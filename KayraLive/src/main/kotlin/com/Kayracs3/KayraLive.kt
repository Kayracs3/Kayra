package com.Kayracs3

import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/**
 * KayraLive is a general M3U/M3U8 playlist provider.
 * It only reads a playlist URL explicitly configured by the user.
 * Use only streams you are authorized to access.
 */
class KayraLive(private val context: Context) : MainAPI() {
    override var mainUrl = "https://github.com/Kayracs3/Kayra"
    override var name = "KayraLive"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    private val preferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private data class Channel(
        val name: String,
        val streamUrl: String,
        val group: String,
        val logo: String?
    )

    private data class XtreamCredentials(
        val sourceUri: URI,
        val username: String,
        val password: String
    )

    @Volatile private var cachedChannels: List<Channel> = emptyList()
    @Volatile private var cacheTimestamp = 0L

    companion object {
        private const val PREFS_NAME = "kayra_live_playlist"
        private const val PLAYLIST_KEY = "playlist_url"
        // Varsayılan listeler birleştirilir; her satır ayrı bir M3U kaynağıdır.
        private val DEFAULT_PLAYLIST_URLS = listOf(
            "https://iptv-org.github.io/iptv/languages/tur.m3u",
            "https://raw.githubusercontent.com/sunarproje/support/refs/heads/main/belesplus.m3u"
        )
        private const val MAX_PLAYLIST_SOURCES = 10
        // Kullanıcının verdiği 21 M3U kaydı. Aynı URL farklı adla gelirse ikisi de korunur.
        private val DEFAULT_DIRECT_CHANNELS = listOf(
            Channel("Sinema Tv", "https://65.108.239.207/sinema1001/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/0/0/Vod/HLS/22c5fe05-d70b-4c68-98fb-03bae4870e81.png"),
            Channel("Sinema Tv 2", "https://65.108.239.207/sinema2/index.m3u8", "7/24 Dizi/Film", "https://itv224226.tmp.tivibu.com.tr:6430/images/poster/20250801839032.png"),
            Channel("Sinema Aksiyon", "https://65.108.239.207/sinemaaksiyon/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/500/500/channels/logos/bd434731-0e47-4a37-997e-49f71340fcc6.png"),
            Channel("Sinema Aksiyon 2", "https://65.108.239.207/sinemaaksiyon2/index.m3u8", "7/24 Dizi/Film", "https://img.dsmartgo.com.tr/content/M/RG/22895/Thumbnail.png"),
            Channel("Sinema Yerli", "https://65.108.239.207/sinemayerli/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/500/500/channels/logos/ae3d90a0-37ee-4e48-a6bc-1375e5f1329a.png"),
            Channel("Sinema Aile", "https://65.108.239.207/sinemaaile/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/500/500/channels/logos/c8283b71-81f8-4fc6-8e48-6bb8f7f49ad7.png"),
            Channel("Sinema 1001", "https://65.108.239.207/sinema1001/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/500/500/channels/logos/8d9fbebd-cade-492d-9cb4-6522cb558794.png"),
            Channel("Sinema 1002", "https://65.108.239.207/sinema1002/index.m3u8", "7/24 Dizi/Film", "https://itv224226.tmp.tivibu.com.tr:6430/images/poster/20250801838773.png"),
            Channel("Sinema Komedi", "https://65.108.239.207/sinemakomedi/index.m3u8", "7/24 Dizi/Film", "https://feo.kablowebtv.com/resize/168A635D265A4328C2883FB4CD8FF/500/500/channels/logos/4145ea10-96ad-400d-8870-f22a075f4add.png"),
            Channel("Bein Movies Action HD", "https://65.108.239.207/bsaction1/index.m3u8", "7/24 Dizi/Film", "https://mediacms01.digiturkplay.com/channel_logo/Bein_Movies_Action_HD_yeni.png"),
            Channel("Bein Movies Stars HD", "https://65.108.239.207/bsstars/index.m3u8?token=WbvG4CpE9S4KI8vmXLtsQw&tms=1771162595", "7/24 Dizi/Film", "https://mediacms01.digiturkplay.com/channel_logo/Bein_Movies_Stars_HD_yeni.png"),
            Channel("Bein Movies Family HD", "https://65.108.239.207/bsfamily/index.m3u8", "7/24 Dizi/Film", "https://mediacms01.digiturkplay.com/channel_logo/Bein_Movies_Family_HD_yeni.png"),
            Channel("Bein Movies Premiere HD", "https://65.108.239.207/bspremier1/index.m3u8", "7/24 Dizi/Film", "https://mediacms01.digiturkplay.com/channel_logo/Bein_Movies_Premiere_HD_yeni.png"),
            Channel("Bein Movies Turk HD", "https://65.108.239.207/bsturk/index.m3u8", "7/24 Dizi/Film", "https://mediacms01.digiturkplay.com/channel_logo/Bein_Movies_Turk_HD_yeni.png"),
            Channel("Bein Series 1 HD", "https://65.108.239.207/bsseries1/index.m3u8", "7/24 Dizi/Film", "https://w1.pngwing.com/pngs/910/513/png-transparent-network-bein-series-logo-bein-channels-network-bein-media-group-bein-sports-1-lyngsat-organization.png"),
            Channel("Bein Series 2 HD", "https://65.108.239.207/bsseries2/index.m3u8", "7/24 Dizi/Film", "https://w1.pngwing.com/pngs/910/513/png-transparent-network-bein-series-logo-bein-channels-network-bein-media-group-bein-sports-1-lyngsat-organization.png"),
            Channel("Bein Series 3 HD", "https://65.108.239.207/bsseries3/index.m3u8", "7/24 Dizi/Film", "https://w1.pngwing.com/pngs/910/513/png-transparent-network-bein-series-logo-bein-channels-network-bein-media-group-bein-sports-1-lyngsat-organization.png"),
            Channel("Bein Series 4 HD", "https://65.108.239.207/bsseries4/index.m3u8", "7/24 Dizi/Film", "https://w1.pngwing.com/pngs/910/513/png-transparent-network-bein-series-logo-bein-channels-network-bein-media-group-bein-sports-1-lyngsat-organization.png"),
            Channel("BS BOX OFFİCE 1", "https://65.108.239.207/box1/index.m3u8", "7/24 Dizi/Film", "https://www.digiturkburada.com.tr/kanal3/kanal-buyuk/bein-box-office-1-hd-buyuk.png"),
            Channel("BS BOX OFFİCE 2", "https://65.108.239.207/box2/index.m3u8", "7/24 Dizi/Film", "https://www.digiturkburada.com.tr/kanal3/kanal-buyuk/bein-box-office-2-hd-buyuk.png"),
            Channel("BS BOX OFFİCE 3", "https://65.108.239.207/box3/index.m3u8", "7/24 Dizi/Film", "https://www.digiturkburada.com.tr/kanal3/kanal-buyuk/bein-box-office-3-hd-buyuk.png")
        )
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_PLAYLIST_CHARS = 5 * 1024 * 1024
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"

        // Conservative metadata filter. Adult-labelled entries are never shown.
        private val RESTRICTED_LABEL = Regex(
            """(?i)(18\s*\+|xxx|adult|adults|yetişkin|erotik|porn(?:o)?|porno|erotic|sex|playboy|hustler|brazzers|penthouse)"""
        )

        private val ATTRIBUTE = Regex(
            """([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')"""
        )

        private fun attribute(line: String, key: String): String? =
            ATTRIBUTE.findAll(line).firstOrNull {
                it.groupValues[1].equals(key, ignoreCase = true)
            }?.let { it.groupValues[2].ifBlank { it.groupValues[3] } }

        private fun queryParameters(uri: URI): Map<String, String> =
            uri.rawQuery.orEmpty()
                .split('&')
                .mapNotNull { part ->
                    if (part.isBlank()) return@mapNotNull null
                    val key = URLDecoder.decode(part.substringBefore('='), "UTF-8")
                    val value = URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
                    key.takeIf { it.isNotBlank() }?.let { it to value }
                }
                .toMap()

        private fun encodeQueryValue(value: String): String =
            URLEncoder.encode(value, "UTF-8")

        private fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /**
         * Extract login data from a standard Xtream get.php URL.
         * Credentials remain in device preferences and are never written to logs or source files.
         */
        private fun extractXtreamCredentials(raw: String): XtreamCredentials? =
            runCatching {
                val value = raw.trim().replace("\\&", "&")
                val uri = URI(value)
                if (!uri.path.orEmpty().substringAfterLast('/').equals("get.php", true)) {
                    return@runCatching null
                }
                if (uri.rawUserInfo.isNullOrBlank().not() || uri.rawFragment.isNullOrBlank().not()) {
                    return@runCatching null
                }
                val params = queryParameters(uri)
                val username = params.entries.firstOrNull { it.key.equals("username", true) }?.value
                val password = params.entries.firstOrNull { it.key.equals("password", true) }?.value
                if (username.isNullOrBlank() || password.isNullOrBlank()) return@runCatching null
                XtreamCredentials(uri, username, password)
            }.getOrNull()

        private fun xtreamApiUrl(credentials: XtreamCredentials, action: String? = null): String {
            val uri = credentials.sourceUri
            val directory = uri.path.orEmpty().substringBeforeLast("/", "").trimEnd('/')
            val apiPath = if (directory.isBlank()) "/player_api.php" else "$directory/player_api.php"
            val query = buildString {
                append("username=").append(encodeQueryValue(credentials.username))
                append("&password=").append(encodeQueryValue(credentials.password))
                if (!action.isNullOrBlank()) {
                    append("&action=").append(encodeQueryValue(action))
                }
            }
            return "${uri.scheme}://${uri.rawAuthority}$apiPath?$query"
        }

        private fun xtreamServerBase(credentials: XtreamCredentials): String {
            val uri = credentials.sourceUri
            val directory = uri.path.orEmpty().substringBeforeLast("/", "").trimEnd('/')
            return "${uri.scheme}://${uri.rawAuthority}$directory"
        }

        private fun jsonText(json: JSONObject, key: String): String? {
            if (!json.has(key) || json.isNull(key)) return null
            return json.optString(key).trim().takeIf { it.isNotBlank() && it != "null" }
        }

        private fun normalizeKstvTransport(raw: String): String {
            val value = raw.trim().replace("\\&", "&")
            return runCatching {
                val uri = URI(value)
                if (uri.host.equals("kstv.us", ignoreCase = true) &&
                    uri.port == 8080 &&
                    uri.scheme.equals("https", ignoreCase = true)
                ) {
                    value.replaceFirst(Regex("^https://", RegexOption.IGNORE_CASE), "http://")
                } else {
                    value
                }
            }.getOrDefault(value)
        }

        private fun safeHttpsUrl(raw: String): String? {
            val value = normalizeKstvTransport(raw)
            if (value.isBlank()) return null
            return runCatching {
                val uri = URI(value)
                value.takeIf {
                    uri.scheme.equals("https", ignoreCase = true) &&
                        !uri.host.isNullOrBlank() &&
                        uri.rawUserInfo.isNullOrBlank()
                }
            }.getOrNull()
        }

        /**
         * Playlist sources may use HTTP only for the exact KSTV Xtream endpoint.
         * All other user-configured playlist URLs must remain HTTPS.
         */
        private fun safePlaylistUrl(raw: String): String? {
            val value = normalizeKstvTransport(raw)
            if (value.isBlank()) return null
            safeHttpsUrl(value)?.let { return it }

            return runCatching {
                val uri = URI(value)
                val query = uri.rawQuery.orEmpty()
                    .split('&')
                    .mapNotNull { part ->
                        val key = part.substringBefore('=')
                        val item = part.substringAfter('=', "")
                        key.takeIf { it.isNotBlank() }?.let { it to item }
                    }
                    .toMap()

                val allowedKstvEndpoint =
                    uri.scheme.equals("http", ignoreCase = true) &&
                        uri.host.equals("kstv.us", ignoreCase = true) &&
                        uri.port == 8080 &&
                        uri.path.equals("/get.php", ignoreCase = true) &&
                        uri.rawUserInfo.isNullOrBlank() &&
                        uri.rawFragment.isNullOrBlank() &&
                        !query["username"].isNullOrBlank() &&
                        !query["password"].isNullOrBlank() &&
                        query["type"].equals("m3u_plus", ignoreCase = true) &&
                        query["output"].equals("ts", ignoreCase = true)

                value.takeIf { allowedKstvEndpoint }
            }.getOrNull()
        }

        /**
         * KSTV may emit Xtream paths as /live/user/pass/id.ts or /user/pass/id.
         * Accept only stream-shaped paths on the exact kstv.us:8080 host.
         */
        private fun safeStreamUrl(raw: String): String? {
            val value = normalizeKstvTransport(raw)
            safeHttpsUrl(value)?.let { return it }
            return runCatching {
                val uri = URI(value)
                val pathSegments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
                val isStreamPath = uri.path.startsWith("/live/", ignoreCase = true) ||
                    (pathSegments.size >= 3 &&
                        !uri.path.equals("/get.php", ignoreCase = true) &&
                        !uri.path.equals("/player_api.php", ignoreCase = true) &&
                        !uri.path.equals("/xmltv.php", ignoreCase = true))
                val isKstvHttp =
                    uri.scheme.equals("http", ignoreCase = true) &&
                        uri.host.equals("kstv.us", ignoreCase = true) &&
                        uri.port == 8080 &&
                        isStreamPath &&
                        uri.rawFragment.isNullOrBlank() &&
                        uri.rawUserInfo.isNullOrBlank()

                val isLegacyHttp =
                    uri.scheme.equals("http", ignoreCase = true) &&
                        uri.host == "65.108.239.207" &&
                        uri.port == -1 &&
                        uri.path.endsWith(".m3u8", ignoreCase = true) &&
                        uri.rawFragment.isNullOrBlank() &&
                        uri.rawUserInfo.isNullOrBlank()

                when {
                    isKstvHttp -> value
                    isLegacyHttp -> value.replaceFirst(
                        Regex("^http://", RegexOption.IGNORE_CASE),
                        "https://"
                    )
                    else -> null
                }
            }.getOrNull()
        }

        private fun safePlaylistLogTarget(raw: String): String {
            return runCatching {
                val uri = URI(raw)
                "${uri.scheme}://${uri.host}:${uri.port}${uri.path}?query=[redacted]"
            }.getOrDefault("playlist-url=[redacted]")
        }

        private fun channelKey(channel: Channel): String =
            "${channel.name.lowercase()}|${channel.streamUrl}"

        private fun responseUrl(channel: Channel): String {
            val raw = listOf(
                channel.name,
                channel.group,
                channel.logo.orEmpty(),
                channel.streamUrl
            ).joinToString("\n")
            val encoded = Base64.encodeToString(
                raw.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            return "kayralive://channel/$encoded"
        }

        private fun channelFromResponseUrl(url: String): Channel? {
            val prefix = "kayralive://channel/"
            if (!url.startsWith(prefix)) return null
            val raw = runCatching {
                String(
                    Base64.decode(
                        url.removePrefix(prefix),
                        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                    ),
                    Charsets.UTF_8
                )
            }.getOrNull() ?: return null
            val fields = raw.split("\n", limit = 4)
            if (fields.size != 4) return null
            val streamUrl = safeStreamUrl(fields[3]) ?: return null
            return Channel(fields[0], streamUrl, fields[1], fields[2].ifBlank { null })
        }

        private fun isRestricted(name: String, group: String, tvgName: String): Boolean {
            val value = "$name $group $tvgName"
            return RESTRICTED_LABEL.containsMatchIn(value)
        }
    }

    val configuredPlaylistUrl: String
        get() = preferences.getString(PLAYLIST_KEY, null)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_PLAYLIST_URLS.joinToString("\n")

    fun savePlaylistUrl(raw: String): Boolean {
        val urls = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .toList()

        if (urls.isEmpty() || urls.size > MAX_PLAYLIST_SOURCES) return false

        val normalized = urls.mapNotNull { safePlaylistUrl(it) }
        if (normalized.size != urls.size) return false

        preferences.edit()
            .putString(PLAYLIST_KEY, normalized.distinct().joinToString("\n"))
            .apply()
        cachedChannels = emptyList()
        cacheTimestamp = 0L
        return true
    }

    fun clearPlaylistUrl() {
        preferences.edit().remove(PLAYLIST_KEY).apply()
        cachedChannels = emptyList()
        cacheTimestamp = 0L
    }

    override val mainPage = mainPageOf("playlist" to "Yetkili Canlı TV Listesi")

    private suspend fun requestXtreamArray(
        credentials: XtreamCredentials,
        action: String
    ): JSONArray {
        val response = app.get(
            xtreamApiUrl(credentials, action),
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json, text/plain, */*"
            ),
            timeout = 20
        )

        println("KayraLive: Xtream action=$action HTTP ${response.code}")
        if (!response.isSuccessful) {
            throw ErrorLoadingException("Xtream $action HTTP ${response.code}")
        }

        val body = response.text
        if (body.length > MAX_PLAYLIST_CHARS) {
            throw ErrorLoadingException("Xtream $action yanıtı çok büyük")
        }

        return runCatching { JSONArray(body.trimStart().removePrefix("\uFEFF")) }
            .getOrElse {
                throw ErrorLoadingException("Xtream $action JSON yanıtı geçersiz")
            }
    }

    /**
     * Uses the official Xtream-compatible Player API for account status,
     * category names and live channel metadata. M3U remains a fallback.
     */
    private suspend fun loadXtreamChannels(credentials: XtreamCredentials): List<Channel> {
        val authResponse = app.get(
            xtreamApiUrl(credentials),
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json, text/plain, */*"
            ),
            timeout = 20
        )
        println("KayraLive: Xtream account check HTTP ${authResponse.code}")
        if (!authResponse.isSuccessful) {
            throw ErrorLoadingException("Xtream player_api.php HTTP ${authResponse.code}")
        }

        val authJson = runCatching { JSONObject(authResponse.text) }.getOrElse {
            throw ErrorLoadingException("Xtream hesap yanıtı geçerli JSON değil")
        }
        val userInfo = authJson.optJSONObject("user_info")
        if (userInfo != null) {
            val authValue = userInfo.optInt("auth", -1)
            if (authValue == 0) {
                throw ErrorLoadingException("Xtream hesabı doğrulanmadı")
            }

            val status = jsonText(userInfo, "status")
            if (status != null && status.lowercase() in setOf("expired", "disabled", "banned", "inactive")) {
                throw ErrorLoadingException("Xtream hesap durumu: $status")
            }
        }

        val restrictedCategoryIds = mutableSetOf<String>()
        val categories = try {
            requestXtreamArray(credentials, "get_live_categories")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("KayraLive: Xtream kategori isteği başarısız: ${e::class.simpleName}")
            throw ErrorLoadingException("Xtream canlı kategori listesi alınamadı")
        }
        val categoryNames = buildMap {
            for (index in 0 until categories.length()) {
                val item = categories.optJSONObject(index) ?: continue
                val id = jsonText(item, "category_id") ?: continue
                val title = jsonText(item, "category_name") ?: continue
                if (isRestricted(title, title, title)) {
                    restrictedCategoryIds.add(id)
                } else {
                    put(id, title)
                }
            }
        }

        val streams = requestXtreamArray(credentials, "get_live_streams")
        val serverBase = xtreamServerBase(credentials)
        val usernamePath = encodePathSegment(credentials.username)
        val passwordPath = encodePathSegment(credentials.password)
        val result = linkedMapOf<String, Channel>()

        for (index in 0 until streams.length()) {
            val item = streams.optJSONObject(index) ?: continue
            val name = jsonText(item, "name") ?: continue
            val streamId = jsonText(item, "stream_id") ?: continue
            if (!streamId.matches(Regex("[A-Za-z0-9_-]{1,32}"))) continue

            val categoryId = jsonText(item, "category_id").orEmpty()
            // A restricted category stays hidden even when its channel name looks harmless.
            if (categoryId.isNotBlank() && categoryId in restrictedCategoryIds) continue

            // Do not show streams whose category cannot be identified and screened.
            val group = categoryNames[categoryId]
                ?: jsonText(item, "category_name")
                ?: continue

            // Keep the existing adult-labelled channel/category exclusion.
            if (isRestricted(name, group, name)) continue

            val extension = jsonText(item, "container_extension")
                ?.lowercase()
                ?.takeIf { it == "ts" || it == "m3u8" }
                ?: "ts"

            val generatedUrl =
                "$serverBase/live/$usernamePath/$passwordPath/${encodePathSegment(streamId)}.$extension"

            val directSource = jsonText(item, "direct_source")
            val directUrl = directSource?.let { source ->
                when {
                    source.startsWith("/", ignoreCase = false) ->
                        safeStreamUrl("$serverBase$source")
                    else -> safeStreamUrl(source)
                }
            }

            val streamUrl = directUrl ?: safeStreamUrl(generatedUrl) ?: continue
            val logo = jsonText(item, "stream_icon")?.let { safeHttpsUrl(it) }
            val channel = Channel(name, streamUrl, group, logo)
            result.putIfAbsent(channelKey(channel), channel)
        }

        val channels = result.values.sortedWith(
            compareBy<Channel> { it.group.lowercase() }
                .thenBy { it.name.lowercase() }
        )
        println("KayraLive: Xtream Player API ${channels.size} canlı kanal döndürdü.")
        return channels
    }

    private suspend fun channels(): List<Channel> {
        val now = System.currentTimeMillis()
        if (cachedChannels.isNotEmpty() && now - cacheTimestamp < CACHE_TTL_MS) {
            return cachedChannels
        }

        val playlistUrls = configuredPlaylistUrl.lineSequence()
            .mapNotNull { safePlaylistUrl(it) }
            .distinct()
            .take(MAX_PLAYLIST_SOURCES)
            .toList()

        if (playlistUrls.isEmpty()) {
            throw ErrorLoadingException(
                "En az bir HTTPS M3U/M3U8 veya desteklenen Xtream get.php adresi eklemelisin."
            )
        }

        val mergedChannels = linkedMapOf<String, Channel>()
        DEFAULT_DIRECT_CHANNELS.forEach { channel ->
            mergedChannels.putIfAbsent(channelKey(channel), channel)
        }
        val sourceErrors = mutableListOf<String>()

        for ((index, playlistUrl) in playlistUrls.withIndex()) {
            val sourceChannels = try {
                val xtreamCredentials = extractXtreamCredentials(playlistUrl)
                val apiChannels = if (xtreamCredentials != null) {
                    try {
                        println("KayraLive: Xtream Player API isteği başlıyor: ${safePlaylistLogTarget(playlistUrl)}")
                        loadXtreamChannels(xtreamCredentials)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val safeMessage = e.message.orEmpty()
                            .replace(Regex("(?i)(username|password)=([^&\\s]+)"), "$1=[redacted]")
                        println(
                            "KayraLive: Xtream Player API başarısız: " +
                                "${e::class.simpleName}: ${safeMessage.take(180)}"
                        )
                        sourceErrors += "Liste ${index + 1} Xtream API: ${e::class.simpleName ?: "hata"}"
                        emptyList()
                    }
                } else {
                    emptyList()
                }

                if (apiChannels.isNotEmpty()) {
                    apiChannels
                } else {
                    println("KayraLive: M3U isteği başlıyor: ${safePlaylistLogTarget(playlistUrl)}")
                    val response = app.get(
                        playlistUrl,
                        headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Accept" to "application/vnd.apple.mpegurl, audio/x-mpegurl, text/plain, */*"
                        ),
                        timeout = 20
                    )

                    println(
                        "KayraLive: M3U yanıtı HTTP ${response.code}, " +
                            "contentType=${response.headers["Content-Type"].orEmpty()}, " +
                            "url=${safePlaylistLogTarget(response.url)}"
                    )
                    if (!response.isSuccessful) {
                        throw ErrorLoadingException("M3U HTTP ${response.code}")
                    }

                    val body = response.text
                    if (body.length > MAX_PLAYLIST_CHARS) {
                        throw ErrorLoadingException("M3U dosyası 5 MB sınırını aşıyor")
                    }
                    val playlistBody = body.removePrefix("\uFEFF")
                    if (!playlistBody.trimStart().startsWith("#EXTM3U")) {
                        throw ErrorLoadingException("Yanıt geçerli bir M3U listesi değil")
                    }

                    val parsedChannels = parsePlaylist(playlistBody)
                    println("KayraLive: M3U ayrıştırıldı; ${parsedChannels.size} kanal bulundu.")
                    parsedChannels
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeMessage = e.message.orEmpty()
                    .replace(Regex("(?i)(username|password)=([^&\\s]+)"), "$1=[redacted]")
                println(
                    "KayraLive: Liste yükleme başarısız: " +
                        "${e::class.simpleName}: ${safeMessage.take(240)}"
                )
                sourceErrors += "Liste ${index + 1}: ${e::class.simpleName ?: "hata"}"
                emptyList()
            }

            sourceChannels.forEach { channel ->
                mergedChannels.putIfAbsent(channelKey(channel), channel)
            }
        }

        val parsed = mergedChannels.values.toList()
        if (parsed.isEmpty()) {
            val detail = sourceErrors.joinToString("; ")
            throw ErrorLoadingException(
                "Hiçbir kanal listesi yüklenemedi. ${detail.ifBlank { "Listelerde geçerli kanal bulunamadı." }}"
            )
        }

        cachedChannels = parsed
        cacheTimestamp = System.currentTimeMillis()
        return parsed
    }

