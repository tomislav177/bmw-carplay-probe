package io.bimmergestalt.bmwcarplay.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import io.bimmergestalt.bmwcarplay.ProbeApp
import io.bimmergestalt.bmwcarplay.R
import io.bimmergestalt.bmwcarplay.iap2.csm.Iap2Parsers
import io.bimmergestalt.bmwcarplay.input.BmwTouchAccessibilityService
import io.bimmergestalt.bmwcarplay.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service running ONLY while the user has actively started a BMW CarPlay session.
 *
 * Uses `connectedDevice` always, and adds `mediaProjection` strictly AFTER the user has granted
 * `MediaProjectionManager.createScreenCaptureIntent()` (required by Android 14–17 FGS rules).
 * Renews CPU + screen wake locks every 30 min (45 min crash-safe leash) and pairs with
 * [BmwTouchAccessibilityService.setKeepScreenOnOverlay] so multi-hour road trips never suffer
 * Doze throttling or phone auto-lock even when Google Maps / TuneIn / Spotify is in foreground.
 * Releases all sockets, VirtualDisplay, MediaProjection, and wake locks immediately on stop so
 * idle battery drain is 0.0%.
 */
class ProbeForegroundService : Service() {

    companion object {
        const val ACTION_START_FULL = "io.bimmergestalt.bmwcarplay.ACTION_START_FULL"
        const val ACTION_START_MANUAL_WIFI = "io.bimmergestalt.bmwcarplay.ACTION_START_MANUAL_WIFI"
        const val ACTION_UPDATE_KEEP_SCREEN_ON = "io.bimmergestalt.bmwcarplay.ACTION_UPDATE_KEEP_SCREEN_ON"
        const val ACTION_STOP = "io.bimmergestalt.bmwcarplay.ACTION_STOP"

        const val EXTRA_WIFI_SSID = "extra_wifi_ssid"
        const val EXTRA_WIFI_PASS = "extra_wifi_pass"
        const val EXTRA_WIFI_SECURITY_CODE = "extra_wifi_sec"
        const val EXTRA_MP_RESULT_CODE = "extra_mp_result_code"
        const val EXTRA_MP_DATA = "extra_mp_data"
        const val EXTRA_KEEP_SCREEN_ON = "extra_keep_screen_on"

        private const val CHANNEL_ID = "bmw_carplay_probe_active"
        private const val ALERT_CHANNEL_ID = "bmw_carplay_probe_wifi_alert"
        private const val NOTIFICATION_ID = 1048
        private const val WIFI_ALERT_NOTIFICATION_ID = 1049
        // Renew every 30 min with a 45 min crash-safe leash so 3+ hour road trips never hit Doze or auto-lock
        private const val WAKELOCK_LEASE_MS = 45 * 60 * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 30 * 60 * 1000L

        fun startFull(
            context: Context,
            mpResultCode: Int = Activity.RESULT_CANCELED,
            mpData: Intent? = null,
        ) {
            val intent = Intent(context, ProbeForegroundService::class.java).apply {
                action = ACTION_START_FULL
                putExtra(EXTRA_MP_RESULT_CODE, mpResultCode)
                if (mpData != null) {
                    putExtra(EXTRA_MP_DATA, mpData)
                }
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun startManualWifi(
            context: Context,
            ssid: String,
            passphrase: String,
            securityCode: Int,
            mpResultCode: Int = Activity.RESULT_CANCELED,
            mpData: Intent? = null,
        ) {
            val intent = Intent(context, ProbeForegroundService::class.java).apply {
                action = ACTION_START_MANUAL_WIFI
                putExtra(EXTRA_WIFI_SSID, ssid)
                putExtra(EXTRA_WIFI_PASS, passphrase)
                putExtra(EXTRA_WIFI_SECURITY_CODE, securityCode)
                putExtra(EXTRA_MP_RESULT_CODE, mpResultCode)
                if (mpData != null) {
                    putExtra(EXTRA_MP_DATA, mpData)
                }
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun updateKeepScreenOn(context: Context, enabled: Boolean) {
            val app = context.applicationContext as? ProbeApp
            if (app?.orchestrator?.state?.value?.isRunning != true) {
                BmwTouchAccessibilityService.setKeepScreenOnOverlay(false)
                return
            }
            BmwTouchAccessibilityService.setKeepScreenOnOverlay(enabled)
            val intent = Intent(context, ProbeForegroundService::class.java).apply {
                action = ACTION_UPDATE_KEEP_SCREEN_ON
                putExtra(EXTRA_KEEP_SCREEN_ON, enabled)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            cancelWifiReadyAlert(context)
            BmwTouchAccessibilityService.setKeepScreenOnOverlay(false)
            val intent = Intent(context, ProbeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        /**
         * Posts a high-priority heads-up notification when BMW sends 0x5703 while MainActivity
         * is in the background, so one tap brings MainActivity to the foreground for WifiNetworkSpecifier.
         */
        fun showWifiReadyAlert(context: Context, ssid: String) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val alertChannel = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    context.getString(R.string.notif_alert_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.notif_alert_channel_desc)
                    enableVibration(true)
                }
                nm.createNotificationChannel(alertChannel)

                val openIntent = PendingIntent.getActivity(
                    context,
                    2,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )

                val text = "Dodirni odmah za spajanje na \"$ssid\" (BMW čeka ~60 s)"
                val notif = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_probe_notif)
                    .setContentTitle("BMW Wi-Fi spreman — vrati se u aplikaciju!")
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .setContentIntent(openIntent)
                    .build()
                nm.notify(WIFI_ALERT_NOTIFICATION_ID, notif)
            }
        }

        fun cancelWifiReadyAlert(context: Context) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.cancel(WIFI_ALERT_NOTIFICATION_ID)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectJob: Job? = null
    private var wakeLockRenewJob: Job? = null
    private var partialWakeLock: PowerManager.WakeLock? = null
    private var screenWakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as ProbeApp
        when (intent?.action) {
            ACTION_STOP -> {
                stopSessionAndSelf(app)
                return START_NOT_STICKY
            }

            ACTION_UPDATE_KEEP_SCREEN_ON -> {
                if (app.orchestrator.state.value.isRunning) {
                    val enabled = intent.getBooleanExtra(EXTRA_KEEP_SCREEN_ON, app.prefs.keepScreenOn)
                    applyKeepScreenOnLocks(app, enabled)
                }
                return START_NOT_STICKY
            }

            ACTION_START_MANUAL_WIFI -> {
                val ssid = intent.getStringExtra(EXTRA_WIFI_SSID).orEmpty()
                val pass = intent.getStringExtra(EXTRA_WIFI_PASS).orEmpty()
                val secCode = intent.getIntExtra(EXTRA_WIFI_SECURITY_CODE, 2)
                val mpResultCode = intent.getIntExtra(EXTRA_MP_RESULT_CODE, Activity.RESULT_CANCELED)
                val mpData = IntentCompat.getParcelableExtra(intent, EXTRA_MP_DATA, Intent::class.java)
                val hasMpConsent = mpResultCode == Activity.RESULT_OK && mpData != null

                if (!promoteForeground(app, "Ručni Wi-Fi test: $ssid...", withMediaProjection = hasMpConsent)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startWakeLocksWithRenewal(app)
                attachOrClearProjection(app, mpResultCode, mpData)
                observeOrchestratorStatus(app)
                app.orchestrator.startManualWifiTest(
                    ssid = ssid,
                    passphrase = pass,
                    securityType = Iap2Parsers.WifiSecurityType.fromCode(secCode),
                )
            }

            ACTION_START_FULL, null -> {
                val mpResultCode = intent?.getIntExtra(EXTRA_MP_RESULT_CODE, Activity.RESULT_CANCELED)
                    ?: Activity.RESULT_CANCELED
                val mpData = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_MP_DATA, Intent::class.java) }
                val hasMpConsent = mpResultCode == Activity.RESULT_OK && mpData != null

                if (!promoteForeground(app, "Pokrećem BMW CarPlay Probe…", withMediaProjection = hasMpConsent)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startWakeLocksWithRenewal(app)
                attachOrClearProjection(app, mpResultCode, mpData)
                observeOrchestratorStatus(app)
                val ok = app.orchestrator.startFullProbe()
                if (!ok) {
                    app.orchestrator.clearMediaProjection()
                    stopSessionAndSelf(app, stopOrchestrator = false)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val app = application as? ProbeApp
        stateCollectJob?.cancel()
        stateCollectJob = null
        if (app != null) {
            if (app.orchestrator.state.value.isRunning) {
                app.logger.log("SESIJA", "Aplikacija uklonjena iz nedavnih zadataka (onTaskRemoved) — uredno zaustavljam sesiju i vraćam glasnoću")
                app.orchestrator.stop()
            } else {
                app.spotifyWebHost.shutdown("uklonjeno iz nedavnih zadataka")
                io.bimmergestalt.bmwcarplay.audio.CarPlayAudioSender.VolumeRestorer.restoreIfNeeded(
                    context = this,
                    prefs = app.prefs,
                    logger = app.logger,
                    pauseMediaFirst = true,
                    reason = "zatvaranje aplikacije (onTaskRemoved)",
                )
            }
        }
        releaseAllWakeLocks()
        removeForegroundNotification()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        stateCollectJob = null
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        serviceScope.cancel()
        val app = application as? ProbeApp
        if (app?.orchestrator?.state?.value?.isRunning == true) {
            app.orchestrator.stop()
        } else {
            app?.orchestrator?.clearMediaProjection()
        }
        if (app != null) {
            io.bimmergestalt.bmwcarplay.audio.CarPlayAudioSender.VolumeRestorer.restoreIfNeeded(
                context = this,
                prefs = app.prefs,
                logger = app.logger,
                pauseMediaFirst = true,
                reason = "gašenje foreground servisa (onDestroy)",
            )
        }
        releaseAllWakeLocks()
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    private fun stopSessionAndSelf(app: ProbeApp, stopOrchestrator: Boolean = true) {
        // Cancel status observer FIRST so no late state emission can recreate a ghost ongoing notification
        stateCollectJob?.cancel()
        stateCollectJob = null
        if (stopOrchestrator) {
            app.orchestrator.stop()
        }
        releaseAllWakeLocks()
        removeForegroundNotification()
        stopSelf()
    }

    private fun removeForegroundNotification() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    private fun attachOrClearProjection(app: ProbeApp, resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val projection = runCatching { mpm?.getMediaProjection(resultCode, data) }
                .onFailure { e ->
                    app.logger.log("MIRROR", "✗ getMediaProjection nije uspio: ${e.message}")
                }
                .getOrNull()
            if (projection != null) {
                app.orchestrator.attachMediaProjection(projection)
            } else {
                app.orchestrator.clearMediaProjection()
            }
        } else {
            app.orchestrator.clearMediaProjection()
        }
    }

    private fun observeOrchestratorStatus(app: ProbeApp) {
        stateCollectJob?.cancel()
        stateCollectJob = serviceScope.launch {
            app.orchestrator.state
                .map { it.statusHeadlineHr }
                .distinctUntilChanged()
                .collect { headline ->
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIFICATION_ID, buildNotification(headline))
                }
        }
    }

    private fun promoteForeground(
        app: ProbeApp,
        statusText: String,
        withMediaProjection: Boolean,
    ): Boolean {
        val notification = buildNotification(statusText)
        val fgsType = if (withMediaProjection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        return runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                fgsType,
            )
            true
        }.onFailure { e ->
            app.logger.log("SESIJA", "✗ Foreground servis nije dopušten (${e.javaClass.simpleName}): ${e.message}")
        }.getOrDefault(false)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ProbeForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_probe_notif)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.btn_stop), stopIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startWakeLocksWithRenewal(app: ProbeApp) {
        acquireOrRenewPartialWakeLock()
        applyKeepScreenOnLocks(app, app.prefs.keepScreenOn)

        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = serviceScope.launch {
            while (isActive) {
                delay(WAKELOCK_RENEW_INTERVAL_MS)
                if (!app.orchestrator.state.value.isRunning) break
                acquireOrRenewPartialWakeLock()
                if (app.prefs.keepScreenOn) {
                    acquireOrRenewScreenWakeLock()
                    BmwTouchAccessibilityService.setKeepScreenOnOverlay(true)
                }
                app.logger.log(
                    "SESIJA",
                    "✓ WakeLock obnovljen za dugu vožnju (+45 min, ekranBudan=${app.prefs.keepScreenOn})",
                )
            }
        }
    }

    private fun applyKeepScreenOnLocks(app: ProbeApp, keepScreenOn: Boolean) {
        BmwTouchAccessibilityService.setKeepScreenOnOverlay(keepScreenOn)
        if (keepScreenOn) {
            acquireOrRenewScreenWakeLock()
            app.logger.log("SESIJA", "✓ Zaštita od zaključavanja mobitela aktivna (WakeLock + Pristupačnost overlay)")
        } else {
            releaseScreenWakeLock()
        }
    }

    private fun acquireOrRenewPartialWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        val wl = partialWakeLock ?: pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "BMWCarPlayProbe::ActiveSessionWakeLock",
        ).apply {
            setReferenceCounted(false)
        }.also { partialWakeLock = it }
        runCatching { wl.acquire(WAKELOCK_LEASE_MS) }
    }

    @Suppress("DEPRECATION")
    private fun acquireOrRenewScreenWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        val wl = screenWakeLock ?: pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
            "BMWCarPlayProbe::RoadTripScreenAwake",
        ).apply {
            setReferenceCounted(false)
        }.also { screenWakeLock = it }
        runCatching { wl.acquire(WAKELOCK_LEASE_MS) }
    }

    private fun releaseScreenWakeLock() {
        runCatching {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        }
        screenWakeLock = null
    }

    private fun releaseAllWakeLocks() {
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        BmwTouchAccessibilityService.setKeepScreenOnOverlay(false)
        releaseScreenWakeLock()
        runCatching {
            if (partialWakeLock?.isHeld == true) partialWakeLock?.release()
        }
        partialWakeLock = null
    }
}
