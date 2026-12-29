package com.flixplay

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class FlixPlayPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(FlixPlay())
    }
}
