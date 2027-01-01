package com.youtube

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * YouTube provider for CloudStream.
 *
 * YouTube does not always return progressive MP4 files in [streamingData.formats].
 * Recent ANDROID/IOS responses can contain only adaptive video/audio formats, or
 * only an HLS manifest. This provider therefore understands all three shapes:
 *
 * - HLS master manifest (self contained audio + video),
 * - progressive MP4 formats,
 * - adaptive video formats with separate audio tracks.
 *
 * The last option is the same mechanism used by CloudStream's own YouTube
 * extractor: each video link carries [ExtractorLink.audioTracks].
 */
class YouTubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Others)

    private val mapper = ObjectMapper()

    /*
     * YouTube's VISIONOS endpoint can return LOGIN_REQUIRED after repeated
     * HTTP/2 requests from NiceHttp. Keep this provider's API/manifest traffic
     * on HTTP/1.1 without changing CloudStream's shared client.
     */
    private val innerTubeApp: Requests by lazy {
        val cloudStreamApp = app
        Requests().apply {
            baseClient = cloudStreamApp.baseClient.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .build()
            defaultHeaders = cloudStreamApp.defaultHeaders
            defaultReferer = cloudStreamApp.defaultReferer
            defaultData = cloudStreamApp.defaultData
            defaultCookies = cloudStreamApp.defaultCookies
            defaultCacheTime = cloudStreamApp.defaultCacheTime
            defaultCacheTimeUnit = cloudStreamApp.defaultCacheTimeUnit
            defaultTimeOut = cloudStreamApp.defaultTimeOut
            responseParser = cloudStreamApp.responseParser
        }
    }

    private val webUA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    /** A YouTube InnerTube device identity. */
    private data class Client(
        val name: String,
        val version: String,
        val id: String,
        val userAgent: String,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val androidSdkVersion: String? = null,
        val userAgentInContext: Boolean = false,
        val musicHost: Boolean = false,
        val embed: Boolean = false,
    ) {
        fun origin(): String = if (musicHost) "https://music.youtube.com" else "https://www.youtube.com"
    }

    private val webClient = Client(
        name = "WEB",
        version = "2.20260708.05.00",
        id = "1",
        userAgent = webUA,
    )

    /*
     * VISIONOS is deliberately first. In current YouTube responses it provides
     * both a usable HLS manifest and direct adaptive URLs, while the older
     * ANDROID_VR/WEB identities are more often answered with a bot check.
     */
    private val visionOsClient = Client(
        name = "VISIONOS",
        version = "1.02",
        id = "101",
        userAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        osName = "visionOS",
        osVersion = "26.5.23O471",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
        musicHost = true,
    )

    private val iosClient = Client(
        name = "IOS",
        version = "21.26.4",
        id = "5",
        userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.3.2.22D82",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        userAgentInContext = true,
    )

    private val androidVrClient = Client(
        name = "ANDROID_VR",
        version = "1.61.48",
        id = "28",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.61.48 " +
                "(Linux; U; Android 12; en_US; Oculus Quest 3; " +
                "Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
        osName = "Android",
        osVersion = "12",
        deviceMake = "Oculus",
        deviceModel = "Oculus Quest 3",
        androidSdkVersion = "32",
        userAgentInContext = true,
        musicHost = true,
    )

    private val androidClient = Client(
        name = "ANDROID",
        version = "21.26.364",
        id = "3",
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        osName = "Android",
        osVersion = "11",
        androidSdkVersion = "30",
        userAgentInContext = true,
    )

    private val embeddedClient = Client(
        name = "WEB_EMBEDDED_PLAYER",
        version = "2.20260708.00.00",
        id = "56",
        userAgent = webUA,
        embed = true,
    )

    private val playbackClients = listOf(
        visionOsClient,
        iosClient,
        androidVrClient,
        androidClient,
        embeddedClient,
    )

    /** visitorData obtained from the homepage or an InnerTube response. */
    @Volatile
    private var visitorData: String? = null

    internal data class MediaFormat(
        val url: String,
        val quality: Int,
        val bitrate: Int,
        val mimeType: String,
        val itag: Int,
        val sampleRate: Int,
        val initRange: String? = null,
        val indexRange: String? = null,
        val contentLength: Long = 0,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Double = 0.0,
        val codecs: String? = null,
        val audioDefault: Boolean = false,
        val audioOriginal: Boolean = false,
        val audioDubbed: Boolean = false,
        val isDrc: Boolean = false,
    )

    private data class HlsSource(
        val url: String,
        val quality: Int,
    )

    private data class PlayerData(
        val title: String,
        val plot: String?,
        val poster: String?,
        val duration: Int,
        val hls: HlsSource?,
        val muxed: List<MediaFormat>,
        val adaptiveVideo: List<MediaFormat>,
        val audio: List<MediaFormat>,
        val client: Client,
        val isLive: Boolean = false,
    )

    private data class CachedPlayer(
        val data: PlayerData,
        val cachedAt: Long,
    )

    private val playerCache = LinkedHashMap<String, CachedPlayer>()
    private val PLAYER_CACHE_MS = 5 * 60 * 1000L
    private val PLAYER_CACHE_SIZE = 12

    private fun cachedPlayer(videoId: String): PlayerData? = synchronized(playerCache) {
        val hit = playerCache[videoId] ?: return null
        if (System.currentTimeMillis() - hit.cachedAt >= PLAYER_CACHE_MS) {
            playerCache.remove(videoId)
            return null
        }
        hit.data
    }

    private fun cachePlayer(videoId: String, data: PlayerData) = synchronized(playerCache) {
        playerCache[videoId] = CachedPlayer(data, System.currentTimeMillis())
        while (playerCache.size > PLAYER_CACHE_SIZE) {
            playerCache.remove(playerCache.keys.first())
        }
    }

    /** Get visitorData once; a missing value is not fatal. */
    private suspend fun ensureVisitorData() {
        if (visitorData != null) return
        try {
            val res = innerTubeApp.get(
                "https://www.youtube.com/",
                headers = mapOf(
                    "user-agent" to webUA,
                    "Accept-Language" to "ar,en;q=0.9",
                    "Referer" to "https://www.youtube.com/",
                ),
                timeout = 10L,
            )
            if (res.isSuccessful) {
                Regex("\"visitorData\":\"([^\"]+)\"")
                    .find(res.text)
                    ?.groupValues
                    ?.get(1)
                    ?.let { visitorData = it }
            }
        } catch (_: Exception) {
            // The player response can provide visitorData even without the homepage.
        }
    }

    private fun rememberVisitor(root: JsonNode?) {
        val value = text(root?.path("responseContext"), "visitorData") ?: return
        visitorData = value
    }

    private fun clientContext(c: Client): Map<String, Any> {
        val client = linkedMapOf<String, Any>(
            "clientName" to c.name,
            "clientVersion" to c.version,
            "gl" to "US",
            "hl" to "ar",
        )
        visitorData?.let { client["visitorData"] = it }
        if (c.userAgentInContext) client["userAgent"] = c.userAgent
        c.osName?.let { client["osName"] = it }
        c.osVersion?.let { client["osVersion"] = it }
        c.deviceMake?.let { client["deviceMake"] = it }
        c.deviceModel?.let { client["deviceModel"] = it }
        c.androidSdkVersion?.let { client["androidSdkVersion"] = it }
        return linkedMapOf("client" to client)
    }

    private fun headers(c: Client): Map<String, String> {
        val origin = c.origin()
        val result = linkedMapOf(
            "Content-Type" to "application/json",
            // Lowercase replaces NiceHttp's default user-agent (case-sensitive merge).
            "user-agent" to c.userAgent,
            "X-YouTube-Client-Name" to c.id,
            "X-YouTube-Client-Version" to c.version,
            "X-Goog-Api-Format-Version" to "1",
            "Origin" to origin,
            "X-Origin" to origin,
            "Referer" to "$origin/",
            "Accept-Language" to "ar,en;q=0.9",
        )
        visitorData?.let { result["X-Goog-Visitor-Id"] = it }
        return result
    }

    /** Headers required by googlevideo URLs issued for this client. */
    private fun linkHeaders(c: Client): Map<String, String> = linkedMapOf(
        // NiceHttp merges default headers case-sensitively. Lowercase replaces
        // CloudStream's default user-agent instead of sending two agents.
        "user-agent" to c.userAgent,
    )

    private fun playerBody(videoId: String, c: Client): Map<String, Any> {
        val body = linkedMapOf<String, Any>(
            "videoId" to videoId,
            "contentCheckOk" to true,
            "racyCheckOk" to true,
        )
        // Dedicated app hosts reject this extra flag; desktop hosts accept it.
        if (!c.musicHost) body["videoCheckOk"] = true
        if (c.embed) {
            body["thirdParty"] = linkedMapOf("embedUrl" to "https://www.youtube.com/embed/$videoId")
            body["playbackContext"] = linkedMapOf(
                "contentPlaybackContext" to linkedMapOf("html5Preference" to "HTML5_PREF_WANTS"),
            )
        }
        return body
    }

    /** POST to InnerTube with bounded timeouts and no retry for API error statuses. */
    private suspend fun postInnerTube(
        endpoint: String,
        c: Client,
        extra: Map<String, Any>,
    ): JsonNode? {
        val body = linkedMapOf<String, Any>("context" to clientContext(c))
        body.putAll(extra)
        val jsonString = try {
            mapper.writeValueAsString(body)
        } catch (_: Exception) {
            return null
        }
        val url = "${c.origin()}/youtubei/v1/$endpoint?prettyPrint=false"

        for (attempt in 1..2) {
            try {
                val res = innerTubeApp.post(
                    url = url,
                    headers = headers(c),
                    requestBody = jsonString.toRequestBody("application/json; charset=utf-8".toMediaType()),
                    timeout = 12L,
                )
                // A 4xx/5xx response is an API answer, not a network hiccup.
                if (!res.isSuccessful) return null
                val root = mapper.readTree(res.text)
                rememberVisitor(root)
                return root
            } catch (_: Exception) {
                if (attempt == 2) return null
            }
        }
        return null
    }

    // ===================== response helpers =====================

    private fun text(node: JsonNode?, field: String): String? =
        runCatching {
            val value = node?.path(field) ?: return@runCatching null
            if (value.isMissingNode || value.isNull) return@runCatching null
            value.asText().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()

    private fun intField(node: JsonNode, field: String): Int {
        val number = node.path(field).asInt(0)
        if (number > 0) return number
        return node.path(field).asText().toIntOrNull() ?: 0
    }

    private fun longField(node: JsonNode, field: String): Long {
        val number = node.path(field).asLong(0)
        if (number > 0) return number
        return node.path(field).asText().toLongOrNull() ?: 0
    }

    private fun doubleField(node: JsonNode, field: String): Double =
        node.path(field).asDouble(0.0)

    private fun boolField(node: JsonNode, field: String): Boolean =
        node.path(field).asBoolean(false)

    /** YouTube has used both "0-699" and {"start":"0","end":"699"} range shapes. */
    private fun rangeField(node: JsonNode, field: String): String? {
        val value = node.path(field)
        if (value.isTextual) return value.asText().trim().takeIf { it.isNotEmpty() }
        val start = value.path("start")
        val end = value.path("end")
        if (start.isMissingNode || end.isMissingNode || start.isNull || end.isNull) return null
        val first = if (start.isNumber) start.asLong().toString() else start.asText().trim()
        val last = if (end.isNumber) end.asLong().toString() else end.asText().trim()
        if (first.isEmpty() || last.isEmpty()) return null
        return "$first-$last"
    }

    private fun watchUrl(id: String) = "$mainUrl/watch?v=$id"

    private fun videoIdOf(url: String): String? {
        val value = url.trim()
        if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(value)) return value
        val query = value.substringAfter('?', "").substringBefore('#')
        for (part in query.split('&')) {
            if (part.startsWith("v=")) {
                val id = part.substring(2).substringBefore('&')
                if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(id)) return id
            }
        }
        listOf(
            Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
            Regex("""youtube\.com/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})"""),
        ).forEach { pattern ->
            pattern.find(value)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun posterOf(id: String): String = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    /** Quality from the label, dimensions, or a known itag fallback. */
    private fun qualityOf(format: JsonNode): Int {
        val label = text(format, "qualityLabel")
        val match = Regex("""(\d{3,4})p""").find(label ?: "")
        if (match != null) return match.groupValues[1].toIntOrNull() ?: Qualities.Unknown.value
        val height = format.path("height").asInt(0)
        if (height > 0) return height
        return when (format.path("itag").asInt(0)) {
            18 -> 360
            22 -> 720
            37 -> 1080
            38 -> 2160
            36 -> 240
            17 -> 144
            35 -> 480
            134 -> 360
            135 -> 480
            136 -> 720
            137 -> 1080
            248 -> 1440
            249 -> 144
            251 -> 144
            264 -> 1440
            266 -> 2160
            271 -> 1440
            272 -> 2160
            313 -> 2160
            314 -> 2160
            315 -> 2160
            616 -> 2160
            617 -> 2160
            else -> Qualities.Unknown.value
        }
    }

    private fun codecRank(mimeType: String): Int = when {
        mimeType.contains("avc1") -> 3
        mimeType.contains("av01") -> 2
        mimeType.contains("vp09") || mimeType.contains("vp9") -> 1
        else -> 0
    }

    private fun audioRank(mimeType: String): Int = when {
        mimeType.contains("mp4a") -> 2
        mimeType.contains("opus") -> 1
        else -> 0
    }

    private fun audioCodec(mimeType: String): String = when {
        mimeType.contains("mp4a") -> "aac"
        mimeType.contains("opus") -> "opus"
        else -> mimeType.substringBefore(';')
    }

    private fun videoCodecName(mimeType: String): String = when {
        mimeType.contains("avc1") -> "H264"
        mimeType.contains("av01") -> "AV1"
        mimeType.contains("vp09") || mimeType.contains("vp9") -> "VP9"
        else -> "Video"
    }

    private fun qualityName(quality: Int): String = if (quality > 0) "${quality}p" else "Auto"

    private data class ParsedFormats(
        val muxed: List<MediaFormat>,
        val video: List<MediaFormat>,
        val audio: List<MediaFormat>,
    )

    /** Parse direct URLs only. Cipher-only formats are not playable without a decipher step. */
    private fun parseFormats(streaming: JsonNode): ParsedFormats {
        val muxed = mutableListOf<MediaFormat>()
        val video = mutableListOf<MediaFormat>()
        val audio = mutableListOf<MediaFormat>()

        for (groupName in listOf("formats", "adaptiveFormats")) {
            val group = streaming.path(groupName)
            if (!group.isArray) continue
            val adaptive = groupName == "adaptiveFormats"
            for (index in 0 until group.size()) {
                val format = group.get(index)
                val url = text(format, "url")?.takeIf { it.isNotBlank() } ?: continue
                val mimeType = text(format, "mimeType")?.lowercase() ?: continue
                val codecs = (text(format, "codecs")
                    ?: mimeType.substringAfter("codecs=", ""))
                    .substringBefore(';')
                    .trim()
                    .trim('"', ' ')
                    .ifEmpty { null }
                val audioTrack = format.path("audioTrack")
                val audioLabel = text(audioTrack, "displayName") ?: ""
                val audioDefault = boolField(audioTrack, "audioIsDefault")
                val audioOriginal = boolField(audioTrack, "audioIsOriginal") ||
                    audioDefault || audioLabel.contains("original", ignoreCase = true)
                val item = MediaFormat(
                    url = url,
                    quality = qualityOf(format),
                    bitrate = intField(format, "bitrate"),
                    mimeType = mimeType,
                    itag = format.path("itag").asInt(0),
                    sampleRate = intField(format, "audioSampleRate"),
                    initRange = rangeField(format, "initRange"),
                    indexRange = rangeField(format, "indexRange"),
                    contentLength = longField(format, "contentLength"),
                    width = intField(format, "width"),
                    height = intField(format, "height"),
                    fps = doubleField(format, "fps"),
                    codecs = codecs,
                    audioDefault = audioDefault,
                    audioOriginal = audioOriginal,
                    audioDubbed = boolField(audioTrack, "audioIsDubbed"),
                    isDrc = boolField(format, "isDrc") || boolField(audioTrack, "audioIsDrc"),
                )
                when {
                    adaptive && mimeType.startsWith("audio/") -> audio.add(item)
                    adaptive && mimeType.startsWith("video/") -> video.add(item)
                    !adaptive && mimeType.startsWith("video/") -> muxed.add(item)
                }
            }
        }

        val videoComparator = compareByDescending<MediaFormat> { it.quality }
            .thenByDescending { codecRank(it.mimeType) }
            .thenByDescending { it.bitrate }
        val muxedComparator = compareByDescending<MediaFormat> { it.quality }
            .thenByDescending { codecRank(it.mimeType) }
            .thenByDescending { it.bitrate }

        val cleanVideo = video.distinctBy { it.url }
            .sortedWith(videoComparator)
            .distinctBy { "${it.quality}|${it.mimeType.substringBefore(';')}" }
            .take(16)
        val cleanMuxed = muxed.distinctBy { it.url }
            .sortedWith(muxedComparator)
            .distinctBy { "${it.quality}|${it.mimeType.substringBefore(';')}" }
            .take(8)

        // Keep one AAC and, when available, one Opus track. Both are direct
        // progressive audio files, so CloudStream can attach them to video links.
        val audioComparator = compareByDescending<MediaFormat> { audioRank(it.mimeType) }
            .thenByDescending { it.audioDefault }
            .thenByDescending { it.audioOriginal }
            .thenByDescending { !it.audioDubbed }
            .thenByDescending { !it.isDrc }
            .thenByDescending { it.bitrate }
            .thenByDescending { it.sampleRate }
        val cleanAudio = mutableListOf<MediaFormat>()
        val codecs = HashSet<String>()
        for (item in audio.distinctBy { it.url }.sortedWith(audioComparator)) {
            if (!codecs.add(audioCodec(item.mimeType))) continue
            cleanAudio.add(item)
            if (cleanAudio.size == 2) break
        }

        return ParsedFormats(cleanMuxed, cleanVideo, cleanAudio)
    }

    /** Validate an HLS-only response and read its highest advertised resolution. */
    private suspend fun fetchHls(url: String, c: Client): HlsSource? {
        return try {
            val res = innerTubeApp.get(url, headers = linkHeaders(c), timeout = 12L)
            if (!res.isSuccessful) return null
            val body = res.text
            if (!body.contains("#EXTM3U")) return null
            val quality = Regex("""RESOLUTION=\d+x(\d+)""")
                .findAll(body)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
                ?: Qualities.Unknown.value
            HlsSource(url, quality)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun parsePlayer(json: JsonNode, c: Client, videoId: String): PlayerData? {
        val status = json.path("playabilityStatus").path("status").asText()
        if (status != "OK") return null
        val details = json.path("videoDetails")
        val title = text(details, "title") ?: return null
        val streaming = json.path("streamingData")
        if (streaming.isMissingNode || streaming.isNull) return null

        val formats = parseFormats(streaming)
        val hasDirectSources = formats.muxed.isNotEmpty() ||
            (formats.video.isNotEmpty() && formats.audio.isNotEmpty())
        val hlsUrl = text(streaming, "hlsManifestUrl")
        var hls: HlsSource? = null

        if (hlsUrl != null) {
            if (hasDirectSources) {
                // The direct formats already prove that this response is usable.
                // Avoid an extra manifest request on the normal playback path.
                val quality = (formats.video + formats.muxed).maxOfOrNull { it.quality }
                    ?: Qualities.Unknown.value
                hls = HlsSource(hlsUrl, quality)
            } else {
                // If HLS is the only source, do not hand CloudStream a broken link.
                hls = fetchHls(hlsUrl, c)
            }
        }
        if (!hasDirectSources && hls == null) return null

        val plot = text(details, "shortDescription")?.ifBlank { null }
        val thumbnails = details.path("thumbnail").path("thumbnails")
        val poster = if (thumbnails.isArray && thumbnails.size() > 0) {
            text(thumbnails.get(thumbnails.size() - 1), "url")
        } else {
            null
        } ?: posterOf(videoId)
        val duration = text(details, "lengthSeconds")?.toIntOrNull() ?: 0
        val isLive = boolField(details, "isLiveContent") || boolField(details, "isLive")

        return PlayerData(
            title = title,
            plot = plot,
            poster = poster,
            duration = duration,
            hls = hls,
            muxed = formats.muxed,
            adaptiveVideo = formats.video,
            audio = formats.audio,
            client = c,
            isLive = isLive,
        )
    }

    /** Return the first response that actually contains a usable source. */
    private suspend fun playerFor(videoId: String): PlayerData? {
        cachedPlayer(videoId)?.let { return it }
        ensureVisitorData()
        for (client in playbackClients) {
            val json = postInnerTube("player", client, playerBody(videoId, client)) ?: continue
            val data = parsePlayer(json, client, videoId) ?: continue
            cachePlayer(videoId, data)
            return data
        }
        return null
    }

    // ===================== search =====================

    private fun collectVideoRenderers(node: JsonNode?, out: MutableList<JsonNode>) {
        if (node == null || node.isNull || node.isMissingNode) return
        if (node.isObject) {
            node.get("videoRenderer")?.takeIf { it.isObject }?.let { out.add(it) }
            node.fields().forEach { (_, child) -> collectVideoRenderers(child, out) }
        } else if (node.isArray) {
            node.forEach { collectVideoRenderers(it, out) }
        }
    }

    private fun rendererToSearch(node: JsonNode): SearchResponse? {
        val id = text(node, "videoId")
            ?.takeIf { Regex("""^[A-Za-z0-9_-]{11}$""").matches(it) } ?: return null
        val title = node.path("title").path("runs").path(0).path("text").asText()
            .ifBlank { node.path("title").path("simpleText").asText() }
            .ifBlank { return null }
        val thumb = node.path("thumbnail").path("thumbnails").path(0).path("url").asText()
            .ifBlank { null }
        return newMovieSearchResponse(title, watchUrl(id), TvType.Movie) {
            this.posterUrl = thumb ?: posterOf(id)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        return try {
            ensureVisitorData()
            val json = postInnerTube(
                "search",
                webClient,
                linkedMapOf(
                    "query" to query,
                    "params" to "EgIQAQ==",
                ),
            ) ?: return emptyList()
            val renderers = mutableListOf<JsonNode>()
            collectVideoRenderers(json, renderers)
            renderers.mapNotNull { rendererToSearch(it) }.distinctBy { it.url }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override val mainPage = mainPageOf(
        "الشائع" to "trending",
        "موسيقى" to "music",
        "ألعاب" to "gaming",
        "أفلام" to "movie",
        "تقنية" to "tech",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val results = search(request.data)
        return newHomePageResponse(request.name, results, hasNext = false)
    }

    // ===================== details =====================

    override suspend fun load(url: String): LoadResponse {
        val id = videoIdOf(url) ?: return newMovieLoadResponse(
            name = "رابط يوتيوب غير صالح",
            url = url,
            type = TvType.Others,
            dataUrl = url,
        ) {}
        val data = playerFor(id)
        val tvType = if (data?.duration == 0) TvType.Others else TvType.Movie
        return newMovieLoadResponse(
            name = data?.title ?: "فيديو يوتيوب",
            url = watchUrl(id),
            type = tvType,
            dataUrl = id,
        ) {
            this.posterUrl = data?.poster
            this.backgroundPosterUrl = data?.poster
            this.plot = data?.plot
            this.duration = data?.let { if (it.duration > 0) (it.duration / 60).toInt() else null }
        }
    }

    // ===================== links =====================

    /** Build AudioFile objects outside callbacks so this remains suspend-safe. */
    private suspend fun makeAudioTracks(
        audio: List<MediaFormat>,
        headers: Map<String, String>,
    ): List<AudioFile> {
        val result = mutableListOf<AudioFile>()
        for (item in audio) {
            result.add(
                newAudioFile(item.url) {
                    this.headers = headers
                }
            )
        }
        return result
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val id = videoIdOf(data) ?: return false
        return try {
            val player = playerFor(id) ?: return false
            val headers = linkHeaders(player.client)
            val seen = HashSet<String>()
            var sent = false

            // A local origin can put the selected AAC track and the selected video track into one
            // fragmented-MP4 HLS presentation. Dartotsu opens this one URL; no audioTracks entry
            // is needed (or wanted) for these links.
            val muxedHandle = if (!isCasting && !player.isLive && player.duration > 0 &&
                player.adaptiveVideo.isNotEmpty() && player.audio.isNotEmpty()
            ) {
                runCatching {
                    MuxedHlsProxy.register(
                        video = player.adaptiveVideo,
                        audio = player.audio,
                        headers = headers,
                        durationSeconds = player.duration,
                        isLive = player.isLive,
                    )
                }.getOrNull()
            } else {
                null
            }

            if (muxedHandle != null) {
                if (seen.add("muxed-hls|master")) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name Muxed HLS Auto",
                            url = muxedHandle.masterUrl,
                            type = ExtractorLinkType.M3U8,
                        ) {
                            this.headers = headers
                            this.quality = muxedHandle.topQuality
                        }
                    )
                    sent = true
                }

                // Keep explicit quality choices as well as the master. Each media playlist contains
                // both tracks, so choosing one does not reintroduce a separate audio input.
                val emittedQualities = HashSet<Int>()
                for (itag in muxedHandle.qualityItags) {
                    val format = player.adaptiveVideo.firstOrNull { it.itag == itag } ?: continue
                    if (!emittedQualities.add(format.quality)) continue
                    if (!seen.add("muxed-hls|$itag")) continue
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name ${qualityName(format.quality)} Muxed HLS",
                            url = muxedHandle.qualityUrl(itag),
                            type = ExtractorLinkType.M3U8,
                        ) {
                            this.headers = headers
                            this.quality = format.quality
                        }
                    )
                    sent = true
                }

                // Progressive MP4s are already single-file fallbacks, usually at lower quality.
                for (format in player.muxed) {
                    if (!seen.add("muxed|${format.url}")) continue
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name ${qualityName(format.quality)} MP4",
                            url = format.url,
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            this.headers = headers
                            this.quality = format.quality
                        }
                    )
                    sent = true
                }
                return sent
            }

            // Casting is outside the Dartotsu single-file contract: a loopback origin is not
            // reachable from the cast receiver. Keep the old casting fallback there. For a normal
            // Dartotsu request, never offer a demuxed HLS rendition or a separate audioTracks
            // attachment when muxing failed; only an already combined progressive MP4 is valid.
            if (isCasting) {
                player.hls?.let { hls ->
                    if (seen.add("hls|${hls.url}")) {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name HLS Auto",
                                url = hls.url,
                                type = ExtractorLinkType.M3U8,
                            ) {
                                this.headers = headers
                                this.quality = hls.quality
                            }
                        )
                        sent = true
                    }
                }

                if (player.adaptiveVideo.isNotEmpty() && player.audio.isNotEmpty()) {
                    val audioTracks = makeAudioTracks(player.audio, headers)
                    for (format in player.adaptiveVideo) {
                        if (!seen.add("adaptive|${format.url}")) continue
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name ${qualityName(format.quality)} ${videoCodecName(format.mimeType)}",
                                url = format.url,
                                type = ExtractorLinkType.VIDEO,
                            ) {
                                this.headers = headers
                                this.quality = format.quality
                                this.audioTracks = audioTracks
                            }
                        )
                        sent = true
                    }
                }
            }

            for (format in player.muxed) {
                if (!seen.add("muxed|${format.url}")) continue
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name ${qualityName(format.quality)} MP4",
                        url = format.url,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.headers = headers
                        this.quality = format.quality
                    }
                )
                sent = true
            }
            sent
        } catch (_: Exception) {
            false
        }
    }
}