    private fun parsePlaylist(body: String): List<Channel> {
        val result = linkedMapOf<String, Channel>()
        var currentInfo: String? = null
        var currentGroup = ""

        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    currentInfo = line
                    currentGroup = attribute(line, "group-title").orEmpty().ifBlank { "Diğer" }
                }

                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    currentGroup = line.substringAfter(':').trim().ifBlank { "Diğer" }
                }

                line.startsWith("#") -> continue

                else -> {
                    val info = currentInfo ?: continue
                    val streamUrl = safeStreamUrl(line)
                    currentInfo = null
                    if (streamUrl == null) continue

                    val comma = info.indexOf(',')
                    val displayName = if (comma >= 0) {
                        info.substring(comma + 1).trim()
                    } else {
                        ""
                    }
                    val tvgName = attribute(info, "tvg-name").orEmpty()
                    val channelName = displayName.ifBlank { tvgName }.ifBlank { "Canlı Kanal" }
                    val group = currentGroup.ifBlank { "Diğer" }

                    if (isRestricted(channelName, group, tvgName)) continue

                    val logo = attribute(info, "tvg-logo")
                        ?.let { safeHttpsUrl(it) }

                    val channel = Channel(channelName, streamUrl, group, logo)
                    result.putIfAbsent(channelKey(channel), channel)
                    currentGroup = ""
                }
            }
        }

        return result.values.sortedWith(
            compareBy<Channel> { it.group.lowercase() }
                .thenBy { it.name.lowercase() }
        )
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)

        val allChannels = channels()
        val lists = allChannels
            .groupBy { it.group }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .map { (group, entries) ->
                HomePageList(
                    group,
                    entries.map { channel ->
                        newLiveSearchResponse(
                            channel.name,
                            channel.streamUrl,
                            TvType.Live
                        ) {
                            this.posterUrl = channel.logo
                        }
                    },
                    false
                )
            }

        return newHomePageResponse(lists, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.length < 2) return emptyList()

        return channels()
            .filter { it.name.contains(term, ignoreCase = true) }
            .map { channel ->
                newLiveSearchResponse(
                    channel.name,
                    channel.streamUrl,
                    TvType.Live
                ) {
                    this.posterUrl = channel.logo
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    override suspend fun load(url: String): LoadResponse? {
        val channel = channels().firstOrNull { it.streamUrl == url }
            ?: channelFromResponseUrl(url)
            ?: return null
        val payload = Base64.encodeToString(
            channel.streamUrl.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        return newLiveStreamLoadResponse(
            channel.name,
            channel.streamUrl,
            payload
        ) {
            this.posterUrl = channel.logo
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val decoded = runCatching {
            String(
                Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8
            )
        }.getOrNull() ?: return false

        val streamUrl = safeStreamUrl(decoded) ?: return false
        val type = when {
            streamUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ->
                ExtractorLinkType.M3U8
            streamUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ->
                ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = streamUrl,
                type = type
            ) {
                this.quality = Qualities.Unknown.value
                this.referer = streamUrl
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to streamUrl
                )
            }
        )
        return true
    }
}
