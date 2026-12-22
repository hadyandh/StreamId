package com.streamid

import android.util.Base64
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder

class AnimasuProvider : MainAPI() {
    override var mainUrl = "https://v21.animasu.dog"
    override var name = "Animasu"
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
        "/pencarian/?status=ongoing&urutan=update" to "Anime Ongoing",
        "/pencarian/?status=completed&urutan=update" to "Anime Tamat",
        "/pencarian/?tipe=Movie&urutan=update" to "Movie",
        "/pencarian/?urutan=populer" to "Populer",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl${request.data}"
        } else {
            "$mainUrl${request.data}&halaman=$page"
        }
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("div.listupd div.bs").mapNotNull { it.toSearchResponse() }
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
        return doc.select("div.listupd div.bs").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        if (doc.selectFirst("ul#daftarepisode") == null) {
            val seriesLink = doc.selectFirst("div.allc a, div.nvs.nvsc a, a[href*='/anime/']")?.attr("href")
            if (!seriesLink.isNullOrBlank()) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val rawTitle = doc.selectFirst("div.infox h1, h1[itemprop=headline], h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")
        val title = cleanTitle(rawTitle)

        val poster = doc.selectFirst("div.thumb img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
        val description = doc.select("div.sinopsis span.desc p, div.sinopsis p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.sinopsis span.desc, div.sinopsis")?.text()?.trim() }

        val infoMap = mutableMapOf<String, String>()
        doc.select("div.spe span").forEach { span ->
            val label = span.selectFirst("b")?.text()?.replace(":", "")?.trim()?.lowercase()
                ?: return@forEach
            val value = span.text().substringAfter(":").trim()
            if (value.isNotBlank()) infoMap[label] = value
        }

        val tags = doc.select("div.spe a[rel=tag], div.genxed a")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val year = (infoMap["rilis"] ?: infoMap["released"])?.let {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        }
        val duration = (infoMap["durasi"] ?: infoMap["duration"])?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val scoreVal = doc.selectFirst("div.rating strong")?.text()
            ?.substringAfter("Rating")?.trim()?.toDoubleOrNull()
        val typeStr = infoMap["tipe"] ?: infoMap["type"] ?: infoMap["jenis"]
        val statusStr = infoMap["status"]

        val seenEpUrls = hashSetOf<String>()
        val episodes = doc.select("ul#daftarepisode li").mapNotNull { li ->
            val a = li.selectFirst("span.lchx a[href]")
                ?: li.selectFirst("a[href]")
                ?: return@mapNotNull null
            val epHref = fixUrl(a.attr("href"))
            if (!seenEpUrls.add(epHref)) return@mapNotNull null
            val epTitle = a.text().trim()
            val epNum = Regex("""Episode\s*(\d+)|\b(\d+)\b""", RegexOption.IGNORE_CASE)
                .find(epTitle)
                ?.let { m -> (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull() }
            newEpisode(epHref) {
                if (epTitle.isNotBlank()) this.name = epTitle
                this.episode = epNum
            }
        }.reversed()

        val recommendations = doc.select("div.listupd div.bs").mapNotNull { it.toSearchResponse() }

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
                statusStr?.contains("Sedang", ignoreCase = true) == true ||
                    statusStr?.contains("Ongoing", ignoreCase = true) == true -> ShowStatus.Ongoing
                statusStr?.contains("Selesai", ignoreCase = true) == true ||
                    statusStr?.contains("Completed", ignoreCase = true) == true -> ShowStatus.Completed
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

        val urls = linkedMapOf<String, String>()

        doc.select("div.player-embed iframe, div#pembed iframe, div#embed_holder iframe").forEach { iframe ->
            val rawSrc = iframe.attr("data-lazy-src").ifBlank { iframe.attr("src") }.trim()
            val src = normalizeMirrorUrl(rawSrc)
            if (src != null && !isIgnoredIframe(src)) {
                urls.putIfAbsent(src, "")
            }
        }

        doc.select("select.mirror option[value]").forEach { opt ->
            val raw = opt.attr("value").trim()
            val qualityHint = opt.text().trim()
            if (raw.isNotEmpty()) {
                runCatching {
                    val decoded = String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
                    val rawSrc = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")?.trim().orEmpty()
                    val src = normalizeMirrorUrl(rawSrc)
                    if (src != null && !isIgnoredIframe(src)) {
                        val existing = urls[src]
                        if (existing.isNullOrBlank()) {
                            urls[src] = qualityHint
                        }
                    }
                }
            }
        }

        doc.select("div.mctnx a[href], div.soraddlx a[href]").forEach { a ->
            val href = normalizeMirrorUrl(a.attr("href").trim())
            if (href != null && isSupportedMirror(href)) {
                urls.putIfAbsent(href, "")
            }
        }

        var found = false
        urls.entries.toList().amap { (targetUrl, qualityHint) ->
            val hintQuality = parseQualityHint(qualityHint)
            val hintedCallback: (ExtractorLink) -> Unit = { link ->
                if (link.quality == Qualities.Unknown.value && hintQuality != Qualities.Unknown.value) {
                    link.quality = hintQuality
                }
                callback.invoke(link)
            }
            val ok = when {
                targetUrl.contains("blogger.com/video.g", ignoreCase = true) -> {
                    extractBlogger(targetUrl, epUrl, callback) ||
                        loadExtractor(targetUrl, epUrl, subtitleCallback, hintedCallback)
                }
                targetUrl.contains("filedon.co", ignoreCase = true) -> {
                    extractFiledon(targetUrl, qualityHint, callback) ||
                        loadExtractor(targetUrl, epUrl, subtitleCallback, hintedCallback)
                }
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

    private fun parseQualityHint(qualityHint: String): Int {
        val label = Regex("""\d{3,4}p""", RegexOption.IGNORE_CASE)
            .findAll(qualityHint)
            .lastOrNull()
            ?.value
            ?: return Qualities.Unknown.value
        return getQualityFromName(label)
    }

    private fun normalizeMirrorUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val absolute = when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            else -> return null
        }
        return absolute
            .replace("vidhidepro.com", "morencius.com", ignoreCase = true)
            .replace("short.ink", "abyssplayer.com", ignoreCase = true)
            .replace("short.icu", "abyssplayer.com", ignoreCase = true)
            .replace("uservideo.nanime.in", "uservideo.xyz", ignoreCase = true)
            .replace("uservideo.in", "uservideo.xyz", ignoreCase = true)
            .replace("nanime.yt", "nanime.in", ignoreCase = true)
    }

    private fun isIgnoredIframe(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("facebook.com/plugins") ||
            lower.contains("cbox.ws") ||
            lower.contains("disqus.com")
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

    private suspend fun extractFiledon(
        rawUrl: String,
        qualityHint: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedUrl = rawUrl.replace("/view/", "/embed/")
        val doc = runCatching {
            app.get(embedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
        }.getOrNull() ?: return false

        val dataPage = doc.selectFirst("[data-page]")?.attr("data-page") ?: return false
        val root = runCatching { mapper.readTree(dataPage) }.getOrNull() ?: return false
        val directUrl = root.path("props").path("url").asText().takeIf { it.startsWith("http") }
            ?: return false

        val qVal = getQualityFromName(qualityHint)
        val cleanHint = Regex("""\d{3,4}p""", RegexOption.IGNORE_CASE).find(qualityHint)?.value.orEmpty()
        callback.invoke(
            newExtractorLink(
                source = "Filedon",
                name = if (cleanHint.isNotBlank()) "Filedon $cleanHint" else "Filedon",
                url = directUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://filedon.co/"
                this.quality = qVal
            }
        )
        return true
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
        qualityHint: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = url.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
        if (id.isEmpty()) return false
        val qVal = getQualityFromName(qualityHint)
        callback.invoke(
            newExtractorLink(
                source = "PixelDrain",
                name = "PixelDrain",
                url = "https://pixeldrain.com/api/file/$id",
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://pixeldrain.com/"
                this.quality = qVal
            }
        )
        return true
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^Nonton\s+Anime\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Sub(?:title)?\s+Indo(?:nesia)?$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = selectFirst("a[href]") ?: return null
        val href = fixUrl(a.attr("href"))
        val rawTitle = selectFirst("div.tt")?.text()?.trim()
            ?.ifBlank { a.attr("title").trim() }
            ?: a.attr("title").trim()
        val title = cleanTitle(rawTitle)
        if (title.isBlank()) return null

        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        val typeText = selectFirst("div.typez")?.text()?.trim()
        val epText = selectFirst("span.epx")?.text()?.trim().orEmpty()
        val epNum = Regex("""(?:Episode|Ep)\s*(\d+)""", RegexOption.IGNORE_CASE)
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
