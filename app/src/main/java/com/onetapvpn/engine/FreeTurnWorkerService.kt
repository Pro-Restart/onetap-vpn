package com.onetapvpn.engine

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.freeturn.core.mobile.EventSink
import com.freeturn.core.mobile.Mobile
import com.onetapvpn.parser.FreeTurnLocalTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs only in the private :freeturn process. Process death is the release boundary. */
class FreeTurnWorkerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nativeLock = Mutex()
    private val started = AtomicBoolean()
    private val stopping = AtomicBoolean()

    private val worker = object : IFreeTurnWorker.Stub() {
        override fun start(config: String, relay: Boolean, tun: ParcelFileDescriptor, host: IFreeTurnHost) {
            if (stopping.get() || !started.compareAndSet(false, true)) {
                tun.close()
                return
            }
            scope.launch { runTunnel(config, relay, tun, host) }
        }

        override fun stop() = stopProcess()
    }

    override fun onBind(intent: Intent): IBinder = worker

    override fun onUnbind(intent: Intent?): Boolean {
        if (started.get()) stopProcess()
        return false
    }

    override fun onDestroy() {
        if (started.get()) stopProcess()
        super.onDestroy()
    }

    private suspend fun runTunnel(config: String, relay: Boolean, tun: ParcelFileDescriptor, host: IFreeTurnHost) {
        try {
            tun.use { descriptor ->
                nativeLock.withLock {
                    if (!FreeTurnLocalTransport.isSafeTunnel(config, relay)) throw FreeTurnFailure(FreeTurnError.CONFIG)
                    val supervisor = host.asBinder()
                    supervisor.linkToDeath({ stopProcess() }, 0)
                    if (stopping.get()) return
                    Mobile.setLogBuffer(false)
                    Mobile.clearLogs()
                    val stateDir = FreeTurnVkSession.lockWorker(this@FreeTurnWorkerService)
                    Mobile.setStateDir(stateDir.absolutePath)
                    if (relay) {
                        val session = FreeTurnVkSession.read(this@FreeTurnWorkerService)
                            ?: throw FreeTurnFailure(FreeTurnError.AUTH)
                        try {
                            if (!Mobile.hasVKSession()) Mobile.setVKSession(session.cookies, session.userAgent)
                        } catch (_: Exception) {
                            throw FreeTurnFailure(FreeTurnError.AUTH)
                        }
                    }
                    Mobile.setProtect { fd ->
                        val protected = !stopping.get() && fd in 0..Int.MAX_VALUE.toLong() && runCatching {
                            ParcelFileDescriptor.fromFd(fd.toInt()).use(host::protect)
                        }.getOrDefault(false)
                        if (!protected && !stopping.get()) runCatching { host.failed(FreeTurnError.PROTECT.ordinal) }
                        protected
                    }
                    Mobile.setEventSink(object : EventSink {
                        override fun onVKAuthRequired() {
                            if (!stopping.get()) {
                                FreeTurnVkSession.invalidate(this@FreeTurnWorkerService)
                                runCatching { host.failed(FreeTurnError.AUTH.ordinal) }
                            }
                        }
                        override fun onCaptcha(url: String, manual: Boolean) {
                            if (manual && url.isNotBlank() && !stopping.get()) {
                                runCatching { host.failed(FreeTurnError.VERIFICATION_REQUIRED.ordinal) }
                            }
                        }

                        override fun onVKCookiesUpdated(cookies: String) = Unit
                        override fun onLog(level: String, message: String, timestamp: Long) = Unit
                        override fun onState(state: String, streams: Long, total: Long, error: String) = Unit
                    })
                    if (stopping.get()) return
                    // StartTunnel owns a positive fd as soon as JNI accepts it, including on failure.
                    val fd = descriptor.detachFd()
                    if (fd <= 0) {
                        if (fd == 0) ParcelFileDescriptor.adoptFd(fd).close()
                        host.failed(FreeTurnError.TUN.ordinal)
                        return
                    }
                    try {
                        Mobile.startTunnel(config, fd.toLong())
                    } catch (e: UnsatisfiedLinkError) {
                        // JNI did not enter the native owner.
                        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                        throw e
                    }
                }
            }
            while (!stopping.get()) {
                val state = Mobile.getState()
                if (state.state == Mobile.StateAuthRequired) {
                    FreeTurnVkSession.invalidate(this)
                    host.failed(FreeTurnError.AUTH.ordinal)
                    return
                }
                if (state.state == Mobile.StateError || state.state == Mobile.StateIdle) {
                    host.failed(FreeTurnError.NETWORK.ordinal)
                    return
                }
                val sampledAt = SystemClock.elapsedRealtime()
                val tunnel = Mobile.tunnelStats()
                host.status(state.state, state.streams > 0, if (tunnel.up) tunnel.handshakeAgeSec else -1,
                    sampledAt)
                delay(200)
            }
        } catch (failure: FreeTurnFailure) {
            if (!stopping.get()) runCatching { host.failed(failure.code.ordinal) }
        } catch (_: Exception) {
            if (!stopping.get()) runCatching { host.failed(FreeTurnError.START.ordinal) }
        } catch (_: LinkageError) {
            if (!stopping.get()) runCatching { host.failed(FreeTurnError.START.ordinal) }
        }
    }

    private fun stopProcess() {
        if (!stopping.compareAndSet(false, true)) return
        if (!started.get()) {
            Process.killProcess(Process.myPid())
            return
        }
        scope.launch {
            delay(1_500)
            Process.killProcess(Process.myPid())
        }
        scope.launch {
            try {
                nativeLock.withLock { Mobile.stop() }
            } finally {
                Process.killProcess(Process.myPid())
            }
        }
    }
}
