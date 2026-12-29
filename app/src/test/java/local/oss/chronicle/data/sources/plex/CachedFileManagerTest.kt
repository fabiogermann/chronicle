package local.oss.chronicle.data.sources.plex

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchGroup
import com.tonyodev.fetch2.FetchGroupListener
import com.tonyodev.fetch2.Status
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.MediaItemTrack
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Tests for [CachedFileManager] download completion, cancellation, deletion, and
 * active-download snapshot emission (Issue #9).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CachedFileManagerTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var fetch: Fetch
    private lateinit var prefsRepo: PrefsRepo
    private lateinit var trackRepository: ITrackRepository
    private lateinit var bookRepository: IBookRepository
    private lateinit var plexConfig: PlexConfig
    private lateinit var context: Context
    private lateinit var manager: CachedFileManager
    private lateinit var capturedListener: FetchGroupListener

    private val groupId = 100
    private val bookId = "plex:$groupId"
    private val track =
        MediaItemTrack(
            id = "plex:201",
            parentKey = bookId,
            libraryId = "plex:library:1",
            media = "/library/parts/201/file.mp3",
            title = "Chapter 1",
        )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        fetch = mockk(relaxed = true)
        prefsRepo = mockk(relaxed = true)
        trackRepository = mockk(relaxed = true)
        bookRepository = mockk(relaxed = true)
        plexConfig = mockk(relaxed = true)
        context = mockk(relaxed = true)

        every { prefsRepo.cachedMediaDir } returns tempFolder.root
        coEvery { trackRepository.getAllTracksAsync() } returns listOf(track)
        coEvery { trackRepository.getTracksForAudiobookAsync(bookId) } returns listOf(track)

        val listenerSlot = slot<FetchGroupListener>()
        every { fetch.addListener(capture(listenerSlot)) } returns fetch

        manager =
            CachedFileManager(
                fetch = fetch,
                prefsRepo = prefsRepo,
                trackRepository = trackRepository,
                bookRepository = bookRepository,
                plexConfig = plexConfig,
                applicationContext = context,
            )
        capturedListener = listenerSlot.captured
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun downloadWith(
        status: Status,
        error: Error = Error.NONE,
    ): Download =
        mockk(relaxed = true) {
            every { this@mockk.status } returns status
            every { this@mockk.error } returns error
        }

    private fun groupWith(downloads: List<Download>): FetchGroup =
        mockk(relaxed = true) {
            every { this@mockk.downloads } returns downloads
        }

    @Test
    fun `cancelled download group with Error NONE is not marked cached`() =
        runTest {
            val cancelled = downloadWith(Status.CANCELLED, Error.NONE)
            val group = groupWith(listOf(cancelled))

            capturedListener.onAdded(groupId, cancelled, group)
            capturedListener.onCancelled(groupId, cancelled, group)
            testScheduler.advanceUntilIdle()

            assertFalse(
                manager.activeBookDownloads.value
                    .orEmpty()
                    .contains(bookId),
            )
            coVerify(exactly = 0) { trackRepository.updateCachedStatus(any(), true) }
            coVerify(exactly = 0) { bookRepository.updateCachedStatus(any(), true) }
        }

    @Test
    fun `deleted download group with Error NONE is not marked cached`() =
        runTest {
            val deleted = downloadWith(Status.DELETED, Error.NONE)
            val group = groupWith(listOf(deleted))

            capturedListener.onDeleted(groupId, deleted, group)
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { trackRepository.updateCachedStatus(any(), true) }
            coVerify(exactly = 0) { bookRepository.updateCachedStatus(any(), true) }
        }

    @Test
    fun `mixed completed and cancelled download group is not marked cached`() =
        runTest {
            val completed = downloadWith(Status.COMPLETED, Error.NONE)
            val cancelled = downloadWith(Status.CANCELLED, Error.NONE)
            val group = groupWith(listOf(completed, cancelled))

            capturedListener.onCancelled(groupId, cancelled, group)
            testScheduler.advanceUntilIdle()

            coVerify(exactly = 0) { trackRepository.updateCachedStatus(any(), true) }
            coVerify(exactly = 0) { bookRepository.updateCachedStatus(any(), true) }
        }

    @Test
    fun `completed download group with Error NONE marks tracks and book cached`() =
        runTest {
            val completed = downloadWith(Status.COMPLETED, Error.NONE)
            val group = groupWith(listOf(completed))

            capturedListener.onCompleted(groupId, completed, group)
            withTimeout(2_000L) {
                testScheduler.advanceUntilIdle()
            }

            coVerify(timeout = 2_000L) { trackRepository.updateCachedStatus(track.id, true) }
            coVerify(timeout = 2_000L) { bookRepository.updateCachedStatus(bookId, true) }
        }

    @Test
    fun `activeBookDownloads emits immutable snapshots on start and finish`() =
        runTest {
            val active = downloadWith(Status.DOWNLOADING, Error.NONE)
            val group = groupWith(listOf(active))

            capturedListener.onAdded(groupId, active, group)
            val afterStart = manager.activeBookDownloads.value!!
            assertTrue(afterStart.contains(bookId))

            val cancelled = downloadWith(Status.CANCELLED, Error.NONE)
            val finishedGroup = groupWith(listOf(cancelled))
            capturedListener.onCancelled(groupId, cancelled, finishedGroup)
            val afterFinish = manager.activeBookDownloads.value!!

            assertFalse(afterFinish.contains(bookId))
            // Snapshot captured on start must not have been mutated when the book finished.
            assertTrue(afterStart.contains(bookId))
        }

    @Test
    fun `deleteCachedBook deletes file and clears cached flags before returning`() =
        runTest {
            val cachedFile = File(tempFolder.root, track.getCachedFileName())
            cachedFile.writeText("audio-data")
            assertTrue(cachedFile.exists())

            manager.deleteCachedBook(bookId)

            assertFalse(cachedFile.exists())
            coVerify(exactly = 1) { fetch.deleteGroup(groupId) }
            coVerify(exactly = 1) { trackRepository.updateCachedStatus(track.id, false) }
            coVerify(exactly = 1) { bookRepository.updateCachedStatus(bookId, false) }
        }
}
