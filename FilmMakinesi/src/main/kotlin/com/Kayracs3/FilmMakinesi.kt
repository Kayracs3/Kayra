package com.Kayracs3

import android.util.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder


class FilmMakinesi : MainAPI() {
    override var mainUrl = "https://filmmakinesi.co"
    override var name = "FilmMakinesi"
    override var lang = "tr"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie)

    private val requestHeaders = mapOf(
        "Accept-Language" to "tr-TR,tr;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private val posterHeaders = mapOf("Referer" to "$mainUrl/")

    override val mainPage: List<MainPageData>
        get() = ROW_BASES.map { (title, path) ->
            MainPageData(title, "$mainUrl$path")
        }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val base = ROW_BASES[request.name] ?: request.data.removePrefix(mainUrl).trimEnd('/')

        // Ana sayfa /page/N/ yolunda aynı kartları döndürüyor; tekrarları göstermeyelim.
        if (page > 1 && base.isBlank()) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val url = if (page <= 1) {
            if (base.isBlank()) "$mainUrl/" else "$mainUrl$base/"
        } else {
            "$mainUrl$base/page/$page/"
        }

        val document = runCatching {
            app.get(url, headers = requestHeaders).document
        }.getOrNull() ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)

        val items = parseCards(document)
        return newHomePageResponse(
            request.name,
            items,
            hasNext = base.isNotBlank() && items.isNotEmpty(),
        )
    }

    private fun parseCards(document: Document): List<SearchResponse> =
        document.select(CARD_SELECTOR)
            .mapNotNull { it.toMovieSearchResult() }
            .distinctBy { it.url }

    private fun Element.toMovieSearchResult(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        val title = selectFirst("strong.poster-title")?.text()?.trim()
            .orEmpty()
            .ifBlank { attr("title").trim() }
            .ifBlank { selectFirst("img")?.attr("alt")?.trim().orEmpty() }

        if (title.isBlank()) return null

        val poster = selectFirst("img.wp-post-image")?.posterSrcLazy()
            ?: selectFirst("img")?.posterSrcLazy()

        return newMovieSearchResponse(title, href, TvType.Movie) {
            posterUrl = fixUrlNull(poster)
            posterHeaders = this@FilmMakinesi.posterHeaders
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()

        val document = runCatching {
            app.get(
                "$mainUrl/",
                headers = requestHeaders,
                params = mapOf("s" to q),
            ).document
        }.getOrNull() ?: return emptyList()

        return parseCards(document)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()

        val encoded = URLEncoder.encode(q, "UTF-8")
        val ajaxUrl = "$mainUrl/?knl_ajax_search=1&s=$encoded"
        val document = runCatching {
            app.get(ajaxUrl, headers = requestHeaders).document
        }.getOrNull() ?: return search(q)

        val ajaxResults = document.select("a.search-result[href]")
            .mapNotNull { anchor ->
                val href = fixUrlNull(anchor.attr("href")) ?: return@mapNotNull null
                val title = anchor.selectFirst("span.title")?.text()?.trim()
                    .orEmpty()
                    .ifBlank { return@mapNotNull null }
                val poster = anchor.selectFirst("img")?.posterSrcLazy()

                newMovieSearchResponse(title, href, TvType.Movie) {
                    posterUrl = fixUrlNull(poster)
                    posterHeaders = this@FilmMakinesi.posterHeaders
                }
            }
            .distinctBy { it.url }

        return ajaxResults.ifEmpty { search(q) }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = runCatching {
            app.get(fixUrl(url), headers = requestHeaders).document
        }.getOrElse {
            throw ErrorLoadingException("$name: içerik sayfası yüklenemedi.")
        }

        val title = cleanTitle(
            document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        ).ifBlank {
            cleanTitle(document.selectFirst("h1")?.text().orEmpty())
        }
        if (title.isBlank()) throw ErrorLoadingException("$name: içerik başlığı bulunamadı.")

        val year = document.selectFirst(".post-info-year-country a[href*=/yil/]")
            ?.text()?.trim()?.toIntOrNull()
            ?: YEAR_REGEX.find(document.selectFirst("h1")?.text().orEmpty())
                ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val poster = document.selectFirst(".post-info-poster img")?.posterSrcLazy()
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        val plot = document.selectFirst(".post-info-content")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val duration = MINUTES_REGEX.find(
            document.selectFirst(".post-info-duration")?.text().orEmpty()
        )?.groupValues?.getOrNull(1)?.toIntOrNull()

        val tags = document.select(".post-info-cats a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val scoreText = document.selectFirst(".post-info-imdb-rating span")?.text()?.trim()
        val score = scoreText?.takeIf { it.isNotBlank() }?.let { Score.from10(it) }

        return newMovieLoadResponse(title, fixUrl(url), TvType.Movie, fixUrl(url)) {
            posterUrl = fixUrlNull(poster)
            posterHeaders = this@FilmMakinesi.posterHeaders
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
            this.score = score
        }
    }

    /**
     * Standart CloudStream extractor akışı.
     * Özel imzalı oynatıcı API'si / challenge-cookie işlemleri bu dosyaya taşınmadı.
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = data.substringBefore('|').let(::fixUrl)
        val document = runCatching {
            app.get(pageUrl, headers = requestHeaders).document
        }.getOrElse {
            throw ErrorLoadingException("$name: oynatıcı sayfası yüklenemedi.")
        }

        val embeds = LinkedHashSet<String>()
        document.select(".player-container iframe[src]").forEach { frame ->
            val src = frame.attr("src").trim()
            if (src.isNotBlank()) embeds.add(fixUrl(src))
        }

        document.select("a.alternative-link[href]")
            .map { fixUrl(it.attr("href")) }
            .filter { it.trimEnd('/') != pageUrl.trimEnd('/') }
            .take(MAX_ALTERNATE_PAGES)
            .forEach { alternativeUrl ->
                val alternativeDocument = runCatching {
                    app.get(alternativeUrl, headers = requestHeaders).document
                }.getOrNull() ?: return@forEach

                alternativeDocument.select(".player-container iframe[src]").forEach { frame ->
                    val src = frame.attr("src").trim()
                    if (src.isNotBlank()) embeds.add(fixUrl(src))
                }
            }

        var found = false
        embeds.forEach { embed ->
            if (isLooseJwPlayerHost(embed)) {
                Log.d("FILMMAKINESI", "Özel HLS ayrıştırması deneniyor: ${playerHost(embed)}")
                val directFound = runCatching {
                    extractInlineM3u8FromPlayer(embed, pageUrl, subtitleCallback, callback)
                }.onFailure {
                    Log.w("FILMMAKINESI", "Özel HLS ayrıştırma hatası: ${it.message}")
                }.getOrDefault(false)

                if (directFound) {
                    found = true
                } else {
                    Log.w("FILMMAKINESI", "Player sayfasında doğrudan HLS bulunamadı: ${playerHost(embed)}")
                }

                // Bu hostlar tek tırnaklı JS nesnesi döndürebiliyor.
                // Yerleşik JWPlayerHelper aynı içeriği hatalı JSON kabul ediyor.
                // Hatalı extractor'a tekrar göndermiyoruz.
                return@forEach
            }

            runCatching {
                loadExtractor(embed, pageUrl, subtitleCallback) { link ->
                    found = true
                    callback(link)
                }
            }.onFailure {
                Log.w("FILMMAKINESI", "Extractor hatası (${playerHost(embed)}): ${it.message}")
            }
        }
        return found
    }

    /**
     * Vidmoly/Vmbox player yanıtındaki HLS URL'lerini JSON olarak parse etmeden bulur.
     * Desteklenen örnekler:
     *   { "file": 'https://host/path/master.m3u8?...' }
     *   { file: "https://host/path/master.m3u8" }
     * Ayrıca script içine doğrudan gömülü .m3u8 URL'lerini yakalar.
     */
    private suspend fun extractInlineM3u8FromPlayer(
        embedUrl: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val response = runCatching {
            app.get(
                embedUrl,
                headers = requestHeaders + mapOf("Referer" to pageUrl),
                referer = pageUrl,
            )
        }.getOrElse {
            Log.w("FILMMAKINESI", "Player isteği başarısız (${playerHost(embedUrl)}): ${it.message}")
            return false
        }

        Log.d("FILMMAKINESI", "Player HTTP ${response.code}: ${playerHost(embedUrl)}")

        val html = response.text
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u003A", ":", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)

        extractPlayerSubtitles(html, embedUrl, subtitleCallback)

        val candidates = LinkedHashSet<String>()
        FILE_M3U8_REGEX.findAll(html).forEach { match ->
            match.groupValues.getOrNull(1)?.let(candidates::add)
        }
        DIRECT_M3U8_REGEX.findAll(html).forEach { match ->
            candidates.add(match.value)
        }

        val urls = candidates.map { raw ->
            raw.trim().trimEnd(')', ']', '}', ';', ',', '"', '.')
        }.filter { url ->
            url.startsWith("https://", ignoreCase = true) ||
                url.startsWith("http://", ignoreCase = true)
        }.distinct()

        if (urls.isEmpty()) return false

        val origin = runCatching {
            val uri = java.net.URI(embedUrl)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(embedUrl.substringBefore("/", ""))

        urls.forEachIndexed { index, mediaUrl ->
            Log.d("FILMMAKINESI", "Player HLS bulundu #${index + 1}: ${playerHost(embedUrl)}")
            callback(
                newExtractorLink(
                    source = name,
                    name = "${playerHost(embedUrl)} HLS ${index + 1}",
                    url = mediaUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = embedUrl
                    this.quality = detectQuality(mediaUrl)
                    this.headers = requestHeaders + mapOf(
                        "Referer" to embedUrl,
                        "Origin" to origin,
                    )
                }
            )
        }
        return true
    }


    /**
     * Vidmoly/Vmbox sayfasındaki HTML track, JWPlayer tracks ve doğrudan altyazı
     * URL'lerini toplar. Özel HLS ayrıştırmasında loadExtractor kullanılmadığı
     * için bu altyazıların ayrıca subtitleCallback'e aktarılması gerekir.
     */
    private suspend fun extractPlayerSubtitles(
        html: String,
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val emitted = linkedSetOf<String>()

        suspend fun emit(rawUrl: String, rawLabel: String? = null) {
            val cleaned = rawUrl
                .replace("\\/", "/")
                .replace("\\u002F", "/", ignoreCase = true)
                .replace("&amp;", "&", ignoreCase = true)
                .trim()
                .trimEnd(';', ',', ')', ']', '}')

            if (!SUBTITLE_EXTENSION_REGEX.containsMatchIn(cleaned)) return

            val absolute = runCatching {
                val uri = java.net.URI(cleaned)
                if (uri.isAbsolute) uri.toString()
                else java.net.URI(playerUrl).resolve(uri).toString()
            }.getOrNull() ?: return

            if (!absolute.startsWith("http://", true) &&
                !absolute.startsWith("https://", true)
            ) return
            if (!emitted.add(absolute.lowercase())) return

            val label = rawLabel?.trim()?.takeIf { it.isNotBlank() } ?: when {
                Regex("(?i)(^|[/_.-])(tr|tur|turkish)([/_.?-]|$)").containsMatchIn(absolute) -> "Türkçe"
                Regex("(?i)(^|[/_.-])(en|eng|english)([/_.?-]|$)").containsMatchIn(absolute) -> "English"
                else -> "Altyazı"
            }

            runCatching {
                subtitleCallback(
                    newSubtitleFile(label, absolute) {
                        headers = requestHeaders + mapOf("Referer" to playerUrl)
                    }
                )
                Log.d("FILMMAKINESI", "Altyazı bulundu: $label (${playerHost(playerUrl)})")
            }.onFailure {
                Log.w("FILMMAKINESI", "Altyazı eklenemedi: ${it.message}")
            }
        }

        val normalizedHtml = html
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u003A", ":", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)

        // HTML5 video track elemanları.
        val document = Jsoup.parse(normalizedHtml, playerUrl)
        for (track in document.select("track")) {
            val kind = track.attr("kind")
            if (kind.equals("chapters", true) || kind.equals("thumbnails", true)) continue

            val source = sequenceOf(
                track.attr("src"),
                track.attr("data-src"),
                track.attr("data-url"),
            ).firstOrNull { it.isNotBlank() } ?: continue

            val label = sequenceOf(
                track.attr("label"),
                track.attr("srclang"),
                track.attr("language"),
            ).firstOrNull { it.isNotBlank() }

            emit(source, label)
        }

        // JWPlayer: tracks: [{file: "...vtt", label: "Türkçe", kind: "captions"}]
        val trackArrays = Regex(
            """(?is)["']?(?:tracks|subtitles?|captions?)["']?\s*:\s*\[([^\]]*)\]"""
        )
        val objects = Regex("""\{([^{}]*)\}""")
        val fileField = Regex(
            """(?is)["']?(?:file|src|url)["']?\s*:\s*["']([^"']+)["']"""
        )
        val labelField = Regex(
            """(?is)["']?(?:label|srclang|language)["']?\s*:\s*["']([^"']+)["']"""
        )
        val kindField = Regex(
            """(?is)["']?kind["']?\s*:\s*["']([^"']+)["']"""
        )

        for (array in trackArrays.findAll(normalizedHtml)) {
            for (item in objects.findAll(array.groupValues[1])) {
                val block = item.groupValues[1]
                val kind = kindField.find(block)?.groupValues?.get(1).orEmpty()
                if (kind.equals("chapters", true) || kind.equals("thumbnails", true)) continue

                val source = fileField.find(block)?.groupValues?.get(1) ?: continue
                val label = labelField.find(block)?.groupValues?.get(1)
                emit(source, label)
            }
        }

        // Player config'inde track dizisi dışında tanımlanan subtitle URL'leri.
        val subtitleFields = Regex(
            """(?is)["']?(?:subtitle|subtitleUrl|subtitle_url|caption|captionUrl)["']?\s*[:=]\s*["']([^"']+)["']"""
        )
        for (match in subtitleFields.findAll(normalizedHtml)) {
            emit(match.groupValues[1])
        }

        // JS içine doğrudan gömülmüş VTT/SRT/ASS adresleri (mutlak veya göreli).
        val directUrls = Regex(
            """(?i)(?:(?:https?:)?//|/)[^"'<>\s]+?\.(?:vtt|srt|ass|ssa|ttml|dfxp|webvtt)(?:\?[^"'<>\s]*)?"""
        )
        for (match in directUrls.findAll(normalizedHtml)) {
            emit(match.value)
        }
    }

    private fun isLooseJwPlayerHost(url: String): Boolean {
        val host = playerHost(url).lowercase()
        return host.contains("vidmoly") ||
            host.endsWith("vmbox.space") ||
            host.endsWith("vmpx.online")
    }

    private fun playerHost(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty()
    }.getOrDefault("unknown-player")

    private fun detectQuality(url: String): Int {
        val lower = url.lowercase()
        return when {
            "2160" in lower || "4k" in lower -> Qualities.P2160.value
            "1440" in lower -> Qualities.P1440.value
            "1080" in lower -> Qualities.P1080.value
            "720" in lower -> Qualities.P720.value
            "480" in lower -> Qualities.P480.value
            "360" in lower -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun cleanTitle(raw: String): String = raw.trim()
        .replace(FILMI_SUFFIX, "")
        .replace(WATCH_SUFFIX, "")
        .replace(YEAR_SUFFIX, "")
        .trim()

    companion object {
        private const val CARD_SELECTOR = ".posters-4-col a.poster"
        private const val MAX_ALTERNATE_PAGES = 3
        private val SUBTITLE_EXTENSION_REGEX = Regex("""(?i)\.(?:vtt|srt|ass|ssa|ttml|dfxp|webvtt)(?:[?#].*)?$""")

        private val FILE_M3U8_REGEX = Regex(
            """(?is)(?:["']file["']|\bfile)\s*:\s*["'](https?://[^"'\s<>]+?\.m3u8[^"'\s<>]*)["']"""
        )
        private val DIRECT_M3U8_REGEX = Regex(
            """(?i)https?://[^"'\s<>\\]+?\.m3u8(?:\?[^"'\s<>\\]*)?"""
        )

        private val ROW_BASES = linkedMapOf(
            "Yeni Filmler" to "",
            "Popüler Filmler" to "/populer-filmler",
            "2026 Filmleri" to "/yil/2026",
            "Aksiyon Filmleri" to "/aksiyon-filmleri-hd-izle",
            "Aile Filmleri" to "/aile-filmleri-hd-izle",
            "Animasyon Filmleri" to "/animasyon-filmleri-hd-izle",
            "Bilim Kurgu Filmleri" to "/bilim-kurgu-filmleri-hd-izle",
            "Fantastik Filmleri" to "/fantastik-filmleri-hd-izle",
            "Gerilim Filmleri" to "/gerilim-filmleri-hd-izle",
            "Gizem Filmleri" to "/gizem-filmleri-hd-izle",
            "Komedi Filmleri" to "/komedi-fimleri-hd-izle",
            "Korku Filmleri" to "/korku-filmleri-hd-izle",
            "Romantik Filmleri" to "/romantik-filmleri-hd-izle",
            "Yerli Filmler" to "/yerli-filmleri-hd-izle",
        )

        private val FILMI_SUFFIX = Regex("""\s+Filmi\b.*$""", RegexOption.IGNORE_CASE)
        private val WATCH_SUFFIX = Regex("""\s+izle\b.*$""", RegexOption.IGNORE_CASE)
        private val YEAR_SUFFIX = Regex("""\s*\(\d{4}\)\s*$""")
        private val YEAR_REGEX = Regex("""\((\d{4})\)""")
        private val MINUTES_REGEX = Regex("""(\d+)\s*dakika""", RegexOption.IGNORE_CASE)
    }
}

private val PLACEHOLDER_POSTER = Regex(
    """^(data:|about:|javascript:)|/(pixel|blank|lazy|placeholder|empty|spacer|transparent|altyazi|dublaj|tr-flag|en-flag)\.(png|gif|jpg|jpeg|svg|webp)""",
    RegexOption.IGNORE_CASE,
)

private val POSTER_BACKGROUND = Regex(
    """url\(['\"]?([^'\")\s]+)['\"]?\)""",
    RegexOption.IGNORE_CASE,
)

private fun Element.posterSrcLazy(): String? {
    val directAttributes = listOf(
        "data-src",
        "data-original",
        "data-lazy-src",
        "data-wpfc-original-src",
        "data-lazy",
        "data-bg",
        "data-background",
        "data-image",
        "data-poster",
        "src",
    )

    for (attribute in directAttributes) {
        val value = attr(attribute).trim()
        if (value.isNotEmpty() && !PLACEHOLDER_POSTER.containsMatchIn(value)) {
            return value
        }
    }

    for (attribute in listOf("data-srcset", "srcset")) {
        val value = attr(attribute)
            .substringBefore(',')
            .trim()
            .substringBefore(' ')
            .trim()
        if (value.isNotEmpty() && !PLACEHOLDER_POSTER.containsMatchIn(value)) {
            return value
        }
    }

    val style = attr("style").trim()
    if (style.isNotEmpty()) {
        val background = POSTER_BACKGROUND.find(style)?.groupValues?.getOrNull(1)?.trim()
        if (!background.isNullOrEmpty() && !PLACEHOLDER_POSTER.containsMatchIn(background)) {
            return background
        }
    }

    return null
}
