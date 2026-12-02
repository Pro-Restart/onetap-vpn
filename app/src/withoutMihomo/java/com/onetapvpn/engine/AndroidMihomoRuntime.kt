package com.onetapvpn.engine

import android.net.VpnService

@Suppress("UNUSED_PARAMETER")
internal object AndroidMihomoRuntime {
    fun checkAvailable(): Unit = unavailable()
    fun validate(config: String): Unit = unavailable()
    fun start(config: String, fd: Long, vpn: VpnService): Unit = unavailable()
    fun stop() = Unit

    private fun unavailable(): Nothing =
        throw SessionFailure("В этой сборке отсутствует ядро Mihomo.")
}
