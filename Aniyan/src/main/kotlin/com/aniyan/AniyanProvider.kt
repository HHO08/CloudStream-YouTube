package com.aniyan

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

class AniyanProvider : MainAPI() {
    override var mainUrl = "https://aniyan.to"
    override var name = "Aniyan"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/data/browse?sort=latest_episode" to "Latest Episodes",
        "$mainUrl/data/browse?sort=updated_at" to "Recently Updated",
        "$mainUrl/data/browse?sort=views" to "Most Popular",
        "$mainUrl/data/browse?status=Finished%20Airing" to "Completed"
    )

    private val mapper = jacksonObjectMapper()

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "application/json",
        "Referer" to "$mainUrl/"
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BrowseResponse(
        val anime: List<AnimeItem> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DetailResponse(
        val anime: List<AnimeDetail> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AnimeItem(
        val id: Int? = null,
        val slug: String? = null,
        val title: String? = null,
        val poster: String? = null,
        @JsonProperty("background_image") val backgroundImage: String? = null,
        val type: String? = null,
        @JsonProperty("is_sub") val isSub: Int? = null,
        @JsonProperty("is_dub") val isDub: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class GenreItem(
        val slug: String? = null,
        val name: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ChapterItem(
        val id: Int? = null,
        @JsonProperty("chapter_number") val chapterNumber: String? = null,
        val title: String? = null,
        @JsonProperty("is_sub") val isSub: Int? = null,
        @JsonProperty("is_dub") val isDub: Int? = null,
        @JsonProperty("s_id") val sId: Int? = null,
        @JsonProperty("mal_id") val malId: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class AnimeDetail(
        val id: Int? = null,
        val slug: String? = null,
        val title: String? = null,
        val poster: String? = null,
        @JsonProperty("background_image") val backgroundImage: String? = null,
        @JsonProperty("short_description") val shortDescription: String? = null,
        val description: String? = null,
        val type: String? = null,
        val status: String? = null,
        val year: Int? = null,
        val score: String? = null,
        val genres: List<GenreItem> = emptyList(),
        val chapters: List<ChapterItem> = emptyList(),
        @JsonProperty("mal_id") val malId: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ServersResponse(
        val ok: Boolean? = null,
        val servers: ServerGroups? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ServerGroups(
        val sub: List<ServerLink> = emptyList(),
        val dub: List<ServerLink> = emptyList()
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class ServerLink(
        val name: String? = null,
        val link: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class MegaPlaySourcesResponse(
        val sources: List<MegaPlaySource> = emptyList(),
        val tracks: List<MegaPlayTrack> = emptyList(),
        val enc: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class MegaPlaySource(
        val file: String? = null,
        val type: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class MegaPlayTrack(
        val file: String? = null,
        val label: String? = null,
        val kind: String? = null
    )

    private fun AnimeItem.toSearchResponse(): SearchResponse? {
        val s = slug?.trim().orEmpty()
        val t = title?.trim().orEmpty()
        if (s.isEmpty() || t.isEmpty()) return null
        val tvType = when {
            type.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            type.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }
        return newAnimeSearchResponse(t, "$mainUrl/anime/$s", tvType) {
            this.posterUrl = poster?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
            addDubStatus(
                dubExist = (isDub ?: 0) > 0,
                subExist = (isSub ?: 0) > 0,
                dubEpisodes = isDub,
                subEpisodes = isSub
            )
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${sep}page=$page"
        val json = app.get(url, headers = headers).text
        val parsed = runCatching { mapper.readValue<BrowseResponse>(json) }.getOrNull()
        val items = parsed?.anime?.mapNotNull { it.toSearchResponse() }.orEmpty()
        return newHomePageResponse(request.name, items, hasNext = items.size >= 12)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")

        val browseJson = runCatching {
            app.get("$mainUrl/data/browse?keyword=$encoded", headers = headers).text
        }.getOrNull()
        val browseItems = browseJson?.let {
            runCatching { mapper.readValue<BrowseResponse>(it).anime.mapNotNull { a -> a.toSearchResponse() } }.getOrNull()
        }.orEmpty()
        if (browseItems.isNotEmpty()) return browseItems

        val suggestJson = runCatching {
            app.get("$mainUrl/data/suggest?q=$encoded", headers = headers).text
        }.getOrNull()
        return suggestJson?.let {
            runCatching { mapper.readValue<BrowseResponse>(it).anime.mapNotNull { a -> a.toSearchResponse() } }.getOrNull()
        }.orEmpty()
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = url.substringAfter("/anime/").substringAfter("/watch/")
            .substringBefore("?").substringBefore("/").trim()
        val encoded = URLEncoder.encode(slug, "UTF-8")
        val json = app.get("$mainUrl/data/anime?slug=$encoded", headers = headers).text
        val detail = mapper.readValue<DetailResponse>(json).anime.firstOrNull()
            ?: throw ErrorLoadingException("Anime not found: $slug")

        val title = detail.title?.trim().orEmpty().ifBlank { slug }
        val poster = detail.poster?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val bg = detail.backgroundImage?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) } ?: poster
        val plot = detail.description?.takeIf { it.isNotBlank() } ?: detail.shortDescription
        val tvType = when {
            detail.type.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            detail.type.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }
        val showStatus = when {
            detail.status.equals("Finished Airing", ignoreCase = true) -> ShowStatus.Completed
            detail.status.equals("Currently Airing", ignoreCase = true) -> ShowStatus.Ongoing
            else -> null
        }

        val subEpisodes = mutableListOf<Episode>()
        val dubEpisodes = mutableListOf<Episode>()

        for (ch in detail.chapters) {
            val chapterId = ch.id ?: continue
            val epNum = ch.chapterNumber?.toFloatOrNull()?.toInt()
            val epTitle = ch.title?.trim()?.takeIf { it.isNotBlank() }
                ?: epNum?.let { "Episode $it" }
                ?: "Episode"
            val dataUrl = "$mainUrl/data/servers?chapter=$chapterId"

            if ((ch.isSub ?: 1) > 0) {
                subEpisodes.add(
                    newEpisode(dataUrl) {
                        this.name = epTitle
                        this.episode = epNum
                    }
                )
            }
            if ((ch.isDub ?: 0) > 0) {
                dubEpisodes.add(
                    newEpisode(dataUrl) {
                        this.name = epTitle
                        this.episode = epNum
                    }
                )
            }
        }

        subEpisodes.sortBy { it.episode ?: Int.MAX_VALUE }
        dubEpisodes.sortBy { it.episode ?: Int.MAX_VALUE }

        return newAnimeLoadResponse(title, "$mainUrl/anime/$slug", tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = bg
            this.plot = plot
            this.year = detail.year
            this.showStatus = showStatus
            this.score = Score.from10(detail.score)
            this.tags = detail.genres.mapNotNull { it.name?.trim()?.takeIf { g -> g.isNotBlank() } }
            if (subEpisodes.isNotEmpty()) addEpisodes(DubStatus.Subbed, subEpisodes)
            if (dubEpisodes.isNotEmpty()) addEpisodes(DubStatus.Dubbed, dubEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val serversJson = try {
            app.get(data, headers = headers).text
        } catch (_: Throwable) {
            return false
        }

        val parsed = runCatching { mapper.readValue<ServersResponse>(serversJson) }.getOrNull()
        val allServers = buildList {
            parsed?.servers?.sub?.forEach { add("SUB" to it) }
            parsed?.servers?.dub?.forEach { add("DUB" to it) }
        }

        val seenEmbeds = HashSet<String>()
        for ((langTag, server) in allServers) {
            val embedUrl = server.link?.trim().orEmpty()
            if (embedUrl.isBlank() || !seenEmbeds.add(embedUrl)) continue

            // 1) Try CloudStream's built-in extractors first
            val extracted = runCatching {
                var got = false
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                    got = true
                    callback(link)
                }
                got
            }.getOrDefault(false)
            if (extracted) {
                found = true
                continue
            }

            // 2) Fallback: fetch embed page -> getSources for direct m3u8 & subtitles
            if (extractFromMegaPlay(embedUrl, "$name $langTag (${server.name ?: "Server"})", subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }

    private suspend fun extractFromMegaPlay(
        embedUrl: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val embedHeaders = mapOf(
            "User-Agent" to headers["User-Agent"].orEmpty(),
            "Referer" to "$mainUrl/"
        )
        val html = runCatching { app.get(embedUrl, headers = embedHeaders).text }.getOrNull() ?: return false
        val dataId = Regex("""data-id=["'](\d+)["']""").find(html)?.groupValues?.get(1) ?: return false

        val origin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.get(1) ?: "https://megaplay.buzz"
        val sourcesUrl = "$origin/stream/getSources?id=$dataId"
        val sourcesJson = runCatching {
            app.get(
                sourcesUrl,
                headers = mapOf(
                    "User-Agent" to headers["User-Agent"].orEmpty(),
                    "Referer" to embedUrl,
                    "X-Requested-With" to "XMLHttpRequest"
                )
            ).text
        }.getOrNull() ?: return false

        val parsed = runCatching { mapper.readValue<MegaPlaySourcesResponse>(sourcesJson) }.getOrNull()
        parsed?.tracks?.forEach { tr ->
            val subUrl = tr.file?.trim().orEmpty()
            if (subUrl.isNotBlank() && tr.kind.equals("captions", ignoreCase = true)) {
                subtitleCallback(
                    newSubtitleFile(
                        lang = tr.label ?: "English",
                        url = subUrl
                    )
                )
            }
        }
        parsed?.sources?.forEach { src ->
            val streamUrl = src.file?.trim().orEmpty()
            if (streamUrl.isNotBlank()) {
                val isM3u8 = streamUrl.contains(".m3u8") || src.type.equals("hls", ignoreCase = true)
                callback(
                    newExtractorLink(
                        source = name,
                        name = label,
                        url = streamUrl,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.headers = mapOf(
                            "User-Agent" to headers["User-Agent"].orEmpty(),
                            "Referer" to "$origin/"
                        )
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }
        }
        return found
    }
}
