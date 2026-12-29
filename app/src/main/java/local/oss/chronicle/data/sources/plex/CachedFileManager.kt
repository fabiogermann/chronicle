package local.oss.chronicle.data.sources.plex

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.widget.Toast
import android.widget.Toast.LENGTH_SHORT
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.work.*
import com.tonyodev.fetch2.*
import com.tonyodev.fetch2core.DownloadBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.oss.chronicle.BuildConfig
import local.oss.chronicle.application.Injector
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID
import local.oss.chronicle.features.download.DownloadNotificationWorker
import local.oss.chronicle.features.download.FetchGroupStartFinishListener
import local.oss.chronicle.util.ScopedCoroutineManager
import timber.log.Timber
import java.io.File
import java.io.FileFilter
import javax.inject.Inject

interface ICachedFileManager {
    enum class CacheStatus { CACHED, CACHING, NOT_CACHED }

    val activeBookDownloads: LiveData<Set<String>>

    fun cancelCaching()

    fun cancelGroup(id: String)

    fun downloadTracks(
        bookId: String,
        bookTitle: String,
    )

    suspend fun uncacheAllInLibrary(): Int

    suspend fun deleteCachedBook(bookId: String)

    suspend fun hasUserCachedTracks(): Boolean

    suspend fun refreshTrackDownloadedStatus()

    /**
     * Reconciles DB cached flags against the filesystem for a single book.
     * Cheaper than [refreshTrackDownloadedStatus] — call it when the user opens a book's
     * details page so a stale flag (file deleted after the startup reconcile) is cleared
     * immediately instead of leaving a phantom "downloaded" book that can't be re-downloaded.
     */
    suspend fun refreshDownloadedStatusForBook(bookId: String)
}

interface SimpleSet<T> {
    fun add(elem: T): Boolean

    fun remove(elem: T): Boolean

    operator fun contains(elem: T): Boolean

    val size: Int
}

