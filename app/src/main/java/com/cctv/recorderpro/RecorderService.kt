package com.cctv.recorderpro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val SEGMENT_MS = 10 * 60 * 1000L
        private const val CHANNEL = "rec"

        @Volatile var recording = false
        @Volatile var currentFile: File? = null
        @Volatile var startedAt = 0L
        @Volatile var status = "Idle"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var vlc: LibVLC? = null
    private var player: MediaPlayer? = null
    private var urlIdx = 0
    @Volatile private var failed = false
    private var segmentEnd = 0L
    private var lastSize = -1L
    private var lastGrow = 0L
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, buildNotification("Starting..."))
        if (intent?.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (!recording) begin()
        return START_STICKY
    }

    private fun begin() {
        recording = true
        startedAt = System.currentTimeMillis()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cctv:rec").apply { acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cctv:wifi").apply { acquire() }
        Config.cleanup(this)
        startSegment()
        handler.postDelayed(tick, 5000)
    }

    private fun startSegment() {
        val urls = Config.urls(this)
        val url = urls[urlIdx % urls.size]
        val dir = Config.dir(this)
        val base = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.US).format(Date())
        var f = File(dir, "$base.mp4")
        if (f.exists()) f = File(dir, "${base}_${System.currentTimeMillis() / 1000 % 60}.mp4")
        currentFile = f
        failed = false
        lastSize = -1L
        lastGrow = System.currentTimeMillis()
        segmentEnd = System.currentTimeMillis() + SEGMENT_MS
        try {
            val v = LibVLC(this, arrayListOf("--rtsp-tcp"))
            val mp = MediaPlayer(v)
            val m = Media(v, Uri.parse(url))
            m.addOption(":rtsp-tcp")
            m.addOption(":no-audio")
            m.addOption(":network-caching=1500")
            val u = Config.user(this)
            if (u.isNotEmpty()) {
                m.addOption(":rtsp-user=$u")
                m.addOption(":rtsp-pwd=${Config.pass(this)}")
            }
            m.addOption(":sout=#std{access=file,mux=mp4,dst=${f.absolutePath}}")
            mp.media = m
            m.release()
            mp.setEventListener(object : MediaPlayer.EventListener {
                override fun onEvent(event: MediaPlayer.Event) {
                    if (event.type == MediaPlayer.Event.EncounteredError ||
                        event.type == MediaPlayer.Event.EndReached
                    ) failed = true
                }
            })
            vlc = v
            player = mp
            mp.play()
            status = "Recording"
        } catch (e: Exception) {
            failed = true
            status = "Error: ${e.message}"
        }
        updateNotification()
    }

    private fun stopPlayer() {
        val p = player
        val v = vlc
        player = null
        vlc = null
        if (p != null || v != null) {
            Thread {
                try { p?.stop() } catch (_: Exception) {}
                try { Thread.sleep(800) } catch (_: Exception) {}
                try { p?.release() } catch (_: Exception) {}
                try { v?.release() } catch (_: Exception) {}
            }.start()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!recording) return
            val now = System.currentTimeMillis()
            val size = currentFile?.length() ?: 0L
            if (size > lastSize) { lastSize = size; lastGrow = now }
            val stalled = now - lastGrow > 30_000
            if (now >= segmentEnd) {
                rotate(false)
                return
            } else if (failed || stalled) {
                rotate(true)
                return
            }
            updateNotification()
            handler.postDelayed(this, 5000)
        }
    }

    private fun rotate(error: Boolean) {
        handler.removeCallbacks(tick)
        stopPlayer()
        val old = currentFile
        if (old != null && old.exists() && old.length() < 50 * 1024) old.delete()
        if (error) {
            urlIdx = (urlIdx + 1) % Config.urls(this).size
            status = "Reconnecting..."
        }
        updateNotification()
        handler.postDelayed({
            if (recording) {
                Config.cleanup(this)
                startSegment()
                handler.postDelayed(tick, 5000)
            }
        }, if (error) 4000L else 2500L)
    }

    private fun stopAll() {
        recording = false
        status = "Stopped"
        handler.removeCallbacksAndMessages(null)
        stopPlayer()
        releaseLocks()
        stopForeground(true)
        stopSelf()
    }

    private fun releaseLocks() {
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifi?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wake = null; wifi = null
    }

    override fun onDestroy() {
        recording = false
        handler.removeCallbacksAndMessages(null)
        stopPlayer()
        releaseLocks()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("CCTV Recorder Pro")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        val f = currentFile
        val text = "$status  " + (f?.let { "${it.name}  ${Config.size(it.length())}" } ?: "")
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(1, buildNotification(text))
    }
}
