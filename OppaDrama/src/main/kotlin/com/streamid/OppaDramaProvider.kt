package com.streamid

import android.util.Base64
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.UUID

class OppaDramaProvider : MainAPI() {
    override var mainUrl = "https://oppadrama.io"
    override var name = "OppaDrama"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.TvSeries,
        TvType.Movie,
        TvType.Anime,
    )

    companion object {
        private val mapper = ObjectMapper()
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "/series/?status=&type=&order=update" to "Terbaru",
        "/series/?status=ongoing&type=&order=update" to "Ongoing",
        "/series/?status=completed&type=drama&order=update" to "Completed",
        "/series/?country%5B%5D=south-korea&type=drama&order=update" to "Drama Korea",
        "/series/?country%5B%5D=china&type=drama&order=update" to "Drama China",
        "/series/?country%5B%5D=japan&type=drama&order=update" to "Drama Jepang",
        "/series/?country%5B%5D=thailand&type=drama&order=update" to "Drama Thailand",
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

        val embedUrls = linkedSetOf<String>()
        val mirrorPages = linkedSetOf<String>()

        doc.select("div#pembed iframe, div.player-embed iframe, div#embed_holder iframe").forEach { iframe ->
            val rawSrc = iframe.attr("data-lazy-src")
                .ifBlank { iframe.attr("data-src") }
                .ifBlank { iframe.attr("src") }
                .trim()
            normalizeUrl(rawSrc)?.takeIf { !isIgnoredIframe(it) }?.let { embedUrls.add(it) }
        }

        doc.select("select.mirror option[value]").forEach { opt ->
            val raw = opt.attr("value").trim()
            if (raw.isEmpty()) return@forEach
            if (raw.startsWith("http", ignoreCase = true) || raw.startsWith("//")) {
                normalizeUrl(raw)?.let { mirrorPages.add(it) }
            } else {
                runCatching {
                    val decoded = String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
                    val iframeSrc = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")?.trim().orEmpty()
                    normalizeUrl(iframeSrc)?.takeIf { !isIgnoredIframe(it) }?.let { embedUrls.add(it) }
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
                                synchronized(embedUrls) { embedUrls.add(it) }
                            }
                        }
                }
            }
        }

        var found = false
        embedUrls.toList().amap { targetUrl ->
            val ok = when {
                targetUrl.contains("embedorigin.cc/e/", ignoreCase = true) ||
                    targetUrl.contains("streamorigin.cc/e/", ignoreCase = true) -> {
                    extractStreamOrigin(targetUrl, "$mainUrl/", subtitleCallback, callback)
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

    private suspend fun extractStreamOrigin(
        embedUrl: String,
        siteReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val code = Regex("""/e/([A-Za-z0-9_-]+)""").find(embedUrl)?.groupValues?.get(1) ?: return false
        val originBase = if (embedUrl.contains("streamorigin.cc", ignoreCase = true)) {
            "https://streamorigin.cc"
        } else {
            "https://embedorigin.cc"
        }
        val pageUrl = "$originBase/e/$code"

        val html1 = runCatching {
            app.get(
                pageUrl,
                headers = mapOf("User-Agent" to USER_AGENT, "Referer" to siteReferer)
            ).text
        }.getOrNull() ?: return false

        val data1 = parseSoPlayJson(html1)?.path("data") ?: return false
        var hlsUrl = data1.path("hls").asText("").trim()
        var mp4Url = data1.path("mp4").asText("").trim()
        var activeData = data1

        if (hlsUrl.isEmpty() && mp4Url.isEmpty()) {
            val ad = data1.path("ad").asText("").trim()
            val fCode = data1.path("f").asText("").trim()
            val view = data1.path("view").asText("").trim()
            if (ad.isEmpty() || fCode.isEmpty()) return false

            val k = evalStreamOriginHash(fCode, ad) ?: return false
            if (view.isNotEmpty()) {
                val beatJson = mapper.writeValueAsString(
                    mapOf(
                        "session" to UUID.randomUUID().toString().replace("-", "").take(16),
                        "watched_sec" to 0,
                        "adblock" to false,
                        "ref" to siteReferer,
                        "pos" to 0,
                        "len" to 0,
                        "view" to view
                    )
                )
                runCatching {
                    app.post(
                        "$originBase/app/v1/play/$code/beat",
                        headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Referer" to pageUrl,
                            "Origin" to originBase,
                        ),
                        requestBody = beatJson.toRequestBody("application/json".toMediaType())
                    )
                }
            }

            val query = "ref=${URLEncoder.encode(siteReferer, "UTF-8")}" +
                "&ad=${URLEncoder.encode(ad, "UTF-8")}" +
                "&k=${URLEncoder.encode(k, "UTF-8")}"
            val html2 = runCatching {
                app.get(
                    "$pageUrl?$query",
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to pageUrl)
                ).text
            }.getOrNull() ?: return false

            val data2 = parseSoPlayJson(html2)?.path("data") ?: return false
            hlsUrl = data2.path("hls").asText("").trim()
            mp4Url = data2.path("mp4").asText("").trim()
            activeData = data2
        }

        var emitted = false
        activeData.path("subtitles").forEach { sub ->
            val rawSubUrl = sub.path("url").asText("").trim()
            if (rawSubUrl.isNotEmpty()) {
                val fullSubUrl = if (rawSubUrl.startsWith("/")) "$originBase$rawSubUrl" else rawSubUrl
                val label = sub.path("label").asText("").ifBlank { sub.path("lang").asText("Sub") }
                subtitleCallback.invoke(newSubtitleFile(label, fullSubUrl))
            }
        }

        val streamHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$originBase/",
        )

        if (hlsUrl.startsWith("http")) {
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    "StreamOrigin",
                    hlsUrl,
                    "$originBase/",
                    headers = streamHeaders
                )
            }.getOrDefault(emptyList())
            if (generated.isNotEmpty()) {
                generated.forEach {
                    callback.invoke(it)
                    emitted = true
                }
            } else {
                callback.invoke(
                    newExtractorLink(
                        source = "StreamOrigin",
                        name = "StreamOrigin",
                        url = hlsUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$originBase/"
                        this.headers = streamHeaders
                        this.quality = Qualities.Unknown.value
                    }
                )
                emitted = true
            }
        }

        if (mp4Url.startsWith("http")) {
            callback.invoke(
                newExtractorLink(
                    source = "StreamOrigin",
                    name = "StreamOrigin MP4",
                    url = mp4Url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$originBase/"
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                }
            )
            emitted = true
        }

        return emitted
    }

    private fun parseSoPlayJson(html: String) = runCatching {
        val raw = Regex("""<script[^>]+id=["']so-play["'][^>]*>(.*?)</script>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(html)?.groupValues?.get(1)?.trim() ?: return null
        mapper.readTree(raw)
    }.getOrNull()

    private fun evalStreamOriginHash(fCode: String, input: String): String? {
        val header = Regex("""var\s+(\w+)=(\d+),(\w+)=0,(\w+),(\w+)=t\.length;""").find(fCode)
            ?: return null
        val hVar = header.groupValues[1]
        var h = header.groupValues[2].toLong().toInt()
        val iVar = header.groupValues[3]
        val cVar = header.groupValues[4]
        val lenVar = header.groupValues[5]

        val loopMatch = Regex("""for\(;[^)]*\)\{([^}]*)\}(.*)return\s+\w+\.toString\(36\)""")
            .find(fCode) ?: return null
        val loopBody = loopMatch.groupValues[1]
        val tailBody = loopMatch.groupValues[2]

        val hEsc = Regex.escape(hVar)
        val iEsc = Regex.escape(iVar)
        val cEsc = Regex.escape(cVar)

        val imulRe = Regex("""^$hEsc=Math\.imul\($hEsc,(\d+)\)>>>0$""")
        val addRe = Regex("""^$hEsc=\($hEsc\+(\d+)\)>>>0$""")
        val subRe = Regex("""^$hEsc=\($hEsc-(\d+)\)>>>0$""")
        val xorConstRe = Regex("""^$hEsc=\($hEsc\^(\d+)\)>>>0$""")
        val xorShiftRe = Regex("""^$hEsc=\($hEsc\^$hEsc>>>(\d+)\)>>>0$""")
        val rotlRe = Regex("""^$hEsc=\($hEsc<<(\d+)\|$hEsc>>>(\d+)\)>>>0$""")
        val addCharIdxRe = Regex("""^$hEsc=\($hEsc\+$cEsc\*\($iEsc\+(\d+)\)\)>>>0$""")
        val xorCharAddRe = Regex("""^$hEsc=\($hEsc\^\($cEsc\+(\d+)\)\)>>>0$""")
        val branchRe = Regex("""^$hEsc=\((\w+)&1\?$hEsc\^(\d+):$hEsc\+(\d+)\)>>>0$""")

        fun execStmt(stmt: String, c: Int, idx: Int): Boolean {
            val s = stmt.trim()
            if (s.isEmpty() || s == "$cVar=t.charCodeAt($iVar)") return true
            imulRe.find(s)?.let {
                val a = it.groupValues[1].toLong()
                h = (h.toLong() * a).toInt()
                return true
            }
            addRe.find(s)?.let {
                val a = it.groupValues[1].toLong()
                h = (h.toLong() + a).toInt()
                return true
            }
            subRe.find(s)?.let {
                val a = it.groupValues[1].toLong()
                h = (h.toLong() - a).toInt()
                return true
            }
            xorConstRe.find(s)?.let {
                val a = it.groupValues[1].toLong().toInt()
                h = h xor a
                return true
            }
            xorShiftRe.find(s)?.let {
                val shift = it.groupValues[1].toInt()
                h = h xor (h ushr shift)
                return true
            }
            rotlRe.find(s)?.let {
                val left = it.groupValues[1].toInt()
                val right = it.groupValues[2].toInt()
                h = (h shl left) or (h ushr right)
                return true
            }
            addCharIdxRe.find(s)?.let {
                val a = it.groupValues[1].toLong()
                h = (h.toLong() + c.toLong() * (idx.toLong() + a)).toInt()
                return true
            }
            xorCharAddRe.find(s)?.let {
                val a = it.groupValues[1].toLong()
                h = h xor (c.toLong() + a).toInt()
                return true
            }
            branchRe.find(s)?.let {
                val condVar = it.groupValues[1]
                val condVal = when (condVar) {
                    cVar -> c
                    lenVar -> input.length
                    iVar -> idx
                    else -> return false
                }
                val xorVal = it.groupValues[2].toLong().toInt()
                val addVal = it.groupValues[3].toLong()
                h = if ((condVal and 1) != 0) (h xor xorVal) else (h.toLong() + addVal).toInt()
                return true
            }
            return false
        }

        val loopStmts = loopBody.split(';').filter { it.isNotBlank() }
        val tailStmts = tailBody.split(';').filter { it.isNotBlank() }

        for (i in input.indices) {
            val c = input[i].code
            for (stmt in loopStmts) {
                if (!execStmt(stmt, c, i)) return null
            }
        }
        for (stmt in tailStmts) {
            if (!execStmt(stmt, 0, input.length)) return null
        }

        return (h.toLong() and 0xFFFFFFFFL).toString(36)
    }

    private suspend fun extractPixeldrain(
        rawUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex("""pixeldrain\.com/u/([A-Za-z0-9]+)""").find(rawUrl)?.groupValues?.get(1)
            ?: return false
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
