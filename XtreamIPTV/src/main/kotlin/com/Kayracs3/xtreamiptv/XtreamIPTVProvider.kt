package com.Kayracs3.xtreamiptv

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.io.IOException
import javax.net.ssl.SSLException

class XtreamIPTVProvider : MainAPI() {
    private val appContext: Context
        get() = XtreamProfileStore.context()
    override var mainUrl = "https://xtream.kayra.invalid"
    override var name = "Xtream IPTV"
    override var lang = "tr"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Live, TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    override val mainPage = mainPageOf(
        "$mainUrl/catalog/live" to "Canlı TV",
        "$mainUrl/catalog/movie" to "Filmler",
        "$mainUrl/catalog/series" to "Diziler"
    )

    private data class CacheItem(val savedAt: Long, val body: String)
    private val apiCache = ConcurrentHashMap<String, CacheItem>()
    private val routeCache = ConcurrentHashMap<String, Route>()
    private val cacheTtlMs = 60_000L
    private val pageSize = 60

    private data class Route(
        val profileId: String,
        val kind: String,
        val id: String,
        val extension: String,
        val title: String,
        val poster: String,
        val directSource: String
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun dec(value: String?): String =
        runCatching { URLDecoder.decode(value.orEmpty(), "UTF-8") }.getOrDefault("")

    private fun queryMap(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split("&")
            .filter { it.isNotBlank() }
            .associate { part ->
                dec(part.substringBefore("=")) to dec(part.substringAfter("=", ""))
            }

    // CloudStream-facing URL follows KayraLive's proven pattern: a normal
    // HTTP stream-shaped URL. The private route payload is carried separately
    // as Base64 in LoadResponse.data, not in a custom URI scheme.
    // This is an internal CloudStream route. Account credentials are never put in it.
    private fun routeLookupUrl(
        profile: XtreamProfile,
        id: String,
        extension: String,
        kind: String = "live"
    ): String {
        return mainUrl.trimEnd('/') + "/item/" + Uri.encode(profile.id) + "/" +
            kind + "/" + id + "." + extension
    }

    private fun parseLookupUrl(url: String): Route? {
        return runCatching {
            val uri = URI(url)
            val internalHost = URI(mainUrl).host.orEmpty()
            if (!uri.host.equals(internalHost, true)) return null
            val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
            when {
                parts.size >= 4 && parts[0] == "item" -> {
                    val profileId = dec(parts[1])
                    val kind = parts[2]
                    val media = parts[3]
                    val id = media.substringBeforeLast('.', media)
                    val extension = media.substringAfterLast('.', "ts").lowercase()
                    if (kind !in setOf("live", "movie", "series", "vod") ||
                        !profileId.matches(Regex("[A-Za-z0-9_-]{1,80}")) ||
                        !id.matches(Regex("[A-Za-z0-9_-]+")) ||
                        !extension.matches(Regex("[A-Za-z0-9]{1,8}"))
                    ) return null
                    val cached = routeCache[url]
                    Route(
                        profileId = profileId,
                        kind = kind,
                        id = id,
                        extension = extension,
                        title = cached?.title ?: "IPTV",
                        poster = cached?.poster.orEmpty(),
                        directSource = ""
                    )
                }
                parts.size >= 2 && parts[0] == "m3u" -> {
                    val channelId = dec(parts[1])
                    val channel = XtreamM3uStore.byId(appContext, channelId) ?: return null
                    val cached = routeCache[url]
                    Route(
                        profileId = "",
                        kind = "m3u",
                        id = channel.id,
                        extension = cached?.extension ?: "ts",
                        title = channel.name,
                        poster = channel.logo,
                        directSource = ""
                    )
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun encodeRoute(route: Route): String {
        val payload = JSONObject()
            .put("profileId", route.profileId)
            .put("kind", route.kind)
            .put("id", route.id)
            .put("extension", route.extension)
            .put("title", route.title)
            .put("poster", route.poster)
            .toString()
        return Base64.encodeToString(
            payload.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    private fun parseRoute(data: String): Route? {
        return runCatching {
            val decoded = String(
                Base64.decode(
                    data.trim(),
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                ),
                Charsets.UTF_8
            )
            val json = JSONObject(decoded)
            val profileId = json.optString("profileId").trim()
            val kind = json.optString("kind").trim()
            val id = json.optString("id").trim()
            val extension = json.optString("extension").trim().lowercase().ifBlank { "ts" }
            if (kind !in setOf("live", "m3u", "movie", "series", "vod") ||
                (kind != "m3u" && (
                    profileId.isBlank() ||
                        !profileId.matches(Regex("[A-Za-z0-9_-]{1,80}"))
                    )) ||
                !id.matches(Regex("[A-Za-z0-9_-]+")) ||
                !extension.matches(Regex("[A-Za-z0-9]{1,8}"))
            ) return null

            Route(
                profileId = profileId,
                kind = kind,
                id = id,
                extension = extension,
                title = json.optString("title").ifBlank { "IPTV" },
                poster = json.optString("poster"),
                directSource = json.optString("directSource")
            )
        }.getOrNull()
    }


    private fun manualM3uLookupUrl(channel: XtreamM3uChannel): String {
        return mainUrl.trimEnd('/') + "/m3u/" + Uri.encode(channel.id)
    }

    private fun createManualM3uResponse(channel: XtreamM3uChannel): LiveSearchResponse {
        val path = runCatching { URI(channel.url).path.orEmpty() }.getOrDefault("").lowercase()
        val extension = path.substringAfterLast('.', "ts").takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "ts"
        val lookupUrl = manualM3uLookupUrl(channel)
        routeCache[lookupUrl] = Route(
            profileId = "",
            kind = "m3u",
            id = channel.id,
            extension = extension,
            title = channel.name,
            poster = channel.logo,
            directSource = channel.url
        )
        return newLiveSearchResponse(channel.name, lookupUrl, TvType.Live) {
            posterUrl = channel.logo.takeIf { it.isNotBlank() }
        }
    }

    private fun profileOrThrow(): XtreamProfile {
        return XtreamProfileStore.active(appContext)
            ?: throw ErrorLoadingException(
                "Xtream IPTV hesabı eklenmemiş. Eklentinin ayarlarından Profil Ekle bölümünü aç."
            )
    }

    private fun apiUrl(profile: XtreamProfile, action: String?, extra: Map<String, String> = emptyMap()): String {
        val params = linkedMapOf(
            "username" to profile.username,
            "password" to profile.password
        )
        if (!action.isNullOrBlank()) params["action"] = action
        params.putAll(extra)
        val query = params.entries.joinToString("&") { (key, value) ->
            "${enc(key)}=${enc(value)}"
        }
        return "${profile.server}/player_api.php?$query"
    }

    private suspend fun apiText(
        profile: XtreamProfile,
        action: String?,
        extra: Map<String, String> = emptyMap()
    ): String {
        val cacheKey = profile.id + "|" + profile.server + "|" + profile.username + "|" + profile.password.hashCode() + "|" + action.orEmpty() + "|" +
            extra.toSortedMap().entries.joinToString("&") { "${it.key}=${it.value}" }
        val now = System.currentTimeMillis()
        apiCache[cacheKey]?.takeIf { now - it.savedAt < cacheTtlMs }?.let { return it.body }

        val response = try {
            app.get(
                apiUrl(profile, action, extra),
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to profile.server.trimEnd('/') + "/"
                ),
                timeout = 25
            )
        } catch (error: Exception) {
            val causes = generateSequence(error as Throwable?) { it.cause }.take(8).toList()
            val message = when {
                causes.any { it is UnknownHostException } ->
                    "IPTV sunucusunun adresi bulunamadı. URL ve DNS ayarını kontrol et."
                causes.any { it is SocketTimeoutException } ->
                    "IPTV sunucusu zamanında yanıt vermedi. Sunucu yoğun veya erişim engelli olabilir."
                causes.any { it is SSLException } ->
                    "IPTV sunucusunun HTTPS sertifikasıyla bağlantı kurulamadı. Sağlayıcının verdiği http/https adresini kontrol et."
                causes.any { it is IOException } ->
                    "IPTV sunucusuna ağ bağlantısı kurulamadı. Sunucu adresini ve internet bağlantısını kontrol et."
                else ->
                    "IPTV isteği başarısız oldu (${error.javaClass.simpleName}). Sunucu adresini kontrol et."
            }
            throw ErrorLoadingException(message)
        }

        if (response.code !in 200..299) {
            val message = when (response.code) {
                401, 403 -> "IPTV sunucusu erişimi reddetti (HTTP ${response.code}). Hesap, IP izni veya abonelik durumunu kontrol et."
                404 -> "player_api.php bulunamadı (HTTP 404). Sunucu alanına yalnızca sağlayıcının ana Xtream adresini yaz."
                else -> "IPTV sunucusu HTTP ${response.code} yanıtı verdi."
            }
            throw ErrorLoadingException(message)
        }

        val body = response.text.removePrefix("\uFEFF").trim()
        if (body.isBlank()) throw ErrorLoadingException("IPTV sunucusu boş yanıt döndürdü.")
        apiCache[cacheKey] = CacheItem(now, body)
        return body
    }

    private fun parseApiArray(raw: String, action: String): JSONArray {
        runCatching { return JSONArray(raw) }
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw ErrorLoadingException("IPTV sunucusu $action için JSON olmayan bir yanıt döndürdü.")
        }

        val keys = when (action) {
            "get_live_categories" -> listOf("categories", "data", "results", "result", "items")
            "get_live_streams" -> listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
            "get_short_epg" -> listOf("epg_list", "data", "results", "result", "items")
            else -> listOf("data", "results", "result", "items")
        }

        val containers = buildList {
            add(root)
            root.optJSONObject("data")?.let(::add)
            root.optJSONObject("result")?.let(::add)
        }
        for (container in containers) {
            for (key in keys) {
                container.optJSONArray(key)?.let { return it }
            }
        }

        val authInfo = root.optJSONObject("user_info")
        val auth = authInfo?.opt("auth")?.toString()
        if (auth == "0" || auth.equals("false", true)) {
            throw ErrorLoadingException("IPTV kullanıcı adı veya şifresi sunucu tarafından reddedildi.")
        }
        val message = root.optString("message").ifBlank {
            root.optString("error").ifBlank {
                root.optString("detail")
            }
        }
        throw ErrorLoadingException(
            message.takeIf { it.isNotBlank() }
                ?: "IPTV sunucusu $action için liste döndürmedi. Gelen yanıt biçimi desteklenmiyor."
        )
    }

    private suspend fun apiArray(
        profile: XtreamProfile,
        action: String,
        extra: Map<String, String> = emptyMap()
    ): JSONArray = parseApiArray(apiText(profile, action, extra), action)



    private suspend fun validateAccount(profile: XtreamProfile) {
        val raw = apiText(profile, null)
        val info = runCatching { JSONObject(raw).optJSONObject("user_info") }.getOrNull()
            ?: return
        val auth = info.opt("auth")?.toString()
        if (auth == "0" || auth.equals("false", true)) {
            throw ErrorLoadingException("IPTV kullanıcı adı veya şifresi hatalı ya da hesap devre dışı.")
        }
        val status = jsonText(info, "status").lowercase()
        if (status in setOf("disabled", "expired", "banned", "inactive", "blocked")) {
            throw ErrorLoadingException("IPTV hesabının durumu: $status. Sağlayıcından abonelik durumunu kontrol etmesini iste.")
        }
    }

    /**
     * The API endpoint and media endpoint can use different hosts/ports.
     * Try the server_info endpoint first, then its advertised HTTP/HTTPS ports,
     * and retain the user-entered URL as a fallback.
     */
    private suspend fun mediaServerBases(profile: XtreamProfile): List<String> {
        val fallback = profile.server.trimEnd('/')
        val root = runCatching { JSONObject(apiText(profile, null)) }.getOrNull()
            ?: return listOf(fallback)
        val info = root.optJSONObject("server_info") ?: return listOf(fallback)
        val inputUri = runCatching { URI(profile.server) }.getOrNull()

        val protocol = jsonText(info, "server_protocol").lowercase()
            .takeIf { it == "http" || it == "https" }
            ?: inputUri?.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: "http"

        val serverValue = jsonText(info, "url")
        val serverUri = runCatching {
            if (serverValue.isBlank()) inputUri
            else URI(if (serverValue.contains("://")) serverValue else "$protocol://$serverValue")
        }.getOrNull() ?: inputUri ?: return listOf(fallback)

        val host = serverUri.host ?: inputUri?.host ?: return listOf(fallback)
        val httpPort = jsonText(info, "port").toIntOrNull()?.takeIf { it in 1..65535 }
        val httpsPort = jsonText(info, "https_port").toIntOrNull()?.takeIf { it in 1..65535 }
        val serverUriPort = serverUri.port.takeIf { it in 1..65535 }
        val inputPort = inputUri?.port?.takeIf { it in 1..65535 }
        val path = serverUri.path?.trimEnd('/').orEmpty()
            .ifBlank { inputUri?.path?.trimEnd('/').orEmpty() }

        val bases = linkedSetOf<String>()
        fun addBase(scheme: String, port: Int?) {
            if (scheme != "http" && scheme != "https") return
            runCatching {
                URI(scheme, null, host, port ?: -1, path, null, null)
                    .toASCIIString()
                    .trimEnd('/')
            }.getOrNull()?.let(bases::add)
        }

        val preferredPort = if (protocol == "https") httpsPort else httpPort
        addBase(protocol, preferredPort ?: serverUriPort ?: inputPort)
        httpPort?.let { addBase("http", it) }
        httpsPort?.let { addBase("https", it) }
        addBase(serverUri.scheme?.lowercase() ?: protocol, serverUriPort)
        inputUri?.let {
            val inputScheme = it.scheme?.lowercase()
            if (inputScheme == "http" || inputScheme == "https") addBase(inputScheme, inputPort)
        }
        bases.add(fallback)
        return bases.toList()
    }

    private suspend fun allowedLiveExtensions(profile: XtreamProfile, preferred: String): List<String> {
        val root = runCatching { JSONObject(apiText(profile, null)) }.getOrNull()
            ?: return listOf(preferred, "m3u8", "ts").distinct()
        val formats = root.optJSONObject("user_info")?.optJSONArray("allowed_output_formats")

        // If the panel declares permitted formats, use only those formats and honor its order.
        if (formats != null && formats.length() > 0) {
            val allowed = mutableListOf<String>()
            for (index in 0 until formats.length()) {
                val format = formats.optString(index).lowercase().removePrefix(".")
                if (format in setOf("m3u8", "ts") && format !in allowed) allowed.add(format)
            }
            return allowed
        }

        // Older or non-standard panels may omit allowed_output_formats.
        return listOf(preferred, "m3u8", "ts").distinct()
    }


    private suspend fun apiObject(
        profile: XtreamProfile,
        action: String,
        extra: Map<String, String> = emptyMap()
    ): JSONObject {
        val raw = apiText(profile, action, extra)
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw ErrorLoadingException("IPTV sunucusu " + action + " için geçerli JSON döndürmedi.")
        }
        return root
    }

    private fun mediaRoute(
        profile: XtreamProfile,
        item: JSONObject,
        kind: String
    ): Route? {
        val id = if (kind == "series") {
            jsonText(item, "series_id", "id")
        } else {
            jsonText(item, "stream_id", "id")
        }
        if (!id.matches(Regex("[A-Za-z0-9_-]+"))) return null

        val title = jsonText(item, "name", "title").ifBlank {
            if (kind == "series") "Dizi " + id else "Film " + id
        }
        val poster = jsonText(item, "cover", "cover_big", "stream_icon", "movie_image")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .orEmpty()
        val extension = jsonText(item, "container_extension")
            .ifBlank { "mp4" }.lowercase().removePrefix(".")
            .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp4"
        return Route(profile.id, kind, id, extension, title, poster, "")
    }

    private fun createMediaSearchResponse(
        profile: XtreamProfile,
        item: JSONObject,
        kind: String
    ): SearchResponse? {
        val route = mediaRoute(profile, item, kind) ?: return null
        val lookup = routeLookupUrl(profile, route.id, route.extension, kind)
        routeCache[lookup] = route
        return if (kind == "series") {
            newTvSeriesSearchResponse(route.title, lookup, TvType.TvSeries) {
                posterUrl = route.poster.takeIf { it.isNotBlank() }
            }
        } else {
            newMovieSearchResponse(route.title, lookup, TvType.Movie) {
                posterUrl = route.poster.takeIf { it.isNotBlank() }
            }
        }
    }

    private suspend fun mediaCataloguePage(
        profile: XtreamProfile,
        page: Int,
        kind: String
    ): HomePageResponse {
        val categoryAction = if (kind == "movie") "get_vod_categories" else "get_series_categories"
        val streamAction = if (kind == "movie") "get_vod_streams" else "get_series"
        val label = if (kind == "movie") "Film" else "Dizi"
        val categories = runCatching {
            categoryNameMap(apiArray(profile, categoryAction))
        }.getOrDefault(emptyMap())
        val items = apiArray(profile, streamAction)
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            val categoryId = jsonText(item, "category_id")
            val category = categories[categoryId] ?: label
            grouped.getOrPut(category) { mutableListOf() }.add(item)
        }

        val savedCandidates = buildList {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val route = mediaRoute(profile, item, kind) ?: continue
                add(
                    XtreamSavedItem(
                        route.profileId, route.kind, route.id, route.extension,
                        route.title, route.poster
                    )
                )
            }
        }
        XtreamSavedItemStore.rememberCandidates(appContext, savedCandidates)

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        grouped.forEach { (category, groupedItems) ->
            val key = XtreamHomeCategoryStore.xtreamKey(label + ":" + category)
            if (XtreamHomeCategoryStore.isVisible(appContext, key)) {
                val responses = groupedItems.drop(offset).take(pageSize)
                    .mapNotNull { createMediaSearchResponse(profile, it, kind) }
                if (responses.isNotEmpty()) {
                    rows.add(HomePageList(label + " • " + category, responses, false))
                }
                if (groupedItems.size > offset + pageSize) hasNext = true
            }
        }
        return newHomePageResponse(rows, hasNext)
    }

    private suspend fun epgSummary(profile: XtreamProfile, channelId: String): String? {
        val entries = runCatching {
            apiArray(profile, "get_short_epg", mapOf("stream_id" to channelId, "limit" to "3"))
        }.getOrNull() ?: return null
        if (entries.length() == 0) return null
        val lines = mutableListOf<String>()
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            val title = jsonText(item, "title")
            if (title.isBlank()) continue
            val start = jsonText(item, "start", "start_time")
            val end = jsonText(item, "end", "stop", "end_time")
            val description = jsonText(item, "description")
            val time = listOf(start, end).filter { it.isNotBlank() }.joinToString(" - ")
            val prefix = if (index == 0) "Yayın akışı" else "Sonraki"
            val epgLine = buildString {
                append(prefix).append(": ").append(title)
                if (time.isNotBlank()) append(" (").append(time).append(")")
                if (description.isNotBlank()) append("\n").append(description.take(240))
            }
            lines.add(epgLine)
        }
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    private fun savedItemResponse(item: XtreamSavedItem): SearchResponse? {
        return when (item.kind) {
            "m3u" -> XtreamM3uStore.byId(appContext, item.id)?.let { createManualM3uResponse(it) }
            "live" -> {
                val route = Route(item.profileId, "live", item.id, item.extension, item.title, item.poster, "")
                val url = routeLookupUrl(
                    XtreamProfileStore.byId(appContext, item.profileId) ?: return null,
                    item.id, item.extension
                )
                routeCache[url] = route
                newLiveSearchResponse(item.title, url, TvType.Live) {
                    posterUrl = item.poster.takeIf { it.isNotBlank() }
                }
            }
            "movie", "vod" -> {
                val profile = XtreamProfileStore.byId(appContext, item.profileId) ?: return null
                val kind = if (item.kind == "vod") "movie" else item.kind
                val url = routeLookupUrl(profile, item.id, item.extension, kind)
                routeCache[url] = Route(item.profileId, kind, item.id, item.extension, item.title, item.poster, "")
                newMovieSearchResponse(item.title, url, TvType.Movie) {
                    posterUrl = item.poster.takeIf { it.isNotBlank() }
                }
            }
            "series" -> {
                val profile = XtreamProfileStore.byId(appContext, item.profileId) ?: return null
                val url = routeLookupUrl(profile, item.id, item.extension, "series")
                routeCache[url] = Route(item.profileId, "series", item.id, item.extension, item.title, item.poster, "")
                newTvSeriesSearchResponse(item.title, url, TvType.TvSeries) {
                    posterUrl = item.poster.takeIf { it.isNotBlank() }
                }
            }
            else -> null
        }
    }

    private fun jsonText(item: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = item.optString(key, "").trim()
            if (value.isNotBlank() && value != "null") return value
        }
        return ""
    }

    private fun categoryNameMap(categories: JSONArray): Map<String, String> {
        val output = LinkedHashMap<String, String>()
        for (i in 0 until categories.length()) {
            val category = categories.optJSONObject(i) ?: continue
            val id = jsonText(category, "category_id", "id")
            val title = jsonText(category, "category_name", "name")
            if (id.isNotBlank() && title.isNotBlank()) output[id] = title
        }
        return output
    }

    private fun createSearchResponse(
        profile: XtreamProfile,
        item: JSONObject,
        fallbackCategory: String? = null
    ): SearchResponse? {
        val id = jsonText(item, "stream_id", "id")
        if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]+"))) return null

        val title = jsonText(item, "name", "title")
            .ifBlank { (fallbackCategory?.plus(" ") ?: "Kanal ") + id }
        val poster = jsonText(item, "stream_icon", "cover", "logo")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val extension = jsonText(item, "container_extension")
            .ifBlank { "ts" }
            .lowercase()
            .removePrefix(".")
            .takeIf { it.matches(Regex("[A-Za-z0-9]+")) } ?: "ts"
        val directSource = jsonText(item, "direct_source", "directSource")
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        val route = Route(
            profileId = profile.id,
            kind = "live",
            id = id,
            extension = extension,
            title = title,
            poster = poster.orEmpty(),
            directSource = directSource.orEmpty()
        )
        val lookupUrl = routeLookupUrl(profile, id, extension)
        routeCache[lookupUrl] = route

        return newLiveSearchResponse(title, lookupUrl, TvType.Live) {
            posterUrl = poster
        }
    }

    private fun diagnosticPage(message: String): HomePageResponse {
        val shortMessage = message.replace(Regex("\\s+"), " ").take(150)
        val item = newLiveSearchResponse(
            "IPTV Hata: " + shortMessage,
            "xtream-error://" + enc(message),
            TvType.Live
        )
        return newHomePageResponse(
            listOf(HomePageList("Bağlantı Tanısı", listOf(item), false)),
            false
        )
    }

    private suspend fun cataloguePage(
        profile: XtreamProfile,
        page: Int,
        sectionName: String
    ): HomePageResponse {
        val categoryNames = try {
            categoryNameMap(apiArray(profile, "get_live_categories"))
        } catch (_: ErrorLoadingException) {
            emptyMap()
        }

        val streams = apiArray(profile, "get_live_streams")
        val grouped = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until streams.length()) {
            val item = streams.optJSONObject(i) ?: continue
            val categoryId = jsonText(item, "category_id")
            val category = categoryNames[categoryId] ?: sectionName
            grouped.getOrPut(category) { mutableListOf() }.add(item)
        }

        val liveCandidates = buildList {
            for (index in 0 until streams.length()) {
                val item = streams.optJSONObject(index) ?: continue
                val id = jsonText(item, "stream_id", "id")
                if (!id.matches(Regex("[A-Za-z0-9_-]+"))) continue
                val title = jsonText(item, "name", "title").ifBlank { "Kanal " + id }
                val poster = jsonText(item, "stream_icon", "cover", "logo")
                val ext = jsonText(item, "container_extension").ifBlank { "ts" }
                add(XtreamSavedItem(profile.id, "live", id, ext, title, poster))
            }
        }
        XtreamSavedItemStore.rememberCandidates(appContext, liveCandidates)
        XtreamHomeCategoryStore.rememberXtream(appContext, profile.id, grouped.keys)

        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val rows = mutableListOf<HomePageList>()
        var hasNext = false
        grouped.forEach { (category, items) ->
            if (XtreamHomeCategoryStore.isVisible(
                    appContext,
                    XtreamHomeCategoryStore.xtreamKey(category)
                )
            ) {
                val responses = items.drop(offset).take(pageSize)
                    .mapNotNull { createSearchResponse(profile, it, category) }
                if (responses.isNotEmpty()) rows.add(HomePageList(category, responses, false))
                if (items.size > offset + pageSize) hasNext = true
            }
        }

        if (rows.isEmpty() && streams.length() == 0) {
            throw ErrorLoadingException(
                "Canlı kanal listesi boş veya tanınmayan biçimde döndü (get_live_streams: " +
                    streams.length() + ")."
            )
        }
        return newHomePageResponse(rows, hasNext)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val requestedPath = runCatching { URI(request.data).path.orEmpty() }.getOrDefault("")
        val section = requestedPath.substringAfterLast('/').lowercase()
        val profile = XtreamProfileStore.active(appContext)
        if (profile == null) {
            if (section != "live" && section.isNotBlank()) {
                return diagnosticPage("Film ve dizi kataloğu için Xtream profili eklemelisin.")
            }
            val m3uRows = XtreamM3uStore.all(appContext)
                .groupBy { it.group.ifBlank { "Kendi M3U" } }
                .mapNotNull { (group, channels) ->
                    val items = channels.map(::createManualM3uResponse)
                    if (items.isEmpty()) null else HomePageList("M3U • " + group, items, false)
                }
            return if (m3uRows.isEmpty()) {
                diagnosticPage("Xtream profili veya M3U listesi eklenmemiş.")
            } else {
                newHomePageResponse(m3uRows, false)
            }
        }

        return try {
            validateAccount(profile)
            when (section) {
                "movie" -> mediaCataloguePage(profile, page, "movie")
                "series" -> mediaCataloguePage(profile, page, "series")
                else -> {
                    val response = cataloguePage(profile, page, "Canlı TV")
                    if (page > 1) return response
                    val rows = response.items.toMutableList()

                    XtreamM3uStore.all(appContext)
                        .groupBy { it.group.ifBlank { "Kendi M3U" } }
                        .forEach { (group, channels) ->
                            if (XtreamHomeCategoryStore.isVisible(
                                    appContext,
                                    XtreamHomeCategoryStore.m3uKey(group)
                                )
                            ) {
                                val items = channels.map(::createManualM3uResponse)
                                if (items.isNotEmpty()) rows.add(HomePageList("M3U • " + group, items, false))
                            }
                        }

                    val favoriteItems = XtreamSavedItemStore.favorites(appContext)
                        .mapNotNull(::savedItemResponse)
                    if (favoriteItems.isNotEmpty()) {
                        rows.add(0, HomePageList("⭐ Favoriler", favoriteItems, false))
                    }

                    val recentItems = XtreamSavedItemStore.history(appContext)
                        .mapNotNull(::savedItemResponse)
                    if (recentItems.isNotEmpty()) {
                        rows.add(0, HomePageList("🕘 Son İzlenenler", recentItems, false))
                    }
                    newHomePageResponse(rows, response.hasNext)
                }
            }
        } catch (error: ErrorLoadingException) {
            diagnosticPage(error.message ?: "Xtream kataloğu yüklenemedi.")
        } catch (error: Exception) {
            diagnosticPage("Xtream bağlantı hatası: " + error.javaClass.simpleName)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.length < 2) return emptyList()

        val results = mutableListOf<SearchResponse>()
        XtreamM3uStore.all(appContext)
            .filter { it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true) }
            .forEach { results.add(createManualM3uResponse(it)) }

