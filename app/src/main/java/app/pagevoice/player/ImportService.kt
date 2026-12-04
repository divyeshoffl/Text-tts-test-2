package app.pagevoice.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.pagevoice.PageVoiceApp
import app.pagevoice.R
import app.pagevoice.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps a long import (e.g. text recognition of a 300-page scanned book) running when the screen
 * is off or the user switches apps, and shows its progress with a Cancel button.
 */
class ImportService : Service() {
    private lateinit var ctrl: ReaderController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastUpdate = 0L
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ctrl = (application as PageVoiceApp).controller
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL, "Importing books", NotificationManager.IMPORTANCE_LOW)
        )
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PageVoice:import")
            .apply { setReferenceCounted(false); acquire(3 * 60 * 60 * 1000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACT_CANCEL) {
            ctrl.cancelImport()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(this, ID, build(ctrl.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!started) {
            started = true
            scope.launch {
                ctrl.state.collect { st ->
                    if (st.importing == null) {
                        ServiceCompat.stopForeground(this@ImportService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@collect
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUpdate > 1000) {
                        lastUpdate = now
                        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(st))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun build(st: ReaderController.UiState): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(
            this, 2, Intent(this, ImportService::class.java).setAction(ACT_CANCEL), PendingIntent.FLAG_IMMUTABLE
        )
        val pct = (st.importProgress * 100).toInt()
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Importing ${st.importing ?: ""}")
            .setContentText(st.importNote ?: "$pct%")
            .setProgress(100, pct, st.importing == null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel)
            .build()
    }

    override fun onDestroy() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "import"
        private const val ID = 8
        private const val ACT_CANCEL = "app.pagevoice.CANCEL_IMPORT"

        fun start(ctx: Context) {
            // Imports start from a user action, so the app is in the foreground; ignore rare refusals.
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ImportService::class.java)) }
        }
    }
}
