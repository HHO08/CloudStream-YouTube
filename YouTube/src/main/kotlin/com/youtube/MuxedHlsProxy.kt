package com.youtube

import com.youtube.YouTubeProvider.MediaFormat
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A loopback HLS origin for YouTube's fragmented MP4 adaptive tracks.
 *
 * Dartotsu opens one URL. The origin returns an HLS playlist whose initialization segment and
 * every media segment contain both the selected video track and the selected AAC track. It does
 * not return CloudStream audioTracks and it does not re-encode either track.
 */
internal object MuxedHlsProxy {
    private fun Double.isFiniteCompat(): Boolean = !isNaN() && !isInfinite()

    private const val MAX_SESSIONS = 16
    private const val IDLE_MS = 30 * 60 * 1000L
    private const val MAX_CACHED_SEGMENTS = 8
    private const val MAX_CACHED_SEGMENT_BYTES = 16 * 1024 * 1024
    private const val MAX_PLAN_BYTES = 128L * 1024 * 1024
    private const val MAX_PLAN_FRAGMENTS = 64
    private const val READY_TIMEOUT_SECONDS = 12L
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    private data class Stream(
        val format: MediaFormat,
        val url: String,
        val initStart: Long,
        val initEnd: Long,
        val indexStart: Long,
        val indexEnd: Long,
        val contentLength: Long,
        val codecs: String,
        val lock: Any = Any(),
    ) {
        val itag: String get() = format.itag.toString()
        val cacheKey: String get() = "$url|$indexStart-$indexEnd"
    }

    private data class Selection(
        val video: List<Stream>,
        val audio: Stream,
    )

    private data class SegmentKey(val itag: String, val index: Int)

    private class Response(
        val status: Int,
        val body: ByteArray,
        val contentType: String = "text/plain",
        val contentRange: String? = null,
    )

    /** The URLs and quality identifiers exposed to the YouTube provider. */
    internal class Handle internal constructor(
        private val base: String,
        internal val qualityItags: List<Int>,
        internal val topItag: Int,
        internal val topQuality: Int,
    ) {
        val masterUrl: String get() = "$base/master.m3u8"
        val topUrl: String get() = qualityUrl(topItag)
        fun qualityUrl(itag: Int): String = "$base/v$itag.m3u8"
    }

