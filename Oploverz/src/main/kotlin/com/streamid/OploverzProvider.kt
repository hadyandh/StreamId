package com.streamid

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.parser.Parser

class OploverzProvider : MainAPI() {
    override var mainUrl = "https://oploverz.xin"
    override var name = "Oploverz"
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
        private const val PAGE_SIZE = 24
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "latest" to "Episode Terbaru",
        "trending" to "Trending",
        "popular" to "Populer",
        "recently" to "Baru Ditambahkan",
        "series" to "Daftar Anime",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (request.data == "series") {
            val data = fetchSvelteData("$mainUrl/series/__data.json")
            val all = extractSeriesList(data.path("allSeries"))
            val fromIndex = (page - 1) * PAGE_SIZE
            val slice = if (fromIndex < all.size) {
                all.subList(fromIndex, minOf(fromIndex + PAGE_SIZE, all.size))
            } else {
                emptyList()
            }
            val items = slice.mapNotNull { it.toSeriesSearchResponse() }
            return newHomePageResponse(
                list = HomePageList(request.name, items),
                hasNext = fromIndex + PAGE_SIZE < all.size
            )
        }

        if (page > 1) {
            return newHomePageResponse(HomePageList(request.name, emptyList()), hasNext = false)
        }

        val data = fetchSvelteData("$mainUrl/__data.json")
        val items = when (request.data) {
            "latest" -> {
                data.path("latestEpisodes").path("data").mapNotNull { epNode ->
                    val seriesNode = epNode.path("series")
                    val epNum = epNode.str("episodeNumber")?.toIntOrNull()
                    seriesNode.toSeriesSearchResponse(epOverride = epNum)
                }
            }
            "trending" -> data.path("trending").path("data").mapNotNull { it.toSeriesSearchResponse() }
            "popular" -> data.path("popular").path("daily").mapNotNull { it.toSeriesSearchResponse() }
            "recently" -> data.path("recently").path("data").mapNotNull { it.toSeriesSearchResponse() }
            else -> emptyList()
        }

        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val data = fetchSvelteData("$mainUrl/series/__data.json")
        val all = extractSeriesList(data.path("allSeries"))
        return all.filter { node ->
            val title = node.str("title").orEmpty().lowercase()
            val jp = node.str("japaneseTitle").orEmpty().lowercase()
            val slug = node.str("slug").orEmpty().lowercase()
            title.contains(q) || jp.contains(q) || slug.contains(q)
        }.take(40).mapNotNull { it.toSeriesSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url).trimEnd('/')
        val data = fetchSvelteData("$fixedUrl/__data.json")
        val series = data.path("series")
        if (series.isMissingNode || series.isNull) {
            throw ErrorLoadingException("Data anime tidak ditemukan pada $fixedUrl")
        }

        val title = series.str("title") ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val poster = series.str("poster")
        val description = series.str("description")
        val statusStr = series.str("status")
        val typeStr = series.str("releaseType")
        val scoreVal = series.doubleOrNull("score")
        val year = series.str("releaseDate")?.take(4)?.toIntOrNull()
        val duration = series.str("duration")?.let { parseDurationMinutes(it) }
        val tags = series.path("genres").mapNotNull { it.str("name") }

        val slug = series.str("slug")
        val isMovieType = typeStr.equals("Movie", ignoreCase = true)
        val basePath = if (isMovieType) "$mainUrl/movie/$slug" else "$mainUrl/series/$slug"

