package com.youtube

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/**
 * Synchronous HTTP downloader for NewPipeExtractor, backed by OkHttp.
 * No cookies / login required - YouTube public content only.
 */
class YoutubeDownloader(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) : Downloader() {

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override fun execute(request: Request): Response {
        val method = request.httpMethod().uppercase()
        val data = request.dataToSend()

        val body = when (method) {
            "POST", "PUT", "PATCH" -> {
                val mediaType = request.headers()?.entries
                    ?.firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                    ?.value?.firstOrNull()?.toMediaTypeOrNull()
                (data ?: ByteArray(0)).toRequestBody(mediaType)
            }
            else -> if (data != null && data.isNotEmpty()) data.toRequestBody(null) else null
        }

        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .method(method, body)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")

        request.headers()?.forEach { (key, values) ->
            if (key.equals("Accept-Encoding", ignoreCase = true)) return@forEach
            if (values.isNotEmpty()) {
                builder.header(key, values.first())
                for (i in 1 until values.size) builder.addHeader(key, values[i])
            }
        }

        val response = client.newCall(builder.build()).execute()
        val responseBody = response.body?.string().orEmpty()
        val finalUrl = response.request.url.toString()
        val code = response.code
        val message = response.message
        val headers = response.headers.toMultimap()
        response.close()

        return Response(code, message, headers, responseBody, finalUrl)
    }
}
