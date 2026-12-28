package com.youtube

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import org.schabi.newpipe.extractor.NewPipe

@CloudstreamPlugin
class YoutubePlugin : Plugin() {
    override fun load(context: Context) {
        try {
            NewPipe.init(YoutubeDownloader())
        } catch (_: Throwable) {
            // Already initialized - ignore
        }
        registerMainAPI(YoutubeProvider())
    }
}
