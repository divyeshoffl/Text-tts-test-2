package app.pagevoice.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import app.pagevoice.PageVoiceApp
import app.pagevoice.R
import app.pagevoice.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps reading alive with the screen off, and shows the lock-screen / notification controls. */
class ReaderService : Service() {
    private lateinit var ctrl: ReaderController
    private lateinit var session: MediaSessionCompat
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var inForeground = false

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { ctrl.pause() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ctrl = (application as PageVoiceApp).controller
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Reading", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSessionCompat(this, "PageVoice").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = ctrl.play()
                override fun onPause() = ctrl.pause()
                override fun onSkipToNext() = ctrl.nextChapter()
                override fun onSkipToPrevious() = ctrl.prevChapter()
                override fun onStop() { ctrl.pause(); stopSelf() }
            })
            isActive = true
        }
        ContextCompat.registerReceiver(
            this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scope.launch { ctrl.state.collect { update(it) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_PREV -> ctrl.prevChapter()
            ACT_NEXT -> ctrl.nextChapter()
            ACT_TOGGLE -> ctrl.toggle()
            // Started by the app: must go foreground right away after startForegroundService().
            else -> goForeground(build(ctrl.state.value))
        }
        return START_NOT_STICKY
    }

    private fun goForeground(n: Notification) {
        ServiceCompat.startForeground(this, ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        inForeground = true
    }

    private fun update(st: ReaderController.UiState) {
        if (st.bookId == null) { stopSelf(); return }
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.chapterTitles.getOrElse(st.chapter) { st.bookTitle })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, st.bookTitle)
                .build()
        )
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP
                )
                .setState(
                    if (st.playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f
                ).build()
        )
        val n = build(st)
        if (st.playing) {
            goForeground(n)
        } else {
            if (inForeground) { stopForeground(STOP_FOREGROUND_DETACH); inForeground = false }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID, n)
        }
    }

    private fun build(st: ReaderController.UiState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(st.chapterTitles.getOrElse(st.chapter) { st.bookTitle })
            .setContentText(st.bookTitle)
            .setContentIntent(open)
            .setOngoing(st.playing)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, "Previous", action(ACT_PREV))
            .addAction(
                if (st.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (st.playing) "Pause" else "Play",
                action(ACT_TOGGLE)
            )
            .addAction(android.R.drawable.ic_media_next, "Next", action(ACT_NEXT))
            .setStyle(MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun action(a: String): PendingIntent = PendingIntent.getService(
        this, a.hashCode(), Intent(this, ReaderService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE
    )

    override fun onDestroy() {
        runCatching { unregisterReceiver(noisy) }
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "reading"
        private const val ID = 7
        private const val ACT_PREV = "app.pagevoice.PREV"
        private const val ACT_NEXT = "app.pagevoice.NEXT"
        private const val ACT_TOGGLE = "app.pagevoice.TOGGLE"

        fun ensureRunning(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, ReaderService::class.java))
        }
    }
}
