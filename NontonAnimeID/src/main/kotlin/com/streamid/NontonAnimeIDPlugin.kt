package com.streamid

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NontonAnimeIDPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(NontonAnimeIDProvider())
    }
}
