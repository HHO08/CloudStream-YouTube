package com.aniyan

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

class AniyanProvider : MainAPI() {
    override var mainUrl = "https://aniyan.to"
    override var name = "Aniyan"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    override val mainPage = mainPageOf(
        "$mainUrl/home" to "Latest Episodes",
        "$mainUrl/browse?list=new" to "New Releases",
        "$mainUrl/browse?list=completed" to "Completed",
        "$mainUrl/browse?list=upcoming" to "Upcoming"
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1 && request.data.contains("browse")) "${request.data}&page=$page" else request.data
        val doc = app.get(url, headers = headers).document
        val items = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href^=/anime/], a[href^=/watch/]").forEach { el ->
            val rawHref = el.attr("href")
            val slug = rawHref.substringAfter("/anime/").substringAfter("/watch/")
                .substringBefore("?").substringBefore("/").trim()
            if (slug.isBlank() || !seen.add(slug)) return@forEach

            val img = el.selectFirst("img")
            val title = (img?.attr("alt") ?: el.text()).trim().ifBlank { return@forEach }
            val poster = img?.attr("src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
            val fullPoster = poster?.let { fixUrlNull(it) }

            items.add(
                newAnimeSearchResponse(title, "$mainUrl/anime/$slug", TvType.Anime) {
                    this.posterUrl = fullPoster
                }
            )
        }

        return newHomePageResponse(request.name, items, hasNext = request.data.contains("browse"))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = java.net.URLEncoder.encode(q, "UTF-8")
        val doc = app.get("$mainUrl/browse?q=$encoded", headers = headers).document
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        doc.select("a[href^=/anime/]").forEach { el ->
            val slug = el.attr("href").substringAfter("/anime/")
                .substringBefore("?").substringBefore("/").trim()
            if (slug.isBlank() || !seen.add(slug)) return@forEach
            val img = el.selectFirst("img")
            val title = (img?.attr("alt") ?: el.text()).trim().ifBlank { return@forEach }
            val poster = img?.attr("src")?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }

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
            ?: doc.title().substringBefore("-").trim().ifBlank { slug }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
            ?: doc.selectFirst("img[src*=thumbnail], img[src*=tmdb]")?.attr("src")
                ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val episodes = mutableListOf<Episode>()
        val watchLinks = doc.select("a[href*=/watch/$slug]")
        val seenEps = HashSet<Int>()
        for (a in watchLinks) {
            val href = a.attr("href")
            val epNum = Regex("""ep=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (!seenEps.add(epNum)) continue
            episodes.add(
                newEpisode("$mainUrl/watch/$slug?ep=$epNum") {
                    this.name = "Episode $epNum"
                    this.episode = epNum
                }
            )
        }

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode("$mainUrl/watch/$slug?ep=1") {
                    this.name = "Episode 1"
                    this.episode = 1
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
        val html = try {
            app.get(data, headers = headers).text
        } catch (_: Throwable) {
            return false
        }

        // 1) Look for megaplay.buzz / embed iframe URLs in the watch page
        val embedUrls = Regex("""https?://megaplay\.buzz/stream/[^\s"'<>]+""")
            .findAll(html).map { it.value }.distinct().toList()

        for (embedUrl in embedUrls) {
            if (extractFromEmbed(embedUrl, subtitleCallback, callback)) {
                found = true
            }
        }

        // 2) Try any direct m3u8/mp4 URLs present in the page
        if (!found) {
            val directUrls = Regex("""https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*""")
                .findAll(html).map { it.value }.distinct().toList()
            for (u in directUrls) {
                val isM3u8 = u.contains(".m3u8")
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name ${if (isM3u8) "HLS" else "MP4"}",
                        url = u,
                        type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.headers = mapOf("Referer" to "$mainUrl/")
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }
        }

        // 3) Fallback: MAL ID -> megaplay.buzz/stream/mal/<mal>/<ep>/sub
        if (!found) {
            val epNum = Regex("""ep=(\d+)""").find(data)?.groupValues?.get(1) ?: "1"
            val malId = Regex("""mal[_-]?id["']?\s*[:=]\s*["']?(\d+)""").find(html)?.groupValues?.get(1)
            if (malId != null) {
                for (langKey in listOf("sub", "dub")) {
                    val embed = "https://megaplay.buzz/stream/mal/$malId/$epNum/$langKey"
                    if (extractFromEmbed(embed, subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
        }

        return found
    }

    private suspend fun extractFromEmbed(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        try {
            val embedHeaders = mapOf(
                "User-Agent" to headers["User-Agent"].orEmpty(),
                "Referer" to "$mainUrl/"
            )
            val body = app.get(embedUrl, headers = embedHeaders).text
            val m3u8s = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
                .findAll(body).map { it.value.replace("\\/", "/") }.distinct().toList()
            for (u in m3u8s) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name (Megaplay)",
                        url = u,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.headers = mapOf(
                            "User-Agent" to headers["User-Agent"].orEmpty(),
                            "Referer" to "https://megaplay.buzz/"
                        )
                        this.quality = Qualities.P1080.value
                    }
                )
                found = true
            }
            if (!found) {
                loadExtractor(embedUrl, "$mainUrl/", subtitleCallback) { link ->
                    found = true
                    callback(link)
                }
            }
        } catch (_: Throwable) {
        }
        return found
    }
}
