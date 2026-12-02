package com.onetapvpn.engine

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.MihomoProfiles
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object MihomoEngine {
    private val service = AtomicReference<VpnService?>()

    fun attach(vpn: VpnService) { service.set(vpn) }
    fun detach(vpn: VpnService) { service.compareAndSet(vpn, null) }

    suspend fun prepare(profile: ServerProfile): PreparedVpnSession = withContext(Dispatchers.IO) {
        val vpn = service.get() ?: throw SessionFailure("Служба Mihomo недоступна.")
        val config = MihomoProfiles.config(profile.rawLink)
            ?: throw SessionFailure("Некорректный профиль Mihomo.")
        AndroidMihomoRuntime.checkAvailable()
        if (VpnService.prepare(vpn) != null) throw SessionFailure("Разрешение на VPN не получено.")
        checked("Mihomo отклонил конфигурацию.") { AndroidMihomoRuntime.validate(config) }
        MihomoSession(vpn, config) { service.get() === vpn }
    }
}

private class MihomoSession(
    private val vpn: VpnService,
    private val config: String,
    private val isAttached: () -> Boolean
) : PreparedVpnSession {
    private val mutex = Mutex()
    private var tun: ParcelFileDescriptor? = null
    private var nativeAttempted = false
    private var cancelled = false

    override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (cancelled || !isAttached()) throw CancellationException()
                checked("Не удалось запустить VPN Mihomo.") {
                    val fd = vpn.Builder()
                        .setSession("OneTap VPN · Mihomo")
                        .setMtu(MihomoProfiles.MTU)
                        .addAddress(MihomoProfiles.TUN_ADDRESS, 30)
                        .addRoute("0.0.0.0", 0)
                        .addDnsServer(MihomoProfiles.TUN_DNS)
                        .establish() ?: throw SessionFailure("Android не создал VPN-интерфейс.")
                    tun = fd
                    // Go duplicates the borrowed FD. Android keeps this PFD until native stop.
                    nativeAttempted = true
                    AndroidMihomoRuntime.start(config, fd.fd.toLong(), vpn)
                }
            }
        }

    override suspend fun disconnect(id: Long): StopResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            cancelled = true
            val stopped = !nativeAttempted || runCatching { AndroidMihomoRuntime.stop() }.isSuccess
            nativeAttempted = false
            val fd = tun
            tun = null
            val closed = runCatching { fd?.close() }.isSuccess
            if (stopped && closed) StopResult.RELEASED else {
                Log.w("MihomoEngine", "cleanup_failed")
                StopResult.FAILED
            }
        }
    }
}

private inline fun checked(message: String, action: () -> Unit) {
    try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SessionFailure) {
        throw e
    } catch (_: Exception) {
        throw SessionFailure(message)
    } catch (_: LinkageError) {
        throw SessionFailure("Не удалось загрузить ядро Mihomo.")
    }
}
