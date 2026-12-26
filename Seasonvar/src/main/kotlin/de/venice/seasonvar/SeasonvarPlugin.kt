package de.venice.seasonvar

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class SeasonvarPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(SeasonvarProvider())
    }
}