        val profile = XtreamProfileStore.active(appContext) ?: return results
        runCatching { validateAccount(profile) }
        val actions = listOf(
            "get_live_streams" to "live",
            "get_vod_streams" to "movie",
            "get_series" to "series"
        )
        for ((action, kind) in actions) {
            val items = runCatching { apiArray(profile, action) }.getOrNull() ?: continue
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val title = jsonText(item, "name", "title")
                if (!title.contains(q, ignoreCase = true)) continue
                if (kind == "live") {
                    createSearchResponse(profile, item)?.let(results::add)
                } else {
                    createMediaSearchResponse(profile, item, kind)?.let(results::add)
                }
            }
        }
        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        if (url.startsWith("xtream-error://")) {
            throw ErrorLoadingException(dec(url.substringAfter("xtream-error://")))
        }
        var route = routeCache[url] ?: parseLookupUrl(url)
            ?: throw ErrorLoadingException("Kanal veya içerik adresi tanınmadı. Listeyi yenileyip tekrar dene.")
        routeCache[url] = route

        if (route.kind == "m3u") {
            val channel = XtreamM3uStore.byId(appContext, route.id)
                ?: throw ErrorLoadingException("Bu M3U kanalı artık listede bulunmuyor.")
            route = route.copy(title = channel.name, poster = channel.logo, directSource = "")
            routeCache[url] = route
            XtreamSavedItemStore.recordHistory(
                appContext,
                XtreamSavedItem("", "m3u", channel.id, route.extension, channel.name, channel.logo)
            )
            return newLiveStreamLoadResponse(route.title, url, encodeRoute(route)) {
                posterUrl = route.poster.takeIf { it.isNotBlank() }
            }
        }

        val profile = XtreamProfileStore.byId(appContext, route.profileId)
            ?: throw ErrorLoadingException("Bu içeriğin bağlı olduğu IPTV profili silinmiş.")
        XtreamSavedItemStore.recordHistory(
            appContext,
            XtreamSavedItem(route.profileId, route.kind, route.id, route.extension, route.title, route.poster)
        )

        return when (route.kind) {
            "live" -> {
                val epg = epgSummary(profile, route.id)
                newLiveStreamLoadResponse(route.title, url, encodeRoute(route)) {
                    posterUrl = route.poster.takeIf { it.isNotBlank() }
                    plot = epg
                }
            }
            "movie" -> {
                val root = apiObject(profile, "get_vod_info", mapOf("vod_id" to route.id))
                val info = root.optJSONObject("info") ?: JSONObject()
                val movieData = root.optJSONObject("movie_data") ?: JSONObject()
                val title = jsonText(info, "name", "title").ifBlank { route.title }
                val poster = jsonText(info, "movie_image", "cover_big", "cover", "stream_icon")
                    .ifBlank { route.poster }
                val plot = jsonText(info, "plot", "description")
                val year = jsonText(info, "releasedate", "releaseDate", "year")
                    .let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
                val extension = jsonText(movieData, "container_extension")
                    .ifBlank { route.extension }.lowercase().removePrefix(".")
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp4"
                val updated = route.copy(
                    title = title,
                    poster = poster,
                    extension = extension,
                    directSource = ""
                )
                routeCache[url] = updated
                newMovieLoadResponse(title, url, TvType.Movie, encodeRoute(updated)) {
                    posterUrl = poster.takeIf { it.isNotBlank() }
                    this.plot = plot.takeIf { it.isNotBlank() }
                    this.year = year
                    val genres = jsonText(info, "genre").split(',', '|').map { it.trim() }.filter { it.isNotBlank() }
                    if (genres.isNotEmpty()) this.tags = genres
                }
            }
            "series" -> {
                val root = apiObject(profile, "get_series_info", mapOf("series_id" to route.id))
                val info = root.optJSONObject("info") ?: JSONObject()
                val title = jsonText(info, "name", "title").ifBlank { route.title }
                val poster = jsonText(info, "cover", "cover_big", "movie_image").ifBlank { route.poster }
                val plot = jsonText(info, "plot", "description")
                val year = jsonText(info, "releaseDate", "release_date", "year")
                    .let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
                val episodesObject = root.optJSONObject("episodes") ?: JSONObject()
                val episodes = mutableListOf<Episode>()
                val seasonKeys = episodesObject.keys()
                while (seasonKeys.hasNext()) {
                    val seasonKey = seasonKeys.next()
                    val seasonArray = episodesObject.optJSONArray(seasonKey) ?: continue
                    val seasonNumber = seasonKey.toIntOrNull() ?: 1
                    for (index in 0 until seasonArray.length()) {
                        val item = seasonArray.optJSONObject(index) ?: continue
                        val episodeId = jsonText(item, "id", "stream_id")
                        if (!episodeId.matches(Regex("[A-Za-z0-9_-]+"))) continue
                        val episodeNumber = jsonText(item, "episode_num", "episode")
                            .toIntOrNull() ?: (index + 1)
                        val episodeTitle = jsonText(item, "title", "name")
                            .ifBlank { "Bölüm " + episodeNumber }
                        val episodeInfo = item.optJSONObject("info") ?: JSONObject()
                        val episodePoster = jsonText(episodeInfo, "movie_image", "cover_big")
                            .ifBlank { poster }
                        val extension = jsonText(item, "container_extension")
                            .ifBlank { "mp4" }.lowercase().removePrefix(".")
                            .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "mp4"
                        val episodeRoute = Route(
                            profileId = profile.id,
                            kind = "vod",
                            id = episodeId,
                            extension = extension,
                            title = episodeTitle,
                            poster = episodePoster,
                            directSource = ""
                        )
                        episodes.add(newEpisode(encodeRoute(episodeRoute)) {
                            name = episodeTitle
                            season = seasonNumber
                            episode = episodeNumber
                            posterUrl = episodePoster.takeIf { it.isNotBlank() }
                            description = jsonText(episodeInfo, "plot", "description")
                        })
                    }
                }
                if (episodes.isEmpty()) {
                    throw ErrorLoadingException("Bu dizinin bölüm listesi sunucudan alınamadı.")
                }
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    posterUrl = poster.takeIf { it.isNotBlank() }
                    this.plot = plot.takeIf { it.isNotBlank() }
                    this.year = year
                    val genres = jsonText(info, "genre").split(',', '|').map { it.trim() }.filter { it.isNotBlank() }
                    if (genres.isNotEmpty()) this.tags = genres
                }
            }
            else -> throw ErrorLoadingException("Desteklenmeyen Xtream içerik türü: " + route.kind)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val route = parseRoute(data) ?: return false
        if (route.kind != "m3u") {
            XtreamSavedItemStore.recordHistory(
                appContext,
                XtreamSavedItem(
                    route.profileId, route.kind, route.id,
                    route.extension, route.title, route.poster
                )
            )
        }

        if (route.kind == "m3u") {
            val channel = XtreamM3uStore.byId(appContext, route.id)
            val directUrl = channel?.url ?: route.directSource
            val streamUri = runCatching { URI(directUrl) }.getOrNull() ?: return false
            if (streamUri.scheme !in setOf("http", "https") || streamUri.host.isNullOrBlank()) return false
            val isHls = streamUri.path.orEmpty().endsWith(".m3u8", true) ||
                streamUri.rawQuery.orEmpty().contains(".m3u8", true)
            val referer = streamUri.scheme + "://" + streamUri.authority + "/"
            callback(
                newExtractorLink(
                    source = name,
                    name = route.title + if (isHls) " (HLS)" else " (M3U)",
                    url = directUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to referer,
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                }
            )
            return true
        }

        val profile = XtreamProfileStore.byId(appContext, route.profileId) ?: return false
        val user = Uri.encode(profile.username)
        val password = Uri.encode(profile.password)

        val bases = mediaServerBases(profile)
        val isLive = route.kind == "live"
        val mediaFolder = if (isLive) "live" else "movie"
        val extensions = if (isLive) {
            allowedLiveExtensions(profile, route.extension)
        } else {
            listOf(route.extension.ifBlank { "mp4" }).distinct()
        }
        val urls = linkedMapOf<String, String>()

        for (base in bases) {
            val baseReferer = base.trimEnd('/') + "/"
            for (extension in extensions) {
                urls.putIfAbsent(
                    baseReferer.trimEnd('/') + "/" + mediaFolder + "/" + user + "/" +
                        password + "/" + route.id + "." + extension,
                    baseReferer
                )
            }
            if (isLive) {
                urls.putIfAbsent(
                    baseReferer.trimEnd('/') + "/" + mediaFolder + "/" + user + "/" +
                        password + "/" + route.id,
                    baseReferer
                )
            }
        }

        urls.forEach { (streamUrl, referer) ->
            val cleanUrl = streamUrl.substringBefore("?").substringBefore("#")
            val isHls = cleanUrl.endsWith(".m3u8", true)
            val label = when {
                isHls -> "HLS"
                cleanUrl.endsWith(".ts", true) -> "TS"
                cleanUrl.endsWith(".mp4", true) -> "MP4"
                else -> "Otomatik"
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = route.title + " (" + label + ")",
                    url = streamUrl,
                    type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    quality = Qualities.Unknown.value
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to referer,
                        "Accept" to "*/*",
                        "Connection" to "keep-alive"
                    )
                }
            )
        }
        return urls.isNotEmpty()
    }
}
