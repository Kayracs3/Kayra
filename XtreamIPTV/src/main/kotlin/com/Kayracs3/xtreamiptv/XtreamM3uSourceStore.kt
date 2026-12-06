package com.Kayracs3.xtreamiptv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class XtreamM3uSource(
    val id: String,
    val name: String,
    val url: String,
    val lastUpdated: Long
)

internal object XtreamM3uSourceStore {
    private const val PREFS = "kayra_xtream_iptv_profiles"
    private const val KEY = "remote_m3u_sources"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<XtreamM3uSource> {
        val prefs = preferences(context)
        val stored = prefs.getString(KEY, null) ?: "[]"
        val raw = if (stored.startsWith(XtreamSecureStorage.PREFIX)) {
            XtreamSecureStorage.decrypt(context, stored)
        } else {
            runCatching { JSONArray(stored) }.getOrElse {
                throw IllegalStateException("Kayıtlı M3U kaynakları okunamıyor.", it)
            }
            if (stored != "[]") {
                val encrypted = XtreamSecureStorage.encrypt(context, stored)
                if (!prefs.edit().putString(KEY, encrypted).commit()) {
                    throw IllegalStateException("M3U kaynakları güvenli alana taşınamadı.")
                }
            }
            stored
        }
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").ifBlank { "M3U Kaynağı" }
                    add(XtreamM3uSource(id, name, url, item.optLong("lastUpdated", 0L)))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun upsert(context: Context, source: XtreamM3uSource) {
        val sources = all(context).associateBy { it.id }.toMutableMap()
        sources[source.id] = source
        save(context, sources.values.toList())
    }

    fun delete(context: Context, sourceId: String) {
        save(context, all(context).filterNot { it.id == sourceId })
        XtreamM3uStore.deleteSource(context, sourceId)
    }

    private fun save(context: Context, sources: List<XtreamM3uSource>) {
        val array = JSONArray()
        sources.forEach { source ->
            array.put(
                JSONObject()
                    .put("id", source.id)
                    .put("name", source.name)
                    .put("url", source.url)
                    .put("lastUpdated", source.lastUpdated)
            )
        }
        val encrypted = XtreamSecureStorage.encrypt(context, array.toString())
        if (!preferences(context).edit().putString(KEY, encrypted).commit()) {
            throw IllegalStateException("M3U kaynakları kaydedilemedi.")
        }
    }
}
