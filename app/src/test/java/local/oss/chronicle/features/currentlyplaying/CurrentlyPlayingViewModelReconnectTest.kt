package local.oss.chronicle.features.currentlyplaying

import android.content.SharedPreferences
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import local.oss.chronicle.data.local.IBookRepository
import local.oss.chronicle.data.local.ITrackRepository
import local.oss.chronicle.data.local.PrefsRepo
import local.oss.chronicle.data.model.Audiobook
import local.oss.chronicle.data.model.Chapter
import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.sources.plex.PlexConfig
import local.oss.chronicle.features.player.EMPTY_PLAYBACK_STATE
import local.oss.chronicle.features.player.MediaServiceConnection
import local.oss.chronicle.features.player.NOTHING_PLAYING
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class CurrentlyPlayingViewModelReconnectTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()

    private val downloadedBook =
        Audiobook(
            id = "plex:20511",
            source = 0L,
            title = "Downloaded Book",
            isCached = true,
            libraryId = "plex:library:7",
        )

    private val downloadedTrack =
        MediaItemTrack(
            id = "plex:20512",
            parentKey = "plex:20511",
            title = "Track 1",
            duration = 100_000L,
            progress = 50_000L,
            cached = true,
        )

    private val chapter =
        Chapter(
            title = "Chapter 1",
            id = 1L,
            index = 1L,
            discNumber = 1,
            startTimeOffset = 0L,
            endTimeOffset = 100_000L,
            trackId = "plex:20512",
            bookId = "plex:20511",
        )

    private lateinit var bookRepository: IBookRepository
    private lateinit var trackRepository: ITrackRepository
    private lateinit var mediaServiceConnection: MediaServiceConnection
    private lateinit var transportControls: MediaControllerCompat.TransportControls
    private lateinit var currentlyPlaying: CurrentlyPlaying
    private lateinit var isConnectedLiveData: MutableLiveData<Boolean>
    private lateinit var playbackStateLiveData: MutableLiveData<PlaybackStateCompat>
    private lateinit var nowPlayingLiveData: MutableLiveData<android.support.v4.media.MediaMetadataCompat>

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        bookRepository = mockk(relaxed = true)
        trackRepository = mockk(relaxed = true)
        mediaServiceConnection = mockk(relaxed = true)
        transportControls = mockk(relaxed = true)
        currentlyPlaying = mockk(relaxed = true)

        isConnectedLiveData = MutableLiveData(false)
        playbackStateLiveData = MutableLiveData(EMPTY_PLAYBACK_STATE)
        nowPlayingLiveData = MutableLiveData(NOTHING_PLAYING)

        every { mediaServiceConnection.isConnected } returns isConnectedLiveData
        every { mediaServiceConnection.playbackState } returns playbackStateLiveData
        every { mediaServiceConnection.nowPlaying } returns nowPlayingLiveData
        every { mediaServiceConnection.transportControls } returns transportControls

        every { currentlyPlaying.book } returns MutableStateFlow(downloadedBook)
        every { currentlyPlaying.track } returns MutableStateFlow(downloadedTrack)
        every { currentlyPlaying.chapter } returns MutableStateFlow(chapter)

        every { bookRepository.getAudiobook(downloadedBook.id) } returns MutableLiveData(downloadedBook)
        every { trackRepository.getTracksForAudiobook(downloadedBook.id) } returns
            MutableLiveData(listOf(downloadedTrack))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(): CurrentlyPlayingViewModel {
        val prefsRepo = mockk<PrefsRepo>(relaxed = true)
        every { prefsRepo.jumpBackwardSeconds } returns 10L
        every { prefsRepo.jumpForwardSeconds } returns 30L
        val plexConfig = mockk<PlexConfig>(relaxed = true)
        every { plexConfig.isConnected } returns MutableLiveData(false)

        return CurrentlyPlayingViewModel(
            bookRepository = bookRepository,
            trackRepository = trackRepository,
            localBroadcastManager = mockk(relaxed = true),
            mediaServiceConnection = mediaServiceConnection,
            prefsRepo = prefsRepo,
            plexConfig = plexConfig,
            currentlyPlaying = currentlyPlaying,
            sharedPrefs = mockk<SharedPreferences>(relaxed = true),
        )
    }

    @Test
    fun `loads active book progress and reconnects when playback started externally`() =
        runTest {
            val viewModel = createViewModel()
            var latestPercent: String? = null
            viewModel.progressPercentageString.observeForever { latestPercent = it }

            advanceUntilIdle()

            verify(atLeast = 1) { mediaServiceConnection.connect() }
            assertEquals("50%", latestPercent)
        }

    @Test
    fun `play connects and pauses active playback when service connection was disconnected`() =
        runTest {
            val callbackSlot = slot<() -> Unit?>()
            every { mediaServiceConnection.connect(capture(callbackSlot)) } answers {
                isConnectedLiveData.value = true
                playbackStateLiveData.value =
                    PlaybackStateCompat
                        .Builder()
                        .setState(PlaybackStateCompat.STATE_PLAYING, 50_000L, 1.0f)
                        .build()
                callbackSlot.captured.invoke()
            }

            val viewModel = createViewModel()
            advanceUntilIdle()

            viewModel.play()

            verify(exactly = 1) { mediaServiceConnection.connect(any()) }
            verify(exactly = 1) { transportControls.pause() }
        }

    @Test
    fun `skipBackwards and skipToPrevious connect and dispatch custom action when disconnected`() =
        runTest {
            val callbackSlot = slot<() -> Unit?>()
            every { mediaServiceConnection.connect(capture(callbackSlot)) } answers {
                isConnectedLiveData.value = true
                callbackSlot.captured.invoke()
            }

            val viewModel = createViewModel()
            advanceUntilIdle()

            viewModel.skipBackwards()
            isConnectedLiveData.value = false
            viewModel.skipToPrevious()

            verify(exactly = 2) { transportControls.sendCustomAction(any<PlaybackStateCompat.CustomAction>(), isNull()) }
        }
}
