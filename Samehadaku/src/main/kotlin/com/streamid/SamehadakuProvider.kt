package com.streamid

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder

class SamehadakuProvider : MainAPI() {
    override var mainUrl = "https://samehadaku.li"
    override var name = "Samehadaku"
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
        "/anime/?status=ongoing&order=update" to "Anime Ongoing",
        "/anime/?status=completed&order=update" to "Anime Tamat",
        "/anime/?type=movie&order=update" to "Movie",
        "/anime/?order=popular" to "Populer",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = "$mainUrl${request.data}&page=$page"
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("div.listupd article.bs").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("a.next.page-numbers, div.hpage a.r") != null
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/?s=$encoded",
            headers = mapOf("User-Agent" to USER_AGENT)
        ).document
        return doc.select("div.listupd article.bs").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        // If an episode URL was opened directly, follow link back to anime detail page
        if (doc.selectFirst("div.eplister") == null) {
            val seriesLink = doc.selectFirst("div.allc a, div.nvs.nvsc a")?.attr("href")
            if (!seriesLink.isNullOrBlank()) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val title = doc.selectFirst("h1.entry-title")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")
        val poster = doc.selectFirst("div.thumb img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
        val description = doc.select("div.entry-content p, div.synp p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.entry-content, div.synp")?.text()?.trim() }

        val infoMap = mutableMapOf<String, String>()
        doc.select("div.spe span").forEach { span ->
            val label = span.selectFirst("b")?.text()?.replace(":", "")?.trim()?.lowercase()
                ?: return@forEach
            val value = span.text().substringAfter(":").trim()
            if (value.isNotBlank()) infoMap[label] = value
        }

        val tags = doc.select("div.genxed a").mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
        val year = infoMap["released"]?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }
        val duration = infoMap["duration"]?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val scoreVal = doc.selectFirst("div.rating strong")?.text()
            ?.substringAfter("Rating")?.trim()?.toDoubleOrNull()
        val typeStr = infoMap["type"]
        val statusStr = infoMap["status"]

        val episodes = doc.select("div.eplister ul li a").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            val epNumStr = a.selectFirst("div.epl-num")?.text()?.trim()
            val epTitle = a.selectFirst("div.epl-title")?.text()?.trim() ?: epNumStr?.let { "Episode $it" }
            val epNum = epNumStr?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            newEpisode(epHref) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum
            }
        }.reversed()

        val recommendations = doc.select("div.listupd article.bs").mapNotNull { it.toSearchResponse() }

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
                this.recommendations = recommendations
                this.score = scoreVal?.let { Score.from10(it) }
            }
        }

        return newAnimeLoadResponse(title, fixedUrl, tvType) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
            this.duration = duration
            this.tags = tags
            this.recommendations = recommendations
            this.score = scoreVal?.let { Score.from10(it) }
            this.showStatus = when {
                statusStr.equals("Ongoing", ignoreCase = true) -> ShowStatus.Ongoing
                statusStr.equals("Completed", ignoreCase = true) -> ShowStatus.Completed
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

        val urls = linkedSetOf<String>()

        // 1. Default iframe
        doc.selectFirst("div.player-embed iframe, div#pembed iframe")
            ?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?.let { urls.add(it) }

        // 2. Mirror select options (Base64 encoded <iframe>)
        doc.select("select.mirror option[value]").forEach { opt ->
            val raw = opt.attr("value").trim()
            if (raw.isNotEmpty()) {
                runCatching {
                    val decoded = String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
                    val src = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")?.trim()
                    if (!src.isNullOrBlank() && src.startsWith("http")) {
                        urls.add(src)
                    }
                }
            }
        }

        // 3. Direct supported download/stream mirrors (PixelDrain, Gofile, Buzzheavier, Acefile, etc.)
        doc.select("div.mctnx a[href], div.soraddlx a[href]").forEach { a ->
            val href = a.attr("href").trim()
            if (href.startsWith("http") && isSupportedMirror(href)) {
                urls.add(href)
            }
        }

        var found = false
        urls.toList().amap { targetUrl ->
            val ok = when {
                targetUrl.contains("blogger.com/video.g", ignoreCase = true) -> {
                    extractBlogger(targetUrl, epUrl, callback) ||
                        loadExtractor(targetUrl, epUrl, subtitleCallback, callback)
                }
                targetUrl.contains("pixeldrain.com/u/", ignoreCase = true) -> {
                    extractPixeldrain(targetUrl, callback) ||
                        loadExtractor(targetUrl, epUrl, subtitleCallback, callback)
                }
                else -> {
                    loadExtractor(targetUrl, epUrl, subtitleCallback, callback)
                }
            }
            if (ok) found = true
        }

        return found
    }

    private fun isSupportedMirror(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("pixeldrain.com/u/") ||
            lower.contains("gofile.io") ||
            lower.contains("buzzheavier.com") ||
            lower.contains("mp4upload.com") ||
            lower.contains("dood") ||
            lower.contains("filedon.co")
    }

    private suspend fun extractBlogger(
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(url, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)).text
        }.getOrNull() ?: return false

        val unescaped = Parser.unescapeEntities(html, false)
            .replace(Regex("""\\+u003d""", RegexOption.IGNORE_CASE), "=")
            .replace(Regex("""\\+u0026""", RegexOption.IGNORE_CASE), "&")
            .replace("\\/", "/")
        val itagRegex = Regex("""[?&]itag=(\d+)""")
        val videoUrls = Regex("""https://[^"'\s\\<>]*googlevideo\.com/videoplayback[^"'\s\\<>]*""")
            .findAll(unescaped)
            .map { it.value }
            .filter { itagRegex.containsMatchIn(it) && !it.contains("sabr=1") }
            .distinctBy { itagRegex.find(it)?.groupValues?.get(1) ?: it }
            .toList()

        if (videoUrls.isEmpty()) return false
        videoUrls.forEach { videoUrl ->
            val itag = itagRegex.find(videoUrl)?.groupValues?.get(1)?.toIntOrNull()
            val quality = when (itag) {
                37 -> Qualities.P1080.value
                22 -> Qualities.P720.value
                59 -> Qualities.P480.value
                18 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            callback.invoke(
                newExtractorLink(
                    source = "Blogger",
                    name = "Blogger",
                    url = videoUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://www.blogger.com/"
                    this.quality = quality
                }
            )
        }
        return true
    }

    private suspend fun extractPixeldrain(
        url: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = url.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
        if (id.isEmpty()) return false
        callback.invoke(
            newExtractorLink(
                source = "PixelDrain",
                name = "PixelDrain",
                url = "https://pixeldrain.com/api/file/$id",
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://pixeldrain.com/"
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = selectFirst("div.tt h2")?.text()?.trim()
            ?: a.attr("title").trim()
        if (title.isBlank()) return null

        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        val typeText = selectFirst("div.typez")?.text()?.trim()
        val epText = selectFirst("span.epx")?.text()?.trim().orEmpty()
        val epNum = Regex("""Ep\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(epText)?.groupValues?.get(1)?.toIntOrNull()

        val tvType = when {
            typeText.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            typeText.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
        }

        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = poster
            addSub(epNum)
        }
    }
}
