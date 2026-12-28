package com.cartoony

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

class CartoonyProvider : MainAPI() {
    override var mainUrl = "https://cartoony.net"
    override var name = "Cartoony"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Cartoon, TvType.Anime, TvType.AnimeMovie)

    private val mapper = jacksonObjectMapper()

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Accept" to "application/json, text/html, */*"
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class CatalogResponse(
        val rows: List<List<Any?>> = emptyList()
    )

    override val mainPage = mainPageOf(
        "all" to "أحدث الإضافات",
        "series" to "مسلسلات كرتون",
        "movie" to "أفلام مدبلجة"
    )

    private suspend fun fetchCatalog(): List<List<Any?>> {
        val json = app.get("$mainUrl/api/v2/catalog?index=1", headers = headers).text
        return runCatching { mapper.readValue<CatalogResponse>(json).rows }.getOrDefault(emptyList())
    }

    private fun List<Any?>.toSearchResponse(): SearchResponse? {
        if (size < 4) return null
        val id = this[1]?.toString()?.trim().orEmpty()
        val title = this[2]?.toString()?.trim().orEmpty()
        if (id.isBlank() || title.isBlank()) return null
        val posterPath = this[3]?.toString()?.trim().orEmpty()
        val category = getOrNull(5)?.toString().orEmpty()
        val tvType = if (category.contains("فيلم")) TvType.AnimeMovie else TvType.Cartoon
        val posterUrl = posterPath.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        return newAnimeSearchResponse(title, "$mainUrl/watch/$id", tvType) {
            this.posterUrl = posterUrl
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rows = fetchCatalog()
        val filtered = when (request.data) {
            "movie" -> rows.filter { it.getOrNull(5)?.toString().orEmpty().contains("فيلم") }
            "series" -> rows.filter { !it.getOrNull(5)?.toString().orEmpty().contains("فيلم") }
            else -> rows
        }
        val pageSize = 24
        val from = (page - 1) * pageSize
        val slice = if (from < filtered.size) filtered.subList(from, minOf(from + pageSize, filtered.size)) else emptyList()
        val items = slice.mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, items, hasNext = from + pageSize < filtered.size)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val rows = fetchCatalog()
        return rows.filter { row ->
            row.getOrNull(2)?.toString()?.lowercase()?.contains(q) == true ||
                row.getOrNull(5)?.toString()?.lowercase()?.contains(q) == true
        }.take(40).mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers).document
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.title().substringBefore("-").trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val id = url.substringAfter("/watch/").substringBefore("?").substringBefore("/").trim()
        val episodes = mutableListOf(
            newEpisode(url) {
                this.name = "تشغيل ($id)"
                this.episode = 1
            }
        )

        return newAnimeLoadResponse(title, url, TvType.Cartoon) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Dubbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val doc = runCatching { app.get(data, headers = headers).document }.getOrNull() ?: return false
        val html = doc.html()
        val seenUrls = HashSet<String>()
        val adDomains = listOf("a-ads.com", "doubleclick.net", "googlesyndication.com", "adservice", "popads")

        // 1) Direct <video><source src="..."> tags
        doc.select("video source[src], video[src]").forEach { el ->
            val streamUrl = fixUrlNull(el.attr("src")) ?: return@forEach
            if (!seenUrls.add(streamUrl)) return@forEach
            val isM3u8 = streamUrl.contains(".m3u8", ignoreCase = true)
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name ${if (isM3u8) "HLS" else "MP4"}",
                    url = streamUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.headers = mapOf(
                        "User-Agent" to headers["User-Agent"].orEmpty(),
                        "Origin" to mainUrl,
                        "Referer" to "$mainUrl/"
                    )
                    this.quality = Qualities.P1080.value
                }
            )
            found = true
        }

        // 2) Direct m3u8 / mp4 URLs with proper headers for smooth ExoPlayer buffering
        Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)[^\s"'<>\\]*""")
            .findAll(html)
            .map { it.value.replace("\\/", "/") }
            .distinct()
            .forEach { streamUrl ->
                if (!seenUrls.add(streamUrl)) return@forEach
                val isM3u8 = streamUrl.contains(".m3u8", ignoreCase = true)
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name ${if (isM3u8) "HLS" else "MP4"}",
                        url = streamUrl,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.headers = mapOf(
                            "User-Agent" to headers["User-Agent"].orEmpty(),
                            "Origin" to mainUrl,
                            "Referer" to "$mainUrl/"
                        )
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }

        // 3) Iframe embeds fallback (skip ad iframes)
        doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
            val src = (iframe.attr("src").ifBlank { iframe.attr("data-src") })
                .let { fixUrlNull(it) } ?: return@forEach
            if (adDomains.any { src.contains(it, ignoreCase = true) }) return@forEach
            if (!seenUrls.add(src)) return@forEach
            val got = runCatching {
                var ok = false
                loadExtractor(src, "$mainUrl/", subtitleCallback) { link ->
                    ok = true
                    callback(link)
                }
                ok
            }.getOrDefault(false)
            if (got) found = true
        }

        return found
    }
}
