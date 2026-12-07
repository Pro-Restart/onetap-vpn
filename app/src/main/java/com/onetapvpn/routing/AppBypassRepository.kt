package com.onetapvpn.routing

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class AppBypassSettings(
    val autoBypassRussianApps: Boolean = true,
    val manualDisallowedPackages: Set<String> = emptySet(),
    val manualAllowedPackages: Set<String> = emptySet(),
    val sites: SiteBypassSettings = SiteBypassSettings()
) {
    fun isExcluded(packageName: String): Boolean =
        packageName !in manualAllowedPackages &&
            (packageName in manualDisallowedPackages ||
                (autoBypassRussianApps && RussianAppDetector.matches(packageName)))

    fun withExclusion(packageName: String, excluded: Boolean): AppBypassSettings {
        val automatic = autoBypassRussianApps && RussianAppDetector.matches(packageName)
        return copy(
            manualDisallowedPackages = (manualDisallowedPackages - packageName)
                .let { if (excluded && !automatic) it + packageName else it },
            manualAllowedPackages = (manualAllowedPackages - packageName)
                .let { if (!excluded && automatic) it + packageName else it }
        )
    }

    fun excludedPackages(eligible: Collection<String>): Set<String> = eligible.filterTo(sortedSetOf(), ::isExcluded)
}

internal class AppBypassRepository private constructor(private val context: Context) {
    private val preferences = context.getSharedPreferences("app_bypass", Context.MODE_PRIVATE)
    private val updates = MutableStateFlow(AppBypassSettings(
        preferences.getBoolean("autoBypassRussianApps", true),
        preferences.getStringSet("manualDisallowedPackages", emptySet()).orEmpty().toSet(),
        preferences.getStringSet("manualAllowedPackages", emptySet()).orEmpty().toSet(),
        SiteBypassSettings(
            preferences.getBoolean("autoBypassRussianSites", true),
            preferences.getStringSet("customBypassDomains", emptySet()).orEmpty().toSet(),
            preferences.getStringSet("disabledBaseDomains", emptySet()).orEmpty().toSet()
        )
    ))
    val settings = updates.asStateFlow()

    @Synchronized
    fun update(transform: (AppBypassSettings) -> AppBypassSettings) {
        val next = transform(updates.value)
        preferences.edit().putBoolean("autoBypassRussianApps", next.autoBypassRussianApps)
            .putStringSet("manualDisallowedPackages", next.manualDisallowedPackages)
            .putStringSet("manualAllowedPackages", next.manualAllowedPackages)
            .putBoolean("autoBypassRussianSites", next.sites.automatic)
            .putStringSet("customBypassDomains", next.sites.customDomains)
            .putStringSet("disabledBaseDomains", next.sites.disabledDomains).apply()
        updates.value = next
    }

    @Suppress("DEPRECATION")
    fun packages(): List<ApplicationInfo> {
        val pm = context.packageManager
        val vpnPackages = pm.queryIntentServices(Intent(VpnService.SERVICE_INTERFACE), 0)
            .mapTo(hashSetOf()) { it.serviceInfo.packageName }
        val candidates = pm.getInstalledApplications(0).filter {
            RussianAppDetector.eligible(it.packageName, context.packageName,
                (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0) &&
                it.packageName !in vpnPackages
        }
        // Android applies VPN policy by UID. Avoid excluding any UID shared with a protected component.
        return candidates.filter {
            val linkedPackages = pm.getPackagesForUid(it.uid).orEmpty()
            linkedPackages.size == 1 && linkedPackages.single() == it.packageName
        }
    }

    fun applyTo(builder: VpnService.Builder) {
        val eligible = packages().map { it.packageName }
        for (packageName in settings.value.excludedPackages(eligible)) {
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
                // A package can be removed between enumeration and establishment.
            }
        }
    }

    companion object {
        private var instance: AppBypassRepository? = null

        @Synchronized
        fun get(context: Context): AppBypassRepository =
            instance ?: AppBypassRepository(context.applicationContext).also { instance = it }
    }
}
