package com.youtube

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * YouTube provider for CloudStream.
 * Powered by NewPipeExtractor - no API key, no login, no cookies required.
 * Supports: Trending / Music / Gaming / Movies / Podcasts / Live home rows,
 * search, channels, playlists, videos, subtitles and adaptive DASH playback.
 */
class YoutubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "all"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Others, TvType.Live, TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "kiosk:Trending" to "🔥 Trending",
        "kiosk:trending_music" to "🎵 Music",
        "kiosk:trending_gaming" to "🎮 Gaming",
        "kiosk:trending_movies_and_shows" to "🎬 Movies & Shows",
        "kiosk:trending_podcasts_episodes" to "🎙️ Podcasts",
        "kiosk:live" to "📡 Live Streams"
    )

    private val service get() = ServiceList.YouTube

    private fun ensureInit() {
        try {
            NewPipe.getDownloader()
        } catch (_: Throwable) {
            try {
                NewPipe.init(YoutubeDownloader())
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------------ Home

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        ensureInit()
        return try {
            val kioskId = request.data.removePrefix("kiosk:").ifBlank { "Trending" }
            val extractor = service.kioskList.getExtractorById(kioskId, null, null)
            extractor.fetchPage()
            val items = extractor.initialPage.items.mapNotNull { toSearchResponse(it) }
            newHomePageResponse(request.name, items, hasNext = false)
        } catch (_: Throwable) {
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    // ---------------------------------------------------------------- Search

    override suspend fun search(query: String): List<SearchResponse> {
        ensureInit()
        return try {
            val extractor = service.getSearchExtractor(query.trim())
            extractor.fetchPage()
            var page = extractor.initialPage
            val items = mutableListOf<InfoItem>()
            items.addAll(page.items)
            // One extra page for more results, still fast
            if (page.hasNextPage()) {
                try {
                    page = extractor.getPage(page.nextPage)
                    items.addAll(page.items)
                } catch (_: Throwable) {
                }
            }
            items.mapNotNull { toSearchResponse(it) }.distinctBy { it.url }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        return try {
            search(query).take(5)
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------ Load

    override suspend fun load(url: String): LoadResponse {
        ensureInit()
        val clean = url.trim()
        return try {
            when {
                isChannelUrl(clean) -> loadChannel(clean)
                isPlaylistUrl(clean) -> loadPlaylist(clean)
                else -> loadVideo(clean)
            }
        } catch (e: ErrorLoadingException) {
            throw e
        } catch (_: Throwable) {
            // Fallbacks: try the other loaders before giving up
            try {
                loadVideo(clean)
            } catch (_: Throwable) {
                throw ErrorLoadingException("Could not load this YouTube link")
            }
        }
    }

    private fun loadVideo(url: String): LoadResponse {
        val watchUrl = toWatchUrl(url)
        val info = StreamInfo.getInfo(service, watchUrl)
        val isLive = info.streamType == StreamType.LIVE_STREAM ||
                info.streamType == StreamType.AUDIO_LIVE_STREAM
        val title = info.name?.takeIf { it.isNotBlank() } ?: "YouTube Video"
        val poster = info.thumbnails.lastOrNull()?.url
        val plot = info.description?.content?.toString()?.takeIf { it.isNotBlank() }
        val durationMin = if (!isLive && info.duration > 0) {
            (info.duration / 60).toInt().coerceAtLeast(1)
        } else null
        val year = try {
            info.uploadDate?.offsetDateTime()?.year
        } catch (_: Throwable) {
            null
        }
        val recommendations = try {
            info.relatedItems?.mapNotNull { toSearchResponse(it) } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val uploader = info.uploaderName?.takeIf { it.isNotBlank() }
        val uploaderAvatar = try {
            info.uploaderAvatars.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        val tags = mutableListOf<String>()
        try {
            info.category?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
            info.tags?.take(6)?.let { tags.addAll(it) }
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
            this.year = year
            this.recommendations = recommendations
            this.tags = tags.distinct()
            if (uploader != null) {
                this.actors = listOf(ActorData(Actor(uploader, uploaderAvatar ?: "")))
            }
        }
    }

    private fun loadChannel(url: String): LoadResponse {
        val info = ChannelInfo.getInfo(service, url)
        val channelName = info.name?.takeIf { it.isNotBlank() } ?: "YouTube Channel"
        val avatar = try {
            info.avatars.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        val banner = try {
            info.banners.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        val description = try {
            info.description?.content?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }

        var items: List<InfoItem> = try {
            info.relatedItems ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        if (items.isEmpty()) {
            // Fallback: open the /videos tab explicitly
            try {
                val tabs = info.tabs ?: emptyList()
                val videosTab = tabs.firstOrNull { it.url?.contains("/videos") == true }
                    ?: tabs.firstOrNull()
                if (videosTab != null) {
                    val tabExtractor = service.getChannelTabExtractor(videosTab)
                    tabExtractor.fetchPage()
                    items = tabExtractor.initialPage.items
                }
            } catch (_: Throwable) {
            }
        }

        val episodes = items.mapIndexedNotNull { index, item ->
            if (item is StreamInfoItem) toEpisode(item, index + 1) else null
        }

        return newTvSeriesLoadResponse(channelName, url, TvType.TvSeries, episodes) {
            this.plot = description
            this.posterUrl = avatar ?: banner
            this.backgroundPosterUrl = banner ?: avatar
            this.actors = listOf(ActorData(Actor(channelName, avatar ?: "")))
        }
    }

    private fun loadPlaylist(url: String): LoadResponse {
        val info = PlaylistInfo.getInfo(service, url)
        val playlistName = info.name?.takeIf { it.isNotBlank() } ?: "YouTube Playlist"
        val thumbnail = try {
            info.thumbnails.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        val description = try {
            info.description?.content?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        val items: List<InfoItem> = try {
            info.relatedItems ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val episodes = items.mapIndexedNotNull { index, item ->
            if (item is StreamInfoItem) toEpisode(item, index + 1) else null
        }

        return newTvSeriesLoadResponse(playlistName, url, TvType.TvSeries, episodes) {
            this.plot = description
            this.posterUrl = thumbnail
            this.backgroundPosterUrl = thumbnail
        }
    }

    // -------------------------------------------------------------- LoadLinks

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureInit()
        val watchUrl = toWatchUrl(data)
        var found = false

        val headers = mapOf(
            "User-Agent" to YoutubeDownloader.USER_AGENT,
            "Referer" to "https://www.youtube.com/",
            "Origin" to "https://www.youtube.com"
        )

        try {
            val info = StreamInfo.getInfo(service, watchUrl)

            // Subtitles
            try {
                info.subtitles?.forEach { sub ->
                    val subName = sub.displayLanguageName ?: sub.languageTag ?: "Subtitle"
                    val subUrl = sub.url
                    if (!subUrl.isNullOrBlank()) {
                        subtitleCallback(newSubtitleFile(subName, subUrl))
                    }
                }
            } catch (_: Throwable) {
            }

            // 1) Adaptive DASH manifest - best quality, smooth playback, no buffering
            if (!info.dashMpdUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name Adaptive (DASH)",
                        url = info.dashMpdUrl,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.headers = headers
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }

            // 2) HLS manifest - live streams
            if (!info.hlsUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name Live (HLS)",
                        url = info.hlsUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.headers = headers
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }

            // 3) Progressive streams (video + audio muxed) - most compatible
            try {
                info.videoStreams?.filter { !it.content.isNullOrBlank() }
                    ?.sortedByDescending { heightOf(it.resolution, it.height) }
                    ?.forEach { stream ->
                        val height = heightOf(stream.resolution, stream.height)
                        if (height <= 0) return@forEach
                        val format = (stream.format?.name ?: "MP4").uppercase()
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name ${height}p ($format)",
                                url = stream.content,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.headers = headers
                                this.quality = qualityOf(height)
                            }
                        )
                        found = true
                    }
            } catch (_: Throwable) {
            }

            // 4) Audio-only streams
            try {
                info.audioStreams?.filter { !it.content.isNullOrBlank() }
                    ?.distinctBy { it.content }
                    ?.forEach { audio ->
                        val format = (audio.format?.name ?: "M4A").uppercase()
                        callback(
                            newExtractorLink(
                                source = name,
                                name = "$name Audio only ($format)",
                                url = audio.content,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.headers = headers
                                this.quality = Qualities.Unknown.value
                            }
                        )
                        found = true
                    }
            } catch (_: Throwable) {
            }

            // 5) Last resort: video-only streams (no audio) if nothing else worked
            if (!found) {
                try {
                    info.videoOnlyStreams?.filter { !it.content.isNullOrBlank() }
                        ?.sortedByDescending { heightOf(it.resolution, it.height) }
                        ?.forEach { stream ->
                            val height = heightOf(stream.resolution, stream.height)
                            if (height <= 0) return@forEach
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = "$name ${height}p [Video Only]",
                                    url = stream.content,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.headers = headers
                                    this.quality = qualityOf(height)
                                }
                            )
                            found = true
                        }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }

        // Fallback: CloudStream built-in extractors
        if (!found) {
            try {
                loadExtractor(watchUrl, subtitleCallback) { link ->
                    found = true
                    callback(link)
                }
            } catch (_: Throwable) {
            }
        }

        return found
    }

    // --------------------------------------------------------------- Helpers

    private fun toSearchResponse(item: InfoItem): SearchResponse? {
        val itemUrl = item.url ?: return null
        val itemName = item.name?.takeIf { it.isNotBlank() } ?: return null
        val thumb = try {
            item.thumbnails.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        return when (item) {
            is ChannelInfoItem -> newTvSeriesSearchResponse(itemName, itemUrl, TvType.TvSeries) {
                this.posterUrl = thumb
            }
            is PlaylistInfoItem -> newTvSeriesSearchResponse(itemName, itemUrl, TvType.TvSeries) {
                this.posterUrl = thumb
            }
            is StreamInfoItem -> {
                val isLive = try {
                    item.streamType == StreamType.LIVE_STREAM ||
                            item.streamType == StreamType.AUDIO_LIVE_STREAM
                } catch (_: Throwable) {
                    false
                }
                newMovieSearchResponse(itemName, toWatchUrl(itemUrl), if (isLive) TvType.Live else TvType.Others) {
                    this.posterUrl = thumb
                }
            }
            else -> newMovieSearchResponse(itemName, toWatchUrl(itemUrl), TvType.Others) {
                this.posterUrl = thumb
            }
        }
    }

    private fun toEpisode(item: StreamInfoItem, number: Int): Episode {
        val watchUrl = toWatchUrl(item.url ?: "")
        val thumb = try {
            item.thumbnails.lastOrNull()?.url
        } catch (_: Throwable) {
            null
        }
        return newEpisode(watchUrl) {
            this.name = item.name ?: "Video $number"
            this.posterUrl = thumb
            this.data = watchUrl
            this.season = 1
            this.episode = number
        }
    }

    private fun isChannelUrl(url: String): Boolean =
        url.contains("/channel/") || url.contains("/c/") ||
                url.contains("/user/") || url.contains("/@")

    private fun isPlaylistUrl(url: String): Boolean =
        url.contains("list=") || url.contains("/playlist")

    private fun extractVideoId(url: String): String? {
        val patterns = listOf(
            Regex("""[?&]v=([\w-]{11})"""),
            Regex("""youtu\.be/([\w-]{11})"""),
            Regex("""/shorts/([\w-]{11})"""),
            Regex("""/embed/([\w-]{11})"""),
            Regex("""/live/([\w-]{11})"""),
            Regex("""/v/([\w-]{11})""")
        )
        for (pattern in patterns) {
            pattern.find(url)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun toWatchUrl(url: String): String {
        val id = extractVideoId(url)
        return if (id != null) "https://www.youtube.com/watch?v=$id" else url
    }

    private fun heightOf(resolution: String?, fallbackHeight: Int): Int {
        if (!resolution.isNullOrBlank()) {
            val match = Regex("""(\d+)\s*p""").find(resolution)
            if (match != null) {
                match.groupValues[1].toIntOrNull()?.let { return it }
            }
        }
        return fallbackHeight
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
