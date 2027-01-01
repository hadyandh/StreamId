package com.streamid

import android.content.Context
import com.lagradost.cloudstream3.extractors.ByseSX
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DrakorindoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DrakorindoProvider())
        registerExtractorAPI(ByseSukior())
        registerExtractorAPI(ByseZoxexe())
        registerExtractorAPI(ByseWihe())
        registerExtractorAPI(ByseTayico())
    }
}

class ByseSukior : ByseSX() {
    override var name = "ByseSukior"
    override var mainUrl = "https://bysesukior.com"
}

class ByseZoxexe : ByseSX() {
    override var name = "ByseZoxexe"
    override var mainUrl = "https://bysezoxexe.com"
}

class ByseWihe : ByseSX() {
    override var name = "ByseWihe"
    override var mainUrl = "https://bysewihe.com"
}

class ByseTayico : ByseSX() {
    override var name = "ByseTayico"
    override var mainUrl = "https://bysetayico.com"
}
