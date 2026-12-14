package com.streamid

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MyNimekuProvider : MainAPI() {
    override var mainUrl = "https://www.mynimeku.com"
    override var name = "MyNimeku"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/full-list/mix/s:on-going~t:BD,LA,MOVIE,MUSIC,ONA,OVA,SPECIAL,TV/" to "Anime Ongoing",
        "/full-list/mix/s:completed~t:BD,LA,MOVIE,MUSIC,ONA,OVA,SPECIAL,TV/" to "Anime Tamat",
        "/full-list/mix/t:MOVIE/" to "Movie",
        "/full-list/mix/o:popular~t:BD,LA,MOVIE,MUSIC,ONA,OVA,SPECIAL,TV/" to "Populer",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl${request.data}"
        } else {
            "$mainUrl${request.data}page/$page/"
        }
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("article").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("a.next.page-numbers, a[rel=next]") != null || items.size >= 18
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/?s=$encoded&post_type=series",
            headers = mapOf("User-Agent" to USER_AGENT)
        ).document
        return doc.select("article").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        if (fixedUrl.contains("/episode/")) {
            val seriesLink = doc.selectFirst("a.mynimeku-episode-chip[href*='/series/']")?.attr("href")
            if (!seriesLink.isNullOrBlank()) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val title = doc.selectFirst("h1.komik-series-hero__title, h1.entry-title")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")

        val poster = doc.selectFirst("div.komik-series-hero__cover img")?.bestImgSrc()
        val description = doc.select("div.komik-series-entry p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.komik-series-entry")?.text()?.trim() }

        val tags = doc.select("div.komik-series-taxonomy a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val infoMap = mutableMapOf<String, String>()
        doc.select("table.komik-series-table tr").forEach { tr ->
            val key = tr.selectFirst("th")?.text()?.trim()?.lowercase() ?: return@forEach
            val value = tr.selectFirst("td")?.text()?.trim().orEmpty()
            if (value.isNotBlank()) infoMap[key] = value
        }

        val year = (infoMap["years"] ?: infoMap["release date"])?.let {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        }
        val duration = infoMap["duration"]?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val scoreVal = infoMap["rating"]?.let {
            Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.get(1)?.toDoubleOrNull()
        }
        val typeStr = infoMap["type"] ?: doc.selectFirst("span.komik-series-hero__type")?.text()?.trim()
        val statusStr = infoMap["status"] ?: doc.selectFirst("span.komik-series-hero__status")?.text()?.trim()

        val episodes = doc.select("a.komik-series-chapter-item[href]").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            val epNumRaw = a.attr("data-episode-number").ifBlank {
                a.selectFirst("span.komik-series-chapter-item__num")?.text().orEmpty()
            }
            val epNum = Regex("""(\d+)""").find(epNumRaw)?.groupValues?.get(1)?.toIntOrNull()
            val epTitle = a.selectFirst("span.komik-series-chapter-item__title")?.text()?.trim()
                ?: epNum?.let { "Episode $it" }
            newEpisode(epHref) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum
            }
        }.reversed()

        val tvType = when {
            typeStr.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            typeStr.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }

        if (tvType == TvType.AnimeMovie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: fixedUrl
            return newMovieLoadResponse(title, fixedUrl, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.duration = duration
                this.tags = tags
                this.score = scoreVal?.let { Score.from10(it) }
            }
        }

        return newAnimeLoadResponse(title, fixedUrl, tvType) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
            this.duration = duration
            this.tags = tags
            this.score = scoreVal?.let { Score.from10(it) }
            this.showStatus = when {
                statusStr?.contains("Ongoing", ignoreCase = true) == true ||
                    statusStr?.contains("On-going", ignoreCase = true) == true -> ShowStatus.Ongoing
                statusStr?.contains("Completed", ignoreCase = true) == true ||
                    statusStr?.contains("Tamat", ignoreCase = true) == true -> ShowStatus.Completed
                else -> null
            }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = fixUrl(data)
        val doc = app.get(epUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        var found = false

        // 1. Direct video servers on MyNimeku episode player (players.myplayerku.my.id -> video/mp4)
        val buttons = doc.select("button.mynimeku-episode-server-btn[data-player-url]")
        buttons.forEach { btn ->
            val playerUrl = btn.attr("data-player-url").trim()
            if (!playerUrl.startsWith("http")) return@forEach

            val hostLabel = btn.attr("data-player-host").trim().ifBlank { btn.text().trim() }
            val serverType = btn.attr("data-player-type").trim().uppercase().ifBlank { "SERVER" }
            val quality = parseQuality(hostLabel)

            callback.invoke(
                newExtractorLink(
                    source = "MyNimeku $serverType",
                    name = "$serverType - $hostLabel",
                    url = playerUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = quality
                }
            )
            found = true
        }

        // 2. Fallback: embedded iframes if any
        val iframes = doc.select("div[data-episode-player-stage] iframe[src], div.player-embed iframe[src]")
            .mapNotNull { it.attr("src").trim().takeIf { s -> s.startsWith("http") } }
            .distinct()

        iframes.amap { iframeUrl ->
            if (loadExtractor(iframeUrl, epUrl, subtitleCallback, callback)) {
                found = true
            }
        }

        return found
    }

    private fun parseQuality(label: String): Int = when {
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720") -> Qualities.P720.value
        label.contains("480") -> Qualities.P480.value
        label.contains("360") -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun Element.bestImgSrc(): String? {
        val candidates = listOf(
            attr("data-lazy-src"),
            attr("data-src"),
            attr("src"),
        )
        return candidates
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
            ?.let { fixUrlNull(it) }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("a[href*='/series/']") ?: return null
        val href = fixUrl(a.attr("href"))
        if (href.contains("/komik/")) return null

        val title = a.attr("aria-label").trim()
            .ifBlank { selectFirst("h2, h3")?.text()?.trim().orEmpty() }
            .ifBlank { selectFirst("img")?.attr("alt")?.trim().orEmpty() }
        if (title.isBlank()) return null

        val poster = selectFirst("img")?.bestImgSrc()
        val typeText = selectFirst("span.mynimeku-mix-feed__type, span.mynimeku-search-feed__type")
            ?.text()?.trim()

        val tvType = when {
            typeText.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            typeText.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }

        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = poster
        }
    }
}
