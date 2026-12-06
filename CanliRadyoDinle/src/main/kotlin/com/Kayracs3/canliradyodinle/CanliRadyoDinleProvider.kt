package com.Kayracs3.canliradyodinle

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class CanliRadyoDinleProvider : MainAPI() {
    override var mainUrl = "https://www.canliradyodinle.fm"
    override var name = "Canlı Radyo Dinle"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Live)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    // Cookies issued by streaming CDNs (for example ListenerInfo) must follow
    // the session playlist request made later by ExoPlayer.
    private val radioSessionCookies =
        java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun headers(referer: String = "$mainUrl/") = mapOf(
        "User-Agent" to userAgent,
        "Referer" to referer,
        "Accept" to "text/html,application/xhtml+xml,application/json,*/*;q=0.8",
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private fun streamHeaders(
        referer: String = "$mainUrl/",
        captured: Map<String, String> = emptyMap(),
        streamUrl: String? = null
    ): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        merged.putAll(headers(referer))
        merged.putAll(captured)

        val actualReferer = merged.entries
            .firstOrNull { it.key.equals("Referer", true) }
            ?.value?.takeIf { it.isNotBlank() } ?: "$mainUrl/"
        val actualOrigin = merged.entries
            .firstOrNull { it.key.equals("Origin", true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: runCatching {
                URI(actualReferer).let { "${it.scheme}://${it.authority}" }
            }.getOrDefault(mainUrl)

        val host = streamUrl?.let {
            runCatching { URI(it).host.orEmpty().lowercase() }.getOrDefault("")
        }.orEmpty()
        val cookieParts = linkedSetOf<String>()
        merged.entries.filter { it.key.equals("Cookie", true) }.forEach { entry ->
            entry.value.split(';').map { it.trim() }
                .filter { it.isNotBlank() }.forEach(cookieParts::add)
        }
        radioSessionCookies[host]?.split(';')?.map { it.trim() }
            ?.filter { it.isNotBlank() }?.forEach(cookieParts::add)

        merged.entries.removeAll {
            it.key.equals("Origin", true) ||
                it.key.equals("Referer", true) ||
                it.key.equals("Cookie", true)
        }
        merged["Origin"] = actualOrigin
        merged["Referer"] = actualReferer
        merged["Accept"] = merged.entries
            .firstOrNull { it.key.equals("Accept", true) }?.value ?: "*/*"
        if (cookieParts.isNotEmpty()) merged["Cookie"] = cookieParts.joinToString("; ")
        return merged
    }

    override val mainPage = mainPageOf(
        mainUrl to "Öne Çıkan Radyolar",
        "$mainUrl/radyolar/turkce-pop-radyolari" to "Türkçe Pop",
        "$mainUrl/radyolar/turkce-slow-radyolari" to "Türkçe Slow",
        "$mainUrl/radyolar/arabesk-radyolari" to "Arabesk",
        "$mainUrl/radyolar/turk-halk-muzigi-radyolari" to "Türk Halk Müziği",
        "$mainUrl/radyolar/turk-sanat-muzigi-radyolari" to "Türk Sanat Müziği",
        "$mainUrl/radyolar/islami-radyolar" to "İslami",
        "$mainUrl/radyolar/haber-spor-radyolari" to "Haber & Spor",
        "$mainUrl/radyolar/rap-rock-radyolari" to "Rap & Rock",
        "$mainUrl/radyolar/yabanci-muzik-radyolari" to "Yabancı",
        "$mainUrl/radyolar/web-radyolari" to "Sanal / Web",
        "$mainUrl/radyolar/klasik-muzik-radyolari" to "Klasik",
        "$mainUrl/radyolar/medya/fenomen-radyolari" to "Fenomen",
        "$mainUrl/radyolar/medya/karnaval-radyolari" to "Karnaval",
        "$mainUrl/radyolar/medya/number-one-radyolari" to "Number One",
        "$mainUrl/radyolar/medya/pal-media-radyolari" to "Pal Grup",
        "$mainUrl/radyolar/medya/power-radyolari" to "Power App",
        "$mainUrl/radyolar/medya/radyo-7" to "Radyo 7",
        "$mainUrl/radyolar/medya/radyo-home-radyolari" to "Radyo Home",
        "$mainUrl/etiket/show-viva" to "Show & Viva",
        "$mainUrl/etiket/nostaljik-muzik-radyolari" to "Nostalji",
        "$mainUrl/etiket/karadeniz-muzik-radyolari" to "Karadeniz",
        "$mainUrl/etiket/ankara-oyun-havalari" to "Ankara Havaları",
        "$mainUrl/radyolar/kampus-radyolari" to "Kampüs",
        "$mainUrl/etiket/k-pop" to "K-Pop",
        "$mainUrl/etiket/akustik" to "Akustik",
        "$mainUrl/etiket/caz-muzik-radyolari" to "Caz",
        "$mainUrl/etiket/kktc" to "KKTC"
    )

    private val pageCache = HashMap<String, MutableMap<Int, String>>()

    private fun absoluteUrl(raw: String?, base: String): String? {
        val value = raw.orEmpty().trim()
            .replace("\\/", "/")
            .replace("&amp;", "&")
        if (value.isBlank() || value.startsWith("javascript:", true) ||
            value.startsWith("data:", true) || value == "#"
        ) return null

        return runCatching {
            val uri = URI(base).resolve(value)
            if ((uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()) {
                uri.toString()
            } else null
        }.getOrNull()
    }

    private fun cleanTitle(raw: String): String {
        return raw.replace(Regex("""\s+"""), " ")
            .replace(Regex("""(?i)\s*(?:canlı\s+)?radyo\s+dinle\s*$"""), "")
            .replace(Regex("""(?i)\s+dinle\s*$"""), "")
            .trim()
    }

    private fun Element.imageCandidate(base: String): String? {
        val image = if (tagName().equals("img", true)) this else selectFirst("img")
        val raw = sequenceOf(
            image?.attr("data-src"),
            image?.attr("data-lazy-src"),
            image?.attr("data-original"),
            image?.attr("data-image"),
            image?.attr("src"),
            image?.attr("srcset")?.substringBefore(",")?.substringBefore(" ")
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
        return absoluteUrl(raw, base)
            ?.takeIf { url ->
                val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
                !path.endsWith(".svg") &&
                    !Regex("""(?i)(placeholder|no-image|blank|transparent|pixel|avatar|favicon)""")
                        .containsMatchIn(path)
            }
    }

    private fun stationItems(document: Document, base: String): List<LiveSearchResponse> {
        val results = LinkedHashMap<String, LiveSearchResponse>()

        document.select("a[href]").forEach { link ->
            val url = absoluteUrl(link.attr("href"), base) ?: return@forEach
            val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrDefault("")
            if (!path.endsWith(".html") || !path.contains("dinle")) return@forEach

            val image = link.imageCandidate(base)
                ?: link.parent()?.imageCandidate(base)
            val rawTitle = sequenceOf(
                link.attr("title"),
                link.selectFirst("h1, h2, h3, h4")?.text(),
                link.selectFirst("img")?.attr("alt"),
                link.text()
            ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
            val title = cleanTitle(rawTitle).ifBlank {
                path.substringAfterLast("/")
                    .removeSuffix(".html")
                    .removeSuffix("-dinle")
                    .replace('-', ' ')
                    .replaceFirstChar { it.uppercase() }
            }
            if (title.length < 2 || title.equals("dinle", true)) return@forEach

            results.putIfAbsent(
                url.substringBefore("#"),
                newLiveSearchResponse(title, url, TvType.Live) {
                    posterUrl = image
                }
            )
        }

        return results.values.toList()
    }

    private fun nextPageUrl(document: Document, currentUrl: String): String? {
        val explicit = document.select(
            "a[rel=next], a.next, .pagination a.next, .nav-links a.next, a.page-numbers.next"
        ).firstOrNull()
        val fallback = explicit ?: document.select("a[href]").firstOrNull { link ->
            val label = (link.text() + " " + link.attr("aria-label") + " " +
                link.className()).lowercase()
            label.contains("sonraki") || label.contains("next") ||
                label.trim() == "›" || label.trim() == "»"
        }
        val target = fallback?.let { absoluteUrl(it.attr("href"), currentUrl) } ?: return null
        return target.takeIf { it != currentUrl && it.startsWith(mainUrl, true) }
    }

    private suspend fun documentAt(url: String, referer: String = "$mainUrl/"): Document? {
        return runCatching {
            app.get(url, headers = headers(referer), timeout = 20).document
        }.getOrNull()
    }

    private suspend fun pageUrlFor(base: String, page: Int): String {
        if (page <= 1) return base
        var current = base
        for (number in 2..page) {
            val cached = pageCache[base]?.get(number)
            if (cached != null) {
                current = cached
                continue
            }
            val document = documentAt(current) ?: return ""
            val next = nextPageUrl(document, current) ?: return ""
            pageCache.getOrPut(base) { HashMap() }[number] = next
            current = next
        }
        return current
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.ifBlank { mainUrl }
        val requestedUrl = pageUrlFor(base, page)
        if (requestedUrl.isBlank()) {
            return newHomePageResponse(
                listOf(HomePageList(request.name, emptyList(), false)),
                false
            )
        }

        val document = documentAt(requestedUrl)
            ?: return newHomePageResponse(
                listOf(HomePageList(request.name, emptyList(), false)),
                false
            )

        val stations = stationItems(document, requestedUrl)
        val next = nextPageUrl(document, requestedUrl)
        if (next != null) {
            pageCache.getOrPut(base) { HashMap() }[page + 1] = next
        }

        return newHomePageResponse(
            listOf(HomePageList(request.name, stations, false)),
            next != null
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val searchUrls = listOf(
            "$mainUrl/?s=$encoded",
            "$mainUrl/?search=$encoded",
            "$mainUrl/?q=$encoded",
            "$mainUrl/ara/$encoded/"
        )

        for (url in searchUrls) {
            val document = documentAt(url) ?: continue
            val matches = stationItems(document, url)
                .filter { it.name.contains(q, ignoreCase = true) }
            if (matches.isNotEmpty()) return matches
        }

        val home = documentAt(mainUrl) ?: return emptyList()
        return stationItems(home, mainUrl)
            .filter { it.name.contains(q, ignoreCase = true) }
    }

    override suspend fun load(url: String): LoadResponse {
        val absolute = absoluteUrl(url, mainUrl)
            ?: throw ErrorLoadingException("Radyo adresi geçersiz.")
        if (isPlayerStreamUrl(absolute)) {
            val hostTitle = runCatching { URI(absolute).host.orEmpty() }
                .getOrDefault("Canlı Radyo")
                .removePrefix("www.")
            val directTitle = "Canlı Radyo • $hostTitle"
            return newLiveStreamLoadResponse(directTitle, absolute, absolute)
        }

        val document = documentAt(absolute) ?: throw ErrorLoadingException("Radyo sayfası açılamadı.")
        val title = sequenceOf(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ).firstOrNull { !it.isNullOrBlank() }
            ?.let { cleanTitle(it) }
            ?.ifBlank { "Canlı Radyo" }
            ?: "Canlı Radyo"

        val poster = sequenceOf(
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
            document.selectFirst("h1")?.parent()?.imageCandidate(url),
            document.selectFirst("main img")?.imageCandidate(url),
            document.selectFirst("article img")?.imageCandidate(url)
        ).firstNotNullOfOrNull { absoluteUrl(it, url) }

        return newLiveStreamLoadResponse(title, url, url) {
            posterUrl = poster
        }
    }

    private val directAudioRegex = Regex(
        """(?i)(?:https?:)?//[^\s"'<>\\]+?\.(?:m3u8|mp3|aacp?|ogg|oga|opus|pls|m3u|asx|wma|wav)(?:\?[^\s"'<>\\]*)?"""
    )

    private val playerValueRegex = Regex(
        """(?is)["']?(?:file|stream|streamurl|stream_url|audio|audiosrc|audio_url|radio_url|playlist|listen_url)["']?\s*[:=]\s*["']([^"'\s]+)["']"""
    )

    private val genericHttpUrlRegex = Regex("""(?i)(?:https?:)?//[^\s"'<>\\]+""")

    private fun normalizePlayerText(raw: String): String = raw
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("\\u003a", ":")
        .replace("\\u002f", "/")
        .replace("\\x3a", ":")
        .replace("\\x2f", "/")
        .replace("&amp;", "&")
        .replace("&#x2F;", "/")
        .replace("&quot;", "\"")

    private val radioMediaExtensions = listOf(
        "m3u8", "mp3", "aac", "aacp", "ogg", "oga", "opus",
        "pls", "m3u", "asx", "wma", "wav"
    )

    private fun mediaExtension(raw: String): String {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return ""
        val pathExtension = uri.path.orEmpty()
            .substringAfterLast('.', "")
            .lowercase()
        if (pathExtension in radioMediaExtensions) return pathExtension

        return uri.rawQuery.orEmpty()
            .split('&')
            .asSequence()
            .map { it.trim().trimStart('?', '/', ';') }
            .map { it.substringBefore('#').substringBefore('?') }
            .map { it.substringAfterLast('.', "").lowercase() }
            .firstOrNull { it in radioMediaExtensions }
            .orEmpty()
    }

    private fun isAudioUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) return false
        val path = uri.path.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty().lowercase()
        val audioExtensions = listOf(
            ".m3u8", ".mp3", ".aac", ".aacp", ".ogg", ".oga",
            ".opus", ".pls", ".m3u", ".asx", ".wma", ".wav"
        )
        val audioExtension = audioExtensions.any { path.endsWith(it) }

        // Icecast/Shoutcast mounts are often expressed in the query portion,
        // e.g. https://host.example/radio?/;stream.mp3. URI.path is only
        // "/radio" in that case, so inspect query segments for a media suffix.
        val queryAudioExtension = query.split('&').any { segment ->
            val candidate = segment.trim().trimStart('?', '/', ';')
            audioExtensions.any { candidate.endsWith(it) }
        }

        val streamPath = Regex("""/(?:stream|listen|radio|audio)(?:/|$|[;?])""")
            .containsMatchIn(path) || path.endsWith("/;") || path == "/;"
        val streamQuery = listOf(
            "mount=", "stream=", "listen=", "type=audio", "format=audio",
            "output=mp3", "format=mp3", "audio=", "station="
        ).any { query.contains(it) }
        return audioExtension || queryAudioExtension || streamPath || streamQuery
    }

    private fun isBlockedAdUrl(uri: URI): Boolean {
        val host = uri.host.orEmpty().lowercase()
        val path = uri.path.orEmpty().lowercase()
        return host == "doubleclick.net" || host.endsWith(".doubleclick.net") ||
            host == "googleadservices.com" || host.endsWith(".googleadservices.com") ||
            host == "googlesyndication.com" || host.endsWith(".googlesyndication.com") ||
            host == "adtrafficquality.google" || host.endsWith(".adtrafficquality.google") ||
            path.startsWith("/pagead/") || path.contains("/ads/")
    }

    private fun isPlayerStreamUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) return false
        if (isBlockedAdUrl(uri)) return false
        if (isAudioUrl(raw)) return true
        val host = uri.host.lowercase()
        val path = uri.path.orEmpty().lowercase()
        val query = uri.rawQuery.orEmpty().lowercase()

        val extension = path.substringAfterLast('.', "")
        if (extension in setOf(
                "html", "htm", "php", "asp", "aspx", "js", "mjs", "css", "json",
                "png", "jpg", "jpeg", "webp", "svg", "gif", "ico", "woff", "woff2",
                "ttf", "map", "xml", "txt"
            )
        ) return false

        val siteHost = runCatching { URI(mainUrl).host.orEmpty().lowercase() }.getOrDefault("")
        val isSiteHost = host == siteHost || (siteHost.isNotBlank() && host.endsWith(".$siteHost"))
        // Structured-data URLs such as schema.org/RadioStation and station
        // homepages are metadata/pages, never playable audio endpoints.
        if (host == "schema.org" || host.endsWith(".schema.org")) return false
        if (isSiteHost) return false

        // Accept extensionless Icecast/Shoutcast endpoints only when the URL
        // itself has a stream-shaped path/query or uses a dedicated stream port.
        // A hostname containing "radio" alone is not sufficient: e.g. / on
        // babaradyo.com is a website, not an audio stream.
        val pathHint = Regex(
            """(?i)(?:^|/)(?:stream|listen|radio|audio|live|media)(?:/|$|;|\\.)"""
        ).containsMatchIn(path)
        // Match only audio-specific query values. Generic "format=" or
        // "type=" also occur on ad/document URLs (for example format=0x0).
        val queryHint = listOf(
            "mount=", "stream=", "listen=", "audio=",
            "type=audio", "format=audio", "format=mp3", "format=aac",
            "output=mp3", "output=aac"
        ).any { query.contains(it) }
        val dedicatedPort = uri.port > 0 && uri.port !in setOf(80, 443)

        return pathHint || queryHint || dedicatedPort
    }

    private fun extractAudioCandidates(raw: String, document: Document, base: String): List<String> {
        val normalizedText = normalizePlayerText(raw)
        val found = LinkedHashSet<String>()

        fun addCandidate(value: String, explicitPlayerField: Boolean = false) {
            val trimmed = value.trim().trimEnd(',', ';', ')', ']', '}', '.')
            val absolute = absoluteUrl(trimmed, base) ?: return
            // URLs explicitly assigned to an audio/player field are stronger evidence
            // than arbitrary links found in page markup. This supports extensionless
            // Icecast/Shoutcast mounts on port 80/443 as well.
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return
            val host = uri.host.orEmpty().lowercase()
            val path = uri.path.orEmpty().lowercase()
            if (isBlockedAdUrl(uri)) return
            val siteHost = URI(mainUrl).host.orEmpty().lowercase()
            val isSiteHost = host == siteHost || host.endsWith(".$siteHost")
            val blockedExtension = path.substringAfterLast('.', "").lowercase() in setOf(
                "html", "htm", "php", "asp", "aspx", "js", "mjs", "css", "json",
                "png", "jpg", "jpeg", "webp", "svg", "gif", "ico", "woff", "woff2",
                "ttf", "map", "xml", "txt"
            )
            if (host == "schema.org" || host.endsWith(".schema.org") || blockedExtension) return
            if (explicitPlayerField && !isSiteHost) found.add(absolute)
            else absolute.takeIf(::isPlayerStreamUrl)?.let(found::add)
        }

        directAudioRegex.findAll(normalizedText).forEach { match -> addCandidate(match.value) }
        genericHttpUrlRegex.findAll(normalizedText).forEach { match -> addCandidate(match.value) }
        playerValueRegex.findAll(normalizedText).forEach { match ->
            addCandidate(match.groupValues[1], explicitPlayerField = true)
        }

        document.select(
            "a[href], audio[src], audio source[src], audio[data-src], audio source[data-src], " +
                "source[src], source[data-src], video[src], video source[src], " +
                "[data-file], [data-stream], [data-audio], [data-url], [data-playlist], " +
                "[data-source], [data-stream-url], [data-audio-url], [data-file-url], " +
                "[data-playlist-url], [data-mp3], [data-hls]"
        ).forEach { node ->
            val href = node.attr("href")
            if (href.isNotBlank()) addCandidate(href)

            sequenceOf(
                node.attr("src"),
                node.attr("data-src"),
                node.attr("data-file"),
                node.attr("data-stream"),
                node.attr("data-audio"),
                node.attr("data-url"),
                node.attr("data-playlist"),
                node.attr("data-source"),
                node.attr("data-stream-url"),
                node.attr("data-audio-url"),
                node.attr("data-file-url"),
                node.attr("data-playlist-url"),
                node.attr("data-mp3"),
                node.attr("data-hls")
            ).filter { it.isNotBlank() }.forEach {
                addCandidate(it, explicitPlayerField = true)
            }
        }

        return found.toList()
    }

    /**
     * Resolve HLS variant URIs. Most playlists follow RFC relative resolution,
     * but Nimble sometimes emits origin-root paths without the leading slash:
     *   playlist: https://host.example/powerrbhiphop/abr/playlist.m3u8
     *   variant:  powerrbhiphop/256/chunks.m3u8?nimblesessionid=...
     * In that case resolve against the origin, not the /abr/ directory.
     */
    private fun resolveHlsVariant(rawLine: String, playlistUrl: String): String? {
        val line = rawLine.trim()
        if (line.isBlank()) return null

        val base = runCatching { URI(playlistUrl) }.getOrNull() ?: return null
        val reference = runCatching { URI(line) }.getOrNull() ?: return null

        if (reference.isAbsolute || line.startsWith("//") || reference.rawPath.orEmpty().startsWith("/")) {
            return absoluteUrl(line, playlistUrl)
        }

        val baseFirstSegment = base.path.orEmpty()
            .trim('/')
            .substringBefore('/')
        val variantFirstSegment = reference.path.orEmpty()
            .trim('/')
            .substringBefore('/')

        val looksOriginRootRelative = baseFirstSegment.isNotBlank() &&
            variantFirstSegment.equals(baseFirstSegment, ignoreCase = true)

        if (looksOriginRootRelative) {
            val rooted = "${base.scheme}://${base.rawAuthority}/${line.trimStart('/')}"
            absoluteUrl(rooted, playlistUrl)?.let { return it }
        }

        return absoluteUrl(line, playlistUrl)
    }

    /**
     * Some stations publish a PLS/M3U/ASX playlist instead of the actual audio
     * endpoint. ExoPlayer cannot treat those small playlist files as MP3 audio;
     * resolve their FileN / media lines first and then emit the real stream URL.
     */
    private suspend fun expandAudioPlaylist(
        url: String,
        referer: String,
        requestHeaders: Map<String, String> = emptyMap()
    ): List<String> {
        val extension = mediaExtension(url)
        if (extension !in setOf("pls", "m3u", "asx", "m3u8")) return listOf(url)

        val response = runCatching {
            app.get(url, headers = streamHeaders(referer, requestHeaders, url), timeout = 12)
        }.getOrNull() ?: return if (extension == "m3u8") listOf(url) else emptyList()
        if (response.code !in 200..299) return if (extension == "m3u8") listOf(url) else emptyList()

        val responseCookies = runCatching {
            response.okhttpResponse.headers.values("Set-Cookie")
        }.getOrDefault(emptyList())
            .map { it.substringBefore(';').trim() }
            .filter { it.isNotBlank() && it.contains('=') }
        val responseHost = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        if (responseHost.isNotBlank() && responseCookies.isNotEmpty()) {
            radioSessionCookies[responseHost] = responseCookies.joinToString("; ")
        }

        val body = normalizePlayerText(response.text)

        // AIS and other radio CDNs can answer the public playlist URL with an
        // HLS master manifest whose only variant is the same path plus a
        // listeningSessionID. ExoPlayer must receive that session URL, not a
        // reconstructed URL without the query token.
        if (extension == "m3u8") {
            val variants = LinkedHashSet<String>()
            var waitingForVariant = false
            body.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    waitingForVariant = true
                } else if (waitingForVariant && line.isNotBlank() && !line.startsWith("#")) {
                    resolveHlsVariant(line, url)
                        ?.takeIf(::isPlayerStreamUrl)
                        ?.let(variants::add)
                    waitingForVariant = false
                }
            }
            return if (variants.isNotEmpty()) variants.take(4) else listOf(url)
        }

        val values = LinkedHashSet<String>()

        when (extension) {
            "pls" -> {
                Regex("""(?im)^\s*File\d+\s*=\s*(.+?)\s*$""")
                    .findAll(body).forEach { values.add(it.groupValues[1].trim()) }
            }
            "m3u" -> {
                body.lineSequence().map { it.trim() }
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .forEach(values::add)
            }
            "asx" -> {
                Regex("""(?is)<ref\b[^>]*\bhref\s*=\s*["']([^"']+)["']""")
                    .findAll(body).forEach { values.add(it.groupValues[1].trim()) }
                genericHttpUrlRegex.findAll(body).forEach { values.add(it.value) }
            }
        }

        return values.mapNotNull { value ->
            absoluteUrl(value, url)?.takeIf(::isPlayerStreamUrl)
        }.distinct().take(8)
    }

    private fun normalizeStationName(raw: String): String = raw.lowercase()
        .replace("ı", "i").replace("ş", "s").replace("ğ", "g")
        .replace("ü", "u").replace("ö", "o").replace("ç", "c")
        .replace(Regex("""[^a-z0-9]+"""), "")

    /**
     * Official stream endpoints supplied for these station pages. These are
     * host-level mappings, not page-specific guesses; other stations continue
     * through embedded-player extraction and Radio Browser discovery.
     */
    private fun knownStationStreams(stationTitle: String): List<String> {
        val station = normalizeStationName(cleanTitle(stationTitle))
        return when {
            station.contains("powerrbhiphop") -> listOf(
                "https://listen.powerapp.com.tr/powerrbhiphop/abr/playlist.m3u8"
            )
            station.contains("powerturk") -> listOf(
                "https://live.powerapp.com.tr/powerturk/abr/playlist.m3u8"
            )
            station.contains("kralpop") -> listOf(
                "https://dygedge.radyotvonline.net/kralpop/playlist.m3u8"
            )
            station.contains("kralfm") || station == "kral" -> listOf(
                "https://dygedge2.radyotvonline.net/kralfm/playlist.m3u8"
            )
            station.contains("alemfm") || station == "alem" -> listOf(
                "https://alemfm.radyotvonline.net/alemfmaac?/;stream.mp3"
            )
            station.contains("babaradyo") || station == "baba" -> listOf(
                "https://officialbabaradyo.radyotvonline.net/babaofficial?/;stream.mp3"
            )
            station.contains("slowturk") -> listOf(
                "https://stream.radyotvonline.net/hls/play/slowturk.m3u8"
            )
            station == "radyod" || station.contains("radyod104") -> listOf(
                "https://moondigitaledge2.radyotvonline.net/radyod/playlist.m3u8"
            )
            station.contains("radyoturku") || station == "turku" -> listOf(
                "https://yayin.radyomadyo.com:8008/stream"
            )
            station.contains("fenomenturk") -> listOf(
                "https://live.radyofenomen.com/fenomenturk/abr/fenomenturk/256/chunks.m3u8"
            )
            station.contains("kuradyo") -> listOf(
                "https://yayin.turkhosted.com/4591/stream"
            )
            station.contains("esasradyo") -> listOf(
                "https://yayin.turkhosted.com:6034/stream/;stream.mp3"
            )
            station.contains("radyogun") -> listOf(
                "https://stream.turkiyeradyolari.com:9390/stream"
            )
            station.contains("radyoekin") -> listOf(
                "https://yayin.turkhosted.com/6006/stream"
            )
            station.contains("radyoarmoni") -> listOf(
                "https://radyo.yayindakiler.com:4084/stream"
            )
            station.contains("radyosahil") -> listOf(
                "https://radyo1.radyo-dinle.tc/8056/stream"
            )
            station.contains("radyosampiyon") -> listOf(
                "https://radyo.yayin.com.tr:4106/stream"
            )
            else -> emptyList()
        }
    }

    /**
     * Fallback for pages which hide the stream until their player is started.
     * Radio Browser exposes checked public station stream endpoints; only close
     * station-name matches with a healthy check result are accepted.
     */
    private suspend fun radioBrowserCandidates(stationTitle: String): List<String> {
        val title = cleanTitle(stationTitle).ifBlank { stationTitle }.trim()
        val wanted = normalizeStationName(title)
        if (wanted.length < 4) return emptyList()

        val queryNames = linkedSetOf(title)
        val withoutGeneric = title
            .replace(Regex("""(?i)\b(radyo|radio|fm|dinle|canlı|live)\b"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (withoutGeneric.length >= 3) queryNames.add(withoutGeneric)

        val mirrors = listOf(
            "https://de1.api.radio-browser.info",
            "https://de2.api.radio-browser.info",
            "https://nl1.api.radio-browser.info",
            "https://nl2.api.radio-browser.info"
        )

        for (mirror in mirrors) {
            val matches = LinkedHashSet<String>()
            for (queryName in queryNames) {
                val encoded = URLEncoder.encode(queryName, "UTF-8")
                val body = runCatching {
                    app.get(
                        "$mirror/json/stations/search?name=$encoded&countrycode=TR&limit=30&order=clickcount&reverse=true&hidebroken=true",
                        headers = mapOf(
                            "User-Agent" to "NeonCS-CanliRadyoDinle/10",
                            "Accept" to "application/json"
                        ),
                        timeout = 10
                    ).text
                }.getOrNull() ?: continue

                val rows = runCatching { org.json.JSONArray(body) }.getOrNull() ?: continue
                for (index in 0 until rows.length()) {
                    val station = rows.optJSONObject(index) ?: continue
                    if (station.optInt("lastcheckok", 0) != 1) continue
                    val remoteName = station.optString("name").orEmpty()
                    val normalizedRemote = normalizeStationName(remoteName)
                    val isCloseMatch = normalizedRemote == wanted ||
                        (wanted.length >= 5 && normalizedRemote.contains(wanted)) ||
                        (normalizedRemote.length >= 5 && wanted.contains(normalizedRemote))
                    if (!isCloseMatch) continue

                    val stream = station.optString("url_resolved")
                        .ifBlank { station.optString("url") }
                        .trim()
                    if (stream.isBlank()) continue

                    val codec = station.optString("codec").uppercase()
                    val verifiedAudioCodec = listOf("MP3", "AAC", "AAC+", "OGG", "OPUS", "HLS")
                        .any { codec.contains(it) }
                    if (isPlayerStreamUrl(stream) || verifiedAudioCodec) {
                        val parsed = runCatching { URI(stream) }.getOrNull() ?: continue
                        if (isBlockedAdUrl(parsed)) continue
                        matches.add(stream)
                    }
                }
            }
            if (matches.isNotEmpty()) return matches.take(4)
        }
        return emptyList()
    }

    private val radioPlayerActivationScript = """
        (function () {
          if (window.__neonRadioActivationScheduled) return;
          window.__neonRadioActivationScheduled = true;

          function buttons() {
            return Array.prototype.slice.call(
              document.querySelectorAll('a,button,[role="button"],[data-play],.jp-play,.mejs-play,.play-button,.player-play,.plyr__control')
            );
          }

          function clickOption(alternate) {
            try {
              var all = buttons();
              var target = all.find(function (el) {
                var visible = (el.innerText || el.textContent || '')
                  .toLowerCase().replace(/\s+/g, ' ').trim();
                var meta = (
                  (el.getAttribute('aria-label') || '') + ' ' +
                  (el.getAttribute('title') || '') + ' ' +
                  (el.className || '') + ' ' +
                  (el.id || '')
                ).toLowerCase();

                if (alternate) {
                  return visible === '2' || visible === 'yayin 2' ||
                    visible === 'yayın 2' || /stream[-_ ]?2|source[-_ ]?2/.test(meta);
                }
                return visible === 'yayın 1' || visible === 'yayin 1' ||
                  /(^|\s)(jp-play|mejs-play|play-button|player-play)(\s|$)/.test(meta) ||
                  /play audio|oynat|çal|dinle/.test(visible + ' ' + meta);
              });

              if (target) {
                var key = alternate ? '__neonRadioAltClicked' : '__neonRadioMainClicked';
                if (!target[key]) {
                  target[key] = true;
                  target.click();
                }
              }

              Array.prototype.slice.call(document.querySelectorAll('audio,video')).forEach(function (media) {
                if (media.paused) {
                  var promise = media.play();
                  if (promise && promise.catch) promise.catch(function () {});
                }
              });
            } catch (_) {}
          }

          [500, 1200, 2200].forEach(function (delay) {
            window.setTimeout(function () { clickOption(false); }, delay);
          });
          [5200, 6800].forEach(function (delay) {
            window.setTimeout(function () { clickOption(true); }, delay);
          });
          if (document.documentElement && window.MutationObserver) {
            var observer = new MutationObserver(function () { clickOption(false); });
            observer.observe(document.documentElement, { childList: true, subtree: true });
            window.setTimeout(function () { observer.disconnect(); }, 10000);
          }
          window.addEventListener('load', function () { clickOption(false); }, { once: true });
        })();
    """.trimIndent()

    private fun capturedHeaders(request: okhttp3.Request): Map<String, String> {
        val result = linkedMapOf<String, String>()
        request.headers.names().forEach { key ->
            request.header(key)?.takeIf { it.isNotBlank() }?.let { result[key] = it }
        }
        return result
    }

    private suspend fun emitRadioLink(
        url: String,
        referer: String,
        requestHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val isHls = mediaExtension(url) == "m3u8"
        val type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

        callback(
            newExtractorLink(
                source = name,
                name = if (isHls) "Canlı Yayın (HLS)" else "Canlı Yayın • $host",
                url = url,
                type = type
            ) {
                val streamRequestHeaders = streamHeaders(referer, requestHeaders, url)
                val capturedReferer = streamRequestHeaders.entries
                    .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                    ?.value ?: "$mainUrl/"
                this.referer = capturedReferer
                this.quality = Qualities.Unknown.value
                this.headers = streamRequestHeaders
            }
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = absoluteUrl(data, mainUrl) ?: return false
        if (isPlayerStreamUrl(pageUrl)) {
            val directStreams = expandAudioPlaylist(pageUrl, "$mainUrl/", streamHeaders("$mainUrl/"))
            if (directStreams.isEmpty()) return false
            directStreams.forEach { streamUrl ->
                emitRadioLink(streamUrl, pageUrl, headers(pageUrl), callback)
            }
            return true
        }

        val response = runCatching {
            app.get(pageUrl, headers = headers("$mainUrl/"), timeout = 20)
        }.getOrNull() ?: return false
        val document = response.document
        val directCandidates = LinkedHashSet<String>()
        directCandidates.addAll(extractAudioCandidates(response.text, document, pageUrl))
        val stationTitle = sequenceOf(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ).firstOrNull { !it.isNullOrBlank() }
            ?.let(::cleanTitle)
            .orEmpty()

        // Use the verified station endpoints first where available.
        directCandidates.addAll(knownStationStreams(stationTitle))

        // Pages may intentionally keep the source behind a click-to-play control.
        // Discover other stations by their exact page title before opening WebView.
        if (directCandidates.isEmpty()) {
            directCandidates.addAll(radioBrowserCandidates(stationTitle))
        }

        // Player settings are sometimes stored in a separate JavaScript file.
        val pageHost = runCatching { URI(pageUrl).host.orEmpty().lowercase() }.getOrDefault("")
        val scripts = document.select("script[src]")
            .mapNotNull { absoluteUrl(it.attr("src"), pageUrl) }
            .filter { scriptUrl ->
                val host = runCatching { URI(scriptUrl).host.orEmpty().lowercase() }.getOrDefault("")
                host == pageHost || Regex("""(?i)(player|radio|audio|stream|listen|media)""")
                    .containsMatchIn(scriptUrl)
            }
            .distinct()
            .take(10)

        for (scriptUrl in scripts) {
            val scriptText = runCatching {
                app.get(scriptUrl, headers = headers(pageUrl), timeout = 10).text
            }.getOrNull().orEmpty()
            directCandidates.addAll(extractAudioCandidates(scriptText, Document.createShell(scriptUrl), scriptUrl))
        }

        // Inspect a few embedded players for a direct station stream configuration.
        val frames = document.select("iframe[src], iframe[data-src]")
            .mapNotNull { node ->
                absoluteUrl(node.attr("src").ifBlank { node.attr("data-src") }, pageUrl)
            }
            .filter { it != pageUrl }
            .distinct()
            .take(4)

        for (frameUrl in frames) {
            val frameResponse = runCatching {
                app.get(frameUrl, headers = headers(pageUrl), timeout = 12)
            }.getOrNull() ?: continue
            directCandidates.addAll(extractAudioCandidates(frameResponse.text, frameResponse.document, frameUrl))
        }

        var emitted = 0
        val emittedUrls = LinkedHashSet<String>()
        val expandedDirect = LinkedHashSet<String>()
        for (candidate in directCandidates.take(12)) {
            expandedDirect.addAll(expandAudioPlaylist(candidate, "$mainUrl/", streamHeaders("$mainUrl/")))
        }
        expandedDirect.take(6).forEach { streamUrl ->
            if (emittedUrls.add(streamUrl)) {
                emitRadioLink(streamUrl, pageUrl, headers(pageUrl), callback)
                emitted++
            }
        }
        if (emittedUrls.size >= 2) return true

        // Run the station player and inspect both stream tabs. Do not stop at the
        // first media request: many station pages provide a second working source.
        val audioRequestPattern = Regex(
            """(?i)(?:\.(?:m3u8|mp3|aacp?|ogg|oga|opus|pls|m3u|asx|wma|wav)(?:[?#&]|$)|/(?:stream|listen|radio|audio|live|media|broadcast|shoutcast|icecast)(?:/|$|[?;]))"""
        )
        val resolver = WebViewResolver(
            // Never stop on the first media request. Collect alternate sources below.
            interceptUrl = Regex("""(?!)"""),
            additionalUrls = listOf(
                audioRequestPattern,
                Regex("""(?i)^https?://[^/]+:\d{2,5}/"""),
                Regex("""(?i)[?&](?:mount|stream|listen|audio|format|type|sid|station|output)=""")
            ),
            userAgent = userAgent,
            useOkhttp = false,
            script = radioPlayerActivationScript,
            timeout = 18_000L
        )

        val captured = runCatching {
            resolver.resolveUsingWebView(
                url = pageUrl,
                referer = "$mainUrl/",
                headers = headers("$mainUrl/"),
                requestCallBack = { request ->
                    val requestUrl = request.url.toString()
                    if (isPlayerStreamUrl(requestUrl)) {
                        synchronized(emittedUrls) { emittedUrls.add(requestUrl) }
                    }
                    synchronized(emittedUrls) { emittedUrls.size >= 2 }
                }
            )
        }.getOrNull()

        val requests = buildList {
            captured?.first?.let { add(it) }
            captured?.second?.let { addAll(it) }
        }.distinctBy { it.url.toString() }

        val capturedStreams = requests.mapNotNull { request ->
            val streamUrl = request.url.toString()
            if (isPlayerStreamUrl(streamUrl)) streamUrl to capturedHeaders(request) else null
        }.distinctBy { it.first }.take(8)

        for ((streamUrl, requestHeaders) in capturedStreams) {
            val expanded = expandAudioPlaylist(streamUrl, pageUrl, requestHeaders)
            expanded.forEach { finalUrl ->
                if (emittedUrls.add(finalUrl)) {
                    emitRadioLink(finalUrl, pageUrl, requestHeaders, callback)
                    emitted++
                }
            }
        }

        return emittedUrls.isNotEmpty()
    }
}
