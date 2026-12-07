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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

internal object RoscomRuleCache {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()
    private var nextRefresh = 0L

    data class SourceStatus(val valid: Int, val total: Int, val updatedAt: Long, val refreshing: Boolean = false)
    private val sourceState = MutableStateFlow<Map<RuleSource, SourceStatus>>(emptyMap())
    val status = sourceState.asStateFlow()

    fun cachedAndRefresh(context: Context, options: RoutingOptions = AppBypassRepository.get(context).settings.value.sites.routing): Map<String, File> {
        val cached = cached(context, options)
        refresh(context, options)
        return cached
    }

    private fun cached(context: Context, options: RoutingOptions): Map<String, File> =
        RoscomRuleSets.categories.mapNotNull { name ->
            val file = File(context.noBackupFilesDir, "${RoscomRuleSets.DIRECTORY}/$name.mrs")
            file.takeIf { hasMatchingDigest(it, RoscomRuleSets.url(name, options)) }?.let { name to it }
        }.toMap()

    fun refresh(context: Context, options: RoutingOptions, force: RuleSource? = null) {
        val app = context.applicationContext
        worker.launch {
            if (force == null && !refreshLock.tryLock()) return@launch
            if (force != null) refreshLock.lock()
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                if (force == null && now < nextRefresh) return@launch
                val directory = File(app.noBackupFilesDir, RoscomRuleSets.DIRECTORY)
                val existing = cached(app, options)
                publishStatus(existing, force, refreshing = true)
                val manager = app.getSystemService(ConnectivityManager::class.java) ?: return@launch
                @Suppress("DEPRECATION")
                val physical = manager.allNetworks.firstOrNull {
                    val caps = manager.getNetworkCapabilities(it)
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } ?: return@launch
                nextRefresh = now + 60_000
                directory.mkdirs()
                for (name in RoscomRuleSets.categories) {
                    if (force != null && RoscomRuleSets.source(name) != force) continue
                    val target = File(directory, "$name.mrs")
                    if (force == null && name in existing && System.currentTimeMillis() - target.lastModified() in
                        0 until RoscomRuleSets.INTERVAL_SECONDS * 1000L) continue
                    val url = RoscomRuleSets.url(name, options)
                    runCatching {
                        val connection = physical.openConnection(URL(url), Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            connection.instanceFollowRedirects = false
                            connection.connectTimeout = 2_500
                            connection.readTimeout = 2_500
                            if (connection.responseCode == 200) connection.inputStream.use { input ->
                                val bytes = readBounded(input)
                                if (bytes != null && bytes.size >= 5 &&
                                    bytes.take(4).map { it.toInt() and 255 } == listOf(0x28, 0xb5, 0x2f, 0xfd)) {
                                    writeAtomically(target, bytes)
                                    writeAtomically(metadata(target), "${digest(url.toByteArray())}:${digest(bytes)}".toByteArray())
                                }
                            }
                        } finally {
                            connection.disconnect()
                        }
                    }
                }
            } finally {
                val latest = AppBypassRepository.get(app).settings.value.sites.routing
                publishStatus(cached(app, latest), null, refreshing = false)
                refreshLock.unlock()
            }
        }
    }

    private fun publishStatus(files: Map<String, File>, source: RuleSource?, refreshing: Boolean) {
        sourceState.value = RuleSource.entries.associateWith { key ->
            val names = RoscomRuleSets.categories.filter { RoscomRuleSets.source(it) == key }
            val valid = names.mapNotNull(files::get)
            SourceStatus(valid.size, names.size, valid.maxOfOrNull(File::lastModified) ?: 0,
                refreshing && (source == null || source == key))
        }
    }

    private fun metadata(file: File) = File(file.parentFile, "${file.name}.sha256")

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun hasMatchingDigest(file: File, url: String): Boolean = runCatching {
        if (!file.isFile || file.length() !in 5L..MAX_BYTES.toLong()) return false
        val sidecar = metadata(file)
        if (!sidecar.isFile || sidecar.length() != 129L) return false
        val bytes = file.inputStream().use(::readBounded) ?: return false
        sidecar.readText() == "${digest(url.toByteArray())}:${digest(bytes)}"
    }.getOrDefault(false)

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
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
