package com.onetapvpn.engine

import android.content.Context
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.MihomoProfiles
import com.onetapvpn.profiles.CatalogProfile
import com.onetapvpn.ui.catalogDisplayName

internal fun CatalogProfile.backgroundProfile(context: Context, profiles: List<CatalogProfile>): ServerProfile? {
    val selected = profile.copy(label = catalogDisplayName(this, profiles), catalogId = id)
    if (profile.engine == Engine.MIHOMO) {
        if (MihomoProfiles.config(profile.rawLink) == null ||
            runCatching { AndroidMihomoRuntime.checkAvailable() }.isFailure) return null
        return selected
    }
    if (profile.engine == Engine.TRUSTTUNNEL) {
        return selected
    }
    if (profile.engine != Engine.FREETURN ||
        freeTurnUnavailable(freeTurnProcessAbi()) != null) return null
    val parsed = connectionConfig() as? FreeTurnImport.Valid ?: return null
    if (parsed.profile.mode == FreeTurnMode.RELAY && !FreeTurnVkSession.available(context)) return null
    return selected.copy(rawLink = parsed.link)
}
