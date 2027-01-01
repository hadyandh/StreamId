package com.streamid

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class PyosubProvider : MainAPI() {
    override var mainUrl = "https://pyosub.site"
    override var name = "Pyosub"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.Movie,
        TvType.TvSeries,
    )

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/series/?status=&type=&order=update" to "Rilisan Terbaru",
        "/series/?status=ongoing&type=&order=update" to "Ongoing",
        "/series/?status=completed&type=&order=update" to "Completed",
        "/series/?type=drama&order=update" to "Drama",
        "/series/?type=anime&order=update" to "Anime",
        "/series/?type=movie&order=update" to "Movie",
        "/series/?order=popular" to "Populer",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl${request.data}"
        } else {
            "$mainUrl/series/?page=$page&${request.data.substringAfter("?")}"
        }
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("div.listupd article.bs, article.bs").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("div.hpage a.r, a.next.page-numbers") != null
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
        return doc.select("div.listupd article.bs, article.bs").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        if (doc.selectFirst("div.eplister ul li a[href]") == null) {
            val seriesLink = doc.selectFirst("div.allc a[href], div.nvs.nvsc a[href], a[href*='/series/']")
                ?.attr("href")
            if (!seriesLink.isNullOrBlank() && seriesLink != fixedUrl) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val title = doc.selectFirst("div.infox h1.entry-title, h1.entry-title, h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")

        val poster = doc.selectFirst("div.thumb img")?.bestImgSrc()
        val description = doc.select("div.entry-content[itemprop=description] p, div.synp p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.entry-content[itemprop=description], div.synp")?.text()?.trim() }

        val infoMap = mutableMapOf<String, String>()
        doc.select("div.spe span").forEach { span ->
            val label = span.selectFirst("b")?.text()?.replace(":", "")?.trim()?.lowercase()
                ?: return@forEach
            val value = span.text().substringAfter(":").trim()
            if (value.isNotBlank()) infoMap.putIfAbsent(label, value)
        }

        val tags = doc.select("div.genxed a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val year = (infoMap["dirilis"] ?: infoMap["released"])?.let {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        }
        val duration = (infoMap["durasi"] ?: infoMap["duration"])?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val scoreVal = doc.selectFirst("meta[itemprop=ratingValue]")?.attr("content")?.toDoubleOrNull()
            ?: doc.selectFirst("div.rating strong")?.text()
                ?.substringAfter("Rating")?.trim()?.toDoubleOrNull()
        val typeStr = infoMap["tipe"] ?: infoMap["type"]
        val statusStr = infoMap["status"]

        val seenUrls = hashSetOf<String>()
        val episodes = doc.select("div.eplister ul li a[href]").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            if (!seenUrls.add(epHref)) return@mapNotNull null
            val epNumText = a.selectFirst("div.epl-num")?.text()?.trim().orEmpty()
            val epTitle = a.selectFirst("div.epl-title")?.text()?.trim()
                ?: epNumText.takeIf { it.isNotBlank() }?.let { "Episode $it" }
            val epNum = Regex("""(\d+)""").find(epNumText)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""Episode\s*(\d+)""", RegexOption.IGNORE_CASE).find(epTitle.orEmpty())
                    ?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(epHref) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum
            }
        }.reversed()

        val recommendations = doc.select("div.listupd article.bs").mapNotNull { it.toSearchResponse() }
            .filter { it.url != fixedUrl }
            .distinctBy { it.url }

        val showStatus = when {
            statusStr?.contains("Ongoing", ignoreCase = true) == true ||
                statusStr?.contains("Sedang", ignoreCase = true) == true -> ShowStatus.Ongoing
            statusStr?.contains("Completed", ignoreCase = true) == true ||
                statusStr?.contains("Selesai", ignoreCase = true) == true -> ShowStatus.Completed
            else -> null
        }

        val tvType = mapTvType(typeStr)
        if (tvType == TvType.Movie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: fixedUrl
            return newMovieLoadResponse(title, fixedUrl, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.duration = duration
                this.tags = tags
                this.recommendations = recommendations
                this.score = scoreVal?.let { Score.from10(it) }
            }
        }

        if (tvType == TvType.Anime) {
            return newAnimeLoadResponse(title, fixedUrl, TvType.Anime) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.duration = duration
                this.tags = tags
                this.recommendations = recommendations
                this.score = scoreVal?.let { Score.from10(it) }
                this.showStatus = showStatus
                addEpisodes(DubStatus.Subbed, episodes)
            }
        }

        return newTvSeriesLoadResponse(title, fixedUrl, tvType, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
            this.duration = duration
            this.tags = tags
            this.recommendations = recommendations
            this.score = scoreVal?.let { Score.from10(it) }
            this.showStatus = showStatus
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

        // url -> qualityLabel (empty if unknown)
        val targets = linkedMapOf<String, String>()
        val mirrorPages = linkedSetOf<String>()

        // 1. Default embedded player iframe
        doc.select("div#pembed iframe, div.player-embed iframe, div#embed_holder iframe").forEach { iframe ->
            val rawSrc = iframe.attr("data-lazy-src")
                .ifBlank { iframe.attr("data-src") }
                .ifBlank { iframe.attr("src") }
                .trim()
            normalizeUrl(rawSrc)?.takeIf { !isIgnoredIframe(it) }?.let {
                targets.putIfAbsent(it, "")
            }
        }

        // 2. Mirror selector (URLs like .../v/1/ when mirrorJsLoad=false, or base64 iframe HTML)
        doc.select("select.mirror option[value]").forEach { opt ->
            val raw = opt.attr("value").trim()
            val label = opt.text().trim()
            if (raw.isEmpty()) return@forEach
            if (raw.startsWith("http", ignoreCase = true) || raw.startsWith("//")) {
                normalizeUrl(raw)?.let { mirrorPages.add(it) }
            } else {
                runCatching {
                    val decoded = String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
                    val iframeSrc = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")?.trim().orEmpty()
                    normalizeUrl(iframeSrc)?.takeIf { !isIgnoredIframe(it) }?.let {
                        targets.putIfAbsent(it, label)
                    }
                }
            }
        }

        if (mirrorPages.isNotEmpty()) {
            mirrorPages.toList().amap { pageUrl ->
                runCatching {
                    val mDoc = app.get(
                        pageUrl,
                        headers = mapOf("User-Agent" to USER_AGENT, "Referer" to epUrl)
                    ).document
                    mDoc.select("div#pembed iframe, div.player-embed iframe, div#embed_holder iframe")
                        .forEach { iframe ->
                            val rawSrc = iframe.attr("data-lazy-src")
                                .ifBlank { iframe.attr("data-src") }
                                .ifBlank { iframe.attr("src") }
                                .trim()
                            normalizeUrl(rawSrc)?.takeIf { !isIgnoredIframe(it) }?.let {
                                synchronized(targets) { targets.putIfAbsent(it, "") }
                            }
                        }
                }
            }
        }

        // 3. Direct download mirrors (essential for drama episodes that only provide PixelDrain/etc.)
        doc.select("div.soraddlx div.soraurlx, div.mctnx div.soraurlx").forEach { block ->
            val qualityLabel = block.selectFirst("strong")?.text()?.trim().orEmpty()
            block.select("a[href]").forEach { a ->
                val href = normalizeUrl(a.attr("href")) ?: return@forEach
                if (isSupportedDownloadMirror(href)) {
                    val existing = targets[href]
                    if (existing.isNullOrBlank()) {
                        targets[href] = qualityLabel
                    }
                }
            }
        }

        var found = false
        targets.entries.toList().amap { (targetUrl, qualityHint) ->
            val hintQuality = parseQualityHint(qualityHint)
            val hintedCallback: (ExtractorLink) -> Unit = { link ->
                if (link.quality == Qualities.Unknown.value && hintQuality != Qualities.Unknown.value) {
                    link.quality = hintQuality
                }
                callback.invoke(link)
            }
            val ok = when {
                targetUrl.contains("pixeldrain.com/u/", ignoreCase = true) -> {
                    extractPixeldrain(targetUrl, qualityHint, callback) ||
                        loadExtractor(targetUrl, epUrl, subtitleCallback, hintedCallback)
                }
                else -> {
                    loadExtractor(targetUrl, epUrl, subtitleCallback, hintedCallback)
                }
            }
            if (ok) found = true
        }

        return found
    }

    private suspend fun extractPixeldrain(
        rawUrl: String,
        qualityHint: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("""pixeldrain\.com/u/([A-Za-z0-9]+)""").find(rawUrl)?.groupValues?.get(1)
            ?: return false
        val qLabel = Regex("""\d{3,4}p""", RegexOption.IGNORE_CASE).find(qualityHint)?.value
        val qVal = qLabel?.let { getQualityFromName(it) } ?: Qualities.Unknown.value
        val linkName = if (qVal == Qualities.Unknown.value && !qLabel.isNullOrBlank()) {
            "PixelDrain $qLabel"
        } else {
            "PixelDrain"
        }
        callback.invoke(
            newExtractorLink(
                source = "PixelDrain",
                name = linkName,
                url = "https://pixeldrain.com/api/file/$id",
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://pixeldrain.com/"
                this.quality = qVal
            }
        )
        return true
    }

    private fun parseQualityHint(qualityHint: String): Int {
        val label = Regex("""\d{3,4}p""", RegexOption.IGNORE_CASE)
            .findAll(qualityHint)
            .lastOrNull()
            ?.value
            ?: return Qualities.Unknown.value
        return getQualityFromName(label)
    }

    private fun isSupportedDownloadMirror(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("pixeldrain.com/u/") ||
            lower.contains("gofile.io/d/") ||
            lower.contains("buzzheavier.com") ||
            lower.contains("mp4upload.com") ||
            lower.contains("dood") ||
            lower.contains("filedon.co") ||
            lower.contains("mega.nz/file/") ||
            lower.contains("mega.nz/embed/")
    }

    private fun normalizeUrl(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty() || s.startsWith("javascript:", ignoreCase = true) || s.startsWith("about:", ignoreCase = true)) {
            return null
        }
        val fixed = when {
            s.startsWith("//") -> "https:$s"
            s.startsWith("/") -> fixUrl(s)
            s.startsWith("http", ignoreCase = true) -> s
            else -> return null
        }
        return fixed
            .replace("short.ink", "abyssplayer.com", ignoreCase = true)
            .replace("short.icu", "abyssplayer.com", ignoreCase = true)
    }

    private fun isIgnoredIframe(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("cbox.ws") ||
            lower.contains("disqus.com") ||
            lower.contains("facebook.com/plugins") ||
            lower.contains("googletagmanager.com")
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = selectFirst("div.tt h2, h2[itemprop=headline], div.tt")?.ownText()?.trim()
            ?.ifBlank { selectFirst("div.tt h2, h2")?.text()?.trim() }
            ?: a.attr("title").trim().ifBlank { return null }
        val poster = selectFirst("img")?.bestImgSrc()
        val typeText = selectFirst("div.typez")?.text()?.trim()
        val tvType = mapTvType(typeText)
        val epText = selectFirst("span.epx")?.text()?.trim()
        val epNum = Regex("""Ep\s*(\d+)""", RegexOption.IGNORE_CASE).find(epText.orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()

        return when (tvType) {
            TvType.Movie -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
            TvType.Anime -> newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                if (epNum != null) addSub(epNum)
            }
            else -> newTvSeriesSearchResponse(title, href, tvType) {
                this.posterUrl = poster
            }
        }
    }

    private fun Element.bestImgSrc(): String? {
        val raw = attr("data-lazy-src")
            .ifBlank { attr("data-src") }
            .ifBlank { attr("src") }
            .trim()
        return raw.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { fixUrl(it) }
    }

    private fun mapTvType(typeStr: String?): TvType = when {
        typeStr.equals("Movie", ignoreCase = true) -> TvType.Movie
        typeStr.equals("Anime", ignoreCase = true) -> TvType.Anime
        typeStr.equals("TV Show", ignoreCase = true) ||
            typeStr.equals("Variety", ignoreCase = true) -> TvType.TvSeries
        else -> TvType.AsianDrama
    }
}
