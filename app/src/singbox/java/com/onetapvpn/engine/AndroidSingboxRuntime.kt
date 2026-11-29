package com.onetapvpn.engine

import android.net.VpnService
import com.onetapvpn.singbox.go.Seq
import com.onetapvpn.singbox.libbox.CommandServer
import com.onetapvpn.singbox.libbox.CommandServerHandler
import com.onetapvpn.singbox.libbox.Libbox
import com.onetapvpn.singbox.libbox.OverrideOptions
import com.onetapvpn.singbox.libbox.SetupOptions
import com.onetapvpn.singbox.libbox.SystemProxyStatus
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object SingboxRuntimeBinding {
    val runtime: SingboxRuntime = AndroidSingboxRuntime
    fun attach(service: VpnService) = AndroidSingboxRuntime.attach(service)
    fun detach(service: VpnService) = AndroidSingboxRuntime.detach(service)
}

internal object AndroidSingboxRuntime : SingboxRuntime {
    private class Host(val service: VpnService) {
        val attached = AtomicBoolean(true)
    }

    private val host = AtomicReference<Host>()
    private val setupLock = Any()
    private var initialized = false

    fun attach(service: VpnService) {
        host.getAndSet(Host(service))?.attached?.set(false)
    }

    fun detach(service: VpnService) {
        val current = host.get() ?: return
        if (current.service === service) {
            current.attached.set(false)
            host.compareAndSet(current, null)
        }
    }

    override suspend fun prepare(config: String): PreparedVpnSession = withContext(Dispatchers.IO) {
        val current = host.get() ?: throw missingPermission()
        checkHost(current)
        SingboxLog.stage("Load libbox") {
            // Libbox initializes the generated Seq binding, which loads libbox.so.
            if (Libbox.version().removePrefix("v") != "1.14.4") {
                throw SessionFailure("Версия библиотеки sing-box не поддерживается.", SessionError.ENGINE)
            }
        }
        initialize(current.service)
        SingboxLog.stage("Libbox.checkConfig") { Libbox.checkConfig(config) }
        SingboxLog.event("Libbox.checkConfig passed")
        NativeSession(current, config)
    }

    private fun checkHost(owner: Host) {
        if (!owner.attached.get() || VpnService.prepare(owner.service) != null) throw missingPermission()
    }

    private fun missingPermission() =
        SessionFailure("Разрешение Android на VPN недоступно.", SessionError.PERMISSION)

    private fun initialize(service: VpnService) = synchronized(setupLock) {
        val work = service.noBackupFilesDir.toPath().resolve("singbox-v1.14.4")
        try {
            Files.createDirectories(work)
            val snapshot = work.resolve("configuration.json")
            // Upstream ignores failures from WriteFile. A directory prevents storing the JSON.
            if (Files.notExists(snapshot, NOFOLLOW_LINKS)) Files.createDirectory(snapshot)
            check(Files.isDirectory(snapshot, NOFOLLOW_LINKS))
            if (!initialized) {
                val sink = Paths.get("/dev/null")
                val crash = work.resolve("CrashReport-onetap.log")
                if (Files.notExists(crash, NOFOLLOW_LINKS)) Files.createSymbolicLink(crash, sink)
                check(Files.isSymbolicLink(crash) && Files.readSymbolicLink(crash) == sink)
                val temp = Files.createDirectories(work.resolve("tmp"))
                Seq.setContext(service.applicationContext)
                Libbox.setup(SetupOptions().apply {
                    basePath = work.toString()
                    workingPath = work.toString()
                    tempPath = temp.toString()
                    crashReportSource = "onetap"
                    commandServerListenPort = 0
                    debug = false
                    oomKillerEnabled = false
                    oomKillerDisabled = true
                    powerReportEnabled = false
                })
                initialized = true
            }
        } catch (failure: Exception) {
            SingboxLog.failed("Libbox.setup", failure)
            throw SessionFailure("Не удалось безопасно подготовить библиотеку sing-box.", SessionError.ENGINE)
        }
    }

    private class NativeSession(private val owner: Host, private val config: String) : PreparedVpnSession {
        override val reportsConnectionState = true
        private val lock = Mutex()
        private val stopping = AtomicBoolean()
        private var platform: SingboxAndroidPlatform? = null
        private var server: CommandServer? = null

        override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) {
            withContext(Dispatchers.IO) {
                val bridge = lock.withLock {
                    checkHost(owner)
                    currentCoroutineContext().ensureActive()
                    if (stopping.get()) return@withContext
                    SingboxAndroidPlatform(owner.service) { owner.attached.get() && !stopping.get() }
                        .also {
                            platform = it
                            SingboxLog.stage("Start physical network monitor", it::startNetworkWatch)
                        }
                }

                if (bridge.network.value == null) onEvent(id, EngineEvent.WAITING_FOR_NETWORK)
                if (withTimeoutOrNull(30_000) { bridge.network.filterNotNull().first() } == null) {
                    SingboxLog.event("Physical network monitor timed out")
                    throw SessionFailure("Нет доступной сети для подключения sing-box.", SessionError.NETWORK)
                }
                onEvent(id, EngineEvent.CONNECTING)
                lock.withLock {
                    currentCoroutineContext().ensureActive()
                    if (stopping.get()) return@withContext
                    checkHost(owner)
                    SingboxLog.stage("Start BoxService") {
                        SingboxLog.event("BoxService starting")
                        val command = Libbox.newCommandServer(Handler { onEvent(id, EngineEvent.DOWN) }, bridge)
                        server = command
                        command.start()
                        currentCoroutineContext().ensureActive()
                        command.startOrReloadService(config, OverrideOptions())
                        if (!bridge.hasTun) throw SingboxPlatformFailure("TUN was not established")
                        SingboxLog.event("BoxService started")
                    }
                }
                currentCoroutineContext().ensureActive()
                bridge.network.collect { network ->
                    lock.withLock {
                        if (stopping.get()) return@collect
                        SingboxLog.stage("Publish physical network") { bridge.publishNetwork(network) }
                        onEvent(id, if (network == null) EngineEvent.WAITING_FOR_NETWORK else EngineEvent.CONNECTED)
                    }
                }
            }
        }

        override suspend fun disconnect(id: Long): StopResult {
            stopping.set(true)
            return withContext(Dispatchers.IO) {
                lock.withLock {
                    var closed = true
                    server?.let {
                        // Release the running instance before closing the command endpoint.
                        closed = runCatching { it.closeService() }
                            .onFailure { SingboxLog.failed("Stop BoxService", it) }.isSuccess
                        if (closed) {
                            closed = runCatching { it.close() }
                                .onFailure { SingboxLog.failed("Close CommandServer", it) }.isSuccess
                            if (closed) server = null
                        }
                    }
                    val platformClosed = platform?.release() ?: true
                    if (platformClosed) platform = null
                    if (closed && platformClosed) {
                        SingboxLog.event("BoxService stopped")
                        StopResult.RELEASED
                    } else {
                        StopResult.FAILED
                    }
                }
            }
        }
    }

    private class Handler(private val down: () -> Unit) : CommandServerHandler {
        override fun serviceStop() = down()
        override fun serviceReload() = Unit
        override fun getSystemProxyStatus() = SystemProxyStatus()
        override fun setSystemProxyEnabled(enabled: Boolean) = Unit
        override fun triggerNativeCrash() { throw IOException() }
        override fun writeDebugMessage(message: String?) = Unit
        override fun connectSSHAgent(): Int = throw IOException()
    }
}