class CachedFileManager
    @Inject
    constructor(
        private val fetch: Fetch,
        private val prefsRepo: PrefsRepo,
        private val trackRepository: ITrackRepository,
        private val bookRepository: IBookRepository,
        private val plexConfig: PlexConfig,
        private val applicationContext: Context,
    ) : ICachedFileManager {
        // Lazy so construction doesn't touch the Injector singleton (which requires the
        // Application instance to exist). Only uncacheAllInLibrary() reads this; deferring
        // keeps every other path (e.g. refreshTrackDownloadedStatus) constructible in unit tests.
        private val externalFileDirs by lazy { Injector.get().externalDeviceDirs() }

        private val scopeManager = ScopedCoroutineManager()

        private val downloadListener =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: Intent?,
                ) {
                    when (intent?.action) {
                        DownloadNotificationWorker.ACTION_CANCEL_ALL_DOWNLOADS ->
                            Injector.get().fetch()
                                .cancelAll()
                        DownloadNotificationWorker.ACTION_CANCEL_BOOK_DOWNLOAD -> {
                            val bookId =
                                intent.getStringExtra(DownloadNotificationWorker.KEY_BOOK_ID)
                            if (bookId != null) {
                                Timber.i("Cancelling book: $bookId")
                                // Extract numeric ID for Fetch group
                                val numericId = bookId.removePrefix("plex:").toIntOrNull() ?: return
                                Injector.get().fetch().cancelGroup(numericId)
                            }
                        }
                    }
                }
            }

        override fun cancelGroup(id: String) {
            // Extract numeric ID for Fetch group
            val numericId = id.removePrefix("plex:").toIntOrNull() ?: return
            fetch.cancelGroup(numericId)
        }

        override fun cancelCaching() {
            fetch.cancelAll()
        }

        override suspend fun hasUserCachedTracks(): Boolean {
            return withContext(Dispatchers.IO) {
                trackRepository.getCachedTracks().isNotEmpty()
            }
        }

        override fun downloadTracks(
            bookId: String,
            bookTitle: String,
        ) {
            // Add downloads to Fetch
            scopeManager.launchSafe(
                tag = "download-book-$bookId",
                onError = { error ->
                    Timber.e("Failed to download book $bookId: ${error.message}")
                },
            ) {
                fetch.enqueue(makeRequests(bookId, bookTitle)) {
                    val errors =
                        it.mapNotNull { (_, error) ->
                            if (error == Error.NONE) null else error
                        }
                    if (BuildConfig.DEBUG && errors.isNotEmpty()) {
                        Toast.makeText(
                            applicationContext,
                            "Error enqueuing download: $errors",
                            LENGTH_SHORT,
                        ).show()
                    }
                    if (errors.isEmpty()) {
                        DownloadNotificationWorker.start()
                    }
                }
            }
        }

        /**
         * Creates [Request]s for all missing files associated with [bookId]
         *
         * @return the number of files to be downloaded
         */
        private suspend fun makeRequests(
            bookId: String,
            bookTitle: String,
        ): List<Request> {
            // Gets all tracks for album id
            val tracks = trackRepository.getTracksForAudiobookAsync(bookId)
            // Extract numeric ID for Fetch group
            val numericBookId = bookId.removePrefix("plex:").toIntOrNull() ?: return emptyList()

            val cachedFilesDir = prefsRepo.cachedMediaDir
            Timber.i("Caching tracks to: ${cachedFilesDir.path}")
            Timber.i("Tracks to cache: $tracks")

            val requests =
                tracks.mapNotNull { track ->
                    // File exists but is not marked as cached in the database- more likely than not
                    // this means that it has failed to fully download
                    val destFile = File(cachedFilesDir, track.getCachedFileName())
                    val trackCached = track.cached
                    val destFileExists = destFile.exists()

                    // No need to make a new request, the file is already downloaded
                    if (trackCached && destFileExists) {
                        return@mapNotNull null
                    }

                    // File exists but is not marked as cached in the database- probably means a download
                    // has failed. Delete it and try again
                    if (!trackCached && destFileExists) {
                        val deleted = destFile.delete()
                        if (!deleted) {
                            Timber.e("Failed to delete previously cached file. Download will fail!")
                        } else {
                            Timber.e("Succeeding in deleting cached file")
                        }
                    }

                    return@mapNotNull makeTrackDownloadRequest(
                        track,
                        numericBookId,
                        bookTitle,
                        "file://${destFile.absolutePath}",
                    )
                }
            Timber.i("Made download requests: ${requests.map { it.file }}")
            return requests
        }

        /** Create a [Request] for a track download with the proper metadata */
        private fun makeTrackDownloadRequest(
            track: MediaItemTrack,
            bookId: Int,
            bookTitle: String,
            dest: String,
        ) = plexConfig.makeDownloadRequest(track.media, bookId, bookTitle, dest)

        override suspend fun uncacheAllInLibrary(): Int {
            Timber.i("Removing books from library")
            val cachedTrackNamesForLibrary =
                trackRepository.getCachedTracks()
                    .map { it.getCachedFileName() }
            val allCachedTrackFiles =
                externalFileDirs.flatMap { dir ->
                    dir.listFiles(
                        FileFilter {
                            MediaItemTrack.cachedFilePattern.matches(it.name)
                        },
                    )?.toList() ?: emptyList()
                }
            allCachedTrackFiles.forEach {
                Timber.i("Cached for library: $cachedTrackNamesForLibrary")
                if (cachedTrackNamesForLibrary.contains(it.name)) {
                    Timber.i("Deleting file: ${it.name}")
                    it.delete()
                } else {
                    Timber.i("Not deleting file: ${it.name}")
                }
            }
            trackRepository.uncacheAll()
            bookRepository.uncacheAll()
            return allCachedTrackFiles.size
        }

        /**
         * Deletes cached tracks from the filesystem corresponding to [tracks]. Assume all tracks have
         * the correct [MediaItemTrack.parentKey] set
         *
         * Return [Result.success] on successful deletion of all files or [Result.failure] if the
         * deletion of any files fail
         */
        override suspend fun deleteCachedBook(bookId: String) {
            Timber.i("Deleting downloaded book: $bookId")
            activeDownloads.remove(bookId)
            // Extract numeric ID for Fetch group
            val numericBookId = bookId.removePrefix("plex:").toIntOrNull()
            if (numericBookId != null) {
                fetch.deleteGroup(numericBookId)
            }
            withContext(Dispatchers.IO) {
                try {
                    val tracks = trackRepository.getTracksForAudiobookAsync(bookId)
                    tracks.forEach {
                        val trackFile = File(prefsRepo.cachedMediaDir, it.getCachedFileName())
                        trackFile.delete()
                        // now count it as deleted
                        trackRepository.updateCachedStatus(it.id, false)
                    }
                    bookRepository.updateCachedStatus(bookId, false)
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Throwable) {
                    Timber.e("Failed to delete cached book $bookId: ${error.message}")
                }
            }
        }

        /** Set of [Audiobook.id] representing all books being actively downloaded */
        private var activeDownloads =
            object : SimpleSet<String> {
                private val internalSet = mutableSetOf<String>()
                override val size: Int
                    get() = synchronized(internalSet) { internalSet.size }

                override fun add(elem: String): Boolean {
                    val (added, snapshot) =
                        synchronized(internalSet) {
                            internalSet.add(elem) to internalSet.toSet()
                        }
                    _activeBookDownloads.postValue(snapshot)
                    return added
                }

                override fun remove(elem: String): Boolean {
                    val (removed, snapshot) =
                        synchronized(internalSet) {
                            internalSet.remove(elem) to internalSet.toSet()
                        }
                    _activeBookDownloads.postValue(snapshot)
                    return removed
                }

                override fun toString() = synchronized(internalSet) { internalSet.toString() }

                override operator fun contains(elem: String) = synchronized(internalSet) { internalSet.contains(elem) }
            }

        private val _activeBookDownloads = MutableLiveData<Set<String>>()
        override val activeBookDownloads: LiveData<Set<String>>
            get() = _activeBookDownloads

        init {
            applicationContext.registerReceiver(
                downloadListener,
                IntentFilter().apply {
                    addAction(DownloadNotificationWorker.ACTION_CANCEL_BOOK_DOWNLOAD)
                    addAction(DownloadNotificationWorker.ACTION_CANCEL_ALL_DOWNLOADS)
                },
                Context.RECEIVER_NOT_EXPORTED,
            )

            // singleton so we can observe downloads always
            fetch.addListener(
                object : FetchGroupStartFinishListener() {
                    override fun onStarted(
                        groupId: Int,
                        fetchGroup: FetchGroup,
                    ) {
                        // Convert numeric group ID to String format
                        val bookId = "plex:$groupId"
                        if (bookId !in activeDownloads) {
                            Timber.i("Starting downloading book with id: $bookId")
                        }
                        activeDownloads.add(bookId)
                    }

                    override fun onStarted(
                        download: Download,
                        downloadBlocks: List<DownloadBlock>,
                        totalBlocks: Int,
                    ) {
                        Timber.i("Starting download!")
                        DownloadNotificationWorker.start()
                        super.onResumed(download)
                    }

                    override fun onFinished(
                        groupId: Int,
                        fetchGroup: FetchGroup,
                    ) {
                        // Convert numeric group ID to String format
                        val bookId = "plex:$groupId"
                        // Handle the various downloaded statuses
                        Timber.i(
                            "Group change for book with id $bookId: ${fetchGroup.downloads.size} tracks downloaded",
                        )
                        val downloads = fetchGroup.downloads
                        Timber.i(downloads.joinToString { it.status.toString() })
                        activeDownloads.remove(bookId)
                        val downloadSuccess =
                            downloads.isNotEmpty() &&
                                downloads.all { it.status == Status.COMPLETED && it.error == Error.NONE }
                        if (downloadSuccess) {
                            scopeManager.launchSafe(
                                tag = "update-cache-status-$bookId",
                                onError = { error ->
                                    Timber.e("Failed to update cache status for book $bookId: ${error.message}")
                                },
                            ) {
                                withContext(Dispatchers.IO) {
                                    Timber.i("Book download success for ($bookId)")
                                    val tracksForBook =
                                        trackRepository.getAllTracksAsync().filter { it.parentKey == bookId }
                                    tracksForBook.forEach { track ->
                                        trackRepository.updateCachedStatus(track.id, true)
                                    }
                                    Timber.i("Marked ${tracksForBook.size} tracks as cached for ($bookId)")
                                    bookRepository.updateCachedStatus(bookId, true)
                                }
                            }
                        }
                    }
                },
            )
        }

        /**
         * Renames download files written by older app versions to the current FAT/exFAT-safe
         * "plex_<numericId>.<ext>" format (underscore).
         *
         * Two legacy schemes are adopted:
         *  - pre-v0.61.1 "<numericId>.<ext>" ("123.mp3"): TrackDatabase MIGRATION_6_7 rewrote
         *    track ids from Int to "plex:<id>" in the DB but nothing renamed the files on disk,
         *    so after upgrading from ≤0.60.x every downloaded book silently became 'not
         *    downloaded' (the reconcile parsed "123.mp3" as track id "123", found no DB row,
         *    and cleared the cached flag of "plex:123").
         *  - v0.61.1-v0.62.x "plex:<numericId>.<ext>" ("plex:123.mp3"): the ':' is illegal on
         *    FAT/exFAT removable storage, so downloads to an SD card sync location failed at
         *    file-creation time. These files live on internal storage (ext4/f2fs, where ':' is
         *    legal); they are renamed in place to the underscore scheme — no re-download.
         *
         * A legacy file is never renamed over an existing current-format file.
         *
         * @return the ids of the adopted tracks in "plex:<n>" form
         */
        private fun adoptLegacyDownloadFiles(cacheDir: File): List<String> {
            val adopted = mutableListOf<String>()
            cacheDir.listFiles()?.forEach { file ->
                val numeric: String
                val ext: String
                val legacyMatch = LEGACY_CACHED_FILE_PATTERN.matchEntire(file.name)
                val colonMatch = COLON_CACHED_FILE_PATTERN.matchEntire(file.name)
                when {
                    legacyMatch != null -> {
                        numeric = legacyMatch.groupValues[1]
                        ext = legacyMatch.groupValues[2]
                    }
                    colonMatch != null -> {
                        numeric = colonMatch.groupValues[1]
                        ext = colonMatch.groupValues[2]
                    }
                    else -> return@forEach
                }
                val target = File(cacheDir, "plex_$numeric.$ext")
                if (target.exists()) {
                    Timber.w("Leaving legacy file ${file.name} in place: ${target.name} already exists")
                    return@forEach
                }
                if (file.renameTo(target)) {
                    Timber.i("Adopted legacy download file ${file.name} -> ${target.name}")
                    adopted.add("plex:$numeric")
                } else {
                    Timber.e("Failed to rename legacy download file ${file.name}")
                }
            }
            return adopted
        }

        /**
         * Update [trackRepository] and [bookRepository] to reflect downloaded files
         *
         * Deletes files for [Audiobook]s no longer in the database and updates [Audiobook.isCached]
         * for downloaded files which no longer exist on the file system
         */
        override suspend fun refreshTrackDownloadedStatus() {
            val idToFileMap = HashMap<String, File>()
            adoptLegacyDownloadFiles(prefsRepo.cachedMediaDir)
            val trackIdsFoundOnDisk =
                prefsRepo.cachedMediaDir.listFiles(
                    FileFilter {
                        MediaItemTrack.cachedFilePattern.matches(it.name)
                    },
                )?.map {
                    val id = MediaItemTrack.getTrackIdFromFileName(it.name)
                    idToFileMap[id] = it
                    id
                } ?: emptyList()

            val reportedCachedKeys = trackRepository.getCachedTracks().map { it.id }

            val alteredTracks = mutableListOf<String>()

            // Exists in DB but not in cache- remove from DB!
            reportedCachedKeys.filter {
                !trackIdsFoundOnDisk.contains(it)
            }.forEach {
                Timber.i("Removed track: $it")
                alteredTracks.add(it)
                trackRepository.updateCachedStatus(it, false)
            }

            // Exists in cache but not in DB- add to DB!
            trackIdsFoundOnDisk.filter {
                !reportedCachedKeys.contains(it)
            }.forEach {
                val rowsUpdated = trackRepository.updateCachedStatus(it, true)
                if (rowsUpdated == 0) {
                    // TODO: this will be relevant when multiple sources is implemented, but for now
                    //       we just have to trust as we allow users to retain downloads across libraries
//                // File has been orphaned- no longer exists in DB, remove it from file system!
//                idToFileMap[it]?.delete()
                } else {
                    alteredTracks.add(it)
                }
            }

            // Update cached status for the books containing any added/removed tracks
            alteredTracks.map {
                trackRepository.getBookIdForTrack(it)
            }.distinct().forEach { bookId: String ->
                Timber.i("Book: $bookId")
                if (bookId == NO_AUDIOBOOK_FOUND_ID) {
                    return@forEach
                }
                val bookTrackCacheCount =
                    trackRepository.getCachedTrackCountForBookAsync(bookId)
                val bookTrackCount = trackRepository.getTrackCountForBookAsync(bookId)
                val isBookCached = bookTrackCacheCount == bookTrackCount && bookTrackCount > 0
                val book = bookRepository.getAudiobookAsync(bookId)
                if (book != null) {
                    bookRepository.update(
                        book.copy(
                            isCached = isBookCached,
                            chapters = book.chapters.map { it.copy(downloaded = isBookCached) },
                        ),
                    )
                }
            }
        }

        /**
         * Reconciles the cached flags of one book's tracks (and the book itself) against the
         * files actually present in the cache directory.
         *
         * Both stale directions are fixed: a track flagged cached whose file is gone is marked
         * not-cached (the phantom-download dead-end), and a track whose file is present but
         * whose flag was lost (e.g. a download-finish listener that never updated the DB) is
         * marked cached so the book reappears in the offline list.
         */
        override suspend fun refreshDownloadedStatusForBook(bookId: String) {
            withContext(Dispatchers.IO) {
                val cacheDir = prefsRepo.cachedMediaDir
                adoptLegacyDownloadFiles(cacheDir)
                val tracks = trackRepository.getTracksForAudiobookAsync(bookId)
                if (tracks.isEmpty()) return@withContext

                tracks.forEach { track ->
                    val fileExists = File(cacheDir, track.getCachedFileName()).exists()
                    if (track.cached != fileExists) {
                        Timber.i(
                            "Reconcile book $bookId: track ${track.id} cached=${track.cached} " +
                                "but fileExists=$fileExists — correcting",
                        )
                        trackRepository.updateCachedStatus(track.id, fileExists)
                    }
                }

                // Recompute the book-level flag: cached only when every track's file exists.
                val allCached =
                    tracks.all { File(cacheDir, it.getCachedFileName()).exists() }
                val book = bookRepository.getAudiobookAsync(bookId)
                if (book != null && book.isCached != allCached) {
                    Timber.i("Reconcile book $bookId: isCached ${book.isCached} -> $allCached")
                    bookRepository.update(
                        book.copy(
                            isCached = allCached,
                            chapters = book.chapters.map { it.copy(downloaded = allCached) },
                        ),
                    )
                }
            }
        }

        /**
         * Cancels all pending download operations.
         * Call this when the manager is no longer needed to prevent leaks.
         */
        fun cancelAllDownloads() {
            scopeManager.cancelAll()
        }

        /**
         * Cancels a specific download by book ID.
         */
        fun cancelDownload(bookId: String) {
            scopeManager.cancel("download-book-$bookId")
        }

        /**
         * Returns true if a download is in progress for the given book.
         */
        fun isDownloading(bookId: String): Boolean {
            return scopeManager.isActive("download-book-$bookId")
        }

        /**
         * Migrates cached files from being named after the [MediaItemTrack.id] to being named after
         * the persistent part in [MediaItemTrack.media]
         */
        private fun migrateCachedFiles() {
        }

        companion object {
            /**
             * Pre-v0.61.1 download file names: "<numericTrackId>.<ext>" (single dot), e.g.
             * "123.mp3". See [adoptLegacyDownloadFiles].
             */
            private val LEGACY_CACHED_FILE_PATTERN = Regex("""(\d+)\.([^.]+)""")

            /**
             * v0.61.1-v0.62.x download file names: "plex:<numericTrackId>.<ext>", e.g.
             * "plex:123.mp3". The ':' is illegal on FAT/exFAT; adopted to "plex_<n>.<ext>".
             * See [adoptLegacyDownloadFiles].
             */
            private val COLON_CACHED_FILE_PATTERN = Regex("""plex:(\d+)\.([^.]+)""")
        }
    }
