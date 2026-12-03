package com.onetapvpn.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ComponentName
import android.service.quicksettings.TileService
import com.onetapvpn.ui.ProcessProfileCatalog
import com.onetapvpn.profiles.nextAvailableProfile
import android.content.Intent
import android.net.VpnService
import android.net.TrafficStats
import android.os.Process
import com.onetapvpn.ui.TrafficSample
import android.net.Uri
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
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AppVpnService : VpnService() {

    companion object {
        private const val TAG = "AppVpnService"
        private const val CHANNEL_ID = "onetap_vpn"
        private const val NOTIFICATION_ID = 1001

        private const val EXTRA_ENGINE = "engine"
        private const val EXTRA_LINK = "raw_link"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_FREETURN_TICKET = "freeturn_ticket"
        private const val ACTION_DISCONNECT = "com.onetapvpn.action.DISCONNECT"
        private const val ACTION_NEXT = "com.onetapvpn.action.NEXT"
        private const val EXTRA_CATALOG_ID = "catalog_id"
        private const val EXTRA_ATTEMPT = "vpn_attempt"
        private val processToken = UUID.randomUUID().toString()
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
                putExtra(EXTRA_CATALOG_ID, profile.catalogId?.toString())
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

        @Volatile private var baseline: Pair<Long, TrafficSample>? = null

        internal fun trafficBaseline(attemptId: Long): TrafficSample? =
            baseline?.takeIf { it.first == attemptId }?.second

        internal fun states(context: Context) = controller(context).state

        private fun attemptIntent(context: Context, attemptId: Long, command: String = ACTION_DISCONNECT) =
            Intent(context, AppVpnService::class.java).apply {
                action = command
                data = Uri.Builder().scheme("onetap").authority(processToken)
                    .appendPath(attemptId.toString()).build()
                putExtra(EXTRA_ATTEMPT, attemptId)
            }

        internal fun stop(context: Context, attemptId: Long) {
            context.startService(attemptIntent(context, attemptId))
        }

    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var binding: VpnServiceBinding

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
                val attempt = state.attemptId
                if (attempt != null && baseline?.first != attempt && state.canDisconnect) {
                    baseline = attempt to TrafficSample(SystemClock.elapsedRealtime(),
                        TrafficStats.getUidRxBytes(Process.myUid()), TrafficStats.getUidTxBytes(Process.myUid()))
                }
                updateNotification(state)
                TileService.requestListeningState(this@AppVpnService, ComponentName(this@AppVpnService, OneTapVpnTileService::class.java))
            }

            override fun reportFailure(message: String) {
                Log.w(TAG, message)
            }

            override fun removeForeground() {
                stopForeground(STOP_FOREGROUND_REMOVE)
                TileService.requestListeningState(this@AppVpnService, ComponentName(this@AppVpnService, OneTapVpnTileService::class.java))
            }

            override fun stopService(startId: Int) {
                if (startId == 0) stopSelf() else stopSelfResult(startId)
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            binding.stopAttempt(startId, intent.getLongExtra(EXTRA_ATTEMPT, -1L)
                .takeIf { it > 0 && intent.data?.authority == processToken })
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_NEXT) {
            val state = states(this).value
            if (intent.data?.authority == processToken && state.canDisconnect &&
                state.attemptId == intent.getLongExtra(EXTRA_ATTEMPT, -1)) {
                val catalog = ProcessProfileCatalog.get(application)
                var profile: ServerProfile? = null
                val next = nextAvailableProfile(catalog.profiles, state.catalogId ?: catalog.selected?.id) { entry ->
                    profile = entry.backgroundProfile(this, catalog.freeTurnMode)
                    profile != null
                }
                if (next != null && binding.start(startId, state.attemptId) { profile }) catalog.select(next.id)
            } else if (!state.canDisconnect) binding.stopAttempt(startId, null)
            return START_NOT_STICKY
        }

        binding.start(startId) {
            val ticket = intent?.getStringExtra(EXTRA_FREETURN_TICKET)
            if (ticket != null) {
                freeTurnTickets.take(ticket)
                    ?: throw SessionFailure("Запрос FreeTurn устарел.")
            } else {
                vpnProfile(
                    intent?.getStringExtra(EXTRA_ENGINE),
                    intent?.getStringExtra(EXTRA_LINK),
                    intent?.getStringExtra(EXTRA_LABEL)
                )?.takeUnless { it.engine == Engine.FREETURN }?.copy(
                    catalogId = intent?.getStringExtra(EXTRA_CATALOG_ID)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        scope.launch { binding.revoke() }
    }

    override fun onDestroy() {
        if (::binding.isInitialized) binding.destroy()
        scope.cancel()
        MihomoEngine.detach(this)
        AndroidFreeTurn.detach(this)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "OneTap VPN", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, attemptId: Long? = null): Notification {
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
            .apply {
                if (attemptId != null) {
                    val stop = PendingIntent.getService(
                        this@AppVpnService, 0, attemptIntent(this@AppVpnService, attemptId),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                    val next = PendingIntent.getService(
                        this@AppVpnService, 0, attemptIntent(this@AppVpnService, attemptId, ACTION_NEXT),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                    addAction(android.R.drawable.ic_media_next, "Сменить", next)
                    addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stop)
                }
            }
            .build()
    }

    private fun updateNotification(state: SessionState) {
        val manager = getSystemService(NotificationManager::class.java)
        val text = listOfNotNull(state.displayText(), state.label).joinToString(" · ")
        val notification = buildNotification(text, state.attemptId.takeIf { state.canDisconnect })
        try {
            manager?.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Foreground operation and in-app controls remain available.
        }
    }


}
