package com.witanime

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder

class WitAnimeProvider : MainAPI() {
    override var mainUrl = "https://witanime.site"
    override var name = "WitAnime"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "أحدث الأنميات",
        "$mainUrl/browse" to "تصفح الأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1 && request.data.contains("/browse")) {
            "${request.data}?page=$page"
        } else {
            request.data
        }
        val doc = app.get(url, headers = headers).document
        val items = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href*=/anime/]").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            val slug = href.substringAfter("/anime/").substringBefore("?").substringBefore("/").trim()
            if (slug.isBlank() || !seen.add(slug)) return@forEach

            val img = el.selectFirst("img")
            val title = (el.selectFirst("h2, h3, .title")?.text()
                ?: img?.attr("alt")
                ?: el.text()).trim().ifBlank { return@forEach }
            val poster = (img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() })
                ?.let { fixUrlNull(it) }

            items.add(
                newAnimeSearchResponse(title, "$mainUrl/anime/$slug", TvType.Anime) {
                    this.posterUrl = poster
                }
            )
        }

        return newHomePageResponse(request.name, items, hasNext = request.data.contains("/browse") && items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded", headers = headers).document
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href*=/anime/]").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            val slug = href.substringAfter("/anime/").substringBefore("?").substringBefore("/").trim()
            if (slug.isBlank() || !seen.add(slug)) return@forEach

            val img = el.selectFirst("img")
            val title = (el.selectFirst("h2, h3, .title")?.text()
                ?: img?.attr("alt")
                ?: el.text()).trim().ifBlank { return@forEach }
            val poster = (img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() })
                ?.let { fixUrlNull(it) }

            results.add(
                newAnimeSearchResponse(title, "$mainUrl/anime/$slug", TvType.Anime) {
                    this.posterUrl = poster
                }
            )
        }

        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = url.substringAfter("/anime/").substringAfter("/watch/")
            .substringBefore("?").substringBefore("/").trim()
        val animeUrl = "$mainUrl/anime/$slug"
        val doc = app.get(animeUrl, headers = headers).document

        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.title().substringBefore("—").substringBefore("-").trim().ifBlank { slug }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        val seen = HashSet<Int>()
        doc.select("a[href*=/watch/$slug/]").forEach { a ->
            val href = fixUrlNull(a.attr("href")) ?: return@forEach
            val epNum = Regex("""/watch/[^/]+/(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (!seen.add(epNum)) return@forEach
            episodes.add(
                newEpisode(href) {
                    this.name = "الحلقة $epNum"
                    this.episode = epNum
                }
            )
        }

        episodes.sortBy { it.episode }

        return newAnimeLoadResponse(title, animeUrl, TvType.Anime) {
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
        val response = runCatching { app.get(data, headers = headers) }.getOrNull() ?: return false
        val doc = response.document
        val html = doc.html()
        val seenUrls = HashSet<String>()
        val adDomains = listOf("a-ads.com", "doubleclick.net", "googlesyndication.com", "adservice", "popads")

        // 1) Try WitAnime's watchPlayer sourcesUrl POST manifest endpoint
        val sourcesPath = Regex("""sourcesUrl:\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1)?.replace("\\/", "/")
        val csrfToken = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }
        if (!sourcesPath.isNullOrBlank()) {
            val sourcesUrl = fixUrlNull(sourcesPath)
            if (sourcesUrl != null) {
                val manifestHeaders = buildMap {
                    put("User-Agent", headers["User-Agent"].orEmpty())
                    put("Referer", data)
                    put("Origin", mainUrl)
                    put("Accept", "application/json")
                    put("X-Requested-With", "XMLHttpRequest")
                    if (!csrfToken.isNullOrBlank()) put("X-CSRF-TOKEN", csrfToken)
                }
                val manifestText = runCatching {
                    app.post(sourcesUrl, headers = manifestHeaders, cookies = response.cookies).text
                }.getOrNull()
                if (!manifestText.isNullOrBlank() && manifestText.trimStart().startsWith("{")) {
                    Regex("""https?://[^\s"'<>\\]+""")
                        .findAll(manifestText)
                        .map { it.value.replace("\\/", "/") }
                        .distinct()
                        .forEach { candidate ->
                            if (adDomains.any { candidate.contains(it, ignoreCase = true) }) return@forEach
                            if (!seenUrls.add(candidate)) return@forEach
                            if (candidate.contains(".m3u8", ignoreCase = true) || candidate.contains(".mp4", ignoreCase = true)) {
                                val isM3u8 = candidate.contains(".m3u8", ignoreCase = true)
                                callback(
                                    newExtractorLink(
                                        source = name,
                                        name = "$name ${if (isM3u8) "HLS" else "MP4"}",
                                        url = candidate,
                                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                                    ) {
                                        this.headers = headers + ("Origin" to mainUrl)
                                        this.quality = Qualities.P1080.value
                                    }
                                )
                                found = true
                            } else {
                                val got = runCatching {
                                    var ok = false
                                    loadExtractor(candidate, "$mainUrl/", subtitleCallback) { link ->
                                        ok = true
                                        callback(link)
                                    }
                                    ok
                                }.getOrDefault(false)
                                if (got) found = true
                            }
                        }
                }
            }
        }

        // 2) Iframe embeds (skip ad iframes)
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

        // 3) Direct <video><source src="..."> tags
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

        // 4) Direct m3u8 / mp4 links in page HTML/JS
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
