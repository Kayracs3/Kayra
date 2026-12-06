package com.Kayracs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.io.IOException
import javax.net.ssl.SSLException
import java.util.UUID

internal data class XtreamProfile(
    val id: String,
    val name: String,
    val server: String,
    val username: String,
    val password: String
)

internal object XtreamProfileStore {
    private const val PREFS = "kayra_xtream_iptv_profiles"
    private const val PROFILES_KEY = "profiles"
    private const val ACTIVE_KEY = "active_profile"

    @Volatile private var applicationContext: Context? = null

    fun initialize(context: Context) {
        applicationContext = context.applicationContext
    }

    fun context(): Context = applicationContext
        ?: throw IllegalStateException("Xtream IPTV profilleri henüz başlatılmadı.")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<XtreamProfile> {
        val preferences = prefs(context)
        val stored = preferences.getString(PROFILES_KEY, null) ?: "[]"
        val raw = if (stored.startsWith(XtreamSecureStorage.PREFIX)) {
            try {
                XtreamSecureStorage.decrypt(context, stored)
            } catch (error: Exception) {
                throw IllegalStateException(
                    "IPTV profilleri çözülemedi. Cihazın Android Keystore anahtarı değişmiş veya sıfırlanmış olabilir.",
                    error
                )
            }
        } else {
            // Migrate previously saved plaintext profiles without deleting or re-entering them.
            runCatching { JSONArray(stored) }.getOrElse {
                throw IllegalStateException("Kayıtlı IPTV profil verisi okunamıyor.", it)
            }
            if (stored != "[]") {
                val encrypted = XtreamSecureStorage.encrypt(context, stored)
                if (!preferences.edit().putString(PROFILES_KEY, encrypted).commit()) {
                    throw IllegalStateException("IPTV profilleri güvenli alana taşınamadı.")
                }
            }
            stored
        }

        val array = try {
            JSONArray(raw)
        } catch (error: Exception) {
            throw IllegalStateException("IPTV profil verisi geçersiz.", error)
        }
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                val server = item.optString("server").takeIf { it.isNotBlank() } ?: continue
                val username = item.optString("username").takeIf { it.isNotBlank() } ?: continue
                val password = item.optString("password").takeIf { it.isNotBlank() } ?: continue
                add(XtreamProfile(id, name, server, username, password))
            }
        }
    }

    fun activeId(context: Context): String? =
        prefs(context).getString(ACTIVE_KEY, null)

    fun active(context: Context): XtreamProfile? {
        val profiles = all(context)
        val activeId = activeId(context)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    }

    fun byId(context: Context, id: String): XtreamProfile? =
        all(context).firstOrNull { it.id == id }

    fun save(context: Context, profiles: List<XtreamProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("server", profile.server)
                    .put("username", profile.username)
                    .put("password", profile.password)
            )
        }
        val encrypted = XtreamSecureStorage.encrypt(context, array.toString())
        if (!prefs(context).edit().putString(PROFILES_KEY, encrypted).commit()) {
            throw IllegalStateException("IPTV profilleri güvenli alana kaydedilemedi.")
        }
    }

    fun setActive(context: Context, id: String) {
        prefs(context).edit().putString(ACTIVE_KEY, id).apply()
    }

    fun delete(context: Context, id: String) {
        val remaining = all(context).filterNot { it.id == id }
        save(context, remaining)
        if (activeId(context) == id) {
            prefs(context).edit()
                .putString(ACTIVE_KEY, remaining.firstOrNull()?.id)
                .apply()
        }
    }

    internal data class ParsedConnection(
        val server: String,
        val username: String,
        val password: String,
        val streamId: String? = null
    )

    /**
     * Path formats:
     *   https://host/user/password
     *   https://host/user/password/streamId
     *   https://host/live/user/password/streamId.ts
     * The first two credential segments are used; trailing channel IDs are not passwords.
     */
    fun parseConnectionUrl(raw: String): ParsedConnection? {
        return runCatching {
            val value = raw.trim().let { if (it.contains("://")) it else "http://$it" }
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.rawUserInfo != null) {
                return null
            }

            val queryValues = uri.rawQuery.orEmpty()
                .split("&")
                .filter { it.isNotBlank() }
                .associate { part ->
                    URLDecoder.decode(part.substringBefore("="), "UTF-8") to
                        URLDecoder.decode(part.substringAfter("=", ""), "UTF-8")
                }
            val queryUser = queryValues["username"]?.takeIf { it.isNotBlank() }
            val queryPassword = queryValues["password"]?.takeIf { it.isNotBlank() }
            if (queryUser != null && queryPassword != null) {
                var basePath = uri.path.orEmpty().trimEnd('/')
                if (basePath.lowercase().endsWith("/player_api.php")) {
                    basePath = basePath.dropLast("/player_api.php".length)
                } else if (basePath.lowercase().endsWith("/get.php")) {
                    basePath = basePath.dropLast("/get.php".length)
                }
                val server = URI(scheme, null, uri.host, uri.port, basePath, null, null)
                    .toASCIIString().trimEnd('/')
                return ParsedConnection(server, queryUser, queryPassword)
            }

            val parts = uri.rawPath.orEmpty().split("/").filter { it.isNotBlank() }
            val routePrefixIndex = parts.indexOfFirst {
                it.lowercase() in setOf("live", "movie", "series", "timeshift")
            }
            val credentialStart = if (routePrefixIndex >= 0) routePrefixIndex + 1 else 0
            if (parts.size < credentialStart + 2) return null

            val username = URLDecoder.decode(parts[credentialStart], "UTF-8")
            val password = URLDecoder.decode(parts[credentialStart + 1], "UTF-8")
            if (username.isBlank() || password.isBlank() ||
                username.endsWith(".php", true) || password.endsWith(".php", true)
            ) return null

            val prefix = if (routePrefixIndex >= 0) parts.take(routePrefixIndex) else emptyList()
            val basePath = if (prefix.isEmpty()) "" else "/" + prefix.joinToString("/")
            val server = URI(scheme, null, uri.host, uri.port, basePath, null, null)
                .toASCIIString().trimEnd('/')
            val streamId = parts.getOrNull(credentialStart + 2)?.takeIf { it.isNotBlank() }

            ParsedConnection(server, username, password, streamId)
        }.getOrNull()
    }

    fun credentialsFromUrl(raw: String): Pair<String?, String?> {
        val parsed = parseConnectionUrl(raw) ?: return null to null
        return parsed.username to parsed.password
    }

    fun normalizeServer(raw: String): String? {
        val value = raw.trim()
        if (value.isBlank()) return null
        val parsed = parseConnectionUrl(value)
        if (parsed != null) return parsed.server

        var normalized = value
        if (!normalized.contains("://")) normalized = "http://$normalized"
        normalized = normalized.substringBefore("#").substringBefore("?").trimEnd('/')
        return runCatching {
            val uri = URI(normalized)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https") ||
                uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null
            ) return null

            var path = uri.path.orEmpty().trimEnd('/')
            val lowerPath = path.lowercase()
            when {
                lowerPath.endsWith("/player_api.php") ->
                    path = path.dropLast("/player_api.php".length)
                lowerPath.endsWith("/get.php") ->
                    path = path.dropLast("/get.php".length)
            }

            URI(scheme, null, uri.host, uri.port, path.trimEnd('/'), null, null)
                .toASCIIString().trimEnd('/')
        }.getOrNull()
    }
}


