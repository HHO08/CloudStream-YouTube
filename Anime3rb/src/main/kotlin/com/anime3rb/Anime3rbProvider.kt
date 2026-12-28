package com.anime3rb

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

class Anime3rbProvider : MainAPI() {
    override var mainUrl = "https://anime3rb.com"
    override var name = "Anime3rb"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val cfKiller by lazy { CloudflareKiller() }

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/titles/list?sort=latest" to "أحدث الحلقات",
        "$mainUrl/titles/list?sort=popular" to "الأكثر مشاهدة",
        "$mainUrl/titles/list?type=movie" to "أفلام الأنمي",
        "$mainUrl/titles/list?status=completed" to "مكتمل"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val url = "${request.data}${sep}page=$page"
        val doc = app.get(url, headers = headers, interceptor = cfKiller).document
        val items = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href*=/titles/], a[href*=/episode/]").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            if (!href.contains("/titles/") && !href.contains("/episode/")) return@forEach
            if (href.contains("/titles/list")) return@forEach
            if (!seen.add(href)) return@forEach

            val img = el.selectFirst("img")
            val title = (el.selectFirst("h2, h3, .title, .name")?.text()
                ?: img?.attr("alt")
                ?: el.text()).trim().ifBlank { return@forEach }
            val poster = (img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() })
                ?.let { fixUrlNull(it) }

            items.add(
                newAnimeSearchResponse(title, href, TvType.Anime) {
                    this.posterUrl = poster
                }
            )
        }

        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded", headers = headers, interceptor = cfKiller).document
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href*=/titles/]").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            if (href.contains("/titles/list") || !seen.add(href)) return@forEach

            val img = el.selectFirst("img")
            val title = (el.selectFirst("h2, h3, .title, .name")?.text()
                ?: img?.attr("alt")
                ?: el.text()).trim().ifBlank { return@forEach }
            val poster = (img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() })
                ?.let { fixUrlNull(it) }

            results.add(
                newAnimeSearchResponse(title, href, TvType.Anime) {
                    this.posterUrl = poster
                }
            )
        }

        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = headers, interceptor = cfKiller).document
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.title().substringBefore("-").trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        val seen = HashSet<String>()
        doc.select("a[href*=/episode/]").forEach { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@forEach
            if (!seen.add(href)) return@forEach
            val text = a.text().trim()
            val epNum = Regex("""/episode/[^/]+/(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
            episodes.add(
                newEpisode(href) {
                    this.name = text.ifBlank { epNum?.let { "الحلقة $it" } ?: "Episode" }
                    this.episode = epNum
                }
            )
        }

        episodes.sortBy { it.episode ?: Int.MAX_VALUE }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val doc = runCatching {
            app.get(data, headers = headers, interceptor = cfKiller).document
        }.getOrNull() ?: return false

        val html = doc.html()
        val seenUrls = HashSet<String>()
        val adDomains = listOf("a-ads.com", "doubleclick.net", "googlesyndication.com", "adservice", "popads")

        // 1) Iframe embeds (skip ad iframes)
        doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
            val rawSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }.trim()
            val src = fixUrlNull(rawSrc) ?: return@forEach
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

        // 2) Direct <video><source src="..."> tags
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
                    this.headers = headers + ("Origin" to mainUrl)
                    this.quality = Qualities.P1080.value
                }
            )
            found = true
        }

        // 3) Direct video / m3u8 / mp4 URLs in page scripts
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
                        this.headers = headers + ("Origin" to mainUrl)
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }

        return found
    }
}
