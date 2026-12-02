package it.zeroTituli

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import it.zeroTituli.shared.VixSrcExtractor

@CloudstreamPlugin
class VixSrcPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VixSrcProvider())
        registerExtractorAPI(VixSrcExtractor())
    }
}
