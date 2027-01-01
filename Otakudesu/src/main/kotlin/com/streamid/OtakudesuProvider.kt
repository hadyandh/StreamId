package com.streamid

import android.util.Base64
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder

class OtakudesuProvider : MainAPI() {
    override var mainUrl = "https://otakudesu.host"
    override var name = "Otakudesu"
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
        private const val DEFAULT_NONCE_ACTION = "aa1208d27f29ca340c92c66d1926f13f"
        private const val DEFAULT_MIRROR_ACTION = "2a3505c93b0035d3f455df82bf976b84"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/ongoing-anime" to "Ongoing Anime",
        "/complete-anime" to "Complete Anime",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = if (page <= 1) {
            "$mainUrl${request.data}/"
        } else {
            "$mainUrl${request.data}/page/$page/"
        }
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("div.venz ul li").mapNotNull { it.toHomeSearchResponse() }
        val hasNext = doc.selectFirst("a.next.page-numbers") != null
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/?s=$encoded&post_type=anime",
            headers = mapOf("User-Agent" to USER_AGENT)
        ).document
        return doc.select("ul.chivsrc li").mapNotNull { el ->
            val linkEl = el.selectFirst("h2 a") ?: return@mapNotNull null
            val title = cleanTitle(linkEl.text())
            val href = fixUrl(linkEl.attr("href"))
            val poster = el.selectFirst("img")?.attr("src")
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        val infoMap = mutableMapOf<String, String>()
        doc.select("div.infozingle p").forEach { p ->
            val text = p.text()
            val idx = text.indexOf(':')
            if (idx > 0) {
                val key = text.substring(0, idx).trim().lowercase()
                val value = text.substring(idx + 1).trim()
                infoMap[key] = value
            }
        }

        val rawTitle = infoMap["judul"]
            ?: doc.selectFirst("div.jdlrx h1")?.text()
            ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val title = cleanTitle(rawTitle)
        val poster = doc.selectFirst("div.fotoanime img")?.attr("src")
        val description = doc.select("div.sinopc p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.sinopc")?.text()?.trim() }

        val tags = doc.select("div.infozingle a[rel=tag]")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }

        val year = infoMap["tanggal rilis"]?.let { Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull() }
        val duration = infoMap["durasi"]?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val scoreVal = infoMap["skor"]?.toDoubleOrNull()
        val typeStr = infoMap["tipe"]
        val statusStr = infoMap["status"]

        val episodes = mutableListOf<Episode>()
        doc.select("div.episodelist").forEach { listDiv ->
            val heading = listDiv.selectFirst("div.smokelister")?.text().orEmpty()
            if (heading.contains("Batch", ignoreCase = true) || heading.contains("Lengkap", ignoreCase = true)) {
                return@forEach
            }
            listDiv.select("ul li a").forEach { a ->
                val epHref = fixUrl(a.attr("href"))
                val epName = a.text().trim()
                val epNum = Regex("""Episode\s+(\d+)""", RegexOption.IGNORE_CASE)
                    .find(epName)?.groupValues?.get(1)?.toIntOrNull()
                episodes.add(
                    newEpisode(epHref) {
                        this.name = epName
                        this.episode = epNum
                    }
                )
            }
        }
        episodes.reverse()

        val recommendations = doc.select("div.isi-recommend-anime-series div.isi-konten").mapNotNull { rec ->
            val a = rec.selectFirst("a") ?: return@mapNotNull null
            val recTitle = rec.selectFirst("span.judul-anime a")?.text()?.trim()
                ?: a.attr("title").trim()
            if (recTitle.isBlank()) return@mapNotNull null
            val recHref = fixUrl(a.attr("href"))
            val recPoster = rec.selectFirst("img")?.attr("src")
            newAnimeSearchResponse(cleanTitle(recTitle), recHref, TvType.Anime) {
                this.posterUrl = recPoster
            }
        }

        val tvType = when {
            typeStr.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
            typeStr.equals("OVA", ignoreCase = true) -> TvType.OVA
            else -> TvType.Anime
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
        val res = app.get(epUrl, headers = mapOf("User-Agent" to USER_AGENT))
        val html = res.text
        val doc = res.document

        val embedUrls = linkedSetOf<Pair<String, String>>() // url to qualityLabel

        // Default embedded iframe
        doc.selectFirst("div.responsive-embed-stream iframe, #pembed iframe")
            ?.attr("src")
            ?.takeIf { it.startsWith("http") }
            ?.let { embedUrls.add(it to "") }

        // Parse nonce & mirror AJAX actions from inline script
        val actionMatches = Regex("""action\s*:\s*["']([0-9a-f]{32})["']""")
            .findAll(html)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        val mirrorAction = actionMatches.getOrNull(0) ?: DEFAULT_MIRROR_ACTION
        val nonceAction = actionMatches.getOrNull(1) ?: DEFAULT_NONCE_ACTION

        val mirrorItems = doc.select("div.mirrorstream ul li a[data-content]").mapNotNull { a ->
            val rawB64 = a.attr("data-content").trim()
            if (rawB64.isEmpty()) return@mapNotNull null
            val label = a.text().trim()
            val qClass = a.closest("ul")?.className().orEmpty()
            val quality = Regex("""(\d{3,4}p)""").find(qClass)?.groupValues?.get(1).orEmpty()
            Triple(rawB64, label, quality)
        }

        if (mirrorItems.isNotEmpty()) {
            val ajaxHeaders = mapOf(
                "User-Agent" to USER_AGENT,
                "X-Requested-With" to "XMLHttpRequest",
                "Referer" to epUrl
            )
            val nonceRes = runCatching {
                app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    headers = ajaxHeaders,
                    data = mapOf("action" to nonceAction)
                ).text
            }.getOrNull()

            val nonce = nonceRes?.let {
                runCatching { mapper.readTree(it).path("data").asText() }.getOrNull()
            }

            if (!nonce.isNullOrBlank()) {
                mirrorItems.amap { (b64, _, quality) ->
                    runCatching {
                        val decodedJson = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        val node = mapper.readTree(decodedJson)
                        val id = node.path("id").asText()
                        val i = node.path("i").asText()
                        val q = node.path("q").asText()
                        val mRes = app.post(
                            "$mainUrl/wp-admin/admin-ajax.php",
                            headers = ajaxHeaders,
                            data = mapOf(
                                "id" to id,
                                "i" to i,
                                "q" to q,
                                "nonce" to nonce,
                                "action" to mirrorAction
                            )
                        ).text
                        val dataB64 = mapper.readTree(mRes).path("data").asText()
                        if (dataB64.isNotBlank()) {
                            val iframeHtml = String(Base64.decode(dataB64, Base64.DEFAULT), Charsets.UTF_8)
                            val src = Jsoup.parse(iframeHtml).selectFirst("iframe")?.attr("src")
                            if (!src.isNullOrBlank() && src.startsWith("http")) {
                                synchronized(embedUrls) {
                                    embedUrls.add(src to (q.ifBlank { quality }))
                                }
                            }
                        }
                    }
                }
            }
        }

        var found = false
        embedUrls.toList().amap { (embedUrl, qualityHint) ->
            val extracted = extractEmbedUrl(embedUrl, qualityHint, epUrl, subtitleCallback, callback)
            if (extracted) found = true
        }

        return found
    }

    private suspend fun extractEmbedUrl(
        url: String,
        qualityHint: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = url.trim()
        return when {
            cleanUrl.contains("filedon.co", ignoreCase = true) -> {
                extractFiledon(cleanUrl, qualityHint, callback)
            }
            cleanUrl.contains("blogger.com/video.g", ignoreCase = true) -> {
                val ok = extractBlogger(cleanUrl, referer, callback)
                if (!ok) loadExtractor(cleanUrl, referer, subtitleCallback, callback) else true
            }
            cleanUrl.contains("odvidhide.com", ignoreCase = true) -> {
                val direct = loadExtractor(cleanUrl, referer, subtitleCallback, callback)
                if (!direct) {
                    loadExtractor(
                        cleanUrl.replace("odvidhide.com", "vidhidepro.com"),
                        referer,
                        subtitleCallback,
                        callback
                    )
                } else true
            }
            cleanUrl.contains("desustream.net", ignoreCase = true) -> {
                loadExtractor(cleanUrl, referer, subtitleCallback, callback) ||
                    extractDesustream(cleanUrl, qualityHint, referer, callback)
            }
            else -> {
                loadExtractor(cleanUrl, referer, subtitleCallback, callback)
            }
        }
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
        callback.invoke(
            newExtractorLink(
                source = "Filedon",
                name = if (qualityHint.isNotBlank()) "Filedon $qualityHint" else "Filedon",
                url = directUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://filedon.co/"
                this.quality = qVal
            }
        )
        return true
    }

    private suspend fun extractDesustream(
        url: String,
        qualityHint: String,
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

        val sourceUrls = linkedSetOf<String>()
        Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .forEach { sourceUrls.add(it.groupValues[1]) }

        if (sourceUrls.isEmpty()) {
            Regex("""https://[^"'\s\\<>]*googlevideo\.com/videoplayback[^"'\s\\<>]*""")
                .findAll(unescaped)
                .filter { !it.value.contains("sabr=1") }
                .forEach { sourceUrls.add(it.value) }
        }

        if (sourceUrls.isEmpty()) return false

        val itagRegex = Regex("""[?&]itag=(\d+)""")
        var emitted = false
        for (videoUrl in sourceUrls) {
            val itag = itagRegex.find(videoUrl)?.groupValues?.get(1)?.toIntOrNull()
            val quality = when (itag) {
                37 -> Qualities.P1080.value
                22 -> Qualities.P720.value
                59 -> Qualities.P480.value
                18 -> Qualities.P360.value
                else -> getQualityFromName(qualityHint)
            }
            val isM3u8 = videoUrl.contains(".m3u8", ignoreCase = true)
            callback.invoke(
                newExtractorLink(
                    source = "DesuStream",
                    name = "DesuStream",
                    url = videoUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = url
                    this.quality = quality
                }
            )
            emitted = true
        }
        return emitted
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
        val urls = Regex("""https://[^"'\s\\<>]*googlevideo\.com/videoplayback[^"'\s\\<>]*""")
            .findAll(unescaped)
            .map { it.value }
            .filter { itagRegex.containsMatchIn(it) && !it.contains("sabr=1") }
            .distinctBy { itagRegex.find(it)?.groupValues?.get(1) ?: it }
            .toList()

        if (urls.isEmpty()) return false
        urls.forEach { videoUrl ->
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

    private fun Element.toHomeSearchResponse(): SearchResponse? {
        val a = selectFirst("div.thumb a") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = selectFirst("h2.jdlflm")?.text()?.trim() ?: return null
        val poster = selectFirst("div.thumbz img")?.attr("src")
        val epText = selectFirst("div.epz")?.text().orEmpty()
        val epNum = Regex("""(\d+)""").find(epText)?.groupValues?.get(1)?.toIntOrNull()
        return newAnimeSearchResponse(cleanTitle(title), href, TvType.Anime) {
            this.posterUrl = poster
            addSub(epNum)
        }
    }

    private fun cleanTitle(raw: String): String =
        raw.replace(Regex("""\s*Subtitle\s+Indonesia.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*Sub\s+Indo.*$""", RegexOption.IGNORE_CASE), "")
            .trim()
}
