package com.Kayracs3.xtreamiptv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class XtreamIPTVPlugin : Plugin() {
    override fun load(context: Context) {
        super.load(context)
        val appContext = context.applicationContext
        XtreamProfileStore.initialize(appContext)
        registerMainAPI(XtreamIPTVProvider())
        openSettings = { settingsContext ->
            XtreamProfileSettings.show(settingsContext)
        }
    }
}