internal data class XtreamM3uChannel(
    val id: String,
    val name: String,
    val url: String,
    val logo: String,
    val group: String,
    val sourceId: String = ""
)

internal object XtreamM3uStore {
    private const val PREFS = "kayra_xtream_iptv_profiles"
    private const val CHANNELS_KEY = "manual_m3u_channels"

    fun all(context: Context): List<XtreamM3uChannel> {
        val preferences = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = preferences.getString(CHANNELS_KEY, null) ?: "[]"
        val raw = if (stored.startsWith(XtreamSecureStorage.PREFIX)) {
            XtreamSecureStorage.decrypt(context, stored)
        } else {
            runCatching { JSONArray(stored) }.getOrElse {
                throw IllegalStateException("Kayıtlı M3U verisi okunamıyor.", it)
            }
            if (stored != "[]") {
                val encrypted = XtreamSecureStorage.encrypt(context, stored)
                if (!preferences.edit().putString(CHANNELS_KEY, encrypted).commit()) {
                    throw IllegalStateException("M3U listesi güvenli alana taşınamadı.")
                }
            }
            stored
        }
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val url = item.optString("url").takeIf {
                        it.startsWith("http://", true) || it.startsWith("https://", true)
                    } ?: continue
                    add(
                        XtreamM3uChannel(
                            id = id,
                            name = name,
                            url = url,
                            logo = item.optString("logo"),
                            group = item.optString("group").ifBlank { "Kendi M3U" },
                            sourceId = item.optString("sourceId")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, channels: List<XtreamM3uChannel>) {
        val array = JSONArray()
        channels.forEach { channel ->
            array.put(
                JSONObject()
                    .put("id", channel.id)
                    .put("name", channel.name)
                    .put("url", channel.url)
                    .put("logo", channel.logo)
                    .put("group", channel.group)
                    .put("sourceId", channel.sourceId)
            )
        }
        val encrypted = XtreamSecureStorage.encrypt(context, array.toString())
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(CHANNELS_KEY, encrypted)
            .commit()
    }

    fun byId(context: Context, id: String): XtreamM3uChannel? =
        all(context).firstOrNull { it.id == id }

    fun importPlaylist(context: Context, playlist: String, sourceId: String = ""): Int {
        if (playlist.length > 10 * 1024 * 1024) {
            throw IllegalArgumentException("M3U listesi 10 MB sınırını aşıyor.")
        }

        val imported = mutableListOf<XtreamM3uChannel>()
        var pendingName = ""
        var pendingLogo = ""
        var pendingGroup = "İçe Aktarılan M3U"

        fun attribute(line: String, name: String): String {
            val pattern = Regex(Regex.escape(name) + "=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
            return pattern.find(line)?.groupValues?.getOrNull(1).orEmpty()
        }

        for (rawLine in playlist.lineSequence()) {
            if (imported.size >= 5000) break
            val line = rawLine.trim().removePrefix("\uFEFF")
            when {
                line.startsWith("#EXTINF", true) -> {
                    val comma = line.indexOf(',')
                    pendingName = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    pendingLogo = attribute(line, "tvg-logo")
                    pendingGroup = attribute(line, "group-title").ifBlank { "İçe Aktarılan M3U" }
                    if (pendingName.isBlank()) {
                        pendingName = attribute(line, "tvg-name")
                    }
                }
                line.isBlank() || line.startsWith("#") -> Unit
                line.startsWith("http://", true) || line.startsWith("https://", true) -> {
                    val uri = runCatching { URI(line) }.getOrNull()
                    if (uri != null && uri.host != null) {
                        val name = pendingName.ifBlank {
                            uri.path.orEmpty().substringAfterLast('/').substringBefore('?')
                                .ifBlank { uri.host.orEmpty() }
                        }
                        val identity = line + "|" + name
                        imported.add(
                            XtreamM3uChannel(
                                id = UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8)).toString(),
                                name = name,
                                url = line,
                                logo = pendingLogo,
                                group = pendingGroup,
                                sourceId = sourceId
                            )
                        )
                    }
                    pendingName = ""
                    pendingLogo = ""
                    pendingGroup = "İçe Aktarılan M3U"
                }
            }
        }

        if (imported.isEmpty()) {
            throw IllegalArgumentException("Geçerli kanal bulunamadı. M3U / M3U Plus biçimini kontrol et.")
        }
        val retained = all(context).filterNot {
            sourceId.isNotBlank() && it.sourceId == sourceId
        }
        val merged = retained.associateBy { it.id }.toMutableMap()
        imported.forEach { merged[it.id] = it }
        save(context, merged.values.toList())
        return imported.size
    }

    fun upsert(context: Context, channel: XtreamM3uChannel) {
        val channels = all(context).toMutableList()
        val index = channels.indexOfFirst { it.id == channel.id }
        if (index >= 0) channels[index] = channel else channels.add(channel)
        save(context, channels)
    }

    fun delete(context: Context, id: String) {
        save(context, all(context).filterNot { it.id == id })
    }

    fun deleteSource(context: Context, sourceId: String) {
        save(context, all(context).filterNot { it.sourceId == sourceId })
    }
}


internal object XtreamHomeCategoryStore {
    private const val PREFS = "kayra_xtream_iptv_profiles"
    private const val HIDDEN_KEY = "hidden_home_categories"
    private const val CACHE_KEY = "home_category_cache"

