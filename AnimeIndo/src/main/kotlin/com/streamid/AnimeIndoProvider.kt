package com.streamid

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder

class AnimeIndoProvider : MainAPI() {
    override var mainUrl = "https://anime-indo.lol"
    override var name = "AnimeIndo"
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
        "" to "Episode Terbaru",
        "/movie" to "Movie",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = when {
            request.data.isEmpty() && page <= 1 -> "$mainUrl/"
            request.data.isEmpty() -> "$mainUrl/page/$page/"
            page <= 1 -> "$mainUrl${request.data}/"
            else -> "$mainUrl${request.data}/page/$page/"
        }

        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val mainArea = doc.selectFirst("div.ngiri") ?: doc

        val items = if (request.data.isEmpty()) {
            mainArea.select("a:has(div.list-anime)").mapNotNull { it.toLatestSearchResponse() }
        } else {
            mainArea.select("table.otable").mapNotNull { it.toTableSearchResponse() }
        }

        val hasNext = mainArea.select("div.pag a").any { it.text().trim() == "»" }
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/search.php?q=$encoded",
            headers = mapOf("User-Agent" to USER_AGENT)
        ).document
        val mainArea = doc.selectFirst("div.ngiri") ?: doc
        return mainArea.select("table.otable").mapNotNull { it.toTableSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        // If opened from an episode URL, follow the "Semua Episode" link to the /anime/ detail page
        if (!fixedUrl.contains("/anime/") && doc.selectFirst("div.ep a[href]") == null) {
            val seriesLink = doc.selectFirst("div.navi a[href*='/anime/'], div.ngiri a[href*='/anime/']")
                ?.attr("href")
            if (!seriesLink.isNullOrBlank()) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val title = doc.selectFirst("div.ngirix h1.title, h1.title")?.text()?.trim()
            ?: doc.selectFirst("div.detail h2")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")

        val poster = doc.selectFirst("div.detail img")?.bestImgSrc()
        val description = doc.select("div.detail p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { null }

        val tags = doc.select("div.detail li a[rel=tag], div.detail a[href*='/genres/']")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val rawEpisodes = doc.select("div.ep a[href]").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            val rawLabel = a.text().trim()
            val epNum = Regex("""(\d+)""").find(rawLabel)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE).find(epHref)?.groupValues?.get(1)?.toIntOrNull()
            val epName = if (epNum != null) "Episode $epNum" else rawLabel.ifBlank { "Episode" }
            newEpisode(epHref) {
                this.name = epName
                this.episode = epNum
            }
        }

        // Ensure ascending episode order (AnimeIndo lists are usually ascending, safeguard if reversed)
        val episodes = if (rawEpisodes.size >= 2) {
            val firstNum = rawEpisodes.first().episode
            val lastNum = rawEpisodes.last().episode
            if (firstNum != null && lastNum != null && firstNum > lastNum) {
                rawEpisodes.reversed()
            } else {
                rawEpisodes
            }
        } else {
            rawEpisodes
        }

        val isMovie = (title.contains("Movie", ignoreCase = true) ||
            fixedUrl.contains("movie", ignoreCase = true)) && episodes.size <= 1

        if (isMovie) {
            val movieData = episodes.firstOrNull()?.data ?: fixedUrl
            return newMovieLoadResponse(title, fixedUrl, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
            }
        }

        val tvType = if (title.contains("OVA", ignoreCase = true)) TvType.OVA else TvType.Anime
        return newAnimeLoadResponse(title, fixedUrl, tvType) {
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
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

        val servers = linkedMapOf<String, String>()

        doc.select("div.servers a[data-video]").forEach { a ->
            val videoUrl = fixUrl(a.attr("data-video").trim())
            val label = a.text().trim().ifBlank { "Server" }
            if (videoUrl.startsWith("http") && !servers.containsKey(videoUrl)) {
                servers[videoUrl] = label
            }
        }

        doc.selectFirst("iframe#tontonin[src], div.nonton iframe[src]")
            ?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?.let { src ->
                if (!servers.containsKey(src)) {
                    servers[src] = "Default"
                }
            }

        var found = false
        servers.entries.toList().amap { (serverUrl, label) ->
            val ok = when {
                serverUrl.contains("xtwap.top", ignoreCase = true) -> {
                    extractXtwap(serverUrl, label, epUrl, subtitleCallback, callback)
                }
                else -> {
                    loadExtractor(serverUrl, epUrl, subtitleCallback, callback)
                }
            }
            if (ok) found = true
        }

        return found
    }

    private suspend fun extractXtwap(
        url: String,
        label: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(
                url,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to referer,
                )
            ).text
        }.getOrNull() ?: return false

        val unescaped = Parser.unescapeEntities(html, false)
            .replace(Regex("""\\+u003d""", RegexOption.IGNORE_CASE), "=")
            .replace(Regex("""\\+u0026""", RegexOption.IGNORE_CASE), "&")
            .replace("\\/", "/")
        var found = false

        // 1. Direct HLS (.m3u8) streams (e.g. cepat2.php, hls.php -> hls.xtwap.top)
        val m3u8Urls = Regex("""https?://[^"'\s\\<>]+\.m3u8[^"'\s\\<>]*""")
            .findAll(unescaped)
            .map { it.value }
            .distinct()
            .toList()

        for (m3u8Url in m3u8Urls) {
            val headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to "https://play.xtwap.top/",
            )
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    "$name $label",
                    m3u8Url,
                    "https://play.xtwap.top/",
                    headers = headers
                )
            }.getOrDefault(emptyList())

            if (generated.isNotEmpty()) {
                generated.forEach {
                    callback.invoke(it)
                    found = true
                }
            } else {
                callback.invoke(
                    newExtractorLink(
                        source = "$name $label",
                        name = "$name $label",
                        url = m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "https://play.xtwap.top/"
                        this.headers = headers
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            }
        }

        // 2. Direct <source src="..."> or googlevideo.com/videoplayback (e.g. btube3.php)
        val directVideos = linkedSetOf<String>()
        Regex("""<source[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .forEach { directVideos.add(it.groupValues[1]) }

        val itagRegex = Regex("""[?&]itag=(\d+)""")
        Regex("""https?://[^"'\s\\<>]*googlevideo\.com/videoplayback[^"'\s\\<>]*""")
            .findAll(unescaped)
            .map { it.value }
            .filter { itagRegex.containsMatchIn(it) && !it.contains("sabr=1") }
            .distinctBy { itagRegex.find(it)?.groupValues?.get(1) ?: it }
            .forEach { directVideos.add(it) }

        for (videoUrl in directVideos) {
            val itag = Regex("""[?&]itag=(\d+)""").find(videoUrl)?.groupValues?.get(1)?.toIntOrNull()
            val quality = when (itag) {
                37 -> Qualities.P1080.value
                22 -> Qualities.P720.value
                59 -> Qualities.P480.value
                18 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
            callback.invoke(
                newExtractorLink(
                    source = "$name $label",
                    name = "$name $label",
                    url = videoUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = ""
                    this.quality = quality
                }
            )
            found = true
        }

        // 3. Fallback: nested iframe
        if (!found) {
            val iframeSrc = Regex("""<iframe[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(unescaped)?.groupValues?.get(1)
            if (!iframeSrc.isNullOrBlank()) {
                found = loadExtractor(iframeSrc, url, subtitleCallback, callback)
            }
        }

        return found
    }

    private fun Element.bestImgSrc(): String? {
        val candidates = listOf(
            attr("data-original"),
            attr("data-src"),
            attr("src"),
        )
        return candidates
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:") && !it.endsWith("loading.gif") }
            ?.let { fixUrl(it) }
    }

    private fun Element.toLatestSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href"))
        if (href.isBlank()) return null

        val title = selectFirst("div.list-anime p")?.text()?.trim()
            ?: selectFirst("img")?.attr("alt")?.trim().orEmpty()
        if (title.isBlank()) return null

        val poster = selectFirst("img")?.bestImgSrc()
        val epNum = selectFirst("span.eps")?.text()?.trim()?.let {
            Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            addSub(epNum)
        }
    }

    private fun Element.toTableSearchResponse(): SearchResponse? {
        val linkEl = selectFirst("td.videsc a[href]") ?: selectFirst("td.vithumb a[href]") ?: return null
        val href = fixUrl(linkEl.attr("href"))
        val title = linkEl.text().trim()
        if (title.isBlank()) return null

        val poster = selectFirst("td.vithumb img")?.bestImgSrc()
        val typeText = selectFirst("td.videsc span.label")?.text()?.trim()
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
