package com.streamid

import android.content.Context
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimasuPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimasuProvider())
        registerExtractorAPI(AnimasuMorencius())
    }
}

class AnimasuMorencius : VidHidePro() {
    override var name = "VidHide"
    override var mainUrl = "https://morencius.com"
}
