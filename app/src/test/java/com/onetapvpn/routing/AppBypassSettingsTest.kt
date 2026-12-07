package com.onetapvpn.routing

import org.junit.Assert.*
import org.junit.Test

class AppBypassSettingsTest {
    @Test fun packagePatternsUseWholeNamespaceBoundaries() {
        for (name in listOf("ru.yandex.maps", "ru.sberbankmobile", "com.wildberries.ru",
            "com.idamob.tinkoff.android", "com.2gis.maps", "com.avito.android", "com.vkontakte.android",
            "com.vk.music", "com.kaspersky.app", "com.drweb.app")) {
            assertTrue(name, RussianAppDetector.matches(name))
        }
        for (name in listOf("example.russia", "com.yandexlike.test", "com.avito.androidlookalike",
            "example.ru.other", "org.example.app")) {
            assertFalse(name, RussianAppDetector.matches(name))
        }
    }

    @Test fun ownSystemAndNetworkingPackagesAreNeverEligible() {
        assertFalse(RussianAppDetector.eligible("ru.example.self", "ru.example.self", false))
        assertFalse(RussianAppDetector.eligible("ru.example.system", "com.onetapvpn", true))
        assertFalse(RussianAppDetector.eligible("com.android.networkstack.tethering", "com.onetapvpn", false))
        assertTrue(RussianAppDetector.eligible("ru.example.app", "com.onetapvpn", false))
    }

    @Test fun manualOverridesAreAppliedToInstalledEligiblePackagesOnly() {
        val apps = listOf("ru.example.first", "ru.example.second", "org.example.third")
        val settings = AppBypassSettings().withExclusion(apps[0], false)
            .withExclusion(apps[2], true).withExclusion("org.example.uninstalled", true)
        assertEquals(setOf(apps[1], apps[2]), settings.excludedPackages(apps))
        assertEquals(setOf(apps[2]), settings.copy(autoBypassRussianApps = false).excludedPackages(apps))
        assertEquals(apps.toSet(), settings.withExclusion(apps[0], true).excludedPackages(apps))
        assertEquals(setOf(apps[0], apps[1]), AppBypassSettings().excludedPackages(apps))
    }
}
