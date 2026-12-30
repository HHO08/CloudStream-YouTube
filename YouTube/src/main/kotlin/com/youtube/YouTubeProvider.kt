package com.youtube

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.newMovieLoadResponse
import com.lagradost.cloudstream3.utils.newMovieSearchResponse

/**
 * MuxTube YouTube provider for CloudStream.
 *
 * يتكلم مع YouTube InnerTube API (اللي هو المستعمل في تطبيقات يوتيوب نفسها).
 * الروابط اللي نرجّعها من streamingData.formats هي **مدمجة** (muxed):
 * الصوت والفيديو في رابط واحد — بالضبط كم ما تحب.
 *
 * نستعمل هويات (device clients) متعددة بـ fallback (IOS, ANDROID_VR, ANDROID, WEB)
 * باش نضمن أننا نجيبوا روابط streaming قابلة للتشغيل، مع HLS manifest (يحتوي على
 * الصوت والفيديو) كخيار أول، و MP4 progressive مدمج كخيار ثاني.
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
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** هويات الـ InnerTube اللي نستعملوهم بترتيب (الأول عادةً يعطي HLS كامل). */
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
    )

    private val clients = listOf(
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
            name = "WEB",
            version = "2.20240101.00.00",
            id = "1",
            userAgent = webUA,
        ),
    )

    /** الـ context JSON المطلوب في كل طلب InnerTube. */
    private fun clientContext(c: Client): Map<String, Any> {
        val client = linkedMapOf<String, Any>(
            "clientName" to c.name,
            "clientVersion" to c.version,
            "gl" to "US",
            "hl" to "ar",
        )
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
        "Origin" to mainUrl,
        "Referer" to "$mainUrl/",
        "Accept-Language" to "ar,en;q=0.9",
    )

    /** رابط headers المطلوب عند تشغيل رابط صادر لهوية معينة. */
    private fun linkHeaders(c: Client): Map<String, String> = linkedMapOf(
        "User-Agent" to c.userAgent,
    )

    /** POST على InnerTube endpoint، يرجع JsonNode أو null. */
    private suspend fun postInnerTube(endpoint: String, c: Client, extra: Map<String, Any>): JsonNode? {
        val body = linkedMapOf<String, Any>("context" to clientContext(c))
        body.putAll(extra)
        return runCatching {
            val res = app.post(
                url = "$mainUrl/youtubei/v1/$endpoint?prettyPrint=false",
                headers = headers(c),
                json = body,
            )
            if (res.isSuccessful) mapper.readTree(res.text) else null
        }.getOrNull()
    }

    // ===================== helpers =====================

    private fun text(node: JsonNode, field: String): String? =
        runCatching { if (node.has(field) && !node.get(field).isNull) node.get(field).asText() else null }
            .getOrNull()

    private fun watchUrl(id: String) = "$mainUrl/watch?v=$id"

    /** يستخرج videoId من أي شكل رابط يوتيوب. */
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

    /** quality من qualityLabel (مثال "1080p") أو من itag. */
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
            else -> Qualities.Unknown.value
        }
    }

    /** يجمع كل عقد videoRenderer من أي بنية JSON. */
    private fun collectVideoRenderers(node: JsonNode, out: MutableList<JsonNode>) {
        if (node.has("videoRenderer")) out.add(node.get("videoRenderer"))
        var i = 0
        while (i < node.size()) {
            collectVideoRenderers(node.get(i), out)
            i++
        }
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

    /** نتيجة player: التفاصيل + روابط streaming المدمجة + HLS. */
    private data class PlayerData(
        val title: String,
        val plot: String?,
        val poster: String?,
        val duration: Int,
        val hls: String?,
        val muxed: List<Pair<String, Int>>,
    )

    /** يجيب player response من أول هوية تعطي روابط قابلة للتشغيل. */
    private suspend fun playerFor(videoId: String, clientsToTry: List<Client> = clients): PlayerData? {
        for (c in clientsToTry) {
            val json = postInnerTube("player", c, linkedMapOf(
                "videoId" to videoId,
                "contentCheckOk" to true,
                "racyCheckOk" to true,
            )) ?: continue

            val status = text(json, "playabilityStatus")?.let {
                json.path("playabilityStatus").path("status").asText()
            }
            if (status != "OK") continue

            val vd = json.path("videoDetails")
            val title = text(vd, "title") ?: continue
            val plot = text(vd, "shortDescription")?.ifBlank { null }
            val poster = vd.path("thumbnail").path("thumbnails").path(0).path("url").asText()
                .ifBlank { posterOf(videoId) }
            val duration = text(vd, "lengthSeconds")?.toIntOrNull() ?: 0

            val sd = json.path("streamingData")
            val hls = text(sd, "hlsManifestUrl")
            val muxed = mutableListOf<Pair<String, Int>>()
            sd.path("formats").forEach { f ->
                val url = text(f, "url")?.takeIf { it.isNotBlank() } ?: return@forEach
                muxed.add(url to qualityOf(f))
            }
            if (hls.isNullOrBlank() && muxed.isEmpty()) continue
            return PlayerData(title, plot, poster, duration, hls, muxed)
        }
        return null
    }

    // ===================== search =====================

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val json = postInnerTube("search", clients[3], linkedMapOf(
            "query" to query,
            "params" to "EgIQAQ==", // فيديوهات فقط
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
        // نستعمل البحث كصفحة رئيسية (كل صف يعطي نتائج البحث للكلمة)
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
        // نستعمل player مرة وحدة (من أول هوية تخدم) وضيف كل الروابط المدمجة
        val pd = playerFor(id) ?: return false
        var sent = false
        val seen = HashSet<String>()

        // 1) HLS manifest (يحتوي على الصوت والفيديو مدمجين) — الخيار الأول
        pd.hls?.takeIf { it.isNotBlank() }?.let { hls ->
            if (seen.add("hls")) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name HLS",
                        url = hls,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.headers = linkHeaders(clients[0])
                        this.quality = Qualities.Unknown.value
                    }
                )
                sent = true
            }
        }

        // 2) روابط MP4 progressive **المدمجة** (audio + video في رابط واحد) مرتبة من الأعلى للأسفل
        pd.muxed.sortedByDescending { it.second }
            .distinctBy { it.first }
            .forEach { (url, q) ->
                if (!seen.add(url)) return@forEach
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name ${q}p",
                        url = url,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.headers = linkHeaders(clients[1])
                        this.quality = q
                    }
                )
                sent = true
            }
        return sent
    }
}
