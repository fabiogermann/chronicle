package local.oss.chronicle.features.player

import android.content.ComponentName
import android.content.Context
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.support.v4.media.session.PlaybackStateCompat.Builder
import android.support.v4.media.session.PlaybackStateCompat.STATE_NONE
import androidx.lifecycle.MutableLiveData
import local.oss.chronicle.injection.scopes.ActivityScope
import timber.log.Timber
import javax.inject.Inject

@ActivityScope
class MediaServiceConnection
    @Inject
    constructor(
        applicationContext: Context,
        serviceComponent: ComponentName,
    ) {
        val isConnected = MutableLiveData(false)
        val playbackState = MutableLiveData(EMPTY_PLAYBACK_STATE)
        val nowPlaying = MutableLiveData(NOTHING_PLAYING)

        // Add connection state tracking
        private var isConnecting = false
        private val pendingConnectCallbacks = mutableListOf<() -> Unit?>()

        private val connectionCallbacks =
            object : MediaBrowserCompat.ConnectionCallback() {
                override fun onConnected() {
                    isConnecting = false // Clear connecting flag

                    // Create a MediaControllerCompat from the session token
                    mediaController =
                        MediaControllerCompat(
                            applicationContext,
                            mediaBrowser.sessionToken,
                        ).apply {
                            registerCallback(mediaControllerCallback)
                            this@MediaServiceConnection.transportControls = transportControls
                        }

                    // Update LiveData synchronously on the main thread before running pending
                    // callbacks so callers checking isConnected.value / playbackState.value see
                    // the connected state immediately.
                    isConnected.value = true
                    mediaController?.playbackState?.takeIf { it.state != STATE_NONE }?.let {
                        playbackState.value = it
                    }
                    mediaController
                        ?.metadata
                        ?.takeIf { !it.id.isNullOrEmpty() && !it.title.isNullOrEmpty() }
                        ?.let { nowPlaying.value = it }

                    // Execute pending callbacks from a snapshot to avoid re-entrant modification
                    val callbacks = pendingConnectCallbacks.toList()
                    pendingConnectCallbacks.clear()
                    callbacks.forEach { it.invoke() }
                }

                override fun onConnectionSuspended() {
                    // The Service has crashed. Disable transport controls until it automatically reconnects
                    Timber.i("Service connection suspended")
                    isConnecting = false
                    isConnected.postValue(false)
                }

                override fun onConnectionFailed() {
                    // The Service has refused our connection
                    Timber.i("Service connection failed")
                    isConnecting = false
                    isConnected.postValue(false)
                    pendingConnectCallbacks.clear() // Clear failed callbacks
                }
            }

        val mediaControllerCallback = MediaControllerCallback()

        val mediaBrowser: MediaBrowserCompat =
            MediaBrowserCompat(
                applicationContext,
                serviceComponent,
                connectionCallbacks,
                null,
            )

        var mediaController: MediaControllerCompat? = null

        var transportControls: MediaControllerCompat.TransportControls? = null

        inner class MediaControllerCallback : MediaControllerCompat.Callback() {
            override fun onSessionReady() {
                Timber.i("MediaController session ready")
                super.onSessionReady()
            }

            override fun onPlaybackStateChanged(state: PlaybackStateCompat?) {
                Timber.i("MediaController state: $state")
                playbackState.postValue(state ?: EMPTY_PLAYBACK_STATE)
            }

            override fun onMetadataChanged(metadata: MediaMetadataCompat?) {
                Timber.i("MediaController metadata: ${metadata?.describe()}")
                if (metadata?.id == null || metadata.title == null) {
                    nowPlaying.postValue(NOTHING_PLAYING)
                } else {
                    nowPlaying.postValue(metadata)
                }
            }

            override fun onSessionDestroyed() {
                Timber.i("MediaController callback is kill")
                transportControls = null
                isConnected.postValue(false)
                super.onSessionDestroyed()
            }
        }

        fun disconnect() {
            Timber.i("Disconnecting MediaServiceConnection")
            isConnecting = false
            pendingConnectCallbacks.clear()
            transportControls = null
            isConnected.postValue(false)
            mediaController?.unregisterCallback(mediaControllerCallback)
            mediaBrowser.disconnect()
        }

        fun connect() {
            if (mediaBrowser.isConnected) {
                Timber.d("Already connected")
                return
            }
            if (isConnecting) {
                Timber.d("Connection already in progress, ignoring duplicate connect()")
                return
            }
            isConnecting = true
            mediaBrowser.connect()
        }

        fun connect(onConnected: () -> Unit?) {
            if (mediaBrowser.isConnected) {
                Timber.d("Already connected, executing callback immediately")
                onConnected.invoke()
                return
            }
            pendingConnectCallbacks.add(onConnected)
            if (isConnecting) {
                Timber.d("Connection in progress, queueing callback")
                return
            }
            isConnecting = true
            mediaBrowser.connect()
        }
    }

val EMPTY_PLAYBACK_STATE: PlaybackStateCompat =
    Builder()
        .setState(STATE_NONE, 0, 0f)
        .build()

val NOTHING_PLAYING: MediaMetadataCompat =
    MediaMetadataCompat.Builder()
        .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, "")
        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, "")
        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, 0)
        .build()
