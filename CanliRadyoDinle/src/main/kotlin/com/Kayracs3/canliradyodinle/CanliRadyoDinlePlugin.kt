package com.Kayracs3.canliradyodinle

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class CanliRadyoDinlePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(CanliRadyoDinleProvider())
    }
}
