package com.onetapvpn.routing

internal object RussianAppDetector {
    private val brands = setOf("com.yandex", "com.vk", "com.vkontakte", "com.avito.android", "com.2gis",
        "com.kaspersky", "com.drweb", "com.idamob.tinkoff.android")
    private val systemNetworking = setOf("android", "com.android.phone", "com.android.providers.telephony",
        "com.android.vpndialogs", "com.android.networkstack", "com.google.android.networkstack",
        "com.android.captiveportallogin", "com.google.android.captiveportallogin", "com.android.carrierconfig")

    fun eligible(packageName: String, ownPackage: String, system: Boolean): Boolean =
        !system && packageName != ownPackage &&
            systemNetworking.none { packageName == it || packageName.startsWith("$it.") }

    fun matches(packageName: String): Boolean =
        packageName.startsWith("ru.") || packageName.endsWith(".ru") ||
            brands.any { packageName == it || packageName.startsWith("$it.") }
}
