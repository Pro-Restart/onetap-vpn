package com.onetapvpn.engine

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.parser.MihomoProfiles
import com.onetapvpn.routing.AppBypassRepository
import com.onetapvpn.routing.RoscomRuleCache
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object MihomoEngine {
    private val service = AtomicReference<AppVpnService?>()

    fun attach(vpn: AppVpnService) { service.set(vpn) }
    fun detach(vpn: AppVpnService) { service.compareAndSet(vpn, null) }

    suspend fun prepare(profile: ServerProfile): PreparedVpnSession = withContext(Dispatchers.IO) {
        val vpn = service.get() ?: throw SessionFailure("Служба VPN недоступна.")
        val sites = AppBypassRepository.get(vpn).settings.value.sites
        val fallback = MihomoProfiles.config(profile.rawLink, sites)
            ?: throw SessionFailure("Некорректный профиль сервера.")
        AndroidMihomoRuntime.checkAvailable()
        if (VpnService.prepare(vpn) != null) throw SessionFailure("Разрешение на VPN не получено.")
        val cached = RoscomRuleCache.cachedAndRefresh(vpn)
        val extended = if (cached.isEmpty()) null else MihomoProfiles.config(profile.rawLink, sites, cached)
        val config = extended?.takeIf { runCatching { AndroidMihomoRuntime.validate(it) }.isSuccess }
            ?: fallback.also {
                checked("Не удалось применить настройки подключения.") { AndroidMihomoRuntime.validate(it) }
            }
        MihomoSession(vpn, config) { service.get() === vpn }
    }
}

private class MihomoSession(
    private val vpn: AppVpnService,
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
                checked("Не удалось запустить VPN.") {
                    val fd = vpn.Builder()
                        .setSession(vpn.getString(com.onetapvpn.R.string.app_name))
                        .setMtu(MihomoProfiles.MTU)
                        .addAddress(MihomoProfiles.TUN_ADDRESS, 30)
                        .addRoute("0.0.0.0", 0)
                        .addDnsServer(MihomoProfiles.TUN_DNS)
                        .also(vpn::applyAppBypass)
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
        throw SessionFailure("Не удалось загрузить компонент VPN.")
    }
}
