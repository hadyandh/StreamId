package com.streamid

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class NontonAnimeIDProvider : MainAPI() {
    override var mainUrl = "https://s13.nontonanimeid.boats"
    override var name = "NontonAnimeID"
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
        "status=Currently+Airing&order=update" to "Anime Ongoing",
        "status=Finished+Airing&order=update" to "Anime Tamat",
        "type=Movie&order=update" to "Movie",
        "" to "Terbaru",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val basePath = if (page <= 1) "$mainUrl/anime/" else "$mainUrl/anime/page/$page/"
        val url = if (request.data.isBlank()) basePath else "$basePath?${request.data}"
        val doc = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).document
        val items = doc.select("a.as-anime-card").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("a.next.page-numbers, a.next") != null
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
        return doc.select("a.as-anime-card").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        var fixedUrl = fixUrl(url)
        var doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document

        if (doc.selectFirst("div.episode-list-items") == null && !fixedUrl.contains("/anime/")) {
            val seriesLink = doc.selectFirst("a[href*='/anime/']")?.attr("href")
            if (!seriesLink.isNullOrBlank()) {
                fixedUrl = fixUrl(seriesLink)
                doc = app.get(fixedUrl, headers = mapOf("User-Agent" to USER_AGENT)).document
            }
        }

        val h1 = doc.selectFirst("h1")
        val rawTitle = h1?.selectFirst("span[data-title-default]")?.attr("data-title-default")?.trim()
            ?.ifBlank { h1.text().trim() }
            ?: h1?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan pada $fixedUrl")
        val title = cleanTitle(rawTitle)

        val poster = doc.selectFirst("div.anime-card__sidebar img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
        val description = doc.select("div.synopsis-prose p")
            .joinToString("\n\n") { it.text().trim() }
            .ifBlank { doc.selectFirst("div.synopsis-prose")?.text()?.trim() }

        val scoreVal = doc.selectFirst("div.anime-card__score span.value")?.text()?.trim()?.toDoubleOrNull()
        val typeStr = doc.selectFirst("div.anime-card__score span.type")?.text()?.trim()

        val quickItems = doc.select("div.anime-card__quick-info span.info-item").map { it.text().trim() }
        val statusStr = quickItems.firstOrNull {
            it.contains("Airing", ignoreCase = true) ||
                it.contains("Finished", ignoreCase = true) ||
                it.contains("Ongoing", ignoreCase = true) ||
                it.contains("Completed", ignoreCase = true)
        }
        val duration = quickItems.firstNotNullOfOrNull {
            Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        val year = quickItems.firstNotNullOfOrNull {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        }

        val tags = doc.select("div.anime-card__genres a.genre-tag")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()

        val trailerUrl = doc.selectFirst("a.trailerbutton[href]")?.attr("href")?.trim()
            ?.substringBefore("&autoplay")
            ?.takeIf { it.startsWith("http") }

        val episodes = doc.select("div.episode-list-items a.episode-item[href]").mapNotNull { a ->
            val epHref = fixUrl(a.attr("href"))
            val epTitle = a.selectFirst("span.ep-title")?.text()?.trim()
                ?: a.attr("title").trim()
            val epNum = Regex("""Episode\s*(\d+)|\b(\d+)\b""", RegexOption.IGNORE_CASE)
                .find(epTitle)
                ?.let { m -> (m.groupValues[1].ifBlank { m.groupValues[2] }).toIntOrNull() }
            newEpisode(epHref) {
                if (epTitle.isNotBlank()) this.name = epTitle
                this.episode = epNum
            }
        }.reversed()

        val recommendations = doc.select("a.as-anime-card").mapNotNull { it.toSearchResponse() }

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
                addTrailer(trailerUrl)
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
                statusStr?.contains("Currently Airing", ignoreCase = true) == true ||
                    statusStr?.contains("Ongoing", ignoreCase = true) == true -> ShowStatus.Ongoing
                statusStr?.contains("Finished", ignoreCase = true) == true ||
                    statusStr?.contains("Completed", ignoreCase = true) == true -> ShowStatus.Completed
                else -> null
            }
            addEpisodes(DubStatus.Subbed, episodes)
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
        val resp = app.get(epUrl, headers = mapOf("User-Agent" to USER_AGENT))
        val html = resp.text
        val doc = resp.document

        val nonce = extractAjaxNonce(html)
        val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php"

        val embedTargets = linkedMapOf<String, String>()

        // Direct iframe if already present in HTML
        doc.select("div#videoku iframe[src], div#pembed iframe[src]").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.startsWith("http")) {
                embedTargets[src] = "Default"
            }
        }

        // Server tabs via player_ajax (sequential to avoid tripping 429 cooldown)
        if (!nonce.isNullOrBlank()) {
            val tabs = doc.select("li.kotak_player_option[data-post][data-type][data-nume]")
            for (tab in tabs) {
                val postId = tab.attr("data-post").trim()
                val serverName = tab.attr("data-type").trim()
                val nume = tab.attr("data-nume").trim()
                if (postId.isEmpty() || serverName.isEmpty() || nume.isEmpty()) continue

                val ajaxResp = runCatching {
                    app.post(
                        ajaxUrl,
                        data = mapOf(
                            "action" to "player_ajax",
                            "post" to postId,
                            "nume" to nume,
                            "serverName" to serverName,
                            "nonce" to nonce,
                        ),
                        headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Referer" to epUrl,
                            "Origin" to mainUrl,
                            "X-Requested-With" to "XMLHttpRequest",
                        )
                    )
                }.getOrNull() ?: continue

                if (ajaxResp.code == 429) break

                val iframeSrc = Jsoup.parse(ajaxResp.text)
                    .selectFirst("iframe[src], iframe[data-src]")
                    ?.let { it.attr("src").ifBlank { it.attr("data-src") } }
                    ?.trim()

                if (!iframeSrc.isNullOrBlank() && iframeSrc.startsWith("http")) {
                    if (!embedTargets.containsKey(iframeSrc)) {
                        embedTargets[iframeSrc] = serverName
                    }
                }
            }
        }

        var found = false
        embedTargets.entries.toList().amap { (embedUrl, serverLabel) ->
            val ok = if (embedUrl.contains("kotakanimeid.link", ignoreCase = true)) {
                extractKotakEmbed(embedUrl, serverLabel, epUrl, subtitleCallback, callback)
            } else {
                loadExtractor(embedUrl, epUrl, subtitleCallback, callback)
            }
            if (ok) found = true
        }

        return found
    }

    private fun extractAjaxNonce(html: String): String? {
        // 1. Base64-encoded inline script tag containing kotakajax
        val b64Regex = Regex("""src=["']data:text/javascript;base64,([^"']+)["']""")
        for (match in b64Regex.findAll(html)) {
            val decoded = runCatching {
                String(Base64.decode(match.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            if (decoded.contains("kotakajax")) {
                val n = Regex(""""nonce"\s*:\s*"([^"]+)"""").find(decoded)?.groupValues?.get(1)
                if (!n.isNullOrBlank()) return n
            }
        }
        // 2. Fallback: plain inline script
        return Regex("""kotakajax\s*=\s*\{[^}]*"nonce"\s*:\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1)
    }

    private suspend fun extractKotakEmbed(
        embedUrl: String,
        serverLabel: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHtml = runCatching {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "$mainUrl/",
                )
            ).text
        }.getOrNull() ?: return false

        val embedOrigin = runCatching {
            val uri = URI(embedUrl)
            "${uri.scheme}://${uri.host}/"
        }.getOrDefault("https://s1.kotakanimeid.link/")

        val decodedPayloads = mutableListOf<String>()

        // Format A: var s='...'.split(','); ... r.push((parseInt(s[j],10)-M*(j+O))&255); ... 'BASE64'
        val scriptRegex = Regex("""<script[^>]*>(.*?)</script>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        for (m in scriptRegex.findAll(embedHtml)) {
            val script = m.groupValues[1]

            if (script.contains("split(',')")) {
                val arrStr = Regex("""var\s+s='([0-9,]+)'\.split""").find(script)?.groupValues?.get(1)
                val opMatch = Regex("""parseInt\(s\[j\],10\)\s*([+-])\s*(\d+)\s*\*\s*\(j\s*([+-])\s*(\d+)\)""")
                    .find(script)
                val b64Candidate = Regex("""'([A-Za-z0-9+/=]{100,})'""")
                    .findAll(script)
                    .map { it.groupValues[1] }
                    .maxByOrNull { it.length }

                if (arrStr != null && opMatch != null && b64Candidate != null) {
                    runCatching {
                        val nums = arrStr.split(",").map { it.toInt() }
                        val sgn1 = if (opMatch.groupValues[1] == "-") -1 else 1
                        val mult = opMatch.groupValues[2].toInt()
                        val sgn2 = if (opMatch.groupValues[3] == "-") -1 else 1
                        val off = opMatch.groupValues[4].toInt()
                        val key = ByteArray(nums.size) { j ->
                            ((nums[j] + sgn1 * mult * (j + sgn2 * off)) and 0xFF).toByte()
                        }
                        val raw = Base64.decode(b64Candidate, Base64.DEFAULT)
                        val out = ByteArray(raw.size) { i ->
                            (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
                        }
                        decodedPayloads.add(String(out, Charsets.UTF_8))
                    }
                }
            }

            // Format B: var d = "BASE64"; var k = "KEY_BASE64";
            val fmtB = Regex("""var\s+d\s*=\s*"([^"]+)"\s*;\s*var\s+k\s*=\s*"([^"]+)"""").find(script)
            if (fmtB != null) {
                runCatching {
                    val raw = Base64.decode(fmtB.groupValues[1], Base64.DEFAULT)
                    val key = Base64.decode(fmtB.groupValues[2], Base64.DEFAULT)
                    if (key.isNotEmpty()) {
                        val out = ByteArray(raw.size) { i ->
                            (raw[i].toInt() xor key[i % key.size].toInt()).toByte()
                        }
                        decodedPayloads.add(String(out, Charsets.UTF_8))
                    }
                }
            }
        }

        val searchText = (decodedPayloads + embedHtml).joinToString("\n")
        val allUrls = Regex("""https?://[^\s"'<>\\]+""")
            .findAll(searchText)
            .map { it.value.replace("\\/", "/") }
            .distinct()
            .toList()

        var found = false

        // 1. Direct M3U8 streams
        val m3u8Urls = allUrls.filter { it.contains(".m3u8", ignoreCase = true) }
        for (m3u8Url in m3u8Urls) {
            val headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to embedOrigin,
                "Origin" to embedOrigin.trimEnd('/'),
            )
            val generated = runCatching {
                M3u8Helper.generateM3u8(
                    "$name $serverLabel",
                    m3u8Url,
                    embedOrigin,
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
                        source = "$name $serverLabel",
                        name = "$name $serverLabel",
                        url = m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = embedOrigin
                        this.headers = headers
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            }
        }

        // 2. Direct MP4 streams
        val mp4Urls = allUrls.filter {
            it.contains(".mp4", ignoreCase = true) && !it.contains("kotakanimeid.link/assets")
        }
        for (mp4Url in mp4Urls) {
            callback.invoke(
                newExtractorLink(
                    source = "$name $serverLabel",
                    name = "$name $serverLabel",
                    url = mp4Url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = embedOrigin
                    this.quality = Qualities.Unknown.value
                }
            )
            found = true
        }

        // 3. External third-party video embeds decoded from Format B / Format A (e.g. ok.ru, rpmvip, gdplayer)
        if (!found) {
            val externalUrls = decodedPayloads
                .flatMap { payload -> Regex("""https?://[^\s"'<>\\]+""").findAll(payload).map { it.value } }
                .distinct()
                .filter { u ->
                    !u.contains("kotakanimeid.link", ignoreCase = true) &&
                        !u.endsWith(".css", ignoreCase = true) &&
                        !u.endsWith(".js", ignoreCase = true) &&
                        !u.endsWith(".vtt", ignoreCase = true) &&
                        !u.endsWith(".png", ignoreCase = true) &&
                        !u.endsWith(".jpg", ignoreCase = true)
                }

            for (extUrl in externalUrls) {
                if (loadExtractor(extUrl, embedUrl, subtitleCallback, callback)) {
                    found = true
                }
            }
        }

        return found
    }

    private fun cleanTitle(raw: String): String {
        return raw
            .replace(Regex("""^Nonton\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+Sub(?:title)?\s+Indo(?:nesia)?$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrl(attr("href"))
        if (href.isBlank()) return null

        val titleEl = selectFirst("h3.as-anime-title")
        val title = titleEl?.attr("data-title-default")?.trim()
            ?.ifBlank { titleEl.text().trim() }
            ?: selectFirst("img")?.attr("alt")?.trim().orEmpty()
        if (title.isBlank()) return null

        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { img.attr("src") }
        val typeText = selectFirst("span.as-type, span.type")?.text()?.trim()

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
