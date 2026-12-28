package com.youtube

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure YouTube InnerTube API provider for CloudStream and Dartotsu.
 * Zero external dependencies (uses only CloudStream's built-in NiceHttp + org.json).
 * No API key, no login, no cookies required.
 */
class YoutubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "all"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Others, TvType.Live, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "trending now" to "🔥 Popular",
        "latest trending videos today" to "🆕 Latest",
        "top music hits" to "🎵 Music",
        "gaming highlights" to "🎮 Gaming",
        "movie trailers 4k" to "🎬 Movies & Shows",
        "live stream" to "📡 Live Streams"
    )

    companion object {
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val SEARCH_URL =
            "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val PLAYER_URL =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private const val NEXT_URL =
            "https://www.youtube.com/youtubei/v1/next?prettyPrint=false"

        private val VIDEO_ID_PATTERNS = listOf(
            Regex("""[?&]v=([\w-]{11})"""),
            Regex("""youtu\.be/([\w-]{11})"""),
            Regex("""/shorts/([\w-]{11})"""),
            Regex("""/embed/([\w-]{11})"""),
            Regex("""/live/([\w-]{11})"""),
            Regex("""/v/([\w-]{11})""")
        )

        private val manifests = ConcurrentHashMap<String, String>()
        @Volatile
        private var serverPort: Int = -1
        private val serverLock = Any()

        private fun ensureLocalServer(): Int {
            if (serverPort > 0) return serverPort
            synchronized(serverLock) {
                if (serverPort > 0) return serverPort
                try {
                    val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                    serverPort = ss.localPort
                    Thread({
                        while (!ss.isClosed) {
                            try {
                                val sock = ss.accept()
                                Thread({
                                    try {
                                        sock.soTimeout = 5000
                                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                                        val requestLine = reader.readLine() ?: ""
                                        // Drain all request headers to prevent TCP RST on close
                                        var headerLine = reader.readLine()
                                        while (!headerLine.isNullOrEmpty()) {
                                            headerLine = reader.readLine()
                                        }
                                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                                        val key = path.substringAfterLast("/").substringBefore(".").substringBefore("?")
                                        val xml = manifests[key]
                                        val out = sock.getOutputStream()
                                        if (xml != null) {
                                            val bytes = xml.toByteArray(Charsets.UTF_8)
                                            val header = "HTTP/1.1 200 OK\r\n" +
                                                "Content-Type: application/dash+xml; charset=utf-8\r\n" +
                                                "Content-Length: ${bytes.size}\r\n" +
                                                "Access-Control-Allow-Origin: *\r\n" +
                                                "Connection: close\r\n\r\n"
                                            out.write(header.toByteArray(Charsets.UTF_8))
                                            out.write(bytes)
                                        } else {
                                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                                        }
                                        out.flush()
                                        sock.shutdownOutput()
                                    } catch (_: Throwable) {
                                    } finally {
                                        try { sock.close() } catch (_: Throwable) {}
                                    }
                                }, "yt-mpd-worker").apply { isDaemon = true; start() }
                            } catch (_: Throwable) {
                            }
                        }
                    }, "yt-mpd-server").apply { isDaemon = true; start() }
                } catch (_: Throwable) {
                }
                return serverPort
            }
        }

        private fun escapeXml(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    // ------------------------------------------------------------------ Home

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = try {
            searchInnerTube(request.data)
        } catch (_: Throwable) {
            emptyList()
        }
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    // ---------------------------------------------------------------- Search

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return try {
            searchInnerTube(q)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        return try {
            search(query).take(6)
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun searchInnerTube(query: String): List<SearchResponse> {
        val body = mapOf(
            "context" to mapOf(
                "client" to mapOf(
                    "clientName" to "WEB",
                    "clientVersion" to "2.20250101.00.00",
                    "hl" to "en",
                    "gl" to "US"
                )
            ),
            "query" to query
        )
        val headers = mapOf(
            "User-Agent" to WEB_UA,
            "Content-Type" to "application/json",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        val responseText = app.post(SEARCH_URL, headers = headers, json = body).text
        val root = JSONObject(responseText)
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        val sections = root.optJSONObject("contents")
            ?.optJSONObject("twoColumnSearchResultsRenderer")
            ?.optJSONObject("primaryContents")
            ?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents") ?: return emptyList()

        for (i in 0 until sections.length()) {
            val section = sections.optJSONObject(i) ?: continue
            val itemContents = section.optJSONObject("itemSectionRenderer")
                ?.optJSONArray("contents") ?: continue
            for (j in 0 until itemContents.length()) {
                val item = itemContents.optJSONObject(j) ?: continue
                val vr = item.optJSONObject("videoRenderer") ?: continue
                val videoId = vr.optString("videoId").takeIf { it.length == 11 } ?: continue
                if (!seen.add(videoId)) continue

                val title = readText(vr.optJSONObject("title")) ?: continue
                val thumb = bestThumbnail(vr.optJSONObject("thumbnail"))
                    ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                val watchUrl = "https://www.youtube.com/watch?v=$videoId"
                val isLive = isLiveRenderer(vr)

                results.add(
                    newMovieSearchResponse(
                        title,
                        watchUrl,
                        if (isLive) TvType.Live else TvType.Others
                    ) {
                        this.posterUrl = thumb
                    }
                )
            }
        }
        return results
    }

    // ------------------------------------------------------------------ Load

    override suspend fun load(url: String): LoadResponse {
        val videoId = extractVideoId(url)
            ?: throw ErrorLoadingException("Invalid YouTube URL")
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"

        var title = "YouTube Video"
        var plot: String? = null
        var poster = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
        var durationMin: Int? = null
        var uploader: String? = null
        var isLive = false
        val tags = mutableListOf<String>()
        val recommendations = mutableListOf<SearchResponse>()

        try {
            val player = fetchPlayerJson(
                videoId,
                mapOf(
                    "clientName" to "WEB",
                    "clientVersion" to "2.20250101.00.00",
                    "hl" to "en",
                    "gl" to "US"
                ),
                WEB_UA
            )
            val details = player?.optJSONObject("videoDetails")
            if (details != null) {
                title = details.optString("title").takeIf { it.isNotBlank() } ?: title
                plot = details.optString("shortDescription").takeIf { it.isNotBlank() }
                uploader = details.optString("author").takeIf { it.isNotBlank() }
                isLive = details.optBoolean("isLive", false) ||
                        details.optBoolean("isLiveContent", false)
                val lenSec = details.optString("lengthSeconds").toLongOrNull() ?: 0L
                if (!isLive && lenSec > 0) {
                    durationMin = (lenSec / 60L).toInt().coerceAtLeast(1)
                }
                bestThumbnail(details.optJSONObject("thumbnail"))?.let { poster = it }
                val kw = details.optJSONArray("keywords")
                if (kw != null) {
                    for (i in 0 until minOf(kw.length(), 6)) {
                        kw.optString(i).takeIf { it.isNotBlank() }?.let { tags.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // Load related videos via /next (best effort)
        try {
            val nextBody = mapOf(
                "context" to mapOf(
                    "client" to mapOf(
                        "clientName" to "WEB",
                        "clientVersion" to "2.20250101.00.00",
                        "hl" to "en",
                        "gl" to "US"
                    )
                ),
                "videoId" to videoId
            )
            val nextHeaders = mapOf(
                "User-Agent" to WEB_UA,
                "Content-Type" to "application/json"
            )
            val nextJson = JSONObject(app.post(NEXT_URL, headers = nextHeaders, json = nextBody).text)
            val secondary = nextJson.optJSONObject("contents")
                ?.optJSONObject("twoColumnWatchNextResults")
                ?.optJSONObject("secondaryResults")
                ?.optJSONObject("secondaryResults")
                ?.optJSONArray("results")
            if (secondary != null) {
                val seen = HashSet<String>()
                for (i in 0 until secondary.length()) {
                    val cvr = secondary.optJSONObject(i)?.optJSONObject("compactVideoRenderer")
                        ?: continue
                    val rid = cvr.optString("videoId").takeIf { it.length == 11 } ?: continue
                    if (!seen.add(rid)) continue
                    val rTitle = readText(cvr.optJSONObject("title")) ?: continue
                    val rThumb = bestThumbnail(cvr.optJSONObject("thumbnail"))
                        ?: "https://i.ytimg.com/vi/$rid/hqdefault.jpg"
                    recommendations.add(
                        newMovieSearchResponse(
                            rTitle,
                            "https://www.youtube.com/watch?v=$rid",
                            TvType.Others
                        ) {
                            this.posterUrl = rThumb
                        }
                    )
                }
            }
        } catch (_: Throwable) {
        }

        return newMovieLoadResponse(
            title,
            watchUrl,
            if (isLive) TvType.Live else TvType.Others,
            watchUrl
        ) {
            this.plot = plot
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.duration = durationMin
            this.tags = tags.distinct()
            this.recommendations = recommendations
            if (uploader != null) {
                this.actors = listOf(ActorData(Actor(uploader, "")))
            }
        }
    }

    // -------------------------------------------------------------- LoadLinks

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val videoId = extractVideoId(data) ?: return false
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        var found = false
        var subtitlesLoaded = false
        val seenUrls = HashSet<String>()

        // ANDROID_VR first for instant playback (avoids wasting seconds on slower clients)
        val clients = listOf(
            Triple(
                mapOf(
                    "clientName" to "ANDROID_VR",
                    "clientVersion" to "1.62.27",
                    "deviceMake" to "Oculus",
                    "deviceModel" to "Quest 3",
                    "androidSdkVersion" to 32,
                    "hl" to "en",
                    "gl" to "US"
                ),
                "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                "VR"
            ),
            Triple(
                mapOf(
                    "clientName" to "IOS",
                    "clientVersion" to "20.10.4",
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "hl" to "en",
                    "gl" to "US"
                ),
                "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                "iOS"
            ),
            Triple(
                mapOf(
                    "clientName" to "ANDROID",
                    "clientVersion" to "20.10.38",
                    "androidSdkVersion" to 34,
                    "hl" to "en",
                    "gl" to "US"
                ),
                "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
                "Android"
            ),
            Triple(
                mapOf(
                    "clientName" to "MWEB",
                    "clientVersion" to "2.20250101.00.00",
                    "hl" to "en",
                    "gl" to "US"
                ),
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
                "Mobile"
            )
        )

        val playHeaders = mapOf(
            "User-Agent" to WEB_UA,
            "Referer" to "https://www.youtube.com/",
            "Origin" to "https://www.youtube.com"
        )

        val fallbackVideo = mutableListOf<JSONObject>()
        var bestAudioObj: JSONObject? = null
        var bestAudioBitrate = -1
        var videoDurationSec = 0L

        for ((clientCtx, ua, label) in clients) {
            if (found) break
            try {
                val player = fetchPlayerJson(videoId, clientCtx, ua) ?: continue
                if (videoDurationSec <= 0L) {
                    videoDurationSec = player.optJSONObject("videoDetails")
                        ?.optString("lengthSeconds")?.toLongOrNull() ?: 0L
                }

                if (!subtitlesLoaded) {
                    val captions = player.optJSONObject("captions")
                        ?.optJSONObject("playerCaptionsTracklistRenderer")
                        ?.optJSONArray("captionTracks")
                    if (captions != null && captions.length() > 0) {
                        for (i in 0 until captions.length()) {
                            val cap = captions.optJSONObject(i) ?: continue
                            val baseUrl = cap.optString("baseUrl").takeIf { it.isNotBlank() } ?: continue
                            val langName = readText(cap.optJSONObject("name"))
                                ?: cap.optString("languageCode").ifBlank { "Subtitle" }
                            subtitleCallback(newSubtitleFile(langName, baseUrl))
                        }
                        subtitlesLoaded = true
                    }
                }

                val streaming = player.optJSONObject("streamingData") ?: continue

                // 1) DASH manifest (video + audio synchronized)
                val dashUrl = streaming.optString("dashManifestUrl").takeIf { it.isNotBlank() }
                if (dashUrl != null && seenUrls.add(dashUrl)) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name Auto (DASH)",
                            url = dashUrl,
                            type = ExtractorLinkType.DASH
                        ) {
                            this.headers = playHeaders
                            this.quality = Qualities.P1080.value
                        }
                    )
                    found = true
                }

                // 2) HLS manifest (adaptive video + audio synchronized)
                val hlsUrl = streaming.optString("hlsManifestUrl").takeIf { it.isNotBlank() }
                if (hlsUrl != null && seenUrls.add(hlsUrl)) {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name Auto (HLS)",
                            url = hlsUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.headers = playHeaders
                            this.quality = Qualities.P1080.value
                        }
                    )
                    found = true
                }

                // 3) Progressive muxed MP4 (video + audio in one file)
                val formats = streaming.optJSONArray("formats")
                if (formats != null && formats.length() > 0) {
                    val muxed = mutableListOf<Triple<Int, String, String>>()
                    for (i in 0 until formats.length()) {
                        val f = formats.optJSONObject(i) ?: continue
                        val directUrl = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                        val height = f.optInt("height", 0)
                        val qLabel = f.optString("qualityLabel")
                            .ifBlank { if (height > 0) "${height}p" else "Auto" }
                        muxed.add(Triple(height, qLabel, directUrl))
                    }
                    muxed.sortByDescending { it.first }
                    for ((height, qLabel, directUrl) in muxed) {
                        if (!seenUrls.add(directUrl)) continue
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name $qLabel ($label)",
                                url = directUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.headers = playHeaders
                                this.quality = qualityOf(height)
                            }
                        )
                        found = true
                    }
                }

                // Collect adaptive formats to build a local synchronized DASH MPD (video + audio!)
                val adaptive = streaming.optJSONArray("adaptiveFormats")
                if (adaptive != null && adaptive.length() > 0) {
                    for (i in 0 until adaptive.length()) {
                        val f = adaptive.optJSONObject(i) ?: continue
                        val mime = f.optString("mimeType")
                        val directUrl = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                        if (mime.startsWith("audio/mp4")) {
                            val br = f.optInt("bitrate", 0)
                            if (br > bestAudioBitrate) {
                                bestAudioBitrate = br
                                bestAudioObj = f
                            }
                        } else if (mime.startsWith("video/mp4")) {
                            fallbackVideo.add(f)
                        }
                    }
                    // Stop immediately once we have both video + audio (instant startup!)
                    if (fallbackVideo.isNotEmpty() && bestAudioObj != null) break
                }
            } catch (_: Throwable) {
            }
        }

        // Build and serve a real DASH MPD manifest combining YouTube video + audio locally!
        if (!found && fallbackVideo.isNotEmpty() && bestAudioObj != null) {
            val port = ensureLocalServer()
            val mpdXml = buildDashMpd(fallbackVideo, bestAudioObj!!, videoDurationSec)
            if (port > 0 && mpdXml != null) {
                manifests[videoId] = mpdXml
                val mpdUrl = "http://127.0.0.1:$port/manifest/$videoId.mpd"
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name Auto (DASH)",
                        url = mpdUrl,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.headers = playHeaders
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }
        }

        // Last resort if local MPD couldn't start
        if (!found && fallbackVideo.isNotEmpty()) {
            val sorted = fallbackVideo.sortedByDescending { it.optInt("height", 0) }
            val audioUrl = bestAudioObj?.optString("url")?.takeIf { it.isNotBlank() }
            for (f in sorted) {
                val directUrl = f.optString("url").takeIf { it.isNotBlank() } ?: continue
                if (!seenUrls.add(directUrl)) continue
                val height = f.optInt("height", 0)
                val qLabel = f.optString("qualityLabel")
                    .ifBlank { if (height > 0) "${height}p" else "Auto" }
                val link = newExtractorLink(
                    source = name,
                    name = "$name $qLabel",
                    url = directUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.headers = playHeaders
                    this.quality = qualityOf(height)
                }
                if (audioUrl != null) {
                    attachAudioTrack(link, audioUrl, playHeaders)
                }
                callback(link)
                found = true
            }
        }

        return found
    }

    private fun buildDashMpd(
        videoFormats: List<JSONObject>,
        audioFormat: JSONObject,
        durationSec: Long
    ): String? {
        val sb = StringBuilder()
        val durAttr = if (durationSec > 0) "mediaPresentationDuration=\"PT${durationSec}S\"" else ""
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\" type=\"static\" $durAttr>\n")
        sb.append("  <Period>\n")

        // Video AdaptationSet
        sb.append("    <AdaptationSet mimeType=\"video/mp4\" contentType=\"video\" subsegmentAlignment=\"true\">\n")
        var addedVideo = 0
        for (f in videoFormats.sortedByDescending { it.optInt("height", 0) }.distinctBy { it.optInt("itag", -1) }) {
            val url = f.optString("url").takeIf { it.isNotBlank() } ?: continue
            val initRange = f.optJSONObject("initRange") ?: continue
            val indexRange = f.optJSONObject("indexRange") ?: continue
            val initStart = initRange.optString("start").takeIf { it.isNotBlank() } ?: continue
            val initEnd = initRange.optString("end").takeIf { it.isNotBlank() } ?: continue
            val idxStart = indexRange.optString("start").takeIf { it.isNotBlank() } ?: continue
            val idxEnd = indexRange.optString("end").takeIf { it.isNotBlank() } ?: continue
            val mimeFull = f.optString("mimeType")
            val codecs = Regex("""codecs="([^"]+)"""").find(mimeFull)?.groupValues?.get(1) ?: "avc1.4d401f"
            val bandwidth = f.optInt("bitrate", 500000)
            val width = f.optInt("width", 1280)
            val height = f.optInt("height", 720)
            val itag = f.optInt("itag", addedVideo)
            sb.append("      <Representation id=\"v$itag\" codecs=\"${escapeXml(codecs)}\" bandwidth=\"$bandwidth\" width=\"$width\" height=\"$height\">\n")
            sb.append("        <BaseURL>${escapeXml(url)}</BaseURL>\n")
            sb.append("        <SegmentBase indexRange=\"$idxStart-$idxEnd\"><Initialization range=\"$initStart-$initEnd\"/></SegmentBase>\n")
            sb.append("      </Representation>\n")
            addedVideo++
            if (addedVideo >= 5) break
        }
        sb.append("    </AdaptationSet>\n")

        // Audio AdaptationSet
        val aUrl = audioFormat.optString("url").takeIf { it.isNotBlank() } ?: return null
        val aInit = audioFormat.optJSONObject("initRange") ?: return null
        val aIdx = audioFormat.optJSONObject("indexRange") ?: return null
        val aInitS = aInit.optString("start").takeIf { it.isNotBlank() } ?: return null
        val aInitE = aInit.optString("end").takeIf { it.isNotBlank() } ?: return null
        val aIdxS = aIdx.optString("start").takeIf { it.isNotBlank() } ?: return null
        val aIdxE = aIdx.optString("end").takeIf { it.isNotBlank() } ?: return null
        val aMimeFull = audioFormat.optString("mimeType")
        val aCodecs = Regex("""codecs="([^"]+)"""").find(aMimeFull)?.groupValues?.get(1) ?: "mp4a.40.2"
        val aBandwidth = audioFormat.optInt("bitrate", 128000)
        val aItag = audioFormat.optInt("itag", 140)
        sb.append("    <AdaptationSet mimeType=\"audio/mp4\" contentType=\"audio\">\n")
        sb.append("      <Representation id=\"a$aItag\" codecs=\"${escapeXml(aCodecs)}\" bandwidth=\"$aBandwidth\">\n")
        sb.append("        <BaseURL>${escapeXml(aUrl)}</BaseURL>\n")
        sb.append("        <SegmentBase indexRange=\"$aIdxS-$aIdxE\"><Initialization range=\"$aInitS-$aInitE\"/></SegmentBase>\n")
        sb.append("      </Representation>\n")
        sb.append("    </AdaptationSet>\n")

        sb.append("  </Period>\n")
        sb.append("</MPD>\n")

        return if (addedVideo > 0) sb.toString() else null
    }

    /**
     * Attaches a separate audio track URL to an ExtractorLink via reflection,
     * keeping zero hard dependency on newer CloudStream API versions.
     */
    private fun attachAudioTrack(
        link: ExtractorLink,
        audioUrl: String,
        headers: Map<String, String>
    ) {
        try {
            val audioFileClass = Class.forName("com.lagradost.cloudstream3.AudioFile")
            val ctor = audioFileClass.getConstructor(String::class.java, Map::class.java)
            val setMethod = ExtractorLink::class.java.getMethod("setAudioTracks", List::class.java)
            val audioObj = ctor.newInstance(audioUrl, headers)
            setMethod.invoke(link, listOf(audioObj))
        } catch (_: Throwable) {
        }
    }

    // --------------------------------------------------------------- Helpers

    private suspend fun fetchPlayerJson(
        videoId: String,
        clientCtx: Map<String, Any>,
        userAgent: String
    ): JSONObject? {
        val body = mapOf(
            "context" to mapOf("client" to clientCtx),
            "videoId" to videoId
        )
        val headers = mapOf(
            "User-Agent" to userAgent,
            "Content-Type" to "application/json",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        return try {
            val text = app.post(PLAYER_URL, headers = headers, json = body).text
            JSONObject(text)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readText(obj: JSONObject?): String? {
        if (obj == null) return null
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs: JSONArray = obj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun bestThumbnail(thumbnailObj: JSONObject?): String? {
        val arr = thumbnailObj?.optJSONArray("thumbnails") ?: return null
        if (arr.length() == 0) return null
        val last = arr.optJSONObject(arr.length() - 1) ?: return null
        val u = last.optString("url")
        return when {
            u.startsWith("//") -> "https:$u"
            u.isNotBlank() -> u
            else -> null
        }
    }

    private fun isLiveRenderer(vr: JSONObject): Boolean {
        val badges = vr.optJSONArray("badges") ?: return false
        for (i in 0 until badges.length()) {
            val label = badges.optJSONObject(i)
                ?.optJSONObject("metadataBadgeRenderer")
                ?.optString("label")
                .orEmpty()
            if (label.equals("LIVE", ignoreCase = true)) return true
        }
        return false
    }

    private fun extractVideoId(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.length == 11 && trimmed.matches(Regex("""[\w-]{11}"""))) return trimmed
        for (pattern in VIDEO_ID_PATTERNS) {
            pattern.find(trimmed)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun qualityOf(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1440 -> Qualities.P1440.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        height >= 240 -> Qualities.P240.value
        height >= 144 -> Qualities.P144.value
        else -> Qualities.Unknown.value
    }
}
