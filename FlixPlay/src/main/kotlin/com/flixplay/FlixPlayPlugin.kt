package com.flixplay

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FlixPlayPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(FlixPlay())
    }
}
