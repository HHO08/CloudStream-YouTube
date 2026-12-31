package com.youtube

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * MuxTube YouTube provider for CloudStream.
 *
 * الهدف: يعطي **ملفات H264 مدمجة** (audio + video في رابط واحد) فقط.
 * ما يعطي صوت وفيديو منفصلين (لا DASH ولا HLS adaptive).
 * كل الروابط من streamingData.formats هي progressive muxed MP4
 * (video/mp4; codecs="avc1...") — تشتغل مباشرة في الـ player بسرعة.
 *
 * مطابق لـ FlixTube: client versions حديثة، music.youtube.com لـ ANDROID_VR،
 * retry mechanism، visitorData bootstrap — كلها عشان تجنب bot-check.
 */
class YouTubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Others)

    private val mapper = ObjectMapper()

    private val webUA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    /** هويات InnerTube — نبدأ باللي يعطي أفضل روابط muxed H264. */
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
    ) {
        fun origin(): String = if (musicHost) "https://music.youtube.com" else "https://www.youtube.com"
    }

    // ANDROID_VR و ANDROID يعطيو أفضل روابط progressive muxed H264
    // ANDROID_VR يستعمل music.youtube.com (app host) — أقل bot-blocking
    private val clients = listOf(
        Client(
            name = "ANDROID_VR",
            version = "1.65.10",
            id = "28",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            osName = "Android",
            osVersion = "12L",
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            androidSdkVersion = "32",
            userAgentInContext = true,
            musicHost = true,
        ),
        Client(
            name = "ANDROID",
            version = "21.26.364",
            id = "3",
            userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
            osName = "Android",
            osVersion = "11",
            androidSdkVersion = "30",
            userAgentInContext = true,
        ),
        Client(
            name = "IOS",
            version = "21.26.4",
            id = "5",
            userAgent = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
            deviceMake = "Apple",
            deviceModel = "iPhone16,2",
            userAgentInContext = true,
        ),
        Client(
            name = "WEB",
            version = "2.20260708.05.00",
            id = "1",
            userAgent = webUA,
        ),
    )

    /** visitorData لي تجي من homepage — يساعد في تجنب bot-check. */
    private var visitorData: String? = null

    /** يجيب visitorData من homepage يوتيوب (بـ timeout). */
    private suspend fun ensureVisitorData() {
        if (visitorData != null) return
        try {
            val res = app.get(
                "https://www.youtube.com/",
                headers = mapOf(
                    "User-Agent" to webUA,
                    "Accept-Language" to "ar,en;q=0.9",
                    "Referer" to "https://www.youtube.com/",
                ),
                timeout = 15L,
            )
            if (res.isSuccessful) {
                Regex("\"visitorData\":\"([^\"]+)\"")
                    .find(res.text)
                    ?.groupValues
                    ?.get(1)
                    ?.let { visitorData = it }
            }
        } catch (_: Exception) {
            // مش ضروري — الـ API يرجع visitorData في الـ response
        }
    }

    /** يحفظ visitorData لي تجي في الـ response. */
    private fun rememberVisitor(root: JsonNode?) {
        val v = runCatching { root?.path("responseContext")?.path("visitorData")?.asText() }.getOrNull()
            ?: return
        visitorData = v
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

    private fun headers(c: Client): Map<String, String> = linkedMapOf(
        "Content-Type" to "application/json",
        "User-Agent" to c.userAgent,
        "X-YouTube-Client-Name" to c.id,
        "X-YouTube-Client-Version" to c.version,
        "X-Goog-Api-Format-Version" to "1",
        "Origin" to c.origin(),
        "Referer" to "${c.origin()}/",
        "Accept-Language" to "ar,en;q=0.9",
    )

    /** headers لازم نرسلها مع رابط التشغيل (الـ googlevideo URL). */
    private fun linkHeaders(c: Client): Map<String, String> = linkedMapOf(
        "User-Agent" to c.userAgent,
    )

    /** POST على InnerTube endpoint — بـ retry و timeout مثل FlixTube. */
    private suspend fun postInnerTube(endpoint: String, c: Client, extra: Map<String, Any>): JsonNode? {
        val body = linkedMapOf<String, Any>("context" to clientContext(c))
        body.putAll(extra)
        val jsonString = runCatching { mapper.writeValueAsString(body) }.getOrNull() ?: return null
        val url = "${c.origin()}/youtubei/v1/$endpoint?prettyPrint=false"

        for (attempt in 1..2) {
            try {
                val res = app.post(
                    url = url,
                    headers = headers(c),
                    requestBody = jsonString.toRequestBody("application/json; charset=utf-8".toMediaType()),
                    timeout = 20L,
                )
                if (!res.isSuccessful) {
                    if (attempt == 2) return null
                    delay(400L)
                    continue
                }
                val root = mapper.readTree(res.text)
                rememberVisitor(root)
                return root
            } catch (e: Exception) {
                if (attempt == 2) return null
                delay(400L)
            }
        }
        return null
    }

    // ===================== helpers =====================

    private fun text(node: JsonNode, field: String): String? =
        runCatching { if (node.has(field) && !node.get(field).isNull) node.get(field).asText() else null }
            .getOrNull()

    private fun watchUrl(id: String) = "$mainUrl/watch?v=$id"

    private fun videoIdOf(url: String): String? {
        val t = url.trim()
        if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(t)) return t
        val query = t.substringAfter('?', "").substringBefore('#')
        for (part in query.split('&')) {
            if (part.startsWith("v=")) {
                val id = part.substring(2).substringBefore('&')
                if (Regex("""^[A-Za-z0-9_-]{11}$""").matches(id)) return id
            }
        }
        listOf(
            Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
            Regex("""youtube\.com/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})"""),
        ).forEach { p ->
            p.find(t)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    private fun posterOf(id: String): String = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    /** quality من qualityLabel أو itag. */
    private fun qualityOf(format: JsonNode): Int {
        val label = text(format, "qualityLabel")
        val m = Regex("""(\d{3,4})p""").find(label ?: "")
        if (m != null) return m.groupValues[1].toIntOrNull() ?: Qualities.Unknown.value
        val itag = format.path("itag").asInt(0)
        return when (itag) {
            18 -> 360
            22 -> 720
            37, 137 -> 1080
            36 -> 240
            17 -> 144
            35 -> 480
            136 -> 720
            135 -> 480
            134 -> 360
            133 -> 240
            132 -> 144
            138 -> 144
            else -> Qualities.Unknown.value
        }
    }

    /** يجمع كل عقد videoRenderer من أي بنية JSON — يتعامل مع Object و Array. */
    private fun collectVideoRenderers(node: JsonNode, out: MutableList<JsonNode>) {
        if (node.has("videoRenderer")) out.add(node.get("videoRenderer"))
        node.fields().forEach { (_, child) -> collectVideoRenderers(child, out) }
        node.elements().forEach { child -> collectVideoRenderers(child, out) }
    }

    private fun rendererToSearch(node: JsonNode): SearchResponse? {
        val id = text(node, "videoId")?.takeIf { Regex("""^[A-Za-z0-9_-]{11}$""").matches(it) } ?: return null
        val title = node.path("title").path("runs").path(0).path("text").asText()
            .ifBlank { node.path("title").path("simpleText").asText() }
            .ifBlank { return null }
        val thumb = node.path("thumbnail").path("thumbnails").path(0).path("url").asText()
            .ifBlank { null }
        return newMovieSearchResponse(title, watchUrl(id), TvType.Movie) {
            this.posterUrl = thumb ?: posterOf(id)
        }
    }

    /** نتيجة player: التفاصيل + روابط muxed H264 المدمجة. */
    private data class PlayerData(
        val title: String,
        val plot: String?,
        val poster: String?,
        val duration: Int,
        val muxed: List<Pair<String, Int>>,
        val client: Client,
    )

    /**
     * يجيب player response من أول هوية تعطي روابط muxed H264 قابلة للتشغيل.
     * يقبل ONLY الـ formats اللي mimeType فيها avc1 (H264).
     */
    private suspend fun playerFor(videoId: String, clientsToTry: List<Client> = clients): PlayerData? {
        ensureVisitorData()
        for (c in clientsToTry) {
            val body = linkedMapOf(
                "videoId" to videoId,
                "contentCheckOk" to true,
                "racyCheckOk" to true,
                "videoCheckOk" to true,
            )
            val json = postInnerTube("player", c, body) ?: continue

            val status = json.path("playabilityStatus").path("status").asText()
            if (status != "OK") continue

            val vd = json.path("videoDetails")
            val title = text(vd, "title") ?: continue
            val plot = text(vd, "shortDescription")?.ifBlank { null }
            val poster = vd.path("thumbnail").path("thumbnails").path(0).path("url").asText()
                .ifBlank { posterOf(videoId) }
            val duration = text(vd, "lengthSeconds")?.toIntOrNull() ?: 0

            val sd = json.path("streamingData")
            val muxed = mutableListOf<Pair<String, Int>>()
            sd.path("formats").forEach { f ->
                // نقبل ONLY الـ progressive muxed H264 (avc1) — ما ناخدش VP9 ولا WebM ولا DASH
                val mimeType = text(f, "mimeType") ?: return@forEach
                if (!mimeType.contains("avc1")) return@forEach  // ما يقبل غير H264
                val url = text(f, "url")?.takeIf { it.isNotBlank() } ?: return@forEach
                muxed.add(url to qualityOf(f))
            }
            if (muxed.isEmpty()) continue  // ما فيه حتى رابط H264 muxed، نجرب الهوية الجاية
            muxed.sortByDescending { it.second }
            return PlayerData(title, plot, poster, duration, muxed, c)
        }
        return null
    }

    // ===================== search =====================

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        ensureVisitorData()
        val json = postInnerTube("search", clients[3], linkedMapOf(
            "query" to query,
            "params" to "EgIQAQ==",
        )) ?: return emptyList()
        val renderers = mutableListOf<JsonNode>()
        collectVideoRenderers(json, renderers)
        return renderers.mapNotNull { rendererToSearch(it) }.distinctBy { it.url }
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
        val id = videoIdOf(url) ?: url.substringAfter("v=").substringBefore("&").trim()
        val pd = playerFor(id)
        val tvType = if (pd?.duration == 0) TvType.Others else TvType.Movie
        return newMovieLoadResponse(
            name = pd?.title ?: "فيديو يوتيوب",
            url = watchUrl(id),
            type = tvType,
            dataUrl = id,
        ) {
            this.posterUrl = pd?.poster
            this.backgroundPosterUrl = pd?.poster
            this.plot = pd?.plot
            this.duration = pd?.let { if (it.duration > 0) (it.duration / 60).toInt() else null }
        }
    }

    // ===================== links =====================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = videoIdOf(data) ?: data.substringAfter("v=").substringBefore("&").trim()
        val pd = playerFor(id) ?: return false
        var sent = false
        val seen = HashSet<String>()
        val linkClient = pd.client

        // روابط MP4 progressive **المدمجة** (audio + video في رابط واحد، H264 فقط)
        // مرتبة من الأعلى جودة للأسفل — الأولى تخدم بسرعة
        pd.muxed.forEach { (url, q) ->
            if (!seen.add(url)) return@forEach
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name ${q}p",
                    url = url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.headers = linkHeaders(linkClient)
                    this.quality = q
                }
            )
            sent = true
        }
        return sent
    }
}
