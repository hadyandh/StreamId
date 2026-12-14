package com.streamid

import android.content.Context
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.VidHidePro
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KuronimePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KuronimeProvider())
        registerExtractorAPI(Playmogo())
        registerExtractorAPI(Morencius())
    }
}

class Playmogo : DoodLaExtractor() {
    override var name = "DoodStream"
    override var mainUrl = "https://playmogo.com"
}

class Morencius : VidHidePro() {
    override var name = "FileLions"
    override var mainUrl = "https://morencius.com"
}
