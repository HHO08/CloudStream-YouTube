package com.aniyan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AniyanPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniyanProvider())
        registerMainAPI(Anime3rbProvider())
    }
}