    private class Session(
        val id: String,
        private val selection: Selection,
        private val headers: Map<String, String>,
        private val server: Server,
    ) {
        val createdAt: Long = System.currentTimeMillis()
        @Volatile
        var lastUsed: Long = createdAt
            private set

        private val fragmentCache = ConcurrentHashMap<String, List<MediaFragment>>()
        private val initCache = ConcurrentHashMap<String, MuxedInit>()
        private val initLock = Any()
        private val segmentCache = Collections.synchronizedMap(
            object : LinkedHashMap<SegmentKey, ByteArray>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SegmentKey, ByteArray>?): Boolean =
                    size > MAX_CACHED_SEGMENTS
            }
        )

        private val audio: Stream get() = selection.audio
        private val video: List<Stream> get() = selection.video

        fun touch() {
            lastUsed = System.currentTimeMillis()
        }

        fun masterPlaylist(): String {
            val base = server.base(id)
            val out = StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n")
            for (stream in video) {
                val attributes = mutableListOf<String>()
                val bandwidth = (stream.format.bitrate.toLong() + audio.format.bitrate.toLong())
                    .coerceAtLeast(1L)
                attributes.add("BANDWIDTH=$bandwidth")
                if (stream.format.width > 0 && stream.format.height > 0) {
                    attributes.add("RESOLUTION=${stream.format.width}x${stream.format.height}")
                }
                if (stream.format.fps > 0.0) {
                    attributes.add("FRAME-RATE=${String.format(Locale.US, "%.3f", stream.format.fps)}")
                }
                attributes.add("CODECS=\"${stream.codecs},${audio.codecs}\"")
                out.append("#EXT-X-STREAM-INF:")
                    .append(attributes.joinToString(","))
                    .append('\n')
                out.append("$base/v${stream.itag}.m3u8\n")
            }
            return out.toString()
        }

        fun mediaPlaylist(itag: String): String? {
            val stream = video.firstOrNull { it.itag == itag } ?: return null
            val audioFuture = submit { fragments(audio) }
            val videoFuture = submit { fragments(stream) }
            val audioFragments = try {
                audioFuture.get(30, TimeUnit.SECONDS)
            } catch (e: Exception) {
                audioFuture.cancel(true)
                videoFuture.cancel(true)
                return null
            }
            val videoFragments = try {
                videoFuture.get(30, TimeUnit.SECONDS)
            } catch (e: Exception) {
                videoFuture.cancel(true)
                return null
            }
            if (audioFragments == null || videoFragments == null) return null
            val plans = Mp4Muxer.planSegments(videoFragments, audioFragments) ?: return null
            return buildMediaPlaylist(stream, plans)
        }

        private fun buildMediaPlaylist(
            stream: Stream,
            plans: List<SegmentPlan>,
        ): String? {
            val base = server.base(id)
            if (plans.isEmpty()) return null
            val body = StringBuilder()
            var targetDuration = 1.0
            for ((index, plan) in plans.withIndex()) {
                val duration = plan.durationSeconds
                if (!duration.isFiniteCompat() || duration <= 0) return null
                targetDuration = maxOf(targetDuration, duration)
                body.append("#EXTINF:")
                    .append(String.format(Locale.US, "%.3f", duration))
                    .append(",\n")
                body.append("$base/s/${stream.itag}/$index\n")
            }
            return "#EXTM3U\n" +
                "#EXT-X-VERSION:7\n" +
                "#EXT-X-TARGETDURATION:${kotlin.math.ceil(targetDuration).toInt().coerceAtLeast(1)}\n" +
                "#EXT-X-MEDIA-SEQUENCE:0\n" +
                "#EXT-X-PLAYLIST-TYPE:VOD\n" +
                "#EXT-X-MAP:URI=\"$base/init/${stream.itag}\"\n" +
                body.toString() +
                "#EXT-X-ENDLIST\n"
        }

        fun init(itag: String): MuxedInit? {
            initCache[itag]?.let { return it }
            val stream = video.firstOrNull { it.itag == itag } ?: return null
            synchronized(initLock) {
                initCache[itag]?.let { return it }
                val videoFuture = submit { fetchRange(stream, stream.initStart, stream.initEnd) }
                val audioFuture = submit { fetchRange(audio, audio.initStart, audio.initEnd) }
                val videoInit = try {
                    videoFuture.get(30, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    videoFuture.cancel(true)
                    audioFuture.cancel(true)
                    return null
                }
                val audioInit = try {
                    audioFuture.get(30, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    audioFuture.cancel(true)
                    return null
                }
                if (videoInit == null || audioInit == null) return null
                val muxed = Mp4Muxer.muxInit(videoInit, audioInit) ?: return null
                initCache[itag] = muxed
                return muxed
            }
        }

        fun segment(itag: String, index: Int): ByteArray? {
            if (index < 0) return null
            val key = SegmentKey(itag, index)
            segmentCache[key]?.let { return it }
            val stream = video.firstOrNull { it.itag == itag } ?: return null
            // The initialization result determines the audio track id used in every fragment.
            val muxedInit = init(itag) ?: return null
            val videoFragments = fragments(stream) ?: return null
            val audioFragments = fragments(audio) ?: return null
            val plans = Mp4Muxer.planSegments(videoFragments, audioFragments) ?: return null
            val plan = plans.getOrNull(index) ?: return null
            var planBytes = 0L
            var planFragments = 0
            for (range in plan.video + plan.audio) {
                if (range.length <= 0 || range.length > MAX_PLAN_BYTES ||
                    planBytes > MAX_PLAN_BYTES - range.length
                ) return null
                planBytes += range.length
                planFragments++
                if (planFragments > MAX_PLAN_FRAGMENTS) return null
            }

            val videoFutures = plan.video.map { range ->
                submit { fetchRange(stream, range.start, range.start + range.length - 1) }
            }
            val audioFutures = plan.audio.map { range ->
                submit { fetchRange(audio, range.start, range.start + range.length - 1) }
            }
            val videoBytes = mutableListOf<ByteArray>()
            val audioBytes = mutableListOf<ByteArray>()
            try {
                for (future in videoFutures) {
                    val bytes = future.get(30, TimeUnit.SECONDS) ?: return null
                    videoBytes.add(bytes)
                }
                for (future in audioFutures) {
                    val bytes = future.get(30, TimeUnit.SECONDS) ?: return null
                    audioBytes.add(bytes)
                }
            } catch (e: Exception) {
                (videoFutures + audioFutures).forEach { it.cancel(true) }
                return null
            }

            // If this plan contains both tracks, every audio range is mandatory. Never turn a
            // failed audio request into a video-only segment.
            val result = Mp4Muxer.muxSegments(videoBytes, audioBytes, muxedInit.audioTrackId)
                ?: return null
            if (result.size <= MAX_CACHED_SEGMENT_BYTES) segmentCache[key] = result
            return result
        }

        /** Fetch and validate the top initialization and first planned segment on a worker. */
        fun validateTop(): Boolean {
            val top = video.firstOrNull() ?: return false
            if (init(top.itag) == null) return false
            return segment(top.itag, 0) != null
        }

        fun prefetch() {
            server.executor.execute {
                validateTop()
            }
        }

        private fun fragments(stream: Stream): List<MediaFragment>? {
            fragmentCache[stream.cacheKey]?.let { return it }
            synchronized(stream.lock) {
                fragmentCache[stream.cacheKey]?.let { return it }
                val indexBytes = fetchRange(stream, stream.indexStart, stream.indexEnd) ?: return null
                val result = Mp4Muxer.fragments(
                    indexBytes,
                    stream.indexStart,
                    stream.contentLength,
                ) ?: return null
                fragmentCache[stream.cacheKey] = result
                return result
            }
        }

        private fun <T> submit(block: () -> T): Future<T> =
            server.executor.submit(Callable { block() })

        /** Fetch exactly one bounded upstream range; never download a whole adaptive file. */
        private fun fetchRange(stream: Stream, start: Long, end: Long): ByteArray? {
            if (start < 0 || end < start || end >= stream.contentLength) return null
            val length = end - start + 1
            if (length <= 0 || length > 64L * 1024 * 1024) return null
            repeat(2) { attempt ->
                val builder = Request.Builder()
                    .url(stream.url)
                    .header("Range", "bytes=$start-$end")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", header("user-agent") ?: DEFAULT_UA)
                for ((key, value) in headers) {
                    if (key.equals("range", true) || key.equals("accept-encoding", true) ||
                        key.equals("user-agent", true) || key.equals("content-length", true) ||
                        key.equals("host", true) || key.equals("connection", true)
                    ) continue
                    builder.header(key, value)
                }
                try {
                    httpClient.newCall(builder.build()).execute().use { response ->
                        // A 200 response can be the entire adaptive file. It is not a safe range
                        // response, even when the requested range happens to start at zero.
                        if (response.code != 206) {
                            if (attempt == 0 && (response.code == 403 || response.code == 429)) {
                                Thread.sleep(250)
                                return@repeat
                            }
                            return null
                        }
                        val contentRange = response.header("Content-Range")?.trim()
                        val rangeMatch = contentRange?.let {
                            Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
                                .matchEntire(it)
                        }
                        if (rangeMatch == null ||
                            rangeMatch.groupValues[1].toLongOrNull() != start ||
                            rangeMatch.groupValues[2].toLongOrNull() != end
                        ) return null
                        val total = rangeMatch.groupValues[3]
                        if (total != "*") {
                            val totalLength = total.toLongOrNull() ?: return null
                            if (totalLength != stream.contentLength || totalLength <= end) return null
                        }
                        val declaredLength = response.header("Content-Length")?.trim()?.toLongOrNull()
                        if (declaredLength != null && declaredLength != length) return null
                        val input = response.body?.byteStream() ?: return null
                        val result = readExactly(input, length.toInt()) ?: return null
                        if (input.read() >= 0) return null
                        return result
                    }
                } catch (_: Exception) {
                    if (attempt == 0) Thread.sleep(250)
                }
            }
            return null
        }

        private fun header(name: String): String? = headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private class Server {
        val port: Int
        val sessions = ConcurrentHashMap<String, Session>()
        val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "youtube-mux-worker").apply { isDaemon = true }
        }
        private val listener: ServerSocket

        init {
            listener = ServerSocket()
            listener.reuseAddress = true
            listener.bind(InetSocketAddress("127.0.0.1", 0))
            port = listener.localPort
            Thread({ acceptLoop() }, "youtube-mux-accept").apply {
                isDaemon = true
                start()
            }
        }

        fun base(token: String): String = "http://127.0.0.1:$port/d/$token"

        private fun acceptLoop() {
            while (!listener.isClosed) {
                try {
                    val socket = listener.accept()
                    executor.execute { handleConnection(socket) }
                } catch (_: Exception) {
                    if (listener.isClosed) break
                }
            }
        }

        private fun handleConnection(socket: Socket) {
            try {
                socket.soTimeout = 10_000
                socket.tcpNoDelay = true
                val input = socket.getInputStream()
                val headerBytes = ByteArrayOutputStream()
                while (headerBytes.size() < 65_536) {
                    val next = input.read()
                    if (next < 0) break
                    headerBytes.write(next)
                    val bytes = headerBytes.toByteArray()
                    if (bytes.size >= 4 && bytes[bytes.size - 4] == 13.toByte() &&
                        bytes[bytes.size - 3] == 10.toByte() &&
                        bytes[bytes.size - 2] == 13.toByte() &&
                        bytes[bytes.size - 1] == 10.toByte()
                    ) break
                }
                val text = String(headerBytes.toByteArray(), Charsets.ISO_8859_1)
                val lines = text.split("\r\n")
                val request = lines.firstOrNull()?.split(" ") ?: return
                if (request.size < 2) return
                val method = request[0]
                val target = request[1]
                val headers = mutableMapOf<String, String>()
                for (line in lines.drop(1)) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
                val path = requestPath(target)
                val headOnly = method == "HEAD"
                val response = if (method != "GET" && !headOnly) {
                    Response(405, ByteArray(0))
                } else {
                    route(path, headers["range"])
                }
                writeResponse(socket, response, headOnly)
            } catch (_: Exception) {
                // A player can disconnect while a segment is being fetched.
            } finally {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun requestPath(target: String): String {
            val withoutQuery = target.substringBefore('?')
            if (withoutQuery.startsWith("http://") || withoutQuery.startsWith("https://")) {
                return try {
                    URI(withoutQuery).rawPath ?: "/"
                } catch (_: Exception) {
                    "/"
                }
            }
            return withoutQuery.ifEmpty { "/" }
        }

        private fun route(path: String, rangeHeader: String?): Response {
            val parts = path.split('/').filter { it.isNotEmpty() }
            if (parts.size < 3 || parts[0] != "d") return Response(404, ByteArray(0))
            val session = sessions[parts[1]] ?: return Response(404, ByteArray(0))
            session.touch()
            val resource = parts.drop(2).joinToString("/")
            return try {
                when {
                    resource == "master.m3u8" -> Response(
                        200,
                        session.masterPlaylist().toByteArray(Charsets.UTF_8),
                        "application/vnd.apple.mpegurl",
                    )
                    resource.startsWith("v") && resource.endsWith(".m3u8") -> {
                        val itag = resource.substring(1, resource.length - 5)
                        val playlist = session.mediaPlaylist(itag)
                            ?: return Response(502, ByteArray(0))
                        Response(
                            200,
                            playlist.toByteArray(Charsets.UTF_8),
                            "application/vnd.apple.mpegurl",
                        )
                    }
                    resource.startsWith("init/") -> {
                        val itag = resource.substringAfter("init/")
                        val init = session.init(itag) ?: return Response(502, ByteArray(0))
                        replyRange(init.bytes, rangeHeader)
                    }
                    resource.startsWith("s/") -> {
                        val rest = resource.substringAfter("s/")
                        val itag = rest.substringBefore('/')
                        val index = rest.substringAfter('/', "").toIntOrNull()
                            ?: return Response(404, ByteArray(0))
                        val segment = session.segment(itag, index)
                            ?: return Response(502, ByteArray(0))
                        replyRange(segment, rangeHeader)
                    }
                    else -> Response(404, ByteArray(0))
                }
            } catch (_: Exception) {
                Response(502, ByteArray(0))
            }
        }

        private fun writeResponse(socket: Socket, response: Response, headOnly: Boolean = false) {
            val reason = when (response.status) {
                200 -> "OK"
                206 -> "Partial Content"
                400 -> "Bad Request"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                416 -> "Range Not Satisfiable"
                502 -> "Bad Gateway"
                else -> "Error"
            }
            val head = StringBuilder()
                .append("HTTP/1.1 ${response.status} $reason\r\n")
                .append("Content-Type: ${response.contentType}\r\n")
                .append("Content-Length: ${response.body.size}\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Connection: close\r\n")
            response.contentRange?.let { head.append("Content-Range: $it\r\n") }
            head.append("\r\n")
            val output = socket.getOutputStream()
            output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (!headOnly) output.write(response.body)
            output.flush()
        }
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val server: Server? by lazy {
        runCatching { Server() }.getOrNull()
    }

    private val nextId = AtomicLong(System.currentTimeMillis())
    private val random = SecureRandom()
    private val nonceAlphabet =
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"

    /** True when at least one complete, muxable MP4 audio/video pair is available. */
    fun canRegister(
        video: List<MediaFormat>,
        audio: List<MediaFormat>,
        durationSeconds: Int,
        isLive: Boolean,
    ): Boolean = select(video, audio, durationSeconds, isLive) != null

    /** Register one playback and return its single muxed HLS entry point. */
    fun register(
        video: List<MediaFormat>,
        audio: List<MediaFormat>,
        headers: Map<String, String>,
        durationSeconds: Int,
        isLive: Boolean,
    ): Handle? {
        val selection = select(video, audio, durationSeconds, isLive) ?: return null
        val origin = server ?: return null
        val id = "m${nextId.incrementAndGet().toString(36)}"
        val session = Session(id, selection, headers, origin)
        origin.sessions[id] = session
        trimSessions(origin, id)
        val validation = origin.executor.submit(Callable { session.validateTop() })
        val ready = try {
            validation.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Exception) {
            validation.cancel(true)
            false
        }
        if (!ready) {
            origin.sessions.remove(id)
            return null
        }
        return Handle(
            base = origin.base(id),
            qualityItags = selection.video.map { it.format.itag },
            topItag = selection.video.first().format.itag,
            topQuality = selection.video.first().format.quality,
        )
    }

    private fun trimSessions(origin: Server, keep: String) {
        val now = System.currentTimeMillis()
        val expired = origin.sessions.entries
            .filter { now - it.value.lastUsed > IDLE_MS }
            .map { it.key }
        expired.forEach { origin.sessions.remove(it) }
        while (origin.sessions.size >= MAX_SESSIONS) {
            val oldest = origin.sessions.entries
                .filter { it.key != keep }
                .minByOrNull { it.value.createdAt }?.key ?: break
            origin.sessions.remove(oldest)
        }
    }

    private fun select(
        videoFormats: List<MediaFormat>,
        audioFormats: List<MediaFormat>,
        durationSeconds: Int,
        isLive: Boolean,
    ): Selection? {
        if (isLive || durationSeconds <= 0) return null
        // One playback nonce is shared by every media URL in this playback.
        val nonce = newPlaybackNonce()
        val audio = audioFormats.mapNotNull { toStream(it, audio = true, nonce = nonce) }
            .maxWithOrNull(
                compareByDescending<Stream> { it.format.audioDefault }
                    .thenByDescending { it.format.audioOriginal }
                    .thenByDescending { !it.format.audioDubbed }
                    .thenByDescending { !it.format.isDrc }
                    .thenByDescending { it.format.bitrate }
            ) ?: return null
        val video = videoFormats.mapNotNull { toStream(it, audio = false, nonce = nonce) }
            .sortedWith(
                // Dartotsu's mpv build is most reliable with AVC. Prefer it even when a
                // device-dependent HEVC/AV1 rendition has a higher resolution.
                compareBy<Stream> { codecRank(it.codecs) }
                    .thenByDescending { it.format.quality }
                    .thenByDescending { it.format.fps }
                    .thenByDescending { it.format.bitrate }
            )
            .distinctBy { "${it.format.quality}|${codecFamily(it.codecs)}" }
        if (video.isEmpty()) return null
        return Selection(video, audio)
    }

    private fun toStream(format: MediaFormat, audio: Boolean, nonce: String): Stream? {
        val mime = format.mimeType.lowercase(Locale.US)
        if (audio && !mime.startsWith("audio/mp4")) return null
        if (!audio && !mime.startsWith("video/mp4")) return null
        if (format.url.isBlank() || format.initRange.isNullOrBlank() ||
            format.indexRange.isNullOrBlank()
        ) return null
        val init = parseRange(format.initRange) ?: return null
        val index = parseRange(format.indexRange) ?: return null
        val contentLength = format.contentLength.takeIf { it > 0 }
            ?: contentLengthFromUrl(format.url)
            ?: return null
        if (init.first < 0 || index.first < 0 || init.second >= contentLength ||
            index.second >= contentLength || index.first <= init.second ||
            index.second < index.first
        ) return null
        val codecs = format.codecs?.takeIf { it.isNotBlank() } ?: codecFromMime(format.mimeType)
        if (codecs.isBlank()) return null
        val playable = if (audio) {
            codecs.startsWith("mp4a")
        } else {
            listOf("avc1", "avc3", "hvc1", "hev1", "av01")
                .any { codecs.startsWith(it) }
        }
        if (!playable) return null
        return Stream(
            format = format,
            url = withPlaybackNonce(format.url, nonce),
            initStart = init.first,
            initEnd = init.second,
            indexStart = index.first,
            indexEnd = index.second,
            contentLength = contentLength,
            codecs = codecs,
        )
    }

    private fun parseRange(raw: String): Pair<Long, Long>? {
        val parts = raw.trim().split('-', limit = 2)
        if (parts.size != 2) return null
        val start = parts[0].trim().toLongOrNull() ?: return null
        val end = parts[1].trim().toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        return start to end
    }

    private fun contentLengthFromUrl(url: String): Long? =
        Regex("[?&](?:amp;)?clen=(\\d+)(?:&|#|$)").find(url)?.groupValues?.get(1)?.toLongOrNull()

    private fun codecFromMime(mime: String): String =
        Regex("codecs=\\\"([^\\\"]+)\\\"", RegexOption.IGNORE_CASE)
            .find(mime)?.groupValues?.get(1)
            ?: mime.substringAfter("codecs=", "").substringBefore(';').trim('"', ' ', '\'')

    private fun codecRank(codecs: String): Int = when {
        codecs.startsWith("avc") -> 0
        codecs.startsWith("hv") || codecs.startsWith("he") -> 1
        else -> 2
    }

    private fun codecFamily(codecs: String): String = codecs.substringBefore('.')

    private fun newPlaybackNonce(): String = buildString(16) {
        repeat(16) { append(nonceAlphabet[random.nextInt(nonceAlphabet.length)]) }
    }

    private fun withPlaybackNonce(url: String, nonce: String): String {
        val isCdn = url.contains(".googlevideo.com/") || url.contains("//googlevideo.com/")
        if (!isCdn || Regex("[?&]cpn=").containsMatchIn(url)) return url
        val before = url.substringBefore('#')
        val fragment = url.substring(before.length)
        return before + (if ('?' in before) "&" else "?") + "cpn=" + nonce + fragment
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray? {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(result, offset, length - offset)
            if (count < 0) break
            if (count == 0) continue
            offset += count
        }
        return if (offset == length) result else null
    }

    private fun replyRange(body: ByteArray, header: String?): Response {
        val total = body.size.toLong()
        if (header == null) return Response(200, body, "video/mp4")
        val range = parseClientRange(header, total)
            ?: return Response(416, ByteArray(0), "video/mp4", "bytes */$total")
        if (range.first >= total) {
            return Response(416, ByteArray(0), "video/mp4", "bytes */$total")
        }
        val end = minOf(range.second, total - 1)
        val start = range.first
        val slice = body.copyOfRange(start.toInt(), end.toInt() + 1)
        return Response(
            206,
            slice,
            "video/mp4",
            "bytes $start-$end/$total",
        )
    }

    private fun parseClientRange(header: String, total: Long): Pair<Long, Long>? {
        val value = header.trim()
        if (!value.startsWith("bytes=", ignoreCase = true) || value.substringAfter('=').contains(',')) {
            return null
        }
        val range = value.substringAfter('=').trim()
        val parts = range.split('-', limit = 2)
        if (parts.size != 2 || total <= 0) return null
        return if (parts[0].isBlank()) {
            val suffix = parts[1].toLongOrNull() ?: return null
            if (suffix <= 0) return null
            val start = maxOf(0L, total - suffix)
            start to (total - 1)
        } else {
            val start = parts[0].toLongOrNull() ?: return null
            val end = if (parts[1].isBlank()) total - 1 else parts[1].toLongOrNull() ?: return null
            if (start < 0 || end < start) return null
            start to end
        }
    }
}
