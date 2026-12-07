package com.onetapvpn.routing

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.AtomicFile
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

internal object RoscomRuleCache {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()
    private var nextRefresh = 0L

    fun cachedAndRefresh(context: Context): Map<String, File> {
        val app = context.applicationContext
        val directory = File(app.noBackupFilesDir, RoscomRuleSets.DIRECTORY)
        val cached = RoscomRuleSets.categories.mapNotNull { name ->
            File(directory, "$name.mrs").takeIf { it.isFile && it.length() in 5L..MAX_BYTES.toLong() }
                ?.let { name to it }
        }.toMap()
        worker.launch {
            if (!refreshLock.tryLock()) return@launch
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now < nextRefresh) return@launch
                val network = app.getSystemService(ConnectivityManager::class.java)?.activeNetwork ?: return@launch
                val manager = app.getSystemService(ConnectivityManager::class.java)
                // A VPN-active switch must not make the refresh depend on the tunnel being replaced.
                @Suppress("DEPRECATION")
                val physical = manager.allNetworks.firstOrNull {
                    val caps = manager.getNetworkCapabilities(it)
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } ?: network.takeIf {
                    manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
                } ?: return@launch
                nextRefresh = now + 60_000
                directory.mkdirs()
                for (name in RoscomRuleSets.categories) {
                    val target = File(directory, "$name.mrs")
                    if (target.isFile && System.currentTimeMillis() - target.lastModified() in
                        0 until RoscomRuleSets.INTERVAL_SECONDS * 1000L) continue
                    runCatching {
                        val connection = physical.openConnection(URL(RoscomRuleSets.url(name)), Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            connection.instanceFollowRedirects = false
                            connection.connectTimeout = 2_500
                            connection.readTimeout = 2_500
                            if (connection.responseCode == 200) {
                                connection.inputStream.use { input ->
                                    val bytes = readBounded(input)
                                    if (bytes != null && bytes.size >= 5 &&
                                        bytes.take(4).map { it.toInt() and 255 } == listOf(0x28, 0xb5, 0x2f, 0xfd)) {
                                        val atomic = AtomicFile(target)
                                        val output = atomic.startWrite()
                                        try {
                                            output.write(bytes)
                                            atomic.finishWrite(output)
                                        } catch (e: Exception) {
                                            atomic.failWrite(output)
                                            throw e
                                        }
                                    }
                                }
                            }
                        } finally {
                            connection.disconnect()
                        }
                    }
                }
            } finally {
                refreshLock.unlock()
            }
        }
        return cached
    }

    private fun readBounded(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > MAX_BYTES) return null
            output.write(buffer, 0, count)
        }
    }
}
