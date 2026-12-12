package com.onetapvpn.update

import java.net.URI

@ConsistentCopyVisibility
internal data class UpdateSource private constructor(val repository: String, val includePrereleases: Boolean) {
    val isPrimary: Boolean get() = repository == PRIMARY
    val endpoint: URI get() = URI("https://api.github.com/repos/$repository/releases" +
        if (includePrereleases) "?per_page=20" else "/latest")

    companion object {
        const val PRIMARY = "Pro-Restart/onetap-vpn"
        val DEFAULT = UpdateSource(PRIMARY, false)
        private val pattern = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")

        fun parse(input: String, includePrereleases: Boolean): UpdateSource? {
            val name = input.trim()
            if (name.length > 140 || !pattern.matches(name) || name.split('/').any { it == "." || it == ".." }) return null
            return UpdateSource(if (name.equals(PRIMARY, ignoreCase = true)) PRIMARY else name, includePrereleases)
        }
    }
}

internal data class UpdateCache(
    val source: UpdateSource = UpdateSource.DEFAULT,
    val body: String? = null,
    val lastCheck: Long = 0,
    val retryAt: Long = 0,
    val rateLimitUntil: Long = 0
) {
    fun withSource(selected: UpdateSource): UpdateCache =
        if (selected == source) this else UpdateCache(source = selected)

    fun latest(): AppRelease? = body?.let { parseReleaseResponse(it, source) }
}
