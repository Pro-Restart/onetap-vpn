package com.onetapvpn.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.onetapvpn.dispatcher.EngineDispatcher
import com.onetapvpn.model.Engine
import com.onetapvpn.model.ServerProfile
import com.onetapvpn.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class AppVpnService : VpnService() {

    companion object {
        private const val TAG = "AppVpnService"
        private const val CHANNEL_ID = "onetap_vpn"
        private const val NOTIFICATION_ID = 2
        private const val CAPTCHA_CHANNEL = "onetap_freeturn_verification"
        private const val CAPTCHA_NOTIFICATION = 3

        private const val EXTRA_ENGINE = "engine"
        private const val EXTRA_LINK = "raw_link"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_FREETURN_TICKET = "freeturn_ticket"
        internal const val EXTRA_CAPTCHA_ID = "freeturn_captcha_id"
        internal const val ACTION_CAPTCHA = "com.onetapvpn.action.FREETURN_CAPTCHA"
        private const val ACTION_DISCONNECT = "com.onetapvpn.action.DISCONNECT"
        private var processController: SessionController? = null
        private val freeTurnTickets = FreeTurnProfileTickets(SystemClock::elapsedRealtime)

        @Synchronized
        private fun controller(context: Context): SessionController =
            processController ?: SessionController(
                CoroutineScope(SupervisorJob() + Dispatchers.Default),
                EngineDispatcher(context.applicationContext)::prepare
            ).also { processController = it }

        fun start(context: Context, profile: ServerProfile) {
            val ticket = if (profile.engine == Engine.FREETURN) freeTurnTickets.issue(profile) else null
            val intent = Intent(context, AppVpnService::class.java).apply {
                if (ticket == null) {
                    putExtra(EXTRA_ENGINE, profile.engine.name)
                    putExtra(EXTRA_LINK, profile.rawLink)
                    putExtra(EXTRA_LABEL, profile.label)
                } else {
                    putExtra(EXTRA_FREETURN_TICKET, ticket)
                }
            }
            if (ticket != null) {
                Handler(Looper.getMainLooper()).postDelayed({ freeTurnTickets.discard(ticket) }, FreeTurnProfileTickets.TTL_MILLIS)
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                ticket?.let(freeTurnTickets::discard)
                throw e
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AppVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var binding: VpnServiceBinding
    private var lastCommandWasFreeTurn = false

    override fun onCreate() {
        super.onCreate()
        MihomoEngine.attach(this)
        AndroidFreeTurn.attach(this)
        createNotificationChannel()
        binding = VpnServiceBinding(controller(applicationContext), scope, object : VpnServiceBinding.Actions {
            override fun startForeground() {
                this@AppVpnService.startForeground(NOTIFICATION_ID, buildNotification("Подключение…"))
            }

            override fun showState(state: SessionState) {
                val message = when (state.phase) {
                    SessionPhase.IDLE -> "Отключено"
                    SessionPhase.CONNECTING -> "Подключение…"
                    SessionPhase.CONNECTED -> "Подключено: ${state.label}"
                    SessionPhase.STOPPING -> "Остановка…"
                    SessionPhase.ERROR -> "Ошибка подключения"
                }
                val error = state.error
                if (lastCommandWasFreeTurn) AndroidFreeTurn.userError.value = error
                if (error != null) Log.w(TAG, error)
                updateNotification(if (error != null) "$message. $error" else message)
            }

            override fun reportFailure(message: String) {
                Log.w(TAG, message)
            }

            override fun removeForeground() {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }

            override fun stopService(startId: Int) {
                if (startId == 0) stopSelf() else stopSelfResult(startId)
            }
        })
        scope.launch {
            AndroidFreeTurn.captcha.state.combine(AndroidFreeTurn.activityVisible) { request, visible ->
                request.forNotification(visible, getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true)
            }.collect(::showCaptchaNotification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            binding.stop(startId)
            return START_NOT_STICKY
        }

        val accepted = binding.start(startId) {
            val ticket = intent?.getStringExtra(EXTRA_FREETURN_TICKET)
            if (ticket != null) {
                lastCommandWasFreeTurn = true
                freeTurnTickets.take(ticket).also { profile ->
                    AndroidFreeTurn.userError.value = if (profile == null) "Запрос FreeTurn устарел." else null
                }
            } else {
                lastCommandWasFreeTurn = false
                AndroidFreeTurn.userError.value = null
                vpnProfile(
                    intent?.getStringExtra(EXTRA_ENGINE),
                    intent?.getStringExtra(EXTRA_LINK),
                    intent?.getStringExtra(EXTRA_LABEL)
                )?.takeUnless { it.engine == Engine.FREETURN }
            }
        }
        return if (accepted) START_STICKY else START_NOT_STICKY
    }

    override fun onRevoke() {
        scope.launch { binding.revoke() }
    }

    override fun onDestroy() {
        if (::binding.isInitialized) binding.destroy()
        scope.cancel()
        MihomoEngine.detach(this)
        AndroidFreeTurn.detach(this)
        showCaptchaNotification(null)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "OneTap VPN", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CAPTCHA_CHANNEL, "Проверка FreeTurn", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OneTap VPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun showCaptchaNotification(request: FreeTurnCaptcha.Request?) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (request == null || !manager.areNotificationsEnabled()) {
            manager.cancel(CAPTCHA_NOTIFICATION)
            return
        }
        val open = Intent(this, MainActivity::class.java).apply {
            action = ACTION_CAPTCHA
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_CAPTCHA_ID, request.id)
        }
        val pending = PendingIntent.getActivity(this, CAPTCHA_NOTIFICATION, open,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CAPTCHA_CHANNEL)
            .setContentTitle("Требуется проверка FreeTurn")
            .setContentText("Откройте OneTap VPN, чтобы продолжить подключение.")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        try {
            manager.notify(CAPTCHA_NOTIFICATION, notification)
        } catch (_: SecurityException) {
            // The current request remains accessible in the activity.
        }
    }
}
