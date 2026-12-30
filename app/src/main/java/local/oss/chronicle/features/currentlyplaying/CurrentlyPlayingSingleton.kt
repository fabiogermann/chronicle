package local.oss.chronicle.features.currentlyplaying

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import local.oss.chronicle.data.model.*
import local.oss.chronicle.features.player.PlaybackStateController
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject
import javax.inject.Singleton
import local.oss.chronicle.features.player.OnChapterChangeListener as NewOnChapterChangeListener

/**
 * A global store of state containing information on the [Audiobook]/[MediaItemTrack]/[Chapter]
 * currently playing and the relevant playback information.
 *
 * **ARCHITECTURE CHANGE (PR 2.2):**
 * This singleton now derives all its state from [PlaybackStateController] rather than
 * maintaining its own state. This ensures a single source of truth and prevents
 * state inconsistencies (Critical Issue C1: Chapter detection using stale DB progress).
 *
 * For reactive observation, prefer using [state] StateFlow directly.
 * For legacy code, the [book], [track], and [chapter] StateFlows still work.
 */
@ExperimentalCoroutinesApi
interface CurrentlyPlaying {
    val book: StateFlow<Audiobook>
    val track: StateFlow<MediaItemTrack>
    val chapter: StateFlow<Chapter>

    fun setOnChapterChangeListener(listener: OnChapterChangeListener)

    fun addOnChapterChangeListener(listener: OnChapterChangeListener) {
        setOnChapterChangeListener(listener)
    }

    fun removeOnChapterChangeListener(listener: OnChapterChangeListener) {
    }

    fun update(
        track: MediaItemTrack,
        book: Audiobook,
        tracks: List<MediaItemTrack>,
    )
}

interface OnChapterChangeListener {
    fun onChapterChange(chapter: Chapter)
}

/**
 * Implementation of [CurrentlyPlaying].
 *
 * **Post-Refactor Architecture:**
 * - All state is derived from [PlaybackStateController.state]
 * - No internal mutable state (except for backward compatibility flows)
 * - Chapter detection uses current position from controller, not stale DB data
 * - [update] method is deprecated in favor of direct controller updates
 *
 * **Migration Path:**
 * - Old code using [book], [track], [chapter] flows: continues to work
 * - New code should observe [state] directly from this singleton or controller
 * - [update] is a no-op with deprecation warning
 */
@ExperimentalCoroutinesApi
@Singleton
class CurrentlyPlayingSingleton
    @Inject
    constructor(
        private val playbackStateController: PlaybackStateController,
    ) : CurrentlyPlaying {
        // Use Dispatchers.Main.immediate for proper test dispatcher support
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        // ========================
        // Backward Compatibility Flows
        // ========================
        // These flows derive from PlaybackStateController for legacy code compatibility

        private val _book = MutableStateFlow(EMPTY_AUDIOBOOK)
        override val book: StateFlow<Audiobook> = _book

        private val _track = MutableStateFlow(EMPTY_TRACK)
        override val track: StateFlow<MediaItemTrack> = _track

        private val _chapter = MutableStateFlow(EMPTY_CHAPTER)
        override val chapter: StateFlow<Chapter> = _chapter

        // ========================
        // LiveData Bridge for UI Observation
        // ========================
        // These LiveData fields provide a robust bridge to LiveData for UI observation
        // (StateFlow.asLiveData() has timing issues with mini player updates)

        private val _bookLiveData = MutableLiveData<Audiobook>(EMPTY_AUDIOBOOK)
        val bookLiveData: LiveData<Audiobook> = _bookLiveData

        private val _trackLiveData = MutableLiveData<MediaItemTrack>(EMPTY_TRACK)
        val trackLiveData: LiveData<MediaItemTrack> = _trackLiveData

        private val _chapterLiveData = MutableLiveData<Chapter>(EMPTY_CHAPTER)
        val chapterLiveData: LiveData<Chapter> = _chapterLiveData

        private val _isPlayingLiveData = MutableLiveData<Boolean>(false)
        val isPlayingLiveData: LiveData<Boolean> = _isPlayingLiveData

        /**
         * Exposes the controller's StateFlow for reactive observation.
         * **Prefer this over individual book/track/chapter flows in new code.**
         */
        val state: StateFlow<local.oss.chronicle.features.player.PlaybackState>
            get() = playbackStateController.state

        private val listeners = CopyOnWriteArrayList<OnChapterChangeListener>()

        init {
            // Bridge controller state to backward compatibility flows
            playbackStateController.state.onEach { state ->
                val audiobook = state.audiobook ?: EMPTY_AUDIOBOOK
                _book.value = audiobook
                _bookLiveData.value = audiobook

                // Update track with current position from state
                val currentTrack = state.currentTrack
                val track =
                    if (currentTrack != null) {
                        currentTrack.copy(progress = state.currentTrackPositionMs)
                    } else {
                        EMPTY_TRACK
                    }
                _track.value = track
                _trackLiveData.value = track

                val chapter = state.currentChapter ?: EMPTY_CHAPTER
                _chapter.value = chapter
                _chapterLiveData.value = chapter

                // Update isPlaying state for mini player
                _isPlayingLiveData.value = state.isPlaying

                // Debug logging
                Timber.d("State bridged: isPlaying=${state.isPlaying}, book=${audiobook.title}")
            }.launchIn(scope)

            // Bridge chapter change events from controller to legacy listener
            playbackStateController.addChapterChangeListener(
                object : NewOnChapterChangeListener {
                    override fun onChapterChanged(
                        previousChapter: Chapter?,
                        newChapter: Chapter?,
                        chapterIndex: Int,
                    ) {
                        if (newChapter != null) {
                            listeners.forEach { it.onChapterChange(newChapter) }
                        }
                    }
                },
            )
        }

        override fun setOnChapterChangeListener(listener: OnChapterChangeListener) {
            addOnChapterChangeListener(listener)
        }

        override fun addOnChapterChangeListener(listener: OnChapterChangeListener) {
            if (!listeners.contains(listener)) {
                listeners.add(listener)
            }
        }

        override fun removeOnChapterChangeListener(listener: OnChapterChangeListener) {
            listeners.remove(listener)
        }

        /**
         * Updates the current playback state with track, book, and chapter information.
         *
         * **MIGRATION COMPLETE (PR 5.3):**
         * This method is now a no-op. All state updates are handled by PlaybackStateController.
         * The method signature is kept for backward compatibility with existing callers.
         *
         * State flow:
         * - ProgressUpdater calls playbackStateController.updatePosition()
         * - Controller updates its internal StateFlow
         * - CurrentlyPlayingSingleton observes controller.state in init block
         * - Backward compatibility flows are automatically updated
         *
         * @param track Ignored - for backward compatibility only
         * @param book Ignored - for backward compatibility only
         * @param tracks Ignored - for backward compatibility only
         */
        @Deprecated(
            message = "State is now managed by PlaybackStateController. This method is a no-op kept for backward compatibility.",
            replaceWith =
                ReplaceWith(
                    "// State automatically updated via PlaybackStateController",
                ),
            level = DeprecationLevel.WARNING,
        )
        override fun update(
            track: MediaItemTrack,
            book: Audiobook,
            tracks: List<MediaItemTrack>,
        ) {
            // No-op: State updates are handled by PlaybackStateController
            // The init block observes playbackStateController.state and updates the flows
            Timber.d("CurrentlyPlayingSingleton.update() called - delegating to PlaybackStateController (no-op)")
        }
    }
