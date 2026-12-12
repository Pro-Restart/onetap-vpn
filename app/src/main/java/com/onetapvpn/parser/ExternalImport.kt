package com.onetapvpn.parser

import java.net.URI
import java.net.URLDecoder

internal sealed interface ExternalImport {
    data class Subscription(val url: String) : ExternalImport
    data object Bundle : ExternalImport
}

internal fun parseExternalImport(value: String): ExternalImport? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return when (uri.scheme?.lowercase()) {
        "kyssnet", "otvpn" -> {
            if (!uri.rawAuthority.equals("import", ignoreCase = true) ||
                uri.rawPath !in setOf("", "/") || uri.rawFragment != null
            ) return null
            wrappedSubscription(uri)
        }
        "https" -> when {
            uri.host.equals("bridge.geniigg.ru", ignoreCase = true) && (uri.port == -1 || uri.port in 1..65535) &&
                uri.rawPath == "/api_v3/keygen/open.html" && uri.rawUserInfo == null && uri.rawFragment == null ->
                wrappedSubscription(uri)
            uri.path?.endsWith(".otvpn", ignoreCase = true) == true -> externalSubscription(value)
            else -> null
        }
        "content" -> if (!uri.isOpaque && !uri.rawAuthority.isNullOrBlank()) ExternalImport.Bundle else null
        "file" -> if (!uri.isOpaque && uri.rawAuthority == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.path?.endsWith(".otvpn", ignoreCase = true) == true
        ) ExternalImport.Bundle else null
        else -> null
    }
}

private fun wrappedSubscription(uri: URI): ExternalImport.Subscription? {
    val query = uri.rawQuery ?: return null
    if (!query.startsWith("url=") || '&' in query) return null
    val decoded = runCatching { URLDecoder.decode(query.removePrefix("url="), "UTF-8") }.getOrNull()
        ?: return null
    return externalSubscription(decoded)
}

private fun externalSubscription(value: String): ExternalImport.Subscription? =
    runCatching { ExternalImport.Subscription(subscriptionUri(value).toASCIIString()) }.getOrNull()
