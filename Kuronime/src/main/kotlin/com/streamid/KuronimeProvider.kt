package com.streamid

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    override var name = "Kuronime"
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
        private const val KEY_NAMESPACE = "kuro"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    override val mainPage = mainPageOf(
        "" to "Episode Terbaru",
        "/ongoing-anime" to "Anime Ongoing",
        "/anime?status=completed" to "Anime Tamat",
        "/anime?type=movie" to "Movie",
        "/anime?sort=popular" to "Populer",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val url = when {
            request.data.isEmpty() && page == 1 -> mainUrl
            request.data.isEmpty() -> "$mainUrl/page/$page"
            request.data.contains("?") -> "$mainUrl${request.data}&page=$page"
            else -> "$mainUrl${request.data}?page=$page"
        }

        val doc = app.get(url, headers = mapOf(userAgentHeader())).document
        val props = extractInertiaProps(doc)

        val (itemsNode, hasNext) = if (request.data.isEmpty() && page == 1) {
            val latest = props.path("latest").path("all")
            val lastPage = props.intOrNull("latestLastPage") ?: 1
            latest to (page < lastPage)
        } else {
            val animeList = props.path("anime")
            val lastPage = props.path("pagination").intOrNull("lastPage") ?: 1
            animeList to (page < lastPage)
        }

        val items = itemsNode.mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get(
            "$mainUrl/anime?q=$encoded",
            headers = mapOf(userAgentHeader())
        ).document
        val props = extractInertiaProps(doc)
        return props.path("anime").mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = fixUrl(url)
        val doc = app.get(fixedUrl, headers = mapOf(userAgentHeader())).document
        val props = extractInertiaProps(doc)

        val animeNode = props.path("anime")
        if (animeNode.isMissingNode || animeNode.isNull) {
            throw ErrorLoadingException("Data anime tidak ditemukan pada $fixedUrl")
        }

        val slug = animeNode.str("slug")
        val canonicalUrl = if (!slug.isNullOrBlank()) "$mainUrl/anime/$slug" else fixedUrl
        val title = animeNode.str("title") ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val poster = animeNode.str("poster")
        val banner = animeNode.str("banner") ?: poster
        val description = animeNode.str("description")
        val year = animeNode.intOrNull("year")
        val typeStr = animeNode.str("type")
        val statusStr = animeNode.str("status")
        val scoreVal = animeNode.doubleOrNull("score")
        val durationVal = animeNode.str("duration")?.let { parseDurationMinutes(it) }
        val tags = animeNode.path("genres").mapNotNull { it.str("label") }
        val trailerId = animeNode.str("trailer")
        val trailerUrl = trailerId?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("http")) it else "https://www.youtube.com/watch?v=$it"
        }

        val recommendations = props.path("recommended").mapNotNull { it.toSearchResponse() }

        val episodesNode = props.path("episodes")
        val episodes = episodesNode.mapNotNull { ep ->
            val epHref = ep.str("href") ?: return@mapNotNull null
            val epNum = ep.intOrNull("number")
            val epTitle = ep.str("title") ?: epNum?.let { "Episode $it" }
            newEpisode(fixUrl(epHref)) {
                if (!epTitle.isNullOrBlank()) this.name = epTitle
                this.episode = epNum
            }
        }

        val tvType = mapTvType(typeStr)
        if (tvType == TvType.AnimeMovie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: canonicalUrl
            return newMovieLoadResponse(title, canonicalUrl, TvType.AnimeMovie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = banner
                this.plot = description
                this.year = year
                this.duration = durationVal
                this.tags = tags
                this.recommendations = recommendations
                this.score = scoreVal?.let { Score.from10(it) }
                addTrailer(trailerUrl)
            }
        }

        return newAnimeLoadResponse(title, canonicalUrl, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner
            this.plot = description
            this.year = year
            this.duration = durationVal
            this.tags = tags
            this.recommendations = recommendations
            this.score = scoreVal?.let { Score.from10(it) }
            this.showStatus = when {
                statusStr.equals("Ongoing", ignoreCase = true) -> ShowStatus.Ongoing
                statusStr.equals("Completed", ignoreCase = true) -> ShowStatus.Completed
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
        val episodeUrl = fixUrl(data)
        val slug = episodeUrl.trimEnd('/').substringAfterLast('/')
        if (slug.isBlank()) return false

        val session = fetchCsrfSession(episodeUrl) ?: return false

        val streamJson = callEncryptedApi(
            endpoint = "$mainUrl/api/v1/episodes/$slug/stream",
            purpose = "stream",
            referer = episodeUrl,
            session = session,
            extraBody = emptyMap()
        ) ?: return false

        var found = false

        // 1. Primary VIP HLS (.m3u8) stream
        val primaryUrl = streamJson.str("url")
        if (!primaryUrl.isNullOrBlank() && primaryUrl.startsWith("http")) {
            val m3u8Links = M3u8Helper.generateM3u8(
                name,
                primaryUrl,
                "$mainUrl/",
                headers = mapOf(userAgentHeader(), "Referer" to "$mainUrl/")
            )
            if (m3u8Links.isNotEmpty()) {
                m3u8Links.forEach {
                    callback.invoke(it)
                    found = true
                }
            } else {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name VIP",
                        url = primaryUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            }
        }

        // 2. LOKALAN (Blogger/GoogleVideo via encrypted endpoint)
        val bloggerEndpoint = streamJson.path("blogger").str("endpoint")
        val bloggerLabel = streamJson.path("blogger").str("label") ?: "LOKALAN"
        val bloggerJson = runCatching {
            if (!bloggerEndpoint.isNullOrBlank()) {
                callEncryptedGetApi(bloggerEndpoint, "blogger", episodeUrl)
            } else {
                null
            }
        }.getOrNull() ?: runCatching {
            callEncryptedApi(
                endpoint = "$mainUrl/api/v1/episodes/$slug/blogger",
                purpose = "blogger",
                referer = episodeUrl,
                session = session,
                extraBody = emptyMap()
            )
        }.getOrNull()

        bloggerJson?.path("sources")?.forEach { srcNode ->
            val link = srcNode.str("link") ?: return@forEach
            if (!link.startsWith("http")) return@forEach
            val label = srcNode.str("label").orEmpty()
            val itag = Regex("""[?&]itag=(\d+)""").find(link)?.groupValues?.get(1)?.toIntOrNull()
            val quality = when {
                label.contains("1080") || itag == 37 -> Qualities.P1080.value
                label.contains("720") || label.equals("HD", ignoreCase = true) || itag == 22 -> Qualities.P720.value
                label.contains("480") || itag == 59 -> Qualities.P480.value
                label.contains("360") || label.equals("SD", ignoreCase = true) || itag == 18 -> Qualities.P360.value
                else -> getQualityFromName(label)
            }
            val displayName = when {
                label.isBlank() -> bloggerLabel
                quality != Qualities.Unknown.value &&
                    label.equals(Qualities.getStringByInt(quality), ignoreCase = true) -> bloggerLabel
                else -> "$bloggerLabel $label"
            }
            callback.invoke(
                newExtractorLink(
                    source = bloggerLabel,
                    name = displayName,
                    url = link,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://www.blogger.com/"
                    this.headers = mapOf(userAgentHeader())
                    this.quality = quality
                }
            )
            found = true
        }

        // 3. Direct embeds (if provided)
        streamJson.path("embeds").forEach { embed ->
            val embedUrl = embed.str("url")
            if (!embedUrl.isNullOrBlank() && embedUrl.startsWith("http")) {
                if (loadExtractor(embedUrl, "$mainUrl/", subtitleCallback, callback)) {
                    found = true
                }
            }
        }

        // 4. Mirror embeds (DoodStream, FileLions, Mp4upload, Pixeldrain, etc.)
        val mirrorRequests = mutableListOf<Triple<String, String, String>>() // host, name, label
        streamJson.path("mirrors").forEach { hostNode ->
            val host = hostNode.str("host") ?: return@forEach
            val hostName = hostNode.str("name") ?: host
            hostNode.path("sources").forEach { srcNode ->
                val label = srcNode.str("label")
                if (!label.isNullOrBlank()) {
                    mirrorRequests.add(Triple(host, hostName, label))
                }
            }
        }

        mirrorRequests.amap { (host, hostName, label) ->
            runCatching {
                val mirrorRes = callEncryptedApi(
                    endpoint = "$mainUrl/api/v1/episodes/$slug/mirror",
                    purpose = "mirror",
                    referer = episodeUrl,
                    session = session,
                    extraBody = mapOf(
                        "kind" to "embed",
                        "host" to host,
                        "label" to label
                    )
                )
                val mirrorUrl = mirrorRes?.str("url") ?: return@runCatching
                if (!mirrorUrl.startsWith("http")) return@runCatching
                val ok = extractMirrorUrl(host, hostName, label, mirrorUrl, subtitleCallback, callback)
                if (ok) found = true
            }
        }

        return found
    }

    private suspend fun extractMirrorUrl(
        host: String,
        hostName: String,
        qualityLabel: String,
        mirrorUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val lowerHost = host.lowercase()
        val lowerUrl = mirrorUrl.lowercase()

        // Pixeldrain direct file API (preserves quality label from Kuronime)
        if (lowerHost == "pixeldrain" || lowerUrl.contains("pixeldrain.com/u/")) {
            val id = mirrorUrl.substringAfter("/u/").substringBefore("?").substringBefore("/").trim()
            if (id.isNotEmpty()) {
                val quality = getQualityFromName(qualityLabel)
                val linkName = if (quality == Qualities.Unknown.value && qualityLabel.isNotBlank()) {
                    "PixelDrain $qualityLabel"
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
                        this.quality = quality
                    }
                )
                return true
            }
        }

        // Mp4upload direct <video src="..."> extraction (newer mp4upload player format)
        if (lowerHost == "mp4upload" || lowerUrl.contains("mp4upload.com")) {
            if (extractMp4Upload(mirrorUrl, qualityLabel, callback)) return true
        }

        // Try registered extractors (including Playmogo & Morencius + built-ins)
        if (loadExtractor(mirrorUrl, "$mainUrl/", subtitleCallback, callback)) {
            return true
        }

        // Dynamic fallback if DoodStream or FileLions rotates to a new alias domain
        val origin = runCatching {
            val u = URI(mirrorUrl)
            "${u.scheme}://${u.host}"
        }.getOrNull() ?: return false

        if (lowerHost == "doodstream") {
            val dood = object : DoodLaExtractor() {
                override var name = hostName
                override var mainUrl = origin
            }
            var emitted = false
            dood.getUrl(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                callback.invoke(link)
                emitted = true
            }
            return emitted
        }

        if (lowerHost == "filelions") {
            val lions = object : VidHidePro() {
                override var name = hostName
                override var mainUrl = origin
            }
            var emitted = false
            lions.getUrl(mirrorUrl, "$mainUrl/", subtitleCallback) { link ->
                callback.invoke(link)
                emitted = true
            }
            return emitted
        }

        return false
    }

    private suspend fun extractMp4Upload(
        url: String,
        qualityLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = runCatching {
            app.get(
                url,
                headers = mapOf(
                    userAgentHeader(),
                    "Referer" to "$mainUrl/"
                )
            ).document
        }.getOrNull() ?: return false

        val videoUrl = doc.selectFirst("video[src], video source[src]")?.attr("src")?.trim()
            ?.takeIf { it.startsWith("http") }
            ?: Regex("""src\s*:\s*["'](https?://[^"']+\.mp4[^"']*)["']""")
                .find(doc.html())?.groupValues?.get(1)
            ?: return false

        val quality = getQualityFromName(qualityLabel)
        val linkName = if (quality == Qualities.Unknown.value && qualityLabel.isNotBlank()) {
            "Mp4upload $qualityLabel"
        } else {
            "Mp4upload"
        }
        callback.invoke(
            newExtractorLink(
                source = "Mp4upload",
                name = linkName,
                url = videoUrl,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://www.mp4upload.com/"
                this.quality = quality
            }
        )
        return true
    }

    private suspend fun callEncryptedGetApi(
        endpoint: String,
        purpose: String,
        referer: String
    ): JsonNode? {
        val keyGen = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val keyPair = keyGen.generateKeyPair()
        val clientPub = keyPair.public as ECPublicKey
        val clientPubRaw = encodeEcPublicKeyRaw(clientPub)
        val clientPubB64 = b64UrlEncode(clientPubRaw)

        val sep = if (endpoint.contains("?")) "&" else "?"
        val url = "$endpoint${sep}k=$clientPubB64"

        val res = app.get(
            url,
            headers = mapOf(
                userAgentHeader(),
                "Accept" to "application/json",
                "Referer" to referer
            )
        )
        val node = runCatching { mapper.readTree(res.text) }.getOrNull() ?: return null
        return decryptEnvelopeIfNeeded(node, keyPair.private, clientPub, clientPubRaw, purpose)
    }

    private data class CsrfSession(
        val cookieHeader: String,
        val xsrfToken: String
    )

    private suspend fun fetchCsrfSession(referer: String): CsrfSession? {
        val res = app.get(
            "$mainUrl/api/v1/csrf-token",
            headers = mapOf(
                userAgentHeader(),
                "Accept" to "application/json",
                "Referer" to referer
            )
        )
        val rawCookies = res.headers.values("Set-Cookie")
        val cookiePairs = mutableListOf<String>()
        var xsrfToken: String? = null

        for (header in rawCookies) {
            val pair = header.substringBefore(";").trim()
            if (pair.isNotEmpty()) {
                cookiePairs.add(pair)
                val namePart = pair.substringBefore("=")
                val valuePart = pair.substringAfter("=", "")
                if (namePart.endsWith("-xsrf")) {
                    xsrfToken = URLDecoder.decode(valuePart, "UTF-8")
                }
            }
        }

        if (xsrfToken.isNullOrBlank()) {
            val fallbackXsrf = res.cookies.entries.firstOrNull { it.key.endsWith("-xsrf") }?.value
            if (!fallbackXsrf.isNullOrBlank()) {
                xsrfToken = URLDecoder.decode(fallbackXsrf, "UTF-8")
                if (cookiePairs.isEmpty()) {
                    res.cookies.forEach { (k, v) -> cookiePairs.add("$k=$v") }
                }
            }
        }

        if (xsrfToken.isNullOrBlank()) return null
        return CsrfSession(
            cookieHeader = cookiePairs.joinToString("; "),
            xsrfToken = xsrfToken
        )
    }

    private suspend fun callEncryptedApi(
        endpoint: String,
        purpose: String,
        referer: String,
        session: CsrfSession,
        extraBody: Map<String, String>
    ): JsonNode? {
        val keyGen = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }
        val keyPair = keyGen.generateKeyPair()
        val clientPub = keyPair.public as ECPublicKey
        val clientPubRaw = encodeEcPublicKeyRaw(clientPub)
        val clientPubB64 = b64UrlEncode(clientPubRaw)

        val payload = LinkedHashMap<String, String>(extraBody.size + 1).apply {
            putAll(extraBody)
            put("k", clientPubB64)
        }
        val bodyJson = mapper.writeValueAsString(payload)

        val headers = mapOf(
            userAgentHeader(),
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "X-Requested-With" to "XMLHttpRequest",
            "X-XSRF-TOKEN" to session.xsrfToken,
            "Cookie" to session.cookieHeader,
            "Referer" to referer,
            "Origin" to mainUrl
        )

        val res = app.post(
            endpoint,
            headers = headers,
            requestBody = bodyJson.toRequestBody("application/json".toMediaType())
        )
        val node = runCatching { mapper.readTree(res.text) }.getOrNull() ?: return null
        return decryptEnvelopeIfNeeded(node, keyPair.private, clientPub, clientPubRaw, purpose)
    }

    private fun decryptEnvelopeIfNeeded(
        node: JsonNode,
        clientPriv: java.security.PrivateKey,
        clientPub: ECPublicKey,
        clientPubRaw: ByteArray,
        purpose: String
    ): JsonNode? {
        if (node.intOrNull("v") != 1) {
            return node
        }

        val serverKeyB64 = node.str("k") ?: return null
        val ivB64 = node.str("n") ?: return null
        val cipherB64 = node.str("c") ?: return null

        val serverPubRaw = b64UrlDecode(serverKeyB64)
        val serverPub = decodeEcPublicKeyRaw(serverPubRaw, clientPub)

        val agreement = KeyAgreement.getInstance("ECDH").apply {
            init(clientPriv)
            doPhase(serverPub, true)
        }
        val sharedSecret = agreement.generateSecret()

        val info = "$KEY_NAMESPACE-response-v1:$purpose".toByteArray(Charsets.UTF_8)
        val aesKeyBytes = hkdfSha256(
            ikm = sharedSecret,
            salt = clientPubRaw,
            info = info,
            length = 32
        )

        val iv = b64UrlDecode(ivB64)
        val cipherBytes = b64UrlDecode(cipherB64)
        val aad = "v1:$purpose".toByteArray(Charsets.UTF_8)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(aesKeyBytes, "AES"),
                GCMParameterSpec(128, iv)
            )
            updateAAD(aad)
        }
        val plainBytes = cipher.doFinal(cipherBytes)
        return mapper.readTree(String(plainBytes, Charsets.UTF_8))
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int
    ): ByteArray {
        val extractMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(salt, "HmacSHA256"))
        }
        val prk = extractMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(prk, "HmacSHA256"))
        }
        val t = ByteArray(info.size + 1)
        System.arraycopy(info, 0, t, 0, info.size)
        t[info.size] = 0x01
        val okm = expandMac.doFinal(t)
        return okm.copyOf(length)
    }

    private fun encodeEcPublicKeyRaw(pubKey: ECPublicKey): ByteArray {
        val x = toFixed32Bytes(pubKey.w.affineX)
        val y = toFixed32Bytes(pubKey.w.affineY)
        return ByteArray(65).apply {
            this[0] = 0x04
            System.arraycopy(x, 0, this, 1, 32)
            System.arraycopy(y, 0, this, 33, 32)
        }
    }

    private fun decodeEcPublicKeyRaw(raw: ByteArray, templateKey: ECPublicKey): ECPublicKey {
        require(raw.size == 65 && raw[0] == 0x04.toByte()) {
            "Invalid uncompressed EC public key"
        }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), templateKey.params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun toFixed32Bytes(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return when {
            bytes.size == 32 -> bytes
            bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
            else -> ByteArray(32).also { out ->
                System.arraycopy(bytes, 0, out, 32 - bytes.size, bytes.size)
            }
        }
    }

    private fun b64UrlEncode(data: ByteArray): String =
        Base64.encodeToString(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun b64UrlDecode(text: String): ByteArray =
        Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun userAgentHeader(): Pair<String, String> {
        val key = app.defaultHeaders.keys.firstOrNull {
            it.equals("user-agent", ignoreCase = true)
        } ?: "user-agent"
        return key to USER_AGENT
    }

    private fun extractInertiaProps(doc: Document): JsonNode {
        val scriptData = doc.select("script[type=application/json], script[data-page], script")
            .asSequence()
            .map { it.data().trim() }
            .firstOrNull { it.startsWith("{") && it.contains("\"props\"") }
            ?: throw ErrorLoadingException("Gagal membaca data halaman dari $mainUrl")

        return mapper.readTree(scriptData).path("props")
    }

    private fun JsonNode.toSearchResponse(): SearchResponse? {
        val title = str("title") ?: return null
        val slug = str("slug")
        val rawHref = str("href")
        val targetUrl = when {
            !slug.isNullOrBlank() -> "$mainUrl/anime/$slug"
            !rawHref.isNullOrBlank() -> fixUrl(rawHref)
            else -> return null
        }

        val poster = str("poster")
        val typeStr = str("type")
        val tvType = mapTvType(typeStr)
        val releasedEp = path("episodes").intOrNull("released") ?: intOrNull("episode")
        val scoreVal = doubleOrNull("score")

        return newAnimeSearchResponse(title, targetUrl, tvType) {
            this.posterUrl = poster
            this.score = scoreVal?.let { Score.from10(it) }
            addSub(releasedEp)
        }
    }

    private fun mapTvType(typeStr: String?): TvType = when {
        typeStr.equals("Movie", ignoreCase = true) -> TvType.AnimeMovie
        typeStr.equals("OVA", ignoreCase = true) -> TvType.OVA
        else -> TvType.Anime
    }

    private fun parseDurationMinutes(raw: String): Int? {
        val match = Regex("""(\d+)""").find(raw) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun JsonNode.str(field: String): String? {
        val node = path(field)
        return if (node.isMissingNode || node.isNull) null else node.asText().takeIf { it.isNotBlank() }
    }

    private fun JsonNode.intOrNull(field: String): Int? {
        val node = path(field)
        return if (node.isMissingNode || node.isNull || !node.isNumber && node.asText().toIntOrNull() == null) {
            null
        } else {
            node.asInt()
        }
    }

    private fun JsonNode.doubleOrNull(field: String): Double? {
        val node = path(field)
        return if (node.isMissingNode || node.isNull) {
            null
        } else {
            node.asText().toDoubleOrNull()
        }
    }
}
