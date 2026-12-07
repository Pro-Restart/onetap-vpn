package com.onetapvpn.engine

import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class VpnServiceBinding(
    private val controller: SessionController,
    private val scope: CoroutineScope,
    private val actions: Actions
) {
    interface Actions {
        fun startForeground()
        fun showState(state: SessionState)
        fun reportFailure(message: String)
        fun removeForeground()
        fun stopService(startId: Int)
    }

    private val owner = controller.attach()
    private var startId = 0
    private var foreground = false
    private var notificationRemoved = false
    private var closing = false
    private var detached = false
    private var finishing: Job? = null
    private val observation = scope.launch {
        owner.state.collect { state ->
            if (foreground && canUpdateService() && state.phase != SessionPhase.IDLE) {
                actions.showState(state)
            }
        }
    }

    fun start(id: Int, expectedAttempt: Long? = null, readProfile: () -> ServerProfile?): Boolean {
        startId = id
        if (closing || !canUpdateService()) return false
        try {
            val profile = readProfile()
            if (profile == null) {
                if (!foreground) stop()
                return false
            }
            if (!foreground) {
                actions.startForeground()
                foreground = true
            }
            controller.connect(owner, profile, expectedAttempt)
            return true
        } catch (e: Exception) {
            controller.reportCommandFailure(owner, (e as? SessionFailure)?.problem
                ?: SessionProblem(SessionError.START, "Не удалось запустить VPN по полученной команде."))
            actions.reportFailure("Не удалось запустить VPN по полученной команде.")
            if (!foreground) stop()
            return false
        }
    }

    fun restartForAppBypass(apps: Boolean, sites: Boolean, prefixes: Boolean) {
        if (foreground && !closing && canUpdateService()) controller.restartForAppBypass(owner, apps, sites, prefixes)
    }

    fun stop(id: Int = startId) {
        startId = id
        close(revoked = false)
    }

    fun stopAttempt(id: Int, attemptId: Long?) {
        startId = id
        if (!foreground) {
            if (!closing) stop()
            return
        }
        if (attemptId == null || closing || detached) return
        scope.launch {
            val result = controller.disconnectAttempt(owner, attemptId) ?: return@launch
            closing = true
            finish(result)
        }
    }

    fun revoke() = close(revoked = true)

    fun destroy() {
        if (detached) return
        if (canUpdateService()) removeNotification()
        detached = true
        observation.cancel()
        finishing?.cancel()
        controller.detach(owner)
    }

    private fun close(revoked: Boolean) {
        if (detached || closing) return
        closing = true
        val result = if (revoked) controller.revoke(owner) else controller.disconnect(owner)
        finishing = scope.launch {
            finish(result.await())
        }
    }

    private fun finish(stop: StopResult) {
        if (canUpdateService()) {
            try {
                if (stop == StopResult.FAILED || stop == StopResult.TIMED_OUT) {
                    actions.reportFailure("Остановка VPN не подтверждена.")
                }
            } finally {
                try {
                    removeNotification()
                } finally {
                    foreground = false
                    actions.stopService(startId)
                }
            }
        }
    }

    private fun removeNotification() {
        if (notificationRemoved) return
        notificationRemoved = true
        try {
            actions.removeForeground()
        } catch (_: Exception) {
            actions.reportFailure("Не удалось снять VPN-уведомление.")
        }
    }

    private fun canUpdateService() = !detached && controller.isLatest(owner)
}

internal fun vpnProfile(engine: String?, link: String?, label: String?): ServerProfile? {
    if (engine == null || link == null) return null
    return ServerProfile(Engine.valueOf(engine), link, label ?: "OneTap VPN")
}
