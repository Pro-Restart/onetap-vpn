package com.onetapvpn.engine

import android.content.Context
import com.onetapvpn.BuildConfig
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.FreeTurnImport
import com.onetapvpn.parser.FreeTurnLinkParser
import com.onetapvpn.parser.FreeTurnMode
import com.onetapvpn.parser.MihomoProfiles
import com.onetapvpn.profiles.CatalogProfile

internal fun CatalogProfile.backgroundProfile(context: Context, mode: FreeTurnMode): ServerProfile? {
    if (profile.engine == Engine.MIHOMO) {
        if (MihomoProfiles.config(profile.rawLink) == null ||
            runCatching { AndroidMihomoRuntime.checkAvailable() }.isFailure) return null
        return profile.copy(catalogId = id)
    }
    if (profile.engine == Engine.TRUSTTUNNEL) {
        return profile.copy(catalogId = id)
    }
    if (profile.engine != Engine.FREETURN ||
        freeTurnUnavailable(android.os.Build.SUPPORTED_ABIS.firstOrNull(), BuildConfig.DEBUG) != null) return null
    val parsed = FreeTurnLinkParser.parse(profile.rawLink, mode) as? FreeTurnImport.Valid ?: return null
    if (mode == FreeTurnMode.RELAY && !FreeTurnVkSession.available(context)) return null
    return profile.copy(rawLink = parsed.link, label = mode.label, catalogId = id)
}
