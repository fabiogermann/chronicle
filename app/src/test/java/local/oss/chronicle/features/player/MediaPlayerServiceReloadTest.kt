package local.oss.chronicle.features.player

import local.oss.chronicle.data.model.MediaItemTrack
import local.oss.chronicle.data.model.NO_AUDIOBOOK_FOUND_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MediaPlayerServiceReloadTest {
    @Test
    fun `skips connection reload when all active tracks are cached locally`() {
        val cachedTracks =
            listOf(
                MediaItemTrack(id = "plex:20512", parentKey = "plex:20511", cached = true),
                MediaItemTrack(id = "plex:20513", parentKey = "plex:20511", cached = true),
            )

        val result = MediaPlayerService.bookIdForConnectionReload(cachedTracks, "plex:20511")

        assertNull(result)
    }

    @Test
    fun `returns book id rather than track id when reloading streaming tracks`() {
        val streamingTracks =
            listOf(
                MediaItemTrack(id = "plex:20512", parentKey = "plex:20511", cached = false),
            )

        assertEquals(
            "plex:20511",
            MediaPlayerService.bookIdForConnectionReload(streamingTracks, "plex:20511"),
        )
        assertEquals(
            "plex:20511",
            MediaPlayerService.bookIdForConnectionReload(streamingTracks, NO_AUDIOBOOK_FOUND_ID),
        )
    }
}
