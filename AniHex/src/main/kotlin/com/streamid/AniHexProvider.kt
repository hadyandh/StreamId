package com.streamid

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLEncoder

class AniHexProvider : MainAPI() {
    override var mainUrl = "https://anihex.com"
    override var name = "AniHex"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    companion object {
        private val mapper = ObjectMapper()
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "recent" to "Episode Terbaru",
        "trending" to "Trending",
        "daftar" to "Daftar Anime",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        return when (request.data) {
            "recent" -> {
                val jsonText = app.get(
                    "$mainUrl/ajax/get_anime.php?action=recent&page=$page",
                    headers = mapOf("User-Agent" to USER_AGENT)
                ).text
                val root = mapper.readTree(jsonText)
                val dataNode = root.path("data")
                val items = dataNode.mapNotNull { it.toRecentSearchResponse() }
                newHomePageResponse(
                    list = HomePageList(request.name, items),
                    hasNext = items.size >= 12
                )
            }
            "trending" -> {
                if (page > 1) {
                    return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
                }
                val jsonText = app.get(
                    "$mainUrl/ajax/get_anime.php?action=trending",
                    headers = mapOf("User-Agent" to USER_AGENT)
                ).text
                val root = mapper.readTree(jsonText)
                val items = root.path("data").mapNotNull { it.toTrendingSearchResponse() }
                newHomePageResponse(
                    list = HomePageList(request.name, items),
                    hasNext = false
                )
            }
            else -> {
                val doc = app.get(
                    "$mainUrl/daftar-anime?page=$page",
                    headers = mapOf("User-Agent" to USER_AGENT)
                ).document
                val items = doc.select("a.na-card[href]").mapNotNull { it.toCardSearchResponse() }
                val hasMore = doc.selectFirst("#search-config")?.attr("data-has-more")
                    ?.equals("true", ignoreCase = true) ?: (items.size >= 24)
                newHomePageResponse(
                    list = HomePageList(request.name, items),
                    hasNext = hasMore
                )
            }
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/daftar-anime?q=$encoded",
            headers = mapOf("User-Agent" to USER_AGENT)
        ).document
        return doc.select("a.na-card[href]").mapNotNull { it.toCardSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        // If opened from an episode URL (/nonton/...), navigate back to the parent /anime/... page
        if (fixedUrl.contains("/nonton/")) {
            val animeLink = doc.selectFirst("a[href^='/anime/']")?.attr("href")
            if (!animeLink.isNullOrBlank()) {
                fixedUrl = fixUrl(animeLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val title = doc.selectFirst("h1.na-detail-title, h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")

        val poster = doc.selectFirst("img.na-detail-poster")?.attr("src")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }
        val backdrop = doc.selectFirst("img.na-detail-backdrop")?.attr("src")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }

        val description = doc.selectFirst("div.na-synopsis")?.text()?.trim()
        val tags = doc.select("a.na-tag")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val metaTexts = doc.select("div.na-detail-meta span").map { it.text().trim() }
        val score100 = metaTexts.firstNotNullOfOrNull {
            Regex("""(\d+)\s*/\s*100""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val year = metaTexts.firstNotNullOfOrNull {
            Regex("""\b(19|20)\d{2}\b""").find(it)?.value?.toIntOrNull()
        }

        val trailerId = Regex("""youtube\.com/(?:embed|vi)/([A-Za-z0-9_-]{11})""")
            .find(doc.html())?.groupValues?.get(1)
        val trailerUrl = trailerId?.let { "https://www.youtube.com/watch?v=$it" }

        val episodes = doc.select("a.na-ep-card[href]").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            val epNumText = a.selectFirst("div.na-ep-num")?.text()?.trim().orEmpty()
            val epTitle = a.selectFirst("div.na-ep-title")?.text()?.trim()
                ?.ifBlank { epNumText }
            val epNum = Regex("""(\d+)""").find(epNumText)?.groupValues?.get(1)?.toIntOrNull()
            val epThumb = a.selectFirst("img")?.attr("src")?.trim()?.takeIf { it.startsWith("http") }

            newEpisode(epHref) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum
                this.posterUrl = epThumb
            }
        }.reversed()

        val isDub = fixedUrl.contains("-dub-indo", ignoreCase = true) ||
            title.contains("Dub Indo", ignoreCase = true)
        val isMovie = fixedUrl.contains("/movie-", ignoreCase = true) ||
            title.contains("Movie", ignoreCase = true)

        if (isMovie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: fixedUrl
            return newMovieLoadResponse(title, fixedUrl, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = description
                this.year = year
                this.tags = tags
                this.score = score100?.let { Score.from10(it / 10.0) }
                addTrailer(trailerUrl)
            }
        }

        return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = description
            this.year = year
            this.tags = tags
            this.score = score100?.let { Score.from10(it / 10.0) }
            addEpisodes(if (isDub) DubStatus.Dubbed else DubStatus.Subbed, episodes)
            addTrailer(trailerUrl)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val epUrl = fixUrl(data)
        val html = app.get(epUrl, headers = mapOf("User-Agent" to USER_AGENT)).text

        val videoId = Regex("""videoId\s*:\s*["']([A-Za-z0-9_-]{11})["']""")
            .find(html)?.groupValues?.get(1)
            ?: return false

        val youtubeUrl = "https://www.youtube.com/watch?v=$videoId"
        return loadExtractor(youtubeUrl, epUrl, subtitleCallback, callback)
    }

    private fun JsonNode.str(field: String): String? =
        path(field).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.trim()?.takeIf { it.isNotBlank() }

    private fun JsonNode.toRecentSearchResponse(): SearchResponse? {
        val slug = str("slug") ?: return null
        val title = str("title_romaji") ?: str("title_indo") ?: return null
        val href = "$mainUrl/nonton/$slug"
        val poster = str("cover_image") ?: str("thumbnail_url")
        val epNum = path("episode_number").takeIf { it.isInt }?.asInt()
        val isDub = path("is_dub").asInt(0) == 1

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            if (isDub) addDub(epNum) else addSub(epNum)
        }
    }

    private fun JsonNode.toTrendingSearchResponse(): SearchResponse? {
        val slug = str("slug") ?: return null
        val title = str("title_romaji") ?: str("title_indo") ?: str("title_english") ?: return null
        val href = "$mainUrl/anime/$slug"
        val poster = str("cover_image")
        val isDub = path("is_dub").asInt(0) == 1

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            if (isDub) addDub(null) else addSub(null)
        }
    }

    private fun Element.toCardSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href"))
        if (href.isBlank()) return null
        val title = selectFirst("div.na-card-title")?.text()?.trim() ?: return null
        val poster = selectFirst("img.na-card-img")?.attr("src")?.trim()?.let { fixUrl(it) }
        val isDub = href.contains("-dub-indo", ignoreCase = true) ||
            title.contains("Dub Indo", ignoreCase = true)
        val tvType = if (href.contains("/movie-", ignoreCase = true)) TvType.AnimeMovie else TvType.Anime

        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = poster
            if (isDub) addDub(null) else addSub(null)
        }
    }
}
