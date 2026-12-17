package com.Kayracs3

import android.content.Context
import com.asyawatch.AsyaWatchProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AsyaWatchPlugin : Plugin() {
    override fun load(context: Context) {
        super.load(context)
        registerMainAPI(AsyaWatchProvider())

        // Register the extractor set used by the working Kekik provider.
        registerExtractorAPI(ContentX())
        registerExtractorAPI(Hotlinger())
        registerExtractorAPI(FourCX())
        registerExtractorAPI(PlayRu())
        registerExtractorAPI(FourPlayRu())
        registerExtractorAPI(FourPichive())
        registerExtractorAPI(Pichive())
    }
}