    fun xtreamKey(name: String): String = "xtream:$name"
    fun m3uKey(group: String): String = "m3u:$group"

    fun hidden(context: Context): Set<String> =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(HIDDEN_KEY, emptySet())
            ?.toSet()
            ?: emptySet()

    fun isVisible(context: Context, key: String): Boolean =
        key !in hidden(context)

    fun saveHidden(context: Context, keys: Set<String>) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(HIDDEN_KEY, HashSet(keys))
            .apply()
    }

    /**
     * The settings screen reads the category names that the provider itself
     * successfully used to build the home page. This avoids a second,
     * potentially incompatible API request from the settings activity.
     */
    fun cachedXtream(context: Context, profileId: String): List<String> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CACHE_KEY, "{}")
            ?: "{}"
        return runCatching {
            val array = JSONObject(raw).optJSONArray(profileId) ?: return emptyList()
            buildList {
                for (index in 0 until array.length()) {
                    val name = array.optString(index).trim()
                    if (name.isNotBlank() && name !in this) add(name)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun rememberXtream(context: Context, profileId: String, names: Collection<String>) {
        val cleanNames = names.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        if (profileId.isBlank() || cleanNames.isEmpty()) return

        val preferences = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val root = runCatching {
            JSONObject(preferences.getString(CACHE_KEY, "{}") ?: "{}")
        }.getOrDefault(JSONObject())
        root.put(profileId, JSONArray(cleanNames))
        preferences.edit().putString(CACHE_KEY, root.toString()).apply()
    }
}

internal object XtreamProfileSettings {
    fun show(context: Context) {
        val profiles = XtreamProfileStore.all(context)
        val activeId = XtreamProfileStore.activeId(context)
        val profileLabels = profiles.map { profile ->
            val marker = if (profile.id == activeId) "✓ " else ""
            val host = runCatching { URI(profile.server).host }.getOrNull().orEmpty()
            "$marker${profile.name}  •  $host"
        }
        val labels = (profileLabels + "⚙ Ana Sayfa Kategorileri").toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Xtream IPTV • Profiller")
            .setItems(labels) { _, index ->
                if (index < profiles.size) {
                    profiles.getOrNull(index)?.let { showProfileActions(context, it) }
                } else {
                    showHomeCategorySettings(context)
                }
            }
            .setPositiveButton("Profil Ekle") { _, _ ->
                showEditor(context, null)
            }
            .setNeutralButton("M3U Listem") { _, _ ->
                showM3uManager(context)
            }
            .setNegativeButton("Kapat", null)
            .show()
    }


    private fun showHomeCategorySettings(context: Context) {
        val categories = LinkedHashMap<String, String>()
        val profile = XtreamProfileStore.active(context)
        val cachedXtream = profile?.let {
            XtreamHomeCategoryStore.cachedXtream(context, it.id)
        }.orEmpty()

        // First show the exact categories already used by the provider's home page.
        cachedXtream.forEach { name ->
            categories[XtreamHomeCategoryStore.xtreamKey(name)] = "Canlı TV • $name"
        }
        addM3uCategories(context, categories)

        if (cachedXtream.isNotEmpty() || profile == null) {
            showHomeCategoryDialog(context, categories, null)
            return
        }

        // No home-page cache exists yet (for example, settings were opened
        // before the first catalogue load). Fetch once and cache the result.
        Toast.makeText(context, "Ana sayfa kategorileri yükleniyor...", Toast.LENGTH_SHORT).show()
        Thread({
            var loadError: String? = null
            try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String): String {
                    val endpoint = profile.server.trimEnd('/') +
                        "/player_api.php?$credentials&action=${URLEncoder.encode(action, "UTF-8")}"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            throw IllegalStateException("$action HTTP $code yanıtı verdi.")
                        }
                        body.removePrefix("\uFEFF")
                    } finally {
                        connection.disconnect()
                    }
                }

                fun responseArray(raw: String, keys: List<String>): JSONArray? {
                    runCatching { JSONArray(raw) }.getOrNull()?.let { return it }
                    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
                    val containers = mutableListOf<JSONObject>()
                    containers.add(root)
                    root.optJSONObject("data")?.let(containers::add)
                    root.optJSONObject("result")?.let(containers::add)
                    root.optJSONObject("response")?.let(containers::add)
                    for (container in containers) {
                        for (key in keys) {
                            container.optJSONArray(key)?.let { return it }
                        }
                    }
                    root.optJSONArray("data")?.let { return it }
                    root.optJSONArray("result")?.let { return it }
                    return null
                }

                val categoryNamesById = LinkedHashMap<String, String>()
                val categoryRaw = runCatching { request("get_live_categories") }.getOrNull()
                val categoryArray = categoryRaw?.let {
                    responseArray(it, listOf("categories", "data", "results", "result", "items"))
                }
                if (categoryArray != null) {
                    for (index in 0 until categoryArray.length()) {
                        val item = categoryArray.optJSONObject(index) ?: continue
                        val id = item.optString("category_id")
                            .ifBlank { item.optString("id") }
                            .trim()
                        val name = item.optString("category_name")
                            .ifBlank { item.optString("name") }
                            .ifBlank { item.optString("title") }
                            .trim()
                        if (id.isNotBlank() && name.isNotBlank()) categoryNamesById[id] = name
                    }
                }

                val streams = responseArray(
                    request("get_live_streams"),
                    listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
                ) ?: throw IllegalStateException("Sunucu canlı kanal listesi döndürmedi.")

                val displayedCategories = LinkedHashSet<String>()
                for (index in 0 until streams.length()) {
                    val item = streams.optJSONObject(index) ?: continue
                    val categoryId = item.optString("category_id").trim()
                    displayedCategories.add(categoryNamesById[categoryId] ?: "Canlı TV")
                }
                val effectiveNames = displayedCategories.ifEmpty {
                    LinkedHashSet(categoryNamesById.values)
                }
                XtreamHomeCategoryStore.rememberXtream(context, profile.id, effectiveNames)
                effectiveNames.forEach { name ->
                    categories[XtreamHomeCategoryStore.xtreamKey(name)] = "Canlı TV • $name"
                }
            } catch (error: Exception) {
                loadError = error.message ?: "Canlı TV kategorileri sunucudan alınamadı."
            }

            addM3uCategories(context, categories)
            showHomeCategoryDialog(context, categories, loadError)
        }, "XtreamHomeCategorySettings").apply {
            isDaemon = true
            start()
        }
    }

    private fun addM3uCategories(
        context: Context,
        categories: MutableMap<String, String>
    ) {
        XtreamM3uStore.all(context)
            .map { it.group.ifBlank { "Kendi M3U" } }
            .distinct()
            .forEach { group ->
                categories[XtreamHomeCategoryStore.m3uKey(group)] = "M3U • $group"
            }
    }

    private fun showHomeCategoryDialog(
        context: Context,
        categories: Map<String, String>,
        loadError: String?
    ) {
        Handler(Looper.getMainLooper()).post {
            if (categories.isEmpty()) {
                val message = loadError
                    ?: "Henüz kategori bulunamadı. Önce Xtream IPTV ana sayfasını bir kez açıp kanalların yüklenmesini sağla."
                AlertDialog.Builder(context)
                    .setTitle("Ana Sayfa Kategorileri")
                    .setMessage(message)
                    .setPositiveButton("Tamam", null)
                    .show()
                return@post
            }

            val entries = categories.entries.sortedBy { it.value.lowercase() }
            val keys = entries.map { it.key }
            val hiddenBefore = XtreamHomeCategoryStore.hidden(context)
            val checkboxes = mutableListOf<CheckBox>()

            // Use an explicit scrollable checkbox layout instead of the
            // platform multi-choice list: some Android TV themes show the
            // item count/title but fail to render the list rows.
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(20, 8, 20, 8)
            }
            val hint = TextView(context).apply {
                text = "İşaretli kategoriler ana sayfada görünür. İşaretini kaldırdıkların gizlenir; kanallar silinmez."
                textSize = 14f
                setPadding(4, 8, 4, 16)
            }
            content.addView(
                hint,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val setAllCategoriesVisible: (Boolean) -> Unit = { visible ->
                val hidden = hiddenBefore.filterNot { it in keys.toSet() }.toMutableSet()
                if (!visible) hidden.addAll(keys)
                XtreamHomeCategoryStore.saveHidden(context, hidden)
                checkboxes.forEach { it.isChecked = visible }
                Toast.makeText(
                    context,
                    if (visible) {
                        "Bu listedeki tüm kategoriler gösterilecek."
                    } else {
                        "Bu listedeki tüm kategoriler gizlenecek."
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }

            val bulkActions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, 12)
            }
            bulkActions.addView(
                Button(context).apply {
                    text = "Tümünü Göster"
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { setAllCategoriesVisible(true) }
                },
                LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginEnd = 8 }
            )
            bulkActions.addView(
                Button(context).apply {
                    text = "Tümünü Gizle"
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { setAllCategoriesVisible(false) }
                },
                LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )
            content.addView(
                bulkActions,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            entries.forEach { entry ->
                val checkbox = CheckBox(context).apply {
                    text = entry.value
                    textSize = 16f
                    isChecked = entry.key !in hiddenBefore
                    isFocusable = true
                    isClickable = true
                    setPadding(4, 8, 4, 8)
                }
                checkboxes.add(checkbox)
                content.addView(
                    checkbox,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            val scroll = ScrollView(context).apply {
                isFillViewport = true
                addView(
                    content,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            }

            val dialog = AlertDialog.Builder(context)
                .setTitle("Ana Sayfa Kategorileri • ${keys.size}")
                .setView(scroll)
                .setPositiveButton("Kaydet", null)
                .setNegativeButton("İptal", null)
                .create()

            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val hidden = hiddenBefore.filterNot { it in keys.toSet() }.toMutableSet()
                    keys.forEachIndexed { index, key ->
                        if (!checkboxes[index].isChecked) hidden.add(key)
                    }
                    XtreamHomeCategoryStore.saveHidden(context, hidden)
                    Toast.makeText(
                        context,
                        "Ana sayfa kategori ayarları kaydedildi.",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }


    private fun showProfileActions(context: Context, profile: XtreamProfile) {
        val options = arrayOf(
            if (XtreamProfileStore.activeId(context) == profile.id) "Aktif profil (seçili)" else "Bu profili aktif et",
            "Profili düzenle",
            "Profili sil",
            "Abonelik bilgileri",
            "Bağlantıyı test et"
        )

        AlertDialog.Builder(context)
            .setTitle(profile.name)
            .setItems(options) { _, index ->
                when (index) {
                    0 -> {
                        XtreamProfileStore.setActive(context, profile.id)
                        Toast.makeText(context, "Aktif profil: ${profile.name}", Toast.LENGTH_SHORT).show()
                        show(context)
                    }
                    1 -> showEditor(context, profile)
                    2 -> confirmDelete(context, profile)
                    3 -> showAccountInfo(context, profile)
                    4 -> testConnection(context, profile)
                }
            }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }



    private fun showAccountInfo(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "Abonelik bilgileri sunucudan alınıyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"
                val endpoint = profile.server.trimEnd('/') + "/player_api.php?$credentials"
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 15000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                }

                val body = try {
                    val code = connection.responseCode
                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val responseBody = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    if (code !in 200..299) {
                        throw IllegalStateException("IPTV sunucusu HTTP $code yanıtı verdi.")
                    }
                    responseBody
                } finally {
                    connection.disconnect()
                }

                val root = runCatching { JSONObject(body.removePrefix("\uFEFF")) }.getOrElse {
                    throw IllegalStateException("Sunucu abonelik bilgilerini JSON biçiminde göndermedi.")
                }
                val info = root.optJSONObject("user_info")
                    ?: throw IllegalStateException("Sunucu user_info alanını göndermedi. Bu sağlayıcı abonelik ayrıntılarını desteklemiyor olabilir.")

                fun field(name: String): String {
                    val value = info.opt(name)
                    return if (value == null || value === JSONObject.NULL) "" else value.toString().trim()
                }

                val auth = field("auth")
                val status = field("status").ifBlank {
                    if (auth == "0" || auth.equals("false", true)) "Giriş reddedildi" else "Belirtilmiyor"
                }
                val expirationRaw = field("exp_date")
                val expiration = when {
                    expirationRaw.isBlank() || expirationRaw.equals("null", true) ->
                        "Süresiz / sunucu tarih bildirmedi"
                    expirationRaw.toLongOrNull() == 0L ->
                        "Tarih tanımlanmamış (sunucu 0 döndürdü)"
                    expirationRaw.toLongOrNull() != null -> {
                        val timestamp = expirationRaw.toLong()
                        val millis = if (timestamp >= 100000000000L) timestamp else timestamp * 1000L
                        runCatching {
                            SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale("tr", "TR"))
                                .format(Date(millis))
                        }.getOrDefault(expirationRaw)
                    }
                    else -> expirationRaw
                }

                val maxConnections = field("max_connections").ifBlank { "Belirtilmiyor" }
                val activeConnections = field("active_cons").ifBlank { "Belirtilmiyor" }
                val trial = when (field("is_trial")) {
                    "1" -> "Deneme hesabı"
                    "0" -> "Standart abonelik"
                    else -> "Belirtilmiyor"
                }

                buildString {
                    append("Hesap durumu: ").append(status)
                    append("\nBitiş tarihi: ").append(expiration)
                    append("\nAynı anda kullanılabilecek bağlantı: ").append(maxConnections)
                    append("\nŞu an kullanılan bağlantı: ").append(activeConnections)
                    append("\nAbonelik türü: ").append(trial)
                }
            } catch (_: UnknownHostException) {
                "Sunucu adresi bulunamadı. URL veya DNS hatalı."
            } catch (_: SocketTimeoutException) {
                "Sunucu zamanında yanıt vermedi."
            } catch (_: SSLException) {
                "HTTPS sertifika hatası. Sağlayıcının verdiği http/https adresini kontrol et."
            } catch (error: IllegalStateException) {
                error.message ?: "Abonelik bilgileri alınamadı."
            } catch (_: IOException) {
                "Sunucuya ağ bağlantısı kurulamadı."
            } catch (error: Exception) {
                "Abonelik bilgileri alınamadı (${error.javaClass.simpleName})."
            }

            Handler(Looper.getMainLooper()).post {
                AlertDialog.Builder(context)
                    .setTitle("Abonelik Bilgileri • ${profile.name}")
                    .setMessage(result + "\n\nNot: Bağlantı limiti, aynı anda açılabilen yayın sayısını belirtir.")
                    .setPositiveButton("Tamam", null)
                    .show()
            }
        }, "XtreamAccountInfo").apply {
            isDaemon = true
            start()
        }
    }

    private fun testConnection(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "Giriş ve IPTV kanal listeleri kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String?): String {
                    val suffix = if (action.isNullOrBlank()) "" else "&action=${URLEncoder.encode(action, "UTF-8")}"
                    val endpoint = profile.server.trimEnd('/') + "/player_api.php?$credentials$suffix"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            val safeBody = body
                                .replace(profile.username, "[kullanıcı]", ignoreCase = true)
                                .replace(profile.password, "[şifre]", ignoreCase = true)
                                .replace(Regex("\\s+"), " ")
                                .trim()
                                .take(180)
                            val endpointName = if (action.isNullOrBlank()) {
                                "Giriş isteği"
                            } else {
                                action
                            }
                            throw IllegalStateException(
                                "$endpointName HTTP $code yanıtı verdi." +
                                    if (safeBody.isNotBlank()) " Sunucu yanıtı: $safeBody" else ""
                            )
                        }
                        body
                    } finally {
                        connection.disconnect()
                    }
                }

                val loginBody = request(null).removePrefix("\uFEFF")
                val login = runCatching { JSONObject(loginBody) }.getOrElse {
                    throw IllegalStateException("Giriş yanıtı Xtream JSON değil; sunucu adresini kontrol et.")
                }
                val info = login.optJSONObject("user_info")
                    ?: throw IllegalStateException("Sunucu giriş yaptı ancak user_info alanı göndermedi.")
                val auth = info.opt("auth")?.toString()
                    ?: throw IllegalStateException("Sunucu auth bilgisi göndermedi; kullanıcı doğrulanamadı.")
                if (auth == "0" || auth.equals("false", true)) {
                    throw IllegalStateException("Kullanıcı adı veya şifre sunucu tarafından reddedildi.")
                }
                val accountStatus = info.optString("status", "").lowercase()
                if (accountStatus in setOf("disabled", "expired", "banned", "inactive", "blocked")) {
                    throw IllegalStateException("IPTV hesabı aktif değil: $accountStatus.")
                }

                fun countArray(raw: String, action: String): Int {
                    val root = runCatching { JSONArray(raw) }.getOrNull()
                    if (root != null) return root.length()
                    val objectRoot = runCatching { JSONObject(raw) }.getOrNull()
                        ?: throw IllegalStateException("$action JSON liste döndürmedi.")
                    val keys = when (action) {
                        "get_live_categories" -> listOf("categories", "data", "results", "result", "items")
                        else -> listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
                    }
                    for (key in keys) {
                        objectRoot.optJSONArray(key)?.let { return it.length() }
                        objectRoot.optJSONObject("data")?.optJSONArray(key)?.let { return it.length() }
                    }
                    val msg = objectRoot.optString("message").ifBlank { objectRoot.optString("error") }
                    throw IllegalStateException(
                        msg.ifBlank { "$action yanıtında kanal/kategori listesi bulunamadı." }
                    )
                }

                val categoriesCount = countArray(request("get_live_categories"), "get_live_categories")
                val channelsCount = countArray(request("get_live_streams"), "get_live_streams")
                if (channelsCount == 0) {
                    throw IllegalStateException("Giriş başarılı; ancak sunucu get_live_streams ile hiç kanal göndermedi.")
                }
                "Giriş başarılı. Canlı kategori: $categoriesCount, kanal: $channelsCount. Ana sayfa API'si yanıt veriyor."
            } catch (_: UnknownHostException) {
                "Sunucu adresi bulunamadı. URL veya DNS hatalı."
            } catch (_: SocketTimeoutException) {
                "Sunucu zamanında yanıt vermedi."
            } catch (_: SSLException) {
                "HTTPS sertifika hatası. Sağlayıcının verdiği http/https adresini kontrol et."
            } catch (error: IllegalStateException) {
                error.message ?: "IPTV bağlantısı doğrulanamadı."
            } catch (_: IOException) {
                "Sunucuya ağ bağlantısı kurulamadı."
            } catch (error: Exception) {
                "Bağlantı testi başarısız: ${error.javaClass.simpleName}."
            }

            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            }
        }, "XtreamConnectionTest").apply {
            isDaemon = true
            start()
        }
    }

    private fun confirmDelete(context: Context, profile: XtreamProfile) {
        AlertDialog.Builder(context)
            .setTitle("Profil silinsin mi?")
            .setMessage("\"${profile.name}\" hesabı ve cihazda saklanan giriş bilgileri silinecek.")
            .setPositiveButton("Sil") { _, _ ->
                XtreamProfileStore.delete(context, profile.id)
                Toast.makeText(context, "Profil silindi", Toast.LENGTH_SHORT).show()
                show(context)
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }


    private fun showM3uManager(context: Context) {
        val channels = XtreamM3uStore.all(context)
        val labels = listOf(
            "＋ M3U URL / Metin İçe Aktar",
            "🔄 Kaydedilen M3U Kaynaklarını Yönet",
            "＋ Tek Kanal Ekle",
            "📋 M3U'yu Kopyala"
        ) + channels.map { channel -> "${channel.group}  •  ${channel.name}" }

        AlertDialog.Builder(context)
            .setTitle("Kendi M3U Listem • ${channels.size} kanal")
            .setItems(labels.toTypedArray()) { _, index ->
                when (index) {
                    0 -> showM3uImportDialog(context)
                    1 -> showM3uSources(context)
                    2 -> showM3uEditor(context, null)
                    3 -> copyM3uToClipboard(context)
                    else -> channels.getOrNull(index - 4)?.let {
                        showM3uChannelActions(context, it)
                    }
                }
            }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }

    private fun downloadM3u(url: String): String {
        val uri = URI(url)
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            "M3U adresi http:// veya https:// ile başlamalı."
        }
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
            setRequestProperty("Accept", "*/*")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("M3U sunucusu HTTP " + code)
            val output = java.io.ByteArrayOutputStream()
            connection.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 10 * 1024 * 1024) {
                        throw IllegalStateException("M3U listesi 10 MB sınırını aşıyor.")
                    }
                    output.write(buffer, 0, count)
                }
            }
            String(output.toByteArray(), Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
    }

    private fun sourceIdForUrl(url: String): String =
        UUID.nameUUIDFromBytes(("kayra-m3u-source|" + url).toByteArray(Charsets.UTF_8)).toString()

    private fun sourceName(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault("").ifBlank { "M3U Kaynağı" }

    private fun importM3uUrl(context: Context, url: String): Int {
        val sourceId = sourceIdForUrl(url)
        val body = downloadM3u(url)
        val count = XtreamM3uStore.importPlaylist(context, body, sourceId)
        XtreamM3uSourceStore.upsert(
            context,
            XtreamM3uSource(
                id = sourceId,
                name = sourceName(url),
                url = url,
                lastUpdated = System.currentTimeMillis()
            )
        )
        return count
    }

    private fun showM3uSources(context: Context) {
        val sources = XtreamM3uSourceStore.all(context)
        if (sources.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("M3U Kaynakları")
                .setMessage("Henüz kaydedilmiş bir M3U URL'si yok. URL ile içe aktardığın listeler burada görünür.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }
        val dateFormat = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault())
        val labels = sources.map { source ->
            val count = XtreamM3uStore.all(context).count { it.sourceId == source.id }
            val date = if (source.lastUpdated > 0L) dateFormat.format(java.util.Date(source.lastUpdated)) else "Henüz yenilenmedi"
            source.name + " • " + count + " kanal • " + date
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Kaydedilen M3U Kaynakları")
            .setItems(labels) { _, index ->
                sources.getOrNull(index)?.let { showM3uSourceActions(context, it) }
            }
            .setPositiveButton("Tümünü Yenile") { _, _ ->
                refreshM3uSources(context, sources)
            }
            .setNegativeButton("Geri") { _, _ -> showM3uManager(context) }
            .show()
    }

    private fun showM3uSourceActions(context: Context, source: XtreamM3uSource) {
        val count = XtreamM3uStore.all(context).count { it.sourceId == source.id }
        AlertDialog.Builder(context)
            .setTitle(source.name)
            .setMessage("Sunucu: " + sourceName(source.url) + "\nKanal sayısı: " + count)
            .setPositiveButton("Şimdi Yenile") { _, _ ->
                refreshM3uSources(context, listOf(source))
            }
            .setNeutralButton("Kaynağı Sil") { _, _ ->
                AlertDialog.Builder(context)
                    .setTitle("M3U kaynağı silinsin mi?")
                    .setMessage("Bu kaynağın eklediği kanallar da silinecek. Diğer listeler etkilenmez.")
                    .setPositiveButton("Sil") { _, _ ->
                        XtreamM3uSourceStore.delete(context, source.id)
                        Toast.makeText(context, "M3U kaynağı ve kanalları silindi.", Toast.LENGTH_SHORT).show()
                        showM3uSources(context)
                    }
                    .setNegativeButton("Vazgeç", null)
                    .show()
            }
            .setNegativeButton("Geri") { _, _ -> showM3uSources(context) }
            .show()
    }

    private fun refreshM3uSources(context: Context, sources: List<XtreamM3uSource>) {
        if (sources.isEmpty()) return
        Toast.makeText(context, "M3U kaynakları yenileniyor...", Toast.LENGTH_SHORT).show()
        Thread({
            var refreshed = 0
            val failures = mutableListOf<String>()
            sources.forEach { source ->
                try {
                    val body = downloadM3u(source.url)
                    val count = XtreamM3uStore.importPlaylist(context, body, source.id)
                    XtreamM3uSourceStore.upsert(
                        context,
                        source.copy(lastUpdated = System.currentTimeMillis())
                    )
                    refreshed += count
                } catch (error: Exception) {
                    failures.add(source.name + ": " + (error.message ?: error.javaClass.simpleName))
                }
            }
            Handler(Looper.getMainLooper()).post {
                val message = if (failures.isEmpty()) {
                    "${sources.size} kaynak yenilendi. ${refreshed} kanal güncellendi."
                } else {
                    "${refreshed} kanal güncellendi. Hata: " + failures.take(2).joinToString(" • ")
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                showM3uSources(context)
            }
        }, "XtreamM3uRefresh").apply { isDaemon = true; start() }
    }

    private fun showM3uImportDialog(context: Context) {
        val field = EditText(context).apply {
            hint = "M3U URL'si veya #EXTM3U içeriği"
            minLines = 3
            maxLines = 8
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(36, 24, 36, 24)
        }
        val scroll = ScrollView(context).apply { addView(field) }
        val dialog = AlertDialog.Builder(context)
            .setTitle("M3U / M3U Plus İçe Aktar")
            .setMessage("Bir http(s) liste adresi veya dosyadan kopyaladığın M3U metnini yapıştır.")
            .setView(scroll)
            .setPositiveButton("İçe Aktar", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val input = field.text.toString().trim()
                if (input.isBlank()) {
                    Toast.makeText(context, "M3U adresi veya içeriği gir.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                dialog.dismiss()
                if (input.startsWith("http://", true) || input.startsWith("https://", true)) {
                    Toast.makeText(context, "M3U listesi indiriliyor...", Toast.LENGTH_SHORT).show()
                    Thread({
                        val result = runCatching { importM3uUrl(context, input) }
                        Handler(Looper.getMainLooper()).post {
                            result.onSuccess { count ->
                                Toast.makeText(context, count.toString() + " kanal içe aktarıldı. URL yenileme için kaydedildi.", Toast.LENGTH_LONG).show()
                                showM3uManager(context)
                            }.onFailure { error ->
                                Toast.makeText(context, error.message ?: "M3U içe aktarılamadı.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }, "XtreamM3uImport").apply { isDaemon = true; start() }
                } else {
                    val result = runCatching { XtreamM3uStore.importPlaylist(context, input) }
                    result.onSuccess { count ->
                        Toast.makeText(context, count.toString() + " kanal içe aktarıldı.", Toast.LENGTH_LONG).show()
                        showM3uManager(context)
                    }.onFailure { error ->
                        Toast.makeText(context, error.message ?: "M3U içeriği okunamadı.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun copyM3uToClipboard(context: Context) {
        val channels = XtreamM3uStore.all(context)
        if (channels.isEmpty()) {
            Toast.makeText(context, "Kopyalanacak M3U kanalı yok.", Toast.LENGTH_SHORT).show()
            return
        }

        fun m3uAttribute(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "'").replace("\r", " ").replace("\n", " ")

        val playlist = buildString {
            append("#EXTM3U\n")
            channels.forEach { channel ->
                append("#EXTINF:-1")
                append(" tvg-name=\"").append(m3uAttribute(channel.name)).append("\"")
                if (channel.logo.isNotBlank()) {
                    append(" tvg-logo=\"").append(m3uAttribute(channel.logo)).append("\"")
                }
                append(" group-title=\"").append(m3uAttribute(channel.group)).append("\"")
                append(",").append(channel.name).append("\n")
                append(channel.url).append("\n")
            }
        }

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Xtream IPTV M3U", playlist))
        Toast.makeText(context, "M3U listesi panoya kopyalandı.", Toast.LENGTH_LONG).show()
    }

    private fun showM3uChannelActions(context: Context, channel: XtreamM3uChannel) {
        AlertDialog.Builder(context)
            .setTitle(channel.name)
            .setItems(arrayOf("Düzenle", "Sil")) { _, index ->
                when (index) {
                    0 -> showM3uEditor(context, channel)
                    1 -> AlertDialog.Builder(context)
                        .setTitle("Kanal silinsin mi?")
                        .setMessage(channel.name)
                        .setPositiveButton("Sil") { _, _ ->
                            XtreamM3uStore.delete(context, channel.id)
                            showM3uManager(context)
                        }
                        .setNegativeButton("Vazgeç", null)
                        .show()
                }
            }
            .setNegativeButton("Geri") { _, _ -> showM3uManager(context) }
            .show()
    }

    private fun showM3uEditor(context: Context, existing: XtreamM3uChannel?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hintText: String, value: String, inputTypeValue: Int): EditText {
            val field = EditText(context).apply {
                hint = hintText
                setText(value)
                inputType = inputTypeValue
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            content.addView(field)
            return field
        }

        val nameField = addField(
            "Kanal adı",
            existing?.name.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        val urlField = addField(
            "Yayın URL'si (http:// veya https://)",
            existing?.url.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val logoField = addField(
            "Logo URL'si (isteğe bağlı)",
            existing?.logo.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val groupField = addField(
            "Liste / kategori adı",
            existing?.group ?: "Kendi M3U",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )

        val scroll = ScrollView(context).apply { addView(content) }
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "M3U Kanalı Ekle" else "M3U Kanalını Düzenle")
            .setView(scroll)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val channelName = nameField.text.toString().trim()
                val streamUrl = urlField.text.toString().trim()
                val logoUrl = logoField.text.toString().trim()
                val groupName = groupField.text.toString().trim().ifBlank { "Kendi M3U" }
                val uri = runCatching { URI(streamUrl) }.getOrNull()
                val logoUri = if (logoUrl.isBlank()) null else runCatching { URI(logoUrl) }.getOrNull()

                val error = when {
                    channelName.isBlank() -> "Kanal adı gir."
                    uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ->
                        "Geçerli bir http:// veya https:// yayın URL'si gir."
                    logoUrl.isNotBlank() &&
                        (logoUri == null || logoUri.scheme !in setOf("http", "https") || logoUri.host.isNullOrBlank()) ->
                        "Logo URL'si geçerli bir http:// veya https:// adresi olmalı."
                    else -> null
                }
                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                XtreamM3uStore.upsert(
                    context,
                    XtreamM3uChannel(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = channelName,
                        url = streamUrl,
                        logo = logoUrl,
                        group = groupName,
                        sourceId = existing?.sourceId.orEmpty()
                    )
                )
                dialog.dismiss()
                Toast.makeText(context, "M3U kanalı kaydedildi.", Toast.LENGTH_SHORT).show()
                showM3uManager(context)
            }
        }
        dialog.show()
    }

    private fun showEditor(context: Context, existing: XtreamProfile?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hintText: String, value: String, inputTypeValue: Int): EditText {
            val field = EditText(context).apply {
                hint = hintText
                setText(value)
                inputType = inputTypeValue
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            content.addView(field)
            return field
        }

        val nameField = addField(
            "Profil adı (ör. Ev / Spor)",
            existing?.name.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        val serverField = addField(
            "Sunucu veya tam Xtream URL'si (tek parça bağlantı yapıştırabilirsin)",
            existing?.server.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val usernameField = addField(
            "Kullanıcı adı",
            existing?.username.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
        )
        val passwordField = addField(
            "Şifre",
            existing?.password.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )

        serverField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val parsed = XtreamProfileStore.parseConnectionUrl(s?.toString().orEmpty()) ?: return
                if (usernameField.text.isNullOrBlank()) usernameField.setText(parsed.username)
                if (passwordField.text.isNullOrBlank()) passwordField.setText(parsed.password)
            }
        })

        val scroll = ScrollView(context).apply {
            addView(content)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Yeni IPTV Profili" else "Profili Düzenle")
            .setView(scroll)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawServer = serverField.text.toString().trim()
                val parsedConnection = XtreamProfileStore.parseConnectionUrl(rawServer)
                val server = XtreamProfileStore.normalizeServer(rawServer)
                val profileName = nameField.text.toString().trim().ifBlank {
                    runCatching { URI(server.orEmpty()).host.orEmpty() }.getOrDefault("")
                }
                val username = usernameField.text.toString().trim()
                    .ifBlank { parsedConnection?.username.orEmpty() }
                val password = passwordField.text.toString()
                    .ifBlank { parsedConnection?.password.orEmpty() }

                val error = when {
                    profileName.isBlank() -> "Profil adı otomatik oluşturulamadı; profil adı gir."
                    server == null -> "Geçerli bir http:// veya https:// sunucu adresi gir."
                    username.isBlank() -> "Kullanıcı adı gir."
                    password.isBlank() -> "Şifre gir."
                    else -> null
                }

                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val saved = XtreamProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = profileName,
                    server = server!!,
                    username = username,
                    password = password
                )
                val profiles = XtreamProfileStore.all(context).toMutableList()
                val oldIndex = profiles.indexOfFirst { it.id == saved.id }
                if (oldIndex >= 0) profiles[oldIndex] = saved else profiles.add(saved)
                XtreamProfileStore.save(context, profiles)

                if (XtreamProfileStore.activeId(context).isNullOrBlank()) {
                    XtreamProfileStore.setActive(context, saved.id)
                }

                dialog.dismiss()
                Toast.makeText(context, "Profil kaydedildi", Toast.LENGTH_SHORT).show()
                show(context)
            }
        }
        dialog.show()
    }
}
