// Adapted from keyiflerolsun/Kekik-cloudstream, Dizilla/ContentXExtractor.kt
// and Dizilla/HotlingerExtractor.kt. Original attribution: @keyiflerolsun / @KekikAkademi.
// Source repository is distributed under GPL-3.0; this adaptation retains attribution.

package com.Kayracs3

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

/**
 * The ContentX-family extractor used by the working Kekik provider.
 *
 * It follows the original flow:
 * iframe -> window.openPlayer token -> source2.php -> M3U8 link.
 * The iframe URL is kept as the resulting stream's Referer.
 */
open class ContentX : ExtractorApi() {
    override val name = "ContentX"
    override var mainUrl = "https://contentx.me"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val extRef = referer.orEmpty()
        Log.d("Kekik_${name}", "url » $url")

        val iSource = runCatching {
            app.get(url, referer = extRef).text
        }.getOrElse {
            Log.w("Kekik_${name}", "iframe request failed", it)
            return
        }

        val iExtract = Regex("""window\.openPlayer\s*\(\s*['"]([^'"]+)['"]""")
            .find(iSource)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
            ?: run {
                Log.d("Kekik_${name}", "openPlayer token not found")
                return
            }

        // Keep the subtitle extraction used by the working provider.
        val subUrls = mutableSetOf<String>()
        Regex(""" "file":"([^"]+)","label":"([^"]+)"""".trimStart())
            .findAll(iSource)
            .forEach { match ->
                val rawSubUrl = match.groupValues[1]
                val subLang = match.groupValues[2]
                val normalized = fixUrl(rawSubUrl.replace("\\", ""))
                if (normalized.isBlank() || !subUrls.add(normalized)) return@forEach

                subtitleCallback(
                    SubtitleFile(
                        lang = subLang
                            .replace("\\u0131", "ı")
                            .replace("\\u0130", "İ")
                            .replace("\\u00fc", "ü")
                            .replace("\\u00e7", "ç"),
                        url = normalized,
                    )
                )
            }

        val sourceText = runCatching {
            app.get("${mainUrl}/source2.php?v=${iExtract}", referer = extRef).text
        }.getOrElse {
            Log.w("Kekik_${name}", "source2.php request failed", it)
            return
        }

        val videoUrl = Regex(""""file":"([^"]+)"""")
            .find(sourceText)?.groupValues?.getOrNull(1)
            ?.replace("\\", "")
            ?.takeIf { it.startsWith("http", true) }
            ?: run {
                Log.d("Kekik_${name}", "video URL not found in source2.php")
                return
            }

        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = videoUrl,
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = url
                quality = Qualities.Unknown.value
            }
        )

        // The original extractor also publishes an optional Turkish-dubbed
        // source when the player page includes its second token.
        val dubToken = Regex(""""([^']+)","Türkçe"""")
            .find(iSource)?.groupValues?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }

        if (dubToken != null) {
            val dubSourceText = runCatching {
                app.get("${mainUrl}/source2.php?v=${dubToken}", referer = extRef).text
            }.getOrNull().orEmpty()

            val dubUrl = Regex(""""file":"([^"]+)"""")
                .find(dubSourceText)?.groupValues?.getOrNull(1)
                ?.replace("\\", "")
                ?.takeIf { it.startsWith("http", true) }

            if (dubUrl != null) {
                callback(
                    newExtractorLink(
                        source = "${name} Türkçe Dublaj",
                        name = "${name} Türkçe Dublaj",
                        url = dubUrl,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.referer = url
                        quality = Qualities.Unknown.value
                    }
                )
            }
        }
    }
}

class Hotlinger : ContentX() {
    override var name = "Hotlinger"
    override var mainUrl = "https://hotlinger.com"
}

class FourCX : ContentX() {
    override var name = "FourCX"
    override var mainUrl = "https://four.contentx.me"
}

class PlayRu : ContentX() {
    override var name = "PlayRu"
    override var mainUrl = "https://playru.net"
}

class FourPlayRu : ContentX() {
    override var name = "FourPlayRu"
    override var mainUrl = "https://four.playru.net"
}

class Pichive : ContentX() {
    override var name = "Pichive"
    override var mainUrl = "https://pichive.online"
}

class FourPichive : ContentX() {
    override var name = "FourPichive"
    override var mainUrl = "https://four.pichive.online"
}
