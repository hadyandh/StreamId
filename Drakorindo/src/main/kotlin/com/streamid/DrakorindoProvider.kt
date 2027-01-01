package com.streamid

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class DrakorindoProvider : MainAPI() {
    override var mainUrl = "https://drakorindo.site"
    override var name = "Drakorindo"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.TvSeries,
        TvType.Movie,
    )

    companion object {
        private val mapper = ObjectMapper()
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/" to "Terbaru",
        "/category/drama-korea/" to "Drama Korea",
        "/category/drama-china/" to "Drama China",
        "/category/drama-jepang/" to "Drama Jepang",
        "/category/drama-ongoing/" to "Ongoing",
        "/category/drama-complete/" to "Complete",
        "/category/variety-show/" to "Variety Show",
        "/category/film/" to "Movie",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl${request.data}"
        } else {
            val base = request.data.trimEnd('/')
            "$mainUrl$base/page/$page/"
        }
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("article.mh-loop-item").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a.next.page-numbers") != null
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
        return doc.select("article.mh-loop-item").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        val rawTitle = doc.selectFirst("h1.entry-title, h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")
        val title = cleanTitle(rawTitle)

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("figure.entry-thumbnail img, div.entry-content img")?.bestImgSrc()

        val content = doc.selectFirst("div.entry-content")
        val categories = doc.select("a[rel='category tag']").map { it.text().trim() }

        var plot: String? = null
        val detailsMap = mutableMapOf<String, String>()
        val episodes = mutableListOf<Episode>()
        val directMovieLinks = linkedMapOf<String, String>() // url -> quality

        val paragraphs = content?.select("p").orEmpty()
        var pendingEpisodeNum: Int? = null
        var pendingEpisodeName: String? = null

        for (p in paragraphs) {
            val text = p.text().trim()
            if (text.isEmpty()) continue

            // Synopsis block
            if (plot == null && text.startsWith("Sinopsis", ignoreCase = true)) {
                val cleaned = text.replaceFirst(Regex("""^Sinopsis\s*:?\s*""", RegexOption.IGNORE_CASE), "").trim()
                if (cleaned.isNotBlank()) plot = cleaned
                continue
            }

            // Details block (key: value lines separated by <br>)
            if (text.startsWith("Details", ignoreCase = true) ||
                (detailsMap.isEmpty() && text.contains("Type:", ignoreCase = true) && text.contains("Country:", ignoreCase = true))
            ) {
                parseDetailsBlock(p, detailsMap)
                continue
            }

            // Episode header paragraph (e.g., "Episode 1", "Episode 10 END")
            val epHeaderRegex = Regex("""^Episode\s*(\d+)(?:\s*[-–:]?\s*(.*))?$""", RegexOption.IGNORE_CASE)
            val epHeaderMatch = epHeaderRegex.find(text)
            if (epHeaderMatch != null && p.select("a[href]").isEmpty()) {
                pendingEpisodeNum = epHeaderMatch.groupValues[1].toIntOrNull()
                pendingEpisodeName = text
                continue
            }

            // Inline episode header + links in the same <p> separated by <br> (e.g. Running Man)
            var inlineEpNum: Int? = null
            var inlineEpName: String? = null
            if (pendingEpisodeNum == null) {
                val firstChunk = p.html().split(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)).firstOrNull().orEmpty()
                val firstLine = Jsoup.parseBodyFragment(firstChunk).text().trim()
                val inlineMatch = epHeaderRegex.find(firstLine)
                if (inlineMatch != null) {
                    inlineEpNum = inlineMatch.groupValues[1].toIntOrNull()
                    inlineEpName = firstLine
                }
            }

            // Quality/link paragraph
            val parsedLinks = extractQualityLinks(p)
            if (parsedLinks.isNotEmpty()) {
                val epNum = pendingEpisodeNum ?: inlineEpNum
                if (epNum != null) {
                    val payload = encodeLinksPayload(fixedUrl, parsedLinks)
                    episodes.add(
                        newEpisode(payload) {
                            this.name = pendingEpisodeName ?: inlineEpName ?: "Episode $epNum"
                            this.episode = epNum
                        }
                    )
                    pendingEpisodeNum = null
                    pendingEpisodeName = null
                } else {
                    parsedLinks.forEach { (linkUrl, q) ->
                        directMovieLinks.putIfAbsent(linkUrl, q)
                    }
                }
            }
        }

        val detailTitle = detailsMap["title"]?.takeIf { it.isNotBlank() }
        val finalTitle = if (rawTitle.startsWith("Download ", ignoreCase = true) && !detailTitle.isNullOrBlank()) {
            detailTitle
        } else {
            title
        }

        val tags = detailsMap["genres"]
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.ifEmpty { null }
            ?: categories.filter { !it.matches(Regex("""^\d{4}$""")) && !it.contains("safelink", ignoreCase = true) }

        val year = (detailsMap["aired"] ?: detailsMap["release date"])?.let {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        } ?: categories.firstNotNullOfOrNull { it.toIntOrNull()?.takeIf { y -> y in 1990..2035 } }

        val duration = detailsMap["duration"]?.let { parseDurationMinutes(it) }
        val tvType = detectTvType(rawTitle, detailsMap["type"], categories)

        if (tvType == TvType.Movie || episodes.isEmpty()) {
            val movieLinks = if (directMovieLinks.isNotEmpty()) {
                directMovieLinks.entries.map { it.key to it.value }
            } else {
                emptyList()
            }
            val movieData = if (movieLinks.isNotEmpty()) {
                encodeLinksPayload(fixedUrl, movieLinks)
            } else {
                fixedUrl
            }
            if (episodes.isEmpty()) {
                return newMovieLoadResponse(finalTitle, fixedUrl, TvType.Movie, movieData) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.duration = duration
                    this.tags = tags
                }
            }
        }

        val showStatus = when {
            categories.any { it.contains("ongoing", ignoreCase = true) } -> ShowStatus.Ongoing
            categories.any { it.contains("complete", ignoreCase = true) } -> ShowStatus.Completed
            else -> null
        }

        return newTvSeriesLoadResponse(finalTitle, fixedUrl, tvType, episodes.sortedBy { it.episode ?: 0 }) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
            this.showStatus = showStatus
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pairs = linkedMapOf<String, String>() // normalized url -> quality hint
        var referer = "$mainUrl/"

        if (data.trimStart().startsWith("{")) {
            val node = runCatching { mapper.readTree(data) }.getOrNull()
            referer = node?.path("referer")?.asText("").orEmpty().ifBlank { "$mainUrl/" }
            node?.path("links")?.forEach { entry ->
                val rawUrl = entry.path("url").asText("").trim()
                val quality = entry.path("quality").asText("").trim()
                val norm = normalizeMirrorUrl(rawUrl)
                if (norm != null) {
                    val existing = pairs[norm]
                    if (existing.isNullOrBlank()) pairs[norm] = quality
                }
            }
        } else {
            val doc = app.get(fixUrl(data), headers = mapOf("User-Agent" to USER_AGENT)).document
            doc.select("div.entry-content p").forEach { p ->
                extractQualityLinks(p).forEach { (rawUrl, q) ->
                    val norm = normalizeMirrorUrl(rawUrl)
                    if (norm != null) pairs.putIfAbsent(norm, q)
                }
            }
        }

        var found = false
        pairs.entries.toList().amap { (targetUrl, qualityHint) ->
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
                        loadExtractor(targetUrl, referer, subtitleCallback, hintedCallback)
                }
                else -> {
                    runCatching {
                        loadExtractor(targetUrl, referer, subtitleCallback, hintedCallback)
                    }.getOrDefault(false)
                }
            }
            if (ok) found = true
        }

        return found
    }

    private fun extractQualityLinks(p: Element): List<Pair<String, String>> {
        if (p.select("a[href]").isEmpty()) return emptyList()
        val result = mutableListOf<Pair<String, String>>()
        val chunks = p.html().split(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE))
        for (chunk in chunks) {
            val frag = Jsoup.parseBodyFragment(chunk)
            val text = frag.text()
            val quality = Regex("""\b(360p|480p|540p|720p|1080p|2160p|4k)\b""", RegexOption.IGNORE_CASE)
                .find(text)?.value.orEmpty()
            frag.select("a[href]").forEach { a ->
                val href = a.attr("href").trim()
                if (isSupportedMirror(href)) {
                    result.add(href to quality)
                }
            }
        }
        return result
    }

    private fun encodeLinksPayload(referer: String, links: List<Pair<String, String>>): String {
        val entries = links.map { (url, quality) ->
            mapOf("url" to url, "quality" to quality)
        }
        return mapper.writeValueAsString(
            mapOf(
                "referer" to referer,
                "links" to entries
            )
        )
    }

    private fun normalizeMirrorUrl(raw: String): String? {
        val s = raw.trim()
        if (!s.startsWith("http", ignoreCase = true)) return null
        // Convert Byse download links (/d/<code>/filename) to embed URLs (/e/<code>) for ByseSX extractor
        val byseMatch = Regex("""^(https?://[^/]*byse[^/]+)/d/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE).find(s)
        if (byseMatch != null) {
            return "${byseMatch.groupValues[1]}/e/${byseMatch.groupValues[2]}"
        }
        return s
    }

    private fun isSupportedMirror(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http")) return false
        return lower.contains("gofile.io/d/") ||
            lower.contains("bysesukior.com/") ||
            lower.contains("bysezoxexe.com/") ||
            lower.contains("bysewihe.com/") ||
            lower.contains("bysetayico.com/") ||
            lower.contains("bysezejataos.com/") ||
            lower.contains("luluvdo.com/") ||
            lower.contains("luluvido.com/") ||
            lower.contains("luluvid.com/") ||
            lower.contains("lulust.com/") ||
            lower.contains("luplaylu.com/") ||
            lower.contains("lplaygo.com/") ||
            lower.contains("krakenfiles.com/") ||
            lower.contains("hxfile.co/") ||
            lower.contains("filemoon.") ||
            lower.contains("pixeldrain.com/u/") ||
            lower.contains("voe.sx/") ||
            lower.contains("dood") ||
            lower.contains("mp4upload.com/") ||
            lower.contains("filedon.co/") ||
            lower.contains("mega.nz/file/") ||
            lower.contains("mega.nz/embed/")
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

    private fun parseDetailsBlock(p: Element, map: MutableMap<String, String>) {
        val lines = p.html().split(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE))
        for (line in lines) {
            val clean = Jsoup.parseBodyFragment(line).text().trim()
            val colonIdx = clean.indexOf(':')
            if (colonIdx > 0) {
                val k = clean.substring(0, colonIdx).trim().lowercase()
                val v = clean.substring(colonIdx + 1).trim()
                if (v.isNotBlank()) map.putIfAbsent(k, v)
            }
        }
    }

    private fun parseQualityHint(qualityHint: String): Int {
        val label = Regex("""\d{3,4}p|4k""", RegexOption.IGNORE_CASE)
            .findAll(qualityHint)
            .lastOrNull()
            ?.value
            ?: return Qualities.Unknown.value
        return getQualityFromName(label)
    }

    private fun parseDurationMinutes(raw: String): Int? {
        val hours = Regex("""(\d+)\s*hr""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val mins = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            hours != null -> hours * 60 + (mins ?: 0)
            mins != null -> mins
            else -> Regex("""(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("h3.entry-title a[href], figure.mh-loop-thumb a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        val rawTitle = selectFirst("h3.entry-title a")?.text()?.trim()
            ?: a.attr("title").trim().ifBlank { return null }
        val title = cleanTitle(rawTitle)
        val poster = selectFirst("figure.mh-loop-thumb img")?.bestImgSrc()
        val classes = attr("class").lowercase()
        val tvType = when {
            classes.contains("category-film") || rawTitle.contains("Film ", ignoreCase = true) -> TvType.Movie
            classes.contains("category-variety-show") -> TvType.TvSeries
            else -> TvType.AsianDrama
        }
        return when (tvType) {
            TvType.Movie -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
            }
            else -> newTvSeriesSearchResponse(title, href, tvType) {
                this.posterUrl = poster
            }
        }
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(
            Regex("""^Download\s+(?:(?:Drama|Film)\s+(?:Korea|China|Jepang|Thailand|Taiwan|Asia|Barat|Filipina)\s+)?""", RegexOption.IGNORE_CASE),
            ""
        )
        .replace(Regex("""\s*Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
        .trim()
        .ifBlank { raw.trim() }

    private fun detectTvType(rawTitle: String, typeStr: String?, categories: List<String>): TvType = when {
        typeStr.equals("Movie", ignoreCase = true) ||
            categories.any { it.equals("film", ignoreCase = true) } ||
            rawTitle.contains("Download Film", ignoreCase = true) -> TvType.Movie
        categories.any { it.contains("variety", ignoreCase = true) } -> TvType.TvSeries
        else -> TvType.AsianDrama
    }

    private fun Element.bestImgSrc(): String? {
        val raw = attr("data-lazy-src")
            .ifBlank { attr("data-src") }
            .ifBlank { attr("src") }
            .trim()
        return raw.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { fixUrl(it) }
    }
}