        val episodesList = data.path("episodes").mapNotNull { ep ->
            val epNumStr = ep.str("episodeNumber")
            val epNum = epNumStr?.toIntOrNull()
            val epTitle = ep.str("title") ?: epNumStr?.let { "Episode $it" }

            // Collect direct URLs if already embedded in the episode object (common for movies)
            val embeddedUrls = collectEpisodeUrls(ep)
            val epData = if (embeddedUrls.isNotEmpty() && (epNumStr == null || epNumStr == "0")) {
                mapper.writeValueAsString(mapOf("urls" to embeddedUrls, "referer" to basePath))
            } else {
                "$basePath/episode/${epNumStr ?: 1}"
            }

            newEpisode(epData) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum?.takeIf { it > 0 }
            }
        }.sortedBy { it.episode ?: 0 }

        val tvType = mapTvType(typeStr)
        if (tvType == TvType.AnimeMovie && episodesList.size <= 1) {
            val movieData = episodesList.firstOrNull()?.data ?: fixedUrl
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
                statusStr.equals("Ongoing", ignoreCase = true) -> ShowStatus.Ongoing
                statusStr.equals("Completed", ignoreCase = true) -> ShowStatus.Completed
                else -> null
            }
            addEpisodes(DubStatus.Subbed, episodesList)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pairs = linkedSetOf<Pair<String, String>>() // url to qualityLabel
        var referer = "$mainUrl/"

        if (data.trimStart().startsWith("{")) {
            val node = runCatching { mapper.readTree(data) }.getOrNull()
            referer = node?.str("referer") ?: "$mainUrl/"
            node?.path("urls")?.forEach { entry ->
                val u = entry.str("url")
                val q = entry.str("quality").orEmpty()
                if (!u.isNullOrBlank()) pairs.add(u to q)
            }
        } else {
            val epUrl = fixUrl(data).trimEnd('/')
            referer = epUrl
            val epData = fetchSvelteData("$epUrl/__data.json")
            val epNode = epData.path("episode")
            collectEpisodeUrls(epNode).forEach { m ->
                val u = m["url"].orEmpty()
                val q = m["quality"].orEmpty()
                if (u.isNotBlank()) pairs.add(u to q)
            }
        }

        var found = false
        pairs.toList().amap { (targetUrl, qualityHint) ->
            val ok = when {
                targetUrl.contains("filedon.co", ignoreCase = true) -> {
                    extractFiledon(targetUrl, qualityHint, callback)
                }
                targetUrl.contains("blogger.com/video.g", ignoreCase = true) -> {
                    extractBlogger(targetUrl, referer, callback) ||
                        loadExtractor(targetUrl, referer, subtitleCallback, callback)
                }
                else -> {
                    loadExtractor(targetUrl, referer, subtitleCallback, callback)
                }
            }
            if (ok) found = true
        }

        return found
    }

    private fun collectEpisodeUrls(ep: JsonNode): List<Map<String, String>> {
        val result = mutableListOf<Map<String, String>>()
        val seen = hashSetOf<String>()

        ep.path("streamUrl").forEach { s ->
            val u = s.str("url") ?: return@forEach
            val q = s.str("source").orEmpty()
            if (u.startsWith("http") && seen.add(u)) {
                result.add(mapOf("url" to u, "quality" to q))
            }
        }

        ep.path("downloadUrl").forEach { dl ->
            dl.path("resolutions").forEach { res ->
                val q = res.str("quality").orEmpty()
                res.path("download_links").forEach { link ->
                    val u = link.str("url") ?: return@forEach
                    if (u.startsWith("http") && seen.add(u)) {
                        result.add(mapOf("url" to u, "quality" to q))
                    }
                }
            }
        }
        return result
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

    private suspend fun fetchSvelteData(url: String): JsonNode {
        val text = app.get(url, headers = mapOf("User-Agent" to USER_AGENT)).text
        val root = mapper.readTree(text)
        val nodes = root.path("nodes")
        if (!nodes.isArray || nodes.size() == 0) {
            throw ErrorLoadingException("Respons data tidak valid dari $url")
        }
        val lastData = (nodes.size() - 1 downTo 0)
            .map { nodes[it].path("data") }
            .firstOrNull { it.isArray && it.size() > 0 }
            ?: throw ErrorLoadingException("Node data kosong pada $url")

        return unflattenSvelte(lastData, 0, hashSetOf())
    }

    private fun unflattenSvelte(pool: JsonNode, idx: Int, visiting: MutableSet<Int>): JsonNode {
        if (idx < 0 || idx >= pool.size() || !visiting.add(idx)) {
            return mapper.nullNode()
        }
        val raw = pool[idx]
        val result: JsonNode = when {
            raw.isArray -> {
                val arr: ArrayNode = mapper.createArrayNode()
                for (el in raw) {
                    if (el.isInt) {
                        arr.add(unflattenSvelte(pool, el.asInt(), visiting))
                    } else {
                        arr.add(el)
                    }
                }
                arr
            }
            raw.isObject -> {
                val obj: ObjectNode = mapper.createObjectNode()
                val fields = raw.fields()
                while (fields.hasNext()) {
                    val (k, v) = fields.next()
                    if (v.isInt) {
                        obj.set<JsonNode>(k, unflattenSvelte(pool, v.asInt(), visiting))
                    } else {
                        obj.set<JsonNode>(k, v)
                    }
                }
                obj
            }
            else -> raw
        }
        visiting.remove(idx)
        return result
    }

    private fun extractSeriesList(node: JsonNode): List<JsonNode> {
        val arr = if (node.isArray) node else node.path("data")
        return if (arr.isArray) arr.toList() else emptyList()
    }

    private fun JsonNode.toSeriesSearchResponse(epOverride: Int? = null): SearchResponse? {
        val title = str("title") ?: return null
        val slug = str("slug") ?: return null
        val typeStr = str("releaseType")
        val isMovie = typeStr.equals("Movie", ignoreCase = true)
        val href = if (isMovie) "$mainUrl/movie/$slug" else "$mainUrl/series/$slug"
        val poster = str("poster")
        val scoreVal = doubleOrNull("score")
        val epNum = epOverride ?: intOrNull("totalEpisodes")

        return newAnimeSearchResponse(title, href, mapTvType(typeStr)) {
            this.posterUrl = poster
            this.score = scoreVal?.let { Score.from10(it) }
            addSub(epNum)
        }
    }

    private fun mapTvType(typeStr: String?): TvType = when {
        typeStr.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
        typeStr.equals("OVA", ignoreCase = true) -> TvType.OVA
        else -> TvType.Anime
    }

    private fun parseDurationMinutes(raw: String): Int? {
        val hours = Regex("""(\d+)\s*jam""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val mins = Regex("""(\d+)\s*(?:menit|min)""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            hours != null -> hours * 60 + (mins ?: 0)
            mins != null -> mins
            else -> Regex("""(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        }
    }

    private fun JsonNode.str(field: String): String? {
        val n = path(field)
        return if (n.isMissingNode || n.isNull) null else n.asText().takeIf { it.isNotBlank() }
    }

    private fun JsonNode.intOrNull(field: String): Int? {
        val n = path(field)
        return if (n.isMissingNode || n.isNull) null else n.asText().toIntOrNull()
    }

    private fun JsonNode.doubleOrNull(field: String): Double? {
        val n = path(field)
        return if (n.isMissingNode || n.isNull) null else n.asText().toDoubleOrNull()
    }
}
