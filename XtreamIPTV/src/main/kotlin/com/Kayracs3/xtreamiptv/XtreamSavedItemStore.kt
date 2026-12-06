package com.Kayracs3.xtreamiptv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class XtreamSavedItem(
    val profileId: String,
    val kind: String,
    val id: String,
    val extension: String,
    val title: String,
    val poster: String
) {
    fun stableKey(): String = kind + "|" + profileId + "|" + id
}

internal object XtreamSavedItemStore {
    private const val PREFS = "kayra_xtream_iptv_profiles"
    private const val FAVORITES_KEY = "saved_favorite_items"
    private const val HISTORY_KEY = "saved_recent_items"
    private const val CANDIDATES_KEY = "saved_catalogue_items"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(context: Context, key: String): List<XtreamSavedItem> {
        val raw = preferences(context).getString(key, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    val kind = item.optString("kind").trim()
                    if (id.isBlank() || kind !in setOf("live", "m3u", "movie", "series", "vod")) continue
                    add(
                        XtreamSavedItem(
                            profileId = item.optString("profileId"),
                            kind = kind,
                            id = id,
                            extension = item.optString("extension").ifBlank { "ts" },
                            title = item.optString("title").ifBlank { "IPTV" },
                            poster = item.optString("poster")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun write(context: Context, key: String, items: List<XtreamSavedItem>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("profileId", item.profileId)
                    .put("kind", item.kind)
                    .put("id", item.id)
                    .put("extension", item.extension)
                    .put("title", item.title)
                    .put("poster", item.poster)
            )
        }
        preferences(context).edit().putString(key, array.toString()).apply()
    }

    fun favorites(context: Context): List<XtreamSavedItem> = read(context, FAVORITES_KEY)
    fun history(context: Context): List<XtreamSavedItem> = read(context, HISTORY_KEY)
    fun candidates(context: Context): List<XtreamSavedItem> = read(context, CANDIDATES_KEY)

    fun isFavorite(context: Context, item: XtreamSavedItem): Boolean =
        favorites(context).any { it.stableKey() == item.stableKey() }

    fun saveFavorites(context: Context, items: List<XtreamSavedItem>) {
        write(context, FAVORITES_KEY, items.distinctBy { it.stableKey() })
    }

    fun rememberCandidates(context: Context, items: List<XtreamSavedItem>) {
        val combined = (items + candidates(context))
            .distinctBy { it.stableKey() }
            .take(700)
        write(context, CANDIDATES_KEY, combined)
    }

    fun recordHistory(context: Context, item: XtreamSavedItem) {
        val updated = (listOf(item) + history(context).filterNot {
            it.stableKey() == item.stableKey()
        }).take(30)
        write(context, HISTORY_KEY, updated)
    }

    fun clearHistory(context: Context) {
        write(context, HISTORY_KEY, emptyList())
    }
}
