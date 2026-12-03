package com.onetapvpn.engine

import android.net.VpnService
import android.os.Build
import android.util.Log
import com.onetapvpn.mihomo.mihomo.Mihomo
import com.onetapvpn.mihomo.mihomo.PlatformBridge

internal object AndroidMihomoRuntime {
    fun checkAvailable() {
        // Check the running process ABI, not just the device's list of ABIs.
        val abi = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "arm64-v8a"
            "arm", "armv7l", "armv8l" -> "armeabi-v7a"
            "x86_64", "amd64" -> "x86_64"
            else -> null
        }
        if (abi == null || abi !in Build.SUPPORTED_ABIS) {
            throw SessionFailure("Mihomo недоступен для этой архитектуры устройства.")
        }
    }

    fun validate(config: String) = Mihomo.validateConfig(config)

    fun start(config: String, fd: Long, vpn: VpnService) =
        Mihomo.startTunnel(config, fd, object : PlatformBridge {
            override fun protectSocket(fd: Long): Boolean =
                fd in 0..Int.MAX_VALUE.toLong() && runCatching { vpn.protect(fd.toInt()) }.getOrDefault(false)

            override fun logMessage(level: String, message: String) {
                val event = when (message) {
                    "starting", "started", "stopped" -> message
                    "start_failed", "stop_failed" -> message
                    else -> return
                }
                if (event.endsWith("_failed")) Log.w("MihomoEngine", event)
                else Log.i("MihomoEngine", event)
            }
        })

    fun stop() = Mihomo.stopTunnel()
}
