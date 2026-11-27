package com.onetapvpn.engine

import android.content.Context
import com.onetapvpn.model.ServerProfile
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.StringReader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class AmneziaWgEngine(
    private val worker: CoroutineDispatcher,
    private val setState: (Tunnel, Tunnel.State, Config?) -> Tunnel.State
) {
    constructor(context: Context) : this(Dispatchers.IO, goBackend(context))

    private val backendLock = Mutex()

    suspend fun prepare(profile: ServerProfile): PreparedVpnSession = withContext(worker) {
        if (!profile.rawLink.contains("[Interface]", ignoreCase = true)) {
            throw SessionFailure("Используйте текстовый конфиг WireGuard (.conf).")
        }
        val config = try {
            Config.parse(StringReader(profile.rawLink).buffered())
        } catch (_: Exception) {
            throw SessionFailure("Не удалось разобрать конфиг WireGuard.")
        }
        val name = profile.label.takeIf { !Tunnel.isNameInvalid(it) } ?: "onetap-wg"
        Attempt(config, name)
    }

    private inner class Attempt(private val config: Config, private val name: String) : PreparedVpnSession {
        private var tunnel: Tunnel? = null

        override suspend fun connect(id: Long, onEvent: (Long, EngineEvent) -> Unit) = withContext(worker) {
            backendLock.withLock {
                ensureActive()
                val candidate = object : Tunnel {
                    override fun getName(): String = this@Attempt.name

                    override fun onStateChange(newState: Tunnel.State) {
                        if (newState == Tunnel.State.DOWN) onEvent(id, EngineEvent.DOWN)
                    }
                }
                tunnel = candidate
                if (setState(candidate, Tunnel.State.UP, config) != Tunnel.State.UP) {
                    throw SessionFailure("WireGuard не подтвердил подключение.")
                }
            }
        }

        override suspend fun disconnect(id: Long): StopResult = withContext(worker) {
            backendLock.withLock {
                val current = tunnel ?: return@withLock StopResult.RELEASED
                if (setState(current, Tunnel.State.DOWN, null) != Tunnel.State.DOWN) {
                    return@withLock StopResult.FAILED
                }
                tunnel = null
                StopResult.RELEASED
            }
        }
    }

    private companion object {
        fun goBackend(context: Context): (Tunnel, Tunnel.State, Config?) -> Tunnel.State {
            val backend by lazy { GoBackend(context.applicationContext) }
            return { tunnel, state, config -> backend.setState(tunnel, state, config) }
        }
    }
}
