package local.oss.chronicle.data.sources.plex

import android.net.Uri
import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2core.Extras
import com.tonyodev.fetch2core.InterruptMonitor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OkHttpFetchDownloaderTest {
    private val notInterrupted =
        object : InterruptMonitor {
            override val isInterrupted: Boolean = false
        }

    private val interrupted =
        object : InterruptMonitor {
            override val isInterrupted: Boolean = true
        }

    private fun serverRequest(
        url: String = "https://192-168-1-98.example.plex.direct:32400/library/parts/1/file.m4b?download=1",
        headers: Map<String, String> = mapOf("X-Plex-Token" to "test-token"),
        file: String = "/tmp/plex_1.m4b",
    ) = Downloader.ServerRequest(
        id = 1,
        url = url,
        headers = headers,
        file = file,
        fileUri = Uri.EMPTY,
        tag = "Test Book",
        identifier = 1L,
        requestMethod = "GET",
        extras = Extras.emptyExtras,
        redirected = false,
        redirectUrl = "",
        segment = 0,
    )

    @Test
    fun `execute returns stream metadata and forwards headers with default Referer`() {
        var capturedRequest: Request? = null
        val payload = "audiobook-bytes"
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    capturedRequest = req
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Length", payload.length.toString())
                        .header("Content-MD5", "abc123")
                        .header("Accept-Ranges", "bytes")
                        .body(payload.toResponseBody("audio/mp4".toMediaType()))
                        .build()
                }.build()

        val downloader = OkHttpFetchDownloader(client)
        val response =
            downloader.execute(
                serverRequest(
                    headers =
                        mapOf(
                            "X-Plex-Token" to "test-token",
                            "Range" to "bytes=0-",
                        ),
                ),
                notInterrupted,
            )

        assertNotNull(response)
        response!!
        assertTrue(response.isSuccessful)
        assertEquals(200, response.code)
        assertEquals(payload.length.toLong(), response.contentLength)
        assertEquals("abc123", response.hash)
        assertTrue(response.acceptsRanges)
        assertNull(response.errorResponse)
        assertEquals(payload, response.byteStream!!.bufferedReader().use { it.readText() })

        assertEquals("test-token", capturedRequest?.header("X-Plex-Token"))
        assertEquals("bytes=0-", capturedRequest?.header("Range"))
        assertEquals(1, capturedRequest?.headers("Referer")?.size)
        assertEquals(
            "https://192-168-1-98.example.plex.direct:32400",
            capturedRequest?.header("Referer"),
        )

        downloader.disconnect(response)
        downloader.close()
    }

    @Test
    fun `execute preserves explicit Referer header without duplicating it`() {
        var capturedRequest: Request? = null
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    capturedRequest = req
                    Response
                        .Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }.build()

        val downloader = OkHttpFetchDownloader(client)
        val response =
            downloader.execute(
                serverRequest(headers = mapOf("referer" to "https://custom.example/")),
                notInterrupted,
            )

        assertNotNull(response)
        assertEquals(listOf("https://custom.example/"), capturedRequest?.headers("Referer"))
        downloader.disconnect(response!!)
    }

    @Test
    fun `execute handles 206 partial content with acceptsRanges true`() {
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Length", "4")
                        .body("part".toResponseBody("audio/mp4".toMediaType()))
                        .build()
                }.build()

        val downloader = OkHttpFetchDownloader(client)
        val response = downloader.execute(serverRequest(), notInterrupted)

        assertNotNull(response)
        response!!
        assertTrue(response.isSuccessful)
        assertEquals(206, response.code)
        assertTrue(response.acceptsRanges)
        assertEquals(4L, response.contentLength)
        downloader.disconnect(response)
    }

    @Test
    fun `execute returns error response and null byteStream on non-2xx`() {
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("missing".toResponseBody("text/plain".toMediaType()))
                        .build()
                }.build()

        val downloader = OkHttpFetchDownloader(client)
        val response = downloader.execute(serverRequest(), notInterrupted)

        assertNotNull(response)
        response!!
        assertFalse(response.isSuccessful)
        assertEquals(404, response.code)
        assertNull(response.byteStream)
        assertEquals("missing", response.errorResponse)
        downloader.disconnect(response)
        downloader.close()
    }

    @Test
    fun `execute returns null without calling OkHttp when interrupted`() {
        var called = false
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    called = true
                    chain.proceed(chain.request())
                }.build()

        val downloader = OkHttpFetchDownloader(client)
        val response = downloader.execute(serverRequest(), interrupted)

        assertNull(response)
        assertFalse(called)
    }
}
