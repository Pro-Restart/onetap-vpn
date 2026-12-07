package com.onetapvpn.engine

import android.app.Notification
import com.onetapvpn.routing.AppBypassRepository
import com.onetapvpn.routing.RoscomRuleCache
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.ComponentName
import android.service.quicksettings.TileService
import com.onetapvpn.ui.profileDisplayName
import com.onetapvpn.ui.ProcessProfileCatalog
import com.onetapvpn.ui.notificationSpeed
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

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
        private const val ACTION_PICK = "com.onetapvpn.action.PICK"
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

        private val mutableTraffic = MutableStateFlow<SessionTraffic?>(null)
        internal val traffic = mutableTraffic.asStateFlow()

        internal fun states(context: Context) = controller(context).state

        private fun attemptIntent(context: Context, attemptId: Long, command: String = ACTION_DISCONNECT) =
            Intent(context, AppVpnService::class.java).apply {
                action = command
                data = Uri.Builder().scheme("onetap").authority(processToken)
                    .appendPath(attemptId.toString()).build()
                putExtra(EXTRA_ATTEMPT, attemptId)
            }

        internal fun pickerAttempt(intent: Intent): Long? =
            intent.data?.takeIf { it.authority == processToken }?.lastPathSegment?.toLongOrNull()

        internal fun pick(context: Context, attempt: Long, id: UUID) {
            context.startService(attemptIntent(context, attempt, ACTION_PICK).putExtra(EXTRA_CATALOG_ID, id.toString()))
        }

        internal fun stop(context: Context, attemptId: Long) {
            context.startService(attemptIntent(context, attemptId))
        }

    }

    internal fun applyAppBypass(builder: Builder) {
        AppBypassRepository.get(this).applyTo(builder)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var binding: VpnServiceBinding
    private var baseline: Pair<Long, TrafficSample>? = null

    private fun trafficSample() = TrafficSample(SystemClock.elapsedRealtime(),
        TrafficStats.getUidRxBytes(Process.myUid()), TrafficStats.getUidTxBytes(Process.myUid()))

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
                    baseline = attempt to trafficSample()
                }
                monitorSpeed(state)
                TileService.requestListeningState(this@AppVpnService, ComponentName(this@AppVpnService, OneTapVpnTileService::class.java))
            }

            override fun reportFailure(message: String) {
                Log.w(TAG, message)
            }

            override fun removeForeground() {
                speedJob?.cancel()
                mutableTraffic.value = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                TileService.requestListeningState(this@AppVpnService, ComponentName(this@AppVpnService, OneTapVpnTileService::class.java))
            }

            override fun stopService(startId: Int) {
                if (startId == 0) stopSelf() else stopSelfResult(startId)
            }
        })
        var cacheStamp = RoscomRuleCache.status.value.mapValues { it.value.updatedAt }
        scope.launch {
            RoscomRuleCache.status.collect { state ->
                if (state.values.any { it.refreshing }) return@collect
                val next = state.mapValues { it.value.updatedAt }
                val refreshed = next.any { (key, time) -> time > (cacheStamp[key] ?: 0L) }
                cacheStamp = next
                if (refreshed) binding.restartForAppBypass(apps = false, sites = true, prefixes = false)
            }
        }
        val bypass = AppBypassRepository.get(this)
        var previous = bypass.settings.value
        scope.launch {
            bypass.settings.collectLatest { current ->
                if (previous == current) return@collectLatest
                delay(250)
                val eligible = withContext(Dispatchers.IO) { bypass.packages().map { it.packageName } }
                val changed = previous.excludedPackages(eligible) != current.excludedPackages(eligible)
                val sitesChanged = previous.sites != current.sites
                val prefixesChanged = previous.sites.trustTunnelPrefixes != current.sites.trustTunnelPrefixes
                previous = current
                if (changed || sitesChanged || prefixesChanged) {
                    binding.restartForAppBypass(changed, sitesChanged, prefixesChanged)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            binding.stopAttempt(startId, intent.getLongExtra(EXTRA_ATTEMPT, -1L)
                .takeIf { it > 0 && intent.data?.authority == processToken })
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_PICK) {
            val state = states(this).value
            val catalog = ProcessProfileCatalog.get(application)
            val id = intent.getStringExtra(EXTRA_CATALOG_ID)
            val chosen = if (catalog.canChangeCatalog) catalog.profiles.find { it.id.toString() == id } else null
            if (canPick(state, pickerAttempt(intent), chosen?.id) && chosen != null) {
                val profile = chosen.backgroundProfile(this)
                if (profile != null && binding.start(startId, state.attemptId) { profile }) catalog.select(chosen.id)
            } else if (!state.canDisconnect) binding.stopAttempt(startId, null)
            return START_NOT_STICKY
        }

        binding.start(startId) {
            val ticket = intent?.getStringExtra(EXTRA_FREETURN_TICKET)
            if (ticket != null) {
                freeTurnTickets.take(ticket)
                    ?: throw SessionFailure("Запрос на подключение устарел.")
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

    private fun buildNotification(text: String, attemptId: Long? = null, title: String = "OneTap VPN"): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (attemptId != null) {
                    val stop = PendingIntent.getService(
                        this@AppVpnService, 0, attemptIntent(this@AppVpnService, attemptId),
                        PendingIntent.FLAG_IMMUTABLE
                    )
                    val next = PendingIntent.getActivity(
                        this@AppVpnService, 0, Intent(this@AppVpnService, ServerPickerActivity::class.java).apply {
                            data = attemptIntent(this@AppVpnService, attemptId).data
                        },
                        PendingIntent.FLAG_IMMUTABLE
                    )
                    addAction(android.R.drawable.ic_media_next, "Сменить", next)
                    addAction(android.R.drawable.ic_menu_close_clear_cancel, "Отключить", stop)
                }
            }
            .build()
    }

    private var speedJob: Job? = null

    private fun monitorSpeed(state: SessionState) {
        speedJob?.cancel()
        updateNotification(state)
        mutableTraffic.value = null
        val attempt = state.attemptId ?: return
        if (state.phase != SessionPhase.CONNECTED) return
        speedJob = scope.launch {
            val start = baseline?.takeIf { it.first == attempt }?.second ?: trafficSample()
            var shown: String? = null
            sampleTraffic(attempt, start, { states(this@AppVpnService).value == state }, ::trafficSample).collect {
                mutableTraffic.value = it
                val speed = notificationSpeed(it.display)
                if (shown != speed) updateNotification(state, speed)
                shown = speed
            }
        }
    }

    private fun updateNotification(state: SessionState, speed: String? = null) {
        val manager = getSystemService(NotificationManager::class.java)
        val status = listOfNotNull(state.displayText(), state.label?.let(::profileDisplayName)).joinToString(" · ")
        val notification = buildNotification(
            speed ?: status,
            state.attemptId.takeIf { state.canDisconnect },
            if (speed == null) "OneTap VPN" else status
        )
        try {
            manager?.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Foreground operation and in-app controls remain available.
        }
    }


}
