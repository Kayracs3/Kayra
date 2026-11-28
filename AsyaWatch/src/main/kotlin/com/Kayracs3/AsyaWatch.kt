package com.asyawatch

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URI
import java.security.MessageDigest
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class AsyaWatchProvider : MainAPI() {
    override var name = "AsyaWatch"
    override var mainUrl = "https://asyawatch.com"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    private val headers: Map<String, String>
        get() = mapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/json,*/*",
            "Accept-Language" to "tr-TR,tr;q=0.9,en;q=0.8",
            "Referer" to (mainUrl + "/"),
        )

    override val mainPage = mainPageOf(
        mainUrl + "/dizi-izle" to "Yeni Diziler",
        mainUrl + "/film-izle" to "Son Filmler",
    )

    private val cardSelector = "a.pcard[href], a[href*='/dizi/'], a[href*='/film/']"

    private val badImg = Regex(
        """(?i)^(?:data:|about:|javascript:)|/(?:pixel|blank|lazy|placeholder|empty|spacer|transparent|altyazi|dublaj|tr-flag|en-flag)\.(?:png|gif|jpe?g|svg|webp)(?:[?#]|$)"""
    )

    // [FIX] Cache key artık gate JSON hash'i — algoritma/salt değişirse cache miss
    private val gateCache = ConcurrentHashMap<String, String>()

    private fun log(msg: String) = android.util.Log.d("AsyaWatch", msg)

    // [FIX] İmzalı URL/proof sızdırmayan log yardımcısı
    private fun redactUrl(url: String?): String {
        if (url.isNullOrBlank()) return "<null>"
        val uri = runCatching { URI(url) }.getOrNull() ?: return "<invalid>"
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty()
        val q = if (uri.query.isNullOrBlank()) "" else "?<q>"
        return "$host$path$q"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) request.data.trimEnd('/') + "?page=" + page else request.data
        val document = runCatching {
            app.get(url, headers = headers, referer = mainUrl + "/").document
        }.getOrElse { return newHomePageResponse(request.name, emptyList()) }
        val items = document.select(cardSelector).mapNotNull { it.toHtmlCard() }.distinctBy { it.url }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val url = mainUrl + "/ara?q=" + URLEncoder.encode(term, "UTF-8")
        val document = runCatching {
            app.get(url, headers = headers, referer = mainUrl + "/").document
        }.getOrNull() ?: return emptyList()
        return document.select(cardSelector).mapNotNull { it.toHtmlCard() }.distinctBy { it.url }
    }

    private fun Element.toHtmlCard(): SearchResponse? {
        val href = absoluteUrl(attr("href"))?.takeIf { it.isNotBlank() } ?: return null
        val title = sequenceOf(
            selectFirst("a.tcn, b, h2, h3")?.text(),
            attr("title"),
            selectFirst("img")?.attr("alt"),
        ).mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }.firstOrNull() ?: return null

        val image = selectFirst("img")
        val rawPoster = image?.let {
            sequenceOf(it.attr("data-src"), it.attr("data-lazy-src"), it.attr("data-original"), it.attr("src"))
                .firstOrNull { v -> v.isNotBlank() }
        }?.takeIf { !badImg.containsMatchIn(it) }
        val poster = rawPoster?.let { absoluteUrl(it) }

        return if (href.contains("/dizi/", ignoreCase = true)) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) { posterUrl = poster }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = runCatching {
            app.get(url, headers = headers, referer = mainUrl + "/").document
        }.getOrElse { throw ErrorLoadingException("AsyaWatch içerik sayfası açılamadı") }

        val isSeries = url.contains("/dizi/", ignoreCase = true)
        val ld = readJsonLd(document, isSeries)
        val title = ld?.optString("name")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Başlık okunamadı")

        val imageValue = when (val image = ld?.opt("image")) {
            is JSONArray -> image.optString(0)
            is JSONObject -> image.optString("url")
            is String -> image
            else -> null
        }
        val rawPoster = imageValue?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("meta[name=twitter:image]")?.attr("content")
        val poster = rawPoster?.let { absoluteUrl(it, url) }

        val plot = ld?.optString("description")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
        val rating = ld?.optJSONObject("aggregateRating")?.optString("ratingValue")?.takeIf { it.isNotBlank() }
        val actors = readActors(ld)

        val recommendations = document.select("a.simr[href]").mapNotNull { anchor ->
            val href = absoluteUrl(anchor.attr("href"), url) ?: return@mapNotNull null
            val recommendationName = anchor.selectFirst("b")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: anchor.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newTvSeriesSearchResponse(recommendationName, href, TvType.TvSeries) {
                posterUrl = absoluteUrl(anchor.selectFirst("img")?.attr("src"), url)
            }
        }.distinctBy { it.url }

        val seasonNodes = when (val rawSeasons = ld?.opt("containsSeason")) {
            is JSONObject -> listOf(rawSeasons)
            is JSONArray -> (0 until rawSeasons.length()).mapNotNull { rawSeasons.optJSONObject(it) }
            else -> emptyList()
        }

        val jsonLdEpisodes = seasonNodes.flatMap { seasonNode ->
            val seasonNumber = seasonNode.optString("seasonNumber").toIntOrNull()
                ?: Regex("""(?i)(?:season|sezon)[\s-]*(\d+)""")
                    .find(seasonNode.optString("name"))?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val episodeArray = seasonNode.optJSONArray("episode") ?: JSONArray()
            (0 until episodeArray.length()).mapNotNull { index ->
                val episodeNode = episodeArray.optJSONObject(index) ?: return@mapNotNull null
                val episodeUrl = absoluteUrl(episodeNode.optString("url"), url) ?: return@mapNotNull null
                val episodeName = episodeNode.optString("name").ifBlank { "Bölüm" }
                val episodeNumber = episodeNode.opt("episodeNumber")?.toString()?.toIntOrNull()
                    ?: Regex("""(\d+)""").find(episodeName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                newEpisode(episodeUrl) {
                    name = episodeName
                    season = seasonNumber
                    episode = episodeNumber
                    posterUrl = poster
                }
            }
        }.distinctBy { it.data }

        val fallbackEpisodes = if (jsonLdEpisodes.isEmpty()) {
            document.select("a.simr[href]").mapNotNull { anchor ->
                val href = absoluteUrl(anchor.attr("href"), url) ?: return@mapNotNull null
                if (!href.contains("bolum-", true) && !href.contains("/episode/", true)) return@mapNotNull null
                val label = anchor.text().trim().ifBlank { "Bölüm" }
                newEpisode(href) {
                    name = label
                    season = Regex("""(?i)sezon-(\d+)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    episode = Regex("""(?i)bolum-(\d+)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    posterUrl = poster
                }
            }.distinctBy { it.data }
        } else emptyList()
        val episodes = if (jsonLdEpisodes.isNotEmpty()) jsonLdEpisodes else fallbackEpisodes

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                posterUrl = poster
                this.plot = plot
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                posterUrl = poster
                this.plot = plot
                this.score = Score.from10(rating)
                this.recommendations = recommendations
                if (actors.isNotEmpty()) addActors(actors)
            }
        }
    }

    private fun readJsonLd(document: org.jsoup.nodes.Document, preferSeries: Boolean): JSONObject? {
        val candidates = mutableListOf<JSONObject>()
        document.select("script[type=application/ld+json]").forEach { script ->
            val raw = script.data().ifBlank { script.html() }.trim()
            val parsed: Any = runCatching {
                if (raw.startsWith("[")) JSONArray(raw) else JSONObject(raw)
            }.getOrNull() ?: return@forEach
            when (parsed) {
                is JSONObject -> {
                    val graph = parsed.optJSONArray("@graph")
                    if (graph != null) for (i in 0 until graph.length()) graph.optJSONObject(i)?.let(candidates::add)
                    else candidates.add(parsed)
                }
                is JSONArray -> for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let(candidates::add)
            }
        }
        fun hasType(item: JSONObject, expected: String): Boolean = when (val type = item.opt("@type")) {
            is String -> type.contains(expected, ignoreCase = true)
            is JSONArray -> (0 until type.length()).any { type.optString(it).contains(expected, ignoreCase = true) }
            else -> false
        }
        val preferredType = if (preferSeries) "TVSeries" else "Movie"
        return candidates.firstOrNull { hasType(it, preferredType) }
            ?: candidates.firstOrNull { hasType(it, "TVSeries") || hasType(it, "Movie") }
            ?: candidates.firstOrNull { hasType(it, "CreativeWork") || hasType(it, "Article") }
    }

    private fun readActors(ld: JSONObject?): List<Actor> {
        val raw = ld?.opt("actor") ?: return emptyList()
        val values = when (raw) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it) }
            else -> listOf(raw)
        }
        return values.mapNotNull { item ->
            val actorName = when (item) {
                is JSONObject -> item.optString("name")
                is String -> item
                else -> ""
            }.trim()
            actorName.takeIf { it.isNotBlank() }?.let { Actor(it) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        log("loadLinks data=${redactUrl(data)}")
        val pageResponse = runCatching {
            app.get(data, headers = headers, referer = "$mainUrl/")
        }.getOrNull() ?: return false

        val pageText = pageResponse.text.replace("\\\"", "\"").replace("\\/", "/")
        val document = pageResponse.document
        val candidates = linkedSetOf<String>()
        candidates.addAll(extractPageCandidates(pageText, data))
        candidates.addAll(extractPageSourceEmbeds(document, data))

        Regex("""(?i)["'](?:src|master)["']\s*:\s*["'](https?://[^"']+)["']""")
            .findAll(pageText).map { cleanUrl(it.groupValues[1]) }
            .filter {
                it.contains("pichive", true) || it.contains("hotlinger", true) ||
                    it.contains("playru", true) || it.isMediaUrl()
            }
            .forEach(candidates::add)

        document.select("iframe[src], iframe[data-src], video[src], video source[src], source[src]").forEach { element ->
            val raw = sequenceOf(element.attr("src"), element.attr("data-src")).firstOrNull { it.isNotBlank() }
            absoluteUrl(raw, data)?.let(candidates::add)
        }

        log("candidates=${candidates.size}: ${candidates.map { redactUrl(it) }}")
        var found = false

        for (candidate in candidates) {
            val candidateHost = runCatching { URI(candidate).host.orEmpty().lowercase() }.getOrDefault("")
            val isPichiveHost = candidateHost.contains("pichive", ignoreCase = true)

            // [FIX #3] Pichive host kontrolü ÖNCE — medya olsa bile
            if (isPichiveHost) {
                if (candidate.isMediaUrl()) {
                    // Direct pichive media URL: özel pichive headers
                    log("Pichive direct media: ${redactUrl(candidate)}")
                    if (emitPichiveDirectMedia(candidate, callback)) found = true
                } else {
                    // iframe page: NP_CONFIG akışı
                    log("Trying extractFourPichive: ${redactUrl(candidate)}")
                    val fourPichiveFound = runCatching {
                        extractFourPichive(candidate, data, subtitleCallback, callback)
                    }.getOrDefault(false)
                    log("extractFourPichive result=$fourPichiveFound")
                    if (fourPichiveFound) found = true
                }
                // [FIX] Pichive host için loadExtractor fallback YOK
                continue
            }

            if (candidate.isMediaUrl()) {
                val path = candidate.substringBefore('?').lowercase()
                val type = if (path.endsWith(".mp4") || path.endsWith(".webm")) ExtractorLinkType.VIDEO
                else if (path.endsWith(".mpd")) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                callback(newExtractorLink(name, "AsyaWatch", candidate, type) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")
                })
                found = true
                continue
            }

            var candidateFound = false
            val embed = runCatching {
                app.get(candidate, headers = headers, referer = "$mainUrl/").text
            }.getOrNull()

            if (embed.isNullOrBlank()) {
                var extractorFound = false
                runCatching {
                    loadExtractor(candidate, data, subtitleCallback) { link -> callback(link); extractorFound = true }
                }
                if (extractorFound) found = true
                continue
            }

            val origin = Regex("""^https?://[^/]+""").find(candidate)?.value
            val token = Regex("""(?i)openPlayer\s*\(\s*['"]([^'"]+)""").find(embed)?.groupValues?.getOrNull(1)

            if (!origin.isNullOrBlank() && !token.isNullOrBlank()) {
                val sourceText = runCatching {
                    app.get("$origin/source2.php?v=$token",
                        headers = headers + mapOf("Accept" to "application/json", "Referer" to candidate),
                        referer = candidate).text.replace("\\/", "/")
                }.getOrNull().orEmpty()
                val playlistArray = runCatching { JSONObject(sourceText).optJSONArray("playlist") }.getOrNull()

                if (playlistArray != null) {
                    val embedProof = runCatching { pichiveGateNonce(embed) }.getOrNull()

                    for (i in 0 until playlistArray.length()) {
                        val item = playlistArray.optJSONObject(i) ?: continue
                        val label = item.optString("title").trim().ifBlank { "AsyaWatch" }
                        val sources = item.optJSONArray("sources") ?: continue

                        for (j in 0 until sources.length()) {
                            val rawFile = sources.optJSONObject(j)?.optString("file")
                                ?.takeIf { it.startsWith("http", true) } ?: continue

                            val rawUri = runCatching { URI(rawFile) }.getOrNull()
                            val rawHost = rawUri?.host.orEmpty()
                            val rawPath = rawUri?.path.orEmpty()

                            val urlsToTry = buildPichiveCandidateUrls(rawFile, rawPath, rawHost, embedProof)
                            log("source2.php: urlsToTry=${urlsToTry.map { redactUrl(it) }}")

                            val verifyHeaders = headers + mapOf("Referer" to candidate, "Accept" to "*/*")
                            for (url in urlsToTry) {
                                if (!verifyStreamUrl(url, candidate, verifyHeaders)) continue

                                val path = url.substringBefore('?').lowercase()
                                val type = if (path.endsWith(".mp4") || path.endsWith(".webm")) ExtractorLinkType.VIDEO
                                else if (path.endsWith(".mpd")) ExtractorLinkType.DASH else ExtractorLinkType.M3U8
                                callback(newExtractorLink(name, label, url, type) {
                                    this.referer = candidate
                                    this.quality = Qualities.Unknown.value
                                    this.headers = mapOf("User-Agent" to ua, "Referer" to candidate)
                                })
                                candidateFound = true
                                found = true
                            }
                        }
                    }
                }
            }

            val rawMasters = Regex("""(?i)"(?:master|file)"\s*:\s*"(https?://[^"]+)"""")
                .findAll(embed).map { it.groupValues[1].replace("\\/", "/") }.distinct()

            for (rawMaster in rawMasters) {
                val rawUri = runCatching { URI(rawMaster) }.getOrNull()
                val rawHost = rawUri?.host.orEmpty()
                val rawPath = rawUri?.path.orEmpty()
                val embedProof = runCatching { pichiveGateNonce(embed) }.getOrNull()

                val urlsToTry = buildPichiveCandidateUrls(rawMaster, rawPath, rawHost, embedProof)
                log("rawMasters: urlsToTry=${urlsToTry.map { redactUrl(it) }}")

                val verifyHeaders = headers + mapOf("Referer" to candidate, "Accept" to "*/*")
                for (master in urlsToTry) {
                    if (!verifyStreamUrl(master, candidate, verifyHeaders)) continue
                    callback(newExtractorLink(name, "AsyaWatch", master, ExtractorLinkType.M3U8) {
                        this.referer = candidate
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("User-Agent" to ua, "Referer" to candidate)
                    })
                    candidateFound = true
                    found = true
                }
            }

            if (!candidateFound) {
                runCatching {
                    loadExtractor(candidate, data, subtitleCallback) { link ->
                        callback(link); candidateFound = true; found = true
                    }
                }
            }
        }

        document.select("track[src], track[data-src]").forEach { track ->
            val raw = track.attr("src").ifBlank { track.attr("data-src") }
            val subtitle = absoluteUrl(raw, data) ?: return@forEach
            runCatching {
                subtitleCallback(newSubtitleFile(
                    lang = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Türkçe" } },
                    url = subtitle,
                ) { headers = mapOf("User-Agent" to ua, "Referer" to data) })
            }
        }

        log("loadLinks found=$found")
        return found
    }

    // [FIX #1] Proof SADECE pichive host + /nm.php veya /nsub.php için
    // /nl.php ayrı tutuldu — şu an için özel işlem YOK (dönüşüm/proof eklenmez)
    private fun buildPichiveCandidateUrls(
        rawFile: String,
        rawPath: String,
        rawHost: String,
        proof: String?,
    ): List<String> {
        val isPichive = rawHost.contains("pichive", ignoreCase = true)
        val isProofEndpoint = rawPath.equals("/nm.php", true) || rawPath.equals("/nsub.php", true)

        // [FIX] Pichive değilse veya proof endpoint değilse: dokunma
        if (!isPichive || !isProofEndpoint) {
            return listOf(rawFile)
        }

        val urls = linkedSetOf<String>()
        val isFourPichive = rawHost.startsWith("four.", ignoreCase = true)
        val isNmPhp = rawPath.equals("/nm.php", true)

        if (!isNmPhp) {
            // /nsub.php: sadece proof ekle, master.m3u8 dönüşümü YAPMA
            if (proof != null) urls.add(appendQueryParameter(rawFile, "p", proof))
            urls.add(rawFile)
            return urls.toList()
        }

        val masterM3u8 = rawFile.replace("/nm.php", "/master.m3u8")

        if (isFourPichive) {
            // four.pichive.online: master.m3u8 404 → sadece nm.php
            if (proof != null) urls.add(appendQueryParameter(rawFile, "p", proof))
            urls.add(rawFile)
        } else {
            // pichive.online: master.m3u8 çalışıyor
            urls.add(masterM3u8)
            if (proof != null) urls.add(appendQueryParameter(rawFile, "p", proof))
            urls.add(rawFile)
        }
        return urls.toList()
    }

    // [FIX #3] Pichive direct media (m3u8/mp4/mpd) için özel emit
    private suspend fun emitPichiveDirectMedia(
        url: String,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val origin = runCatching { URI(url).let { "${it.scheme}://${it.authority}" } }.getOrNull()
            ?: return false
        val pichiveHeaders = mapOf(
            "User-Agent" to ua,
            "Accept" to "*/*",
            "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to "$origin/",
            "Origin" to origin,
        )
        if (!verifyStreamUrl(url, "$origin/", pichiveHeaders)) {
            log("emitPichiveDirectMedia: verify FAIL ${redactUrl(url)}")
            return false
        }
        val path = url.substringBefore('?').lowercase()
        val type = when {
            path.endsWith(".mp4") || path.endsWith(".webm") -> ExtractorLinkType.VIDEO
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.M3U8
        }
        callback(newExtractorLink(name, "AsyaWatch (pichive)", url, type) {
            this.referer = "$origin/"
            this.headers = pichiveHeaders
            this.quality = Qualities.Unknown.value
        })
        return true
    }

    // [FIX #1+#5] Medya türüne göre doğrulama + HLS segment derin kontrolü
    private suspend fun verifyStreamUrl(
        url: String,
        referer: String,
        requestHeaders: Map<String, String>,
        deepVerify: Boolean = false,
    ): Boolean = runCatching {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val resp = app.get(url, headers = requestHeaders, referer = referer, allowRedirects = true)

        if (!resp.isSuccessful) {
            log("verify: HTTP ${resp.code} kind=${mediaKind(path)} ${redactUrl(url)}")
            return@runCatching false
        }

        val ct = resp.headers["content-type"].orEmpty().lowercase()

        when {
            path.endsWith(".mp4") || path.endsWith(".webm") -> {
                // [FIX] Content-Type kontrolü (HTML hata sayfasını ele)
                val validCt = ct.isEmpty() ||
                    ct.startsWith("video/") ||
                    ct.contains("octet-stream") ||
                    ct.contains("binary")
                val badCt = ct.startsWith("text/") || ct.contains("html")
                val ok = validCt && !badCt
                log("verify[video]: ok=$ok ct=$ct ${redactUrl(url)}")
                ok
            }
            path.endsWith(".mpd") -> {
                val trimmed = resp.text.trimStart()
                val ok = trimmed.startsWith("<?xml", true) || trimmed.contains("<MPD", true)
                log("verify[dash]: ok=$ok ct=$ct ${redactUrl(url)}")
                ok
            }
            else -> {
                val trimmed = resp.text.trimStart()
                val isM3u8 = trimmed.startsWith("#EXTM3U", true) || ct.contains("mpegurl")
                log("verify[hls]: isM3u8=$isM3u8 ct=$ct ${redactUrl(url)}")
                if (!isM3u8) return@runCatching false
                verifyHlsStructure(trimmed, url, requestHeaders, deepVerify)
            }
        }
    }.getOrDefault(false)

    private fun mediaKind(path: String): String = when {
        path.endsWith(".m3u8") -> "HLS"
        path.endsWith(".mpd") -> "DASH"
        path.endsWith(".mp4") -> "MP4"
        path.endsWith(".webm") -> "WEBM"
        else -> "OTHER"
    }

    // [FIX #5] HLS yapısı + derin doğrulamada ilk segment HTTP kontrolü
    private suspend fun verifyHlsStructure(
        text: String,
        baseUrl: String,
        requestHeaders: Map<String, String>,
        deepVerify: Boolean,
    ): Boolean {
        val lines = text.lines()
        val isMaster = lines.any { it.contains("#EXT-X-STREAM-INF") }

        if (isMaster) {
            val variant = lines.dropWhile { !it.contains("#EXT-X-STREAM-INF") }
                .drop(1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            val variantUrl = absoluteUrl(variant?.trim(), baseUrl)
            log("hls-master variant=${redactUrl(variantUrl)}")
            return true  // master: ExoPlayer variant'ı kendisi çözer
        }

        val firstSeg = lines.dropWhile { !it.startsWith("#EXTINF") }
            .drop(1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
        val segUrl = absoluteUrl(firstSeg?.trim(), baseUrl)
        log("hls-variant first-seg=${redactUrl(segUrl)}")

        if (!deepVerify || segUrl == null) return true

        // [FIX] İlk segment gerçekten HTTP 200 mü?
        val segResp = runCatching {
            app.get(segUrl, headers = requestHeaders, referer = baseUrl, allowRedirects = true)
        }.getOrNull()
        if (segResp == null || !segResp.isSuccessful) {
            log("hls-seg FAIL HTTP ${segResp?.code} ${redactUrl(segUrl)}")
            return false
        }
        log("hls-seg OK HTTP ${segResp.code}")
        return true
    }

    private fun looksLikePlayerUrl(url: String): Boolean {
        val value = url.lowercase()
        return url.isMediaUrl() || listOf("iframe", "player", "pichive", "nm.php", "nl.php",
            "iframe.php", "hotlinger", "playru").any(value::contains)
    }

    private fun extractPageCandidates(raw: String, baseUrl: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val normalized = raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val candidates = linkedSetOf<String>()
        val parsed = runCatching { org.jsoup.Jsoup.parse(normalized, baseUrl) }.getOrNull()
        parsed?.select("iframe, video, source, embed")?.forEach { element ->
            for (attr in listOf("src", "data-src", "data-url", "data-embed", "href")) {
                val abs = absoluteUrl(element.attr(attr), baseUrl) ?: continue
                if (isBarePichiveDomain(abs)) continue
                candidates.add(abs)
            }
        }
        Regex("""(?i)(?:https?:)?//[^"'<>\\\s]+""").findAll(normalized).forEach { match ->
            val rawUrl = match.value.trimEnd('\\', ')', ']', ',', ';', '"')
            val absolute = absoluteUrl(rawUrl, baseUrl) ?: return@forEach
            if (!looksLikePlayerUrl(absolute)) return@forEach
            if (isBarePichiveDomain(absolute)) return@forEach
            candidates.add(absolute)
        }
        return candidates.toList()
    }

    // [FIX #2] Sadece kök dizin filtrelenir. Sorgusuz iframe.php geçer.
    private fun isBarePichiveDomain(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host.orEmpty()
        if (!host.contains("pichive", ignoreCase = true)) return false
        val path = uri.path.orEmpty()
        return path.isBlank() || path == "/"
    }

    private fun extractPageSourceEmbeds(document: org.jsoup.nodes.Document, baseUrl: String): Set<String> {
        val script = document.selectFirst("script#__NEXT_DATA__") ?: return emptySet()
        val raw = script.data().ifBlank { script.html() }.trim()
        if (raw.isBlank()) return emptySet()
        val nextData = runCatching { JSONObject(raw) }.getOrNull() ?: return emptySet()
        val pageProps = nextData.optJSONObject("props")?.optJSONObject("pageProps") ?: return emptySet()
        val secureValue = pageProps.opt("secureData") ?: return emptySet()
        val secureObject = when (secureValue) {
            is JSONObject -> secureValue
            is String -> {
                val value = secureValue.trim().removeSurrounding("\"")
                runCatching { JSONObject(value) }.getOrNull() ?: runCatching {
                    val bytes = android.util.Base64.decode(value, android.util.Base64.DEFAULT)
                    JSONObject(String(bytes, Charsets.UTF_8))
                }.getOrNull() ?: return emptySet()
            }
            else -> return emptySet()
        }
        val found = linkedSetOf<String>()
        fun addFromHtml(rawHtml: String) {
            if (rawHtml.isBlank()) return
            val html = rawHtml.replace("\\\"", "\"").replace("\\/", "/").replace("\\u003d", "=").replace("&amp;", "&")
            val parsed = runCatching { org.jsoup.Jsoup.parse(html, baseUrl) }.getOrNull()
            parsed?.select("iframe[src], iframe[data-src], video[src], source[src], embed[src]")?.forEach { element ->
                val rawUrl = sequenceOf(element.attr("src"), element.attr("data-src")).firstOrNull { it.isNotBlank() }
                val abs = absoluteUrl(rawUrl, baseUrl) ?: return@forEach
                if (!isBarePichiveDomain(abs)) found.add(abs)
            }
            Regex("""(?i)<iframe[^>]+src\s*=\s*["']([^"']+)["']""").findAll(html).forEach {
                val abs = absoluteUrl(it.groupValues[1], baseUrl) ?: return@forEach
                if (!isBarePichiveDomain(abs)) found.add(abs)
            }
            Regex("""(?i)(?:https?:)?//[^"'<>\\\s]+""").findAll(html).map { cleanUrl(it.value) }
                .filter { it.contains("pichive", true) || it.contains("hotlinger", true) || it.contains("playru", true) }
                .forEach {
                    val abs = absoluteUrl(it, baseUrl) ?: return@forEach
                    if (!isBarePichiveDomain(abs)) found.add(abs)
                }
        }
        fun walk(value: Any?) {
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = value.opt(key)
                        if (child is String) {
                            if (key.contains("source_content", true) || key.contains("sourceContent", true) ||
                                child.contains("<iframe", true) || child.contains("pichive", true)) addFromHtml(child)
                        } else walk(child)
                    }
                }
                is JSONArray -> for (i in 0 until value.length()) walk(value.opt(i))
                is String -> addFromHtml(value)
            }
        }
        walk(secureObject)
        return found
    }

    private fun parseNpConfig(html: String): JSONObject? {
        for (key in listOf("window.NP_CONFIG", "NP_CONFIG")) {
            var start = html.indexOf(key)
            while (start >= 0) {
                val assignIdx = html.indexOf('=', start + key.length)
                if (assignIdx < 0) break
                val braceStart = html.indexOf('{', assignIdx)
                if (braceStart < 0) break
                val braceEnd = findMatchingBrace(html, braceStart)
                if (braceEnd < 0) break
                val jsonStr = html.substring(braceStart, braceEnd + 1)
                runCatching { JSONObject(jsonStr) }.getOrNull()?.let {
                    log("parseNpConfig: OK (len=${jsonStr.length})")
                    return it
                }
                start = html.indexOf(key, start + key.length)
            }
        }
        log("parseNpConfig: NOT FOUND")
        return null
    }

    private fun findMatchingBrace(text: String, start: Int): Int {
        if (start >= text.length || text[start] != '{') return -1
        var depth = 0
        var inString = false
        var stringChar = ' '
        var escape = false
        for (i in start until text.length) {
            val c = text[i]
            if (escape) { escape = false; continue }
            if (inString) {
                if (c == '\\') { escape = true; continue }
                if (c == stringChar) inString = false
                continue
            }
            when (c) {
                '"', '\'' -> { inString = true; stringChar = c }
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
        }
        return -1
    }

    private fun appendQueryParameter(url: String, key: String, value: String): String {
        if (Regex("""(?i)[?&]${Regex.escape(key)}=""").containsMatchIn(url)) return url
        val separator = if (url.contains("?")) "&" else "?"
        return "$url$separator$key=$value"
    }

    private fun pichiveBrowserHeaders(iframeUrl: String): Map<String, String> {
        val origin = runCatching { URI(iframeUrl).let { it.scheme + "://" + it.authority } }
            .getOrDefault("https://four.pichive.online")
        return mapOf(
            "User-Agent" to ua,
            "Accept" to "*/*",
            "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to iframeUrl,
            "Origin" to origin,
        )
    }

    private suspend fun extractFourPichive(
        iframeUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val playerHeaders = pichiveBrowserHeaders(iframeUrl)
        val response = runCatching {
            app.get(iframeUrl, headers = playerHeaders, referer = referer, allowRedirects = true)
        }.getOrNull() ?: run { log("extract4p: fetch failed"); return false }

        if (!response.isSuccessful) { log("extract4p: HTTP ${response.code}"); return false }
        val html = response.text
        log("extract4p: html len=${html.length}")

        val config = parseNpConfig(html) ?: run { log("extract4p: NP_CONFIG yok"); return false }
        val gate = config.optJSONObject("gate")
        val proof = if (gate != null) runCatching { pichiveGateNonce(html) }.getOrNull() else null

        log("extract4p: gate_present=${gate != null} proof_computed=${proof != null}")

        val origin = runCatching { URI(iframeUrl).let { it.scheme + "://" + it.authority } }
            .getOrDefault("https://four.pichive.online")
        val cookies = response.headers.values("Set-Cookie").mapNotNull { cookie ->
            cookie.substringBefore(';').trim().takeIf { it.contains('=') && it.substringBefore('=').isNotBlank() }
        }.distinct().joinToString("; ")

        val mediaHeaders = playerHeaders + mapOf(
            "Referer" to iframeUrl,
            "Origin" to origin,
            "Accept" to "*/*",
        ) + if (cookies.isBlank()) emptyMap() else mapOf("Cookie" to cookies)

        val subtitles = config.optJSONArray("subtitles")
        if (subtitles != null) {
            val seen = hashSetOf<String>()
            for (i in 0 until subtitles.length()) {
                val sub = subtitles.optJSONObject(i) ?: continue
                val rawUrl = sub.optString("url").takeIf { it.isNotBlank() } ?: continue
                val absolute = absoluteUrl(rawUrl, iframeUrl) ?: continue
                val finalUrl = if (proof != null) appendQueryParameter(absolute, "p", proof) else absolute
                if (!seen.add(finalUrl)) continue
                val subtitle = SubtitleFile(lang = sub.optString("label").ifBlank { "Altyazı" }, url = finalUrl)
                subtitle.headers = mediaHeaders + ("Accept" to "text/vtt, text/plain, */*")
                subtitleCallback(subtitle)
            }
        }

        val sources = config.optJSONArray("sources") ?: run { log("extract4p: sources yok"); return false }
        var emitted = false

        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            val rawMaster = sequenceOf("master", "url", "file", "src")
                .mapNotNull { key -> source.optString(key).takeIf { it.isNotBlank() && !it.equals("null", true) } }
                .firstOrNull() ?: run {
                    log("extract4p: source[$i] master/url/file/src yok")
                    continue
                }

            val masterUrl = absoluteUrl(rawMaster, iframeUrl) ?: run {
                log("extract4p: source[$i] absoluteUrl fail")
                continue
            }
            val parsed = runCatching { URI(masterUrl) }.getOrNull() ?: run {
                log("extract4p: source[$i] URI parse fail")
                continue
            }
            val masterHost = parsed.host.orEmpty()
            val masterPath = parsed.path.orEmpty()

            val validHost = masterHost.contains("pichive", ignoreCase = true)
            val validPath = masterPath.equals("/nm.php", true) || masterPath.equals("/nl.php", true) ||
                masterPath.endsWith(".m3u8", true) || masterPath.endsWith(".mp4", true) || masterPath.endsWith(".mpd", true)
            if (!validHost || !validPath) {
                log("extract4p: source[$i] skip host=$masterHost path=$masterPath")
                continue
            }

            val label = sequenceOf("title", "name", "kind")
                .mapNotNull { key -> source.optString(key).takeIf { it.isNotBlank() && !it.equals("null", true) } }
                .firstOrNull() ?: "Orijinal"

            val urlsToTry = buildPichiveCandidateUrls(masterUrl, masterPath, masterHost, proof)
            log("extract4p: source[$i] label='$label' urls=${urlsToTry.map { redactUrl(it) }}")

            var anyEmittedForSource = false
            for (finalMaster in urlsToTry) {
                log("extract4p: verify try ${redactUrl(finalMaster)}")
                // [FIX #5] deepVerify=true → segment gerçekten HTTP 200 mü?
                if (!verifyStreamUrl(finalMaster, iframeUrl, mediaHeaders, deepVerify = true)) {
                    log("extract4p: verify FAILED ${redactUrl(finalMaster)}")
                    continue
                }
                log("extract4p: verify OK ${redactUrl(finalMaster)}")

                val finalPath = finalMaster.substringBefore('?').lowercase()
                val type = when {
                    finalPath.endsWith(".mp4") -> ExtractorLinkType.VIDEO
                    finalPath.endsWith(".mpd") -> ExtractorLinkType.DASH
                    else -> ExtractorLinkType.M3U8
                }
                callback(newExtractorLink(source = name, name = "$name $label", url = finalMaster, type = type) {
                    this.referer = iframeUrl
                    this.headers = mediaHeaders
                    this.quality = Qualities.Unknown.value
                })
                emitted = true
                anyEmittedForSource = true
            }

            if (!anyEmittedForSource) {
                log("extract4p: WARN source[$i] label='$label' hiçbir URL preflight'ı geçemedi")
            }
        }
        log("extract4p: emitted=$emitted")
        return emitted
    }

    // [FIX] Cache key artık tüm gate JSON hash'i
    private fun pichiveGateNonce(html: String): String? {
        val gateJsonMatch = Regex(""""gate"\s*:\s*(\{[\s\S]*?\})""", RegexOption.DOT_MATCHES_ALL).find(html)
        val gateJson = gateJsonMatch?.groupValues?.get(1) ?: html.take(300)
        val cacheKey = MessageDigest.getInstance("SHA-256")
            .digest(gateJson.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)

        gateCache[cacheKey]?.let {
            log("gateNonce: cache hit key=$cacheKey")
            return it
        }

        val n = Regex(""""n"\s*:\s*"([^"]+)"""").find(gateJson)?.groupValues?.get(1) ?: return null
        val result = computeGateNonce(html, n)
        if (result != null) gateCache[cacheKey] = result
        return result
    }

    private fun computeGateNonce(html: String, n: String): String? {
        val gateBody = Regex(""""gate"\s*:\s*(\{[\s\S]*?\})""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: html
        val bits = Regex(""""b"\s*:\s*(\d+)"""").find(gateBody)?.groupValues?.get(1)?.toIntOrNull() ?: 12

        val digest = MessageDigest.getInstance("SHA-256")

        fun wordAtBE(bytes: ByteArray, index: Int): Long {
            val offset = index.coerceIn(0, 7) * 4
            return ((bytes[offset].toLong() and 0xff) shl 24) or
                ((bytes[offset + 1].toLong() and 0xff) shl 16) or
                ((bytes[offset + 2].toLong() and 0xff) shl 8) or
                (bytes[offset + 3].toLong() and 0xff)
        }
        fun wordAtLE(bytes: ByteArray, index: Int): Long {
            val offset = index.coerceIn(0, 7) * 4
            return ((bytes[offset + 3].toLong() and 0xff) shl 24) or
                ((bytes[offset + 2].toLong() and 0xff) shl 16) or
                ((bytes[offset + 1].toLong() and 0xff) shl 8) or
                (bytes[offset].toLong() and 0xff)
        }

        val function = Regex(
            """(?:window\.)?NP_GATE\s*=\s*(?:function\s*\(\s*(\w+)\s*,\s*(\w+)\s*\)\s*\{([\s\S]*?)\}|\(\s*(\w+)\s*,\s*(\w+)\s*\)\s*=>\s*\{([\s\S]*?)\})\s*;?""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html) ?: run {
            log("gateNonce: NP_GATE fn yok, brute force (cap 1M)")
            val shift = 32 - bits
            for (i in 0 until 1_000_000) {
                val bytes = digest.digest("$n:$i".toByteArray(Charsets.UTF_8))
                if (wordAtBE(bytes, 0) ushr shift == 0L) {
                    log("gateNonce: brute found at i=$i")
                    return i.toString()
                }
            }
            return null
        }

        val firstArg = function.groupValues[1].ifBlank { function.groupValues[4] }
        val body = function.groupValues[3].ifBlank { function.groupValues[6] }

        val saltMatch = Regex("""(?:var|let|const)\s+(\w+)\s*=\s*String\.fromCharCode\s*\(([\d,\s]+)\)""").find(body)
        val saltVarName = saltMatch?.groupValues?.get(1) ?: ""
        val salt = saltMatch?.groupValues?.get(2)?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull()?.toChar() }?.joinToString("") ?: ""

        val nonceMatch = Regex("""(?:var|let|const)\s+(\w+)\s*=\s*\w+\.toString\s*\(\s*(\w*)\s*\)""").find(body)
            ?: Regex("""(?:var|let|const)\s+(\w+)\s*=\s*String\(\w+\)""").find(body)
            ?: run { log("gateNonce: nonceVar yok"); return null }
        val nonceVar = nonceMatch.groupValues[1]
        val radix = nonceMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: 36

        val hashCallMatch = Regex("""\w+\s*\(([^)]+)\)\s*\[(\d+)\]""").find(body)
            ?: run { log("gateNonce: hash call yok"); return null }
        val rawHashCall = hashCallMatch.groupValues[1].trim()
        val wordIndex = hashCallMatch.groupValues[2].toIntOrNull() ?: 0

        val hashCall = rawHashCall.split('(').last().ifBlank { rawHashCall }
        log("gateNonce: wordIndex=$wordIndex partsLen=${hashCall.count { it == '+' } + 1}")

        val shiftExpr = Regex("""\[\d+\]\s*(>>>|>>)\s*(\(\s*\d+\s*-\s*\w+\s*\)|\d+)""").find(body)
        val defaultShift = 32 - bits
        val shiftsToTry = linkedSetOf<Int>()

        if (shiftExpr != null) {
            val shiftRaw = shiftExpr.groupValues[2]
            val shiftVal = if (shiftRaw.contains("-")) {
                val literal = Regex("""(\d+)\s*-\s*\w+""")
                    .find(shiftRaw)?.groupValues?.get(1)?.toIntOrNull() ?: 32
                (literal - bits).coerceIn(0, 31)
            } else {
                shiftRaw.toIntOrNull()?.coerceIn(0, 31) ?: defaultShift
            }
            shiftsToTry.add(shiftVal)
        }
        shiftsToTry.add(defaultShift)
        log("gateNonce: shifts=$shiftsToTry radix=$radix salt_len=${salt.length}")

        val callParts = hashCall.split('+').map { it.trim() }

        for (shift in shiftsToTry) {
            for (useLE in listOf(false, true)) {
                for (i in 0 until 500_000) {
                    val nonce = java.lang.Long.toString(i.toLong(), radix)
                    val message = buildString {
                        for (part in callParts) {
                            when {
                                part == firstArg -> append(n)
                                part == nonceVar -> append(nonce)
                                saltVarName.isNotEmpty() && part == saltVarName -> append(salt)
                                else -> append(part.trim('\'', '"'))
                            }
                        }
                    }
                    val bytes = digest.digest(message.toByteArray(Charsets.UTF_8))
                    val word = if (useLE) wordAtLE(bytes, wordIndex) else wordAtBE(bytes, wordIndex)
                    if ((word ushr shift) == 0L) {
                        // [FIX] nonce değeri loglanmıyor — sadece uzunluğu
                        log("gateNonce: FOUND nonce_len=${nonce.length} shift=$shift LE=$useLE i=$i")
                        return nonce
                    }
                }
                log("gateNonce: exhausted shift=$shift LE=$useLE")
            }
        }
        log("gateNonce: ALL EXHAUSTED")
        return null
    }

    private fun pichiveSign(html: String, url: String): String {
        if (!(url.contains("/nm.php") || url.contains("/nsub.php"))) return url
        if (Regex("""[?&]p=""").containsMatchIn(url)) return url
        val nonce = pichiveGateNonce(html) ?: return url
        return appendQueryParameter(url, "p", nonce)
    }

    private fun String.isMediaUrl(): Boolean {
        val path = lowercase().substringBefore('#').substringBefore('?')
        return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".mp4") || path.endsWith(".webm")
    }

    private fun cleanUrl(raw: String): String {
        val value = raw.trim().replace("\\/", "/").trim('"', '\'', ' ', ')', ']', '}', ',')
        return if (value.startsWith("//")) "https:" + value else value
    }

    private fun absoluteUrl(raw: String?, base: String = mainUrl): String? {
        val value = raw?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("null", ignoreCase = true) && !it.equals("undefined", ignoreCase = true)
        } ?: return null
        return runCatching { URI(base).resolve(value).toString() }.getOrNull()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }
}
