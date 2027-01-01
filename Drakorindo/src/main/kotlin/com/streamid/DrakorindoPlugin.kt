package com.streamid

import android.content.Context
import com.lagradost.cloudstream3.extractors.ByseSX
import com.lagradost.cloudstream3.extractors.LuluStream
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
        registerExtractorAPI(LuluVido())
        registerExtractorAPI(LuluVid())
        registerExtractorAPI(LuluSt())
        registerExtractorAPI(Luplaylu())
        registerExtractorAPI(Lplaygo())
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

class LuluVido : LuluStream() {
    override var name = "LuluStream"
    override var mainUrl = "https://luluvido.com"
}

class LuluVid : LuluStream() {
    override var name = "LuluStream"
    override var mainUrl = "https://luluvid.com"
}

class LuluSt : LuluStream() {
    override var name = "LuluStream"
    override var mainUrl = "https://lulust.com"
}

class Luplaylu : LuluStream() {
    override var name = "LuluStream"
    override var mainUrl = "https://luplaylu.com"
}

class Lplaygo : LuluStream() {
    override var name = "LuluStream"
    override var mainUrl = "https://lplaygo.com"
}
