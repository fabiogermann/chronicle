package local.oss.chronicle.data.sources.plex

import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2core.InterruptMonitor
import com.tonyodev.fetch2core.acceptRanges
import com.tonyodev.fetch2core.copyDownloadResponseNoStream
import com.tonyodev.fetch2core.getContentLengthFromHeader
import com.tonyodev.fetch2core.getFileMd5String
import com.tonyodev.fetch2core.getHeaderValue
import com.tonyodev.fetch2core.getRefererFromUrl
import com.tonyodev.fetch2core.getRequestContentLength
import com.tonyodev.fetch2core.getRequestSupportedFileDownloaderTypes
import okhttp3.OkHttpClient
import java.util.Collections
import okhttp3.Request as OkHttpRequest
import okhttp3.Response as OkHttpResponse

/**
 * Fetch [Downloader] backed by [OkHttpClient] so offline downloads use the same
 * DNS resolver (including [PlexDirectDns]), TLS configuration, and timeouts as
 * streaming and API requests instead of Fetch's default `HttpURLConnection` stack.
 */
class OkHttpFetchDownloader(
    private val client: OkHttpClient,
    private val fileDownloaderType: Downloader.FileDownloaderType =
        Downloader.FileDownloaderType.SEQUENTIAL,
) : Downloader<OkHttpClient, OkHttpRequest> {
    private val connections: MutableMap<Downloader.Response, OkHttpResponse> =
        Collections.synchronizedMap(HashMap())

    override fun onPreClientExecute(
        client: OkHttpClient,
        request: Downloader.ServerRequest,
    ): OkHttpRequest {
        val builder =
            OkHttpRequest
                .Builder()
                .url(request.url)
                .method(request.requestMethod, null)

        var hasReferer = false
        for ((key, value) in request.headers) {
            if (key.equals(HEADER_REFERER, ignoreCase = true)) {
                hasReferer = true
            }
            builder.addHeader(key, value)
        }
        if (!hasReferer) {
            builder.addHeader(HEADER_REFERER, getRefererFromUrl(request.url))
        }
        return builder.build()
    }

    override fun execute(
        request: Downloader.ServerRequest,
        interruptMonitor: InterruptMonitor,
    ): Downloader.Response? {
        if (interruptMonitor.isInterrupted) {
            return null
        }

        val okHttpRequest = onPreClientExecute(client, request)
        val okHttpResponse = client.newCall(okHttpRequest).execute()
        val responseHeaders = mutableMapOf<String, MutableList<String>>()
        for (i in 0 until okHttpResponse.headers.size) {
            val name = okHttpResponse.headers.name(i)
            val value = okHttpResponse.headers.value(i)
            responseHeaders.getOrPut(name) { mutableListOf() }.add(value)
        }
        val headersMap: MutableMap<String, List<String>> = responseHeaders.toMutableMap()
        val code = okHttpResponse.code
        val isSuccessful = okHttpResponse.isSuccessful
        val contentLength = getContentLengthFromHeader(headersMap, -1L)
        val byteStream = if (isSuccessful) okHttpResponse.body.byteStream() else null
        val errorResponse =
            if (!isSuccessful) {
                runCatching { okHttpResponse.body.string() }.getOrNull()
            } else {
                null
            }
        val hash = if (isSuccessful) getContentHash(headersMap) else ""
        val acceptsRanges = acceptRanges(code, headersMap)

        val fetchResponse =
            Downloader.Response(
                code = code,
                isSuccessful = isSuccessful,
                contentLength = contentLength,
                byteStream = byteStream,
                request = request,
                hash = hash,
                responseHeaders = headersMap,
                acceptsRanges = acceptsRanges,
                errorResponse = errorResponse,
            )

        onServerResponse(request, copyDownloadResponseNoStream(fetchResponse))
        connections[fetchResponse] = okHttpResponse
        return fetchResponse
    }

    override fun disconnect(response: Downloader.Response) {
        val okHttpResponse = connections.remove(response) ?: return
        runCatching { okHttpResponse.close() }
    }

    override fun close() {
        synchronized(connections) {
            connections.values.forEach { response ->
                runCatching { response.close() }
            }
            connections.clear()
        }
    }

    override fun getContentHash(responseHeaders: MutableMap<String, List<String>>): String = getHeaderValue(responseHeaders, HEADER_CONTENT_MD5, HEADER_CONTENT_MD5.lowercase()) ?: ""

    override fun getFileSlicingCount(
        request: Downloader.ServerRequest,
        contentLength: Long,
    ): Int? = null

    override fun getRequestFileDownloaderType(
        request: Downloader.ServerRequest,
        supportedFileDownloaderTypes: Set<Downloader.FileDownloaderType>,
    ): Downloader.FileDownloaderType = fileDownloaderType

    override fun verifyContentHash(
        request: Downloader.ServerRequest,
        hash: String,
    ): Boolean {
        if (hash.isEmpty()) {
            return true
        }
        return getFileMd5String(request.file)?.contentEquals(hash) ?: true
    }

    override fun onServerResponse(
        request: Downloader.ServerRequest,
        response: Downloader.Response,
    ) = Unit

    override fun getHeadRequestMethodSupported(request: Downloader.ServerRequest): Boolean = false

    override fun getRequestBufferSize(request: Downloader.ServerRequest): Int = DEFAULT_BUFFER_SIZE

    override fun getRequestContentLength(request: Downloader.ServerRequest): Long = getRequestContentLength(request, this)

    override fun getRequestSupportedFileDownloaderTypes(
        request: Downloader.ServerRequest,
    ): Set<Downloader.FileDownloaderType> =
        if (fileDownloaderType == Downloader.FileDownloaderType.SEQUENTIAL) {
            mutableSetOf(fileDownloaderType)
        } else {
            try {
                getRequestSupportedFileDownloaderTypes(request, this)
            } catch (_: Exception) {
                mutableSetOf(fileDownloaderType)
            }
        }

    companion object {
        private const val HEADER_REFERER = "Referer"
        private const val HEADER_CONTENT_MD5 = "Content-MD5"
        private const val DEFAULT_BUFFER_SIZE = 8192
    }
}
