package com.cctv.recorderpro

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private var urlIdx = 0
    private var fullscreen = false
    private var userStopped = false
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var pageLive: View
    private lateinit var pageRec: ScrollView
    private lateinit var pageSet: ScrollView
    private lateinit var playerView: PlayerView
    private lateinit var txtStatus: TextView
    private lateinit var txtRec: TextView
    private lateinit var controls: View
    private lateinit var btnRec: Button
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var listRec: LinearLayout
    private lateinit var etUrl: EditText
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var spRet: Spinner
    private lateinit var cbAuto: CheckBox
    private lateinit var txtStorage: TextView
    private val retOptions = listOf(2, 7, 14, 30)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pageLive = findViewById(R.id.pageLive)
        pageRec = findViewById(R.id.pageRec)
        pageSet = findViewById(R.id.pageSet)
        playerView = findViewById(R.id.playerView)
        txtStatus = findViewById(R.id.txtStatus)
        txtRec = findViewById(R.id.txtRec)
        controls = findViewById(R.id.controls)
        btnRec = findViewById(R.id.btnRec)
        bottomNav = findViewById(R.id.bottomNav)
        listRec = findViewById(R.id.listRec)
        etUrl = findViewById(R.id.etUrl)
        etUser = findViewById(R.id.etUser)
        etPass = findViewById(R.id.etPass)
        spRet = findViewById(R.id.spRetention)
        cbAuto = findViewById(R.id.cbAuto)
        txtStorage = findViewById(R.id.txtStorage)

        bottomNav.setOnItemSelectedListener {
            showPage(it.itemId)
            true
        }
        findViewById<Button>(R.id.btnReconnect).setOnClickListener { urlIdx = 0; startLive() }
        btnRec.setOnClickListener {
            if (RecorderService.recording) {
                userStopped = true
                startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
            } else {
                userStopped = false
                startRecorder()
            }
        }
        findViewById<Button>(R.id.btnFull).setOnClickListener { toggleFull() }
        setupSettings()
        askStorageIfNeeded()
    }

    // ---------- permissions ----------
    private fun askStorageIfNeeded() {
        if (Build.VERSION.SDK_INT >= 30 && !Config.hasStorageAccess()) {
            AlertDialog.Builder(this)
                .setTitle("Storage access")
                .setMessage("To save recordings in the CCTV folder, please allow \"All files access\" for this app on the next screen.")
                .setPositiveButton("OK") { _, _ -> openFilesAccess() }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun openFilesAccess() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun openBattery() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already allowed", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    // ---------- lifecycle ----------
    override fun onStart() {
        super.onStart()
        startLive()
    }

    override fun onResume() {
        super.onResume()
        Config.cleanup(this)
        if (Config.autoRec(this) && !RecorderService.recording && !userStopped && Config.hasStorageAccess()) {
            startRecorder()
        }
        ui.post(uiTick)
    }

    override fun onPause() {
        ui.removeCallbacks(uiTick)
        super.onPause()
    }

    override fun onStop() {
        releasePlayer()
        super.onStop()
    }

    private fun startRecorder() {
        ContextCompat.startForegroundService(
            this, Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_START)
        )
    }

    private val uiTick = object : Runnable {
        override fun run() {
            if (RecorderService.recording) {
                val f = RecorderService.currentFile
                txtRec.text = "\u25CF REC  " +
                    Config.hms(System.currentTimeMillis() - RecorderService.startedAt) +
                    "  " + Config.size(f?.length() ?: 0L)
                txtRec.visibility = View.VISIBLE
                btnRec.text = "Stop REC"
            } else {
                txtRec.visibility = View.GONE
                btnRec.text = "Start REC"
            }
            ui.postDelayed(this, 1000)
        }
    }

    // ---------- live ----------
    private fun releasePlayer() {
        player?.release()
        player = null
        playerView.player = null
    }

    private fun startLive() {
        releasePlayer()
        val urls = Config.urls(this)
        val raw = urls[urlIdx % urls.size]
        txtStatus.text = "Connecting... ($raw)"
        val p = ExoPlayer.Builder(this).build()
        val src = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true)
            .createMediaSource(MediaItem.fromUri(Config.withAuth(this, raw)))
        p.setMediaSource(src)
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                txtStatus.text = when (state) {
                    Player.STATE_BUFFERING -> "Buffering..."
                    Player.STATE_READY -> "Connected (LIVE)"
                    Player.STATE_ENDED -> "Stream ended"
                    else -> txtStatus.text
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                urlIdx++
                if (urlIdx < urls.size) {
                    txtStatus.text = "Failed, trying next URL..."
                    ui.postDelayed({ if (player === p) startLive() }, 1000)
                } else {
                    urlIdx = 0
                    txtStatus.text = "Failed to connect: ${error.errorCodeName}. Press Reconnect."
                }
            }
        })
        p.prepare()
        p.playWhenReady = true
        playerView.player = p
        player = p
    }

    @Suppress("DEPRECATION")
    private fun toggleFull() {
        fullscreen = !fullscreen
        requestedOrientation = if (fullscreen) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val vis = if (fullscreen) View.GONE else View.VISIBLE
        bottomNav.visibility = vis
        controls.visibility = vis
        window.decorView.systemUiVisibility = if (fullscreen)
            (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        else 0
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreen) toggleFull() else super.onBackPressed()
    }

    // ---------- pages ----------
    private fun showPage(id: Int) {
        pageLive.visibility = if (id == R.id.nav_live) View.VISIBLE else View.GONE
        pageRec.visibility = if (id == R.id.nav_rec) View.VISIBLE else View.GONE
        pageSet.visibility = if (id == R.id.nav_set) View.VISIBLE else View.GONE
        if (id == R.id.nav_rec) refreshList()
        if (id == R.id.nav_set) refreshStorage()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun refreshList() {
        listRec.removeAllViews()
        val all = Config.dir(this).listFiles { f -> f.isFile && f.extension == "mp4" }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (all.isEmpty()) {
            listRec.addView(TextView(this).apply {
                text = "No recordings yet."
                setTextColor(0xFFBBBBBB.toInt())
                setPadding(dp(8), dp(16), dp(8), dp(8))
            })
            return
        }
        val shown = all.take(200)
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        for (f in shown) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xFF1E1E1E.toInt())
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            val title = TextView(this).apply {
                text = f.name
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 15f
            }
            val live = f == RecorderService.currentFile && RecorderService.recording
            val sub = TextView(this).apply {
                text = "${fmt.format(Date(f.lastModified()))}  \u2022  ${Config.size(f.length())}" +
                    if (live) "  \u2022  recording..." else ""
                setTextColor(0xFFBBBBBB.toInt())
                textSize = 13f
            }
            val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val play = Button(this).apply {
                text = "Play"
                isEnabled = !live
                setOnClickListener { playFile(f) }
            }
            val del = Button(this).apply {
                text = "Delete"
                isEnabled = !live
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("Delete ${f.name}?")
                        .setPositiveButton("Delete") { _, _ -> f.delete(); refreshList() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            btns.addView(play)
            btns.addView(del)
            row.addView(title); row.addView(sub); row.addView(btns)
            listRec.addView(row, lp)

            if (!live && shown.indexOf(f) < 100) {
                Thread {
                    val dur = try {
                        val r = MediaMetadataRetriever()
                        r.setDataSource(f.absolutePath)
                        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
                        r.release()
                        Config.hms(d)
                    } catch (e: Exception) { "--" }
                    runOnUiThread {
                        sub.text = "${fmt.format(Date(f.lastModified()))}  \u2022  $dur  \u2022  ${Config.size(f.length())}"
                    }
                }.start()
            }
        }
        if (all.size > shown.size) {
            listRec.addView(TextView(this).apply {
                text = "Showing newest ${shown.size} of ${all.size} files."
                setTextColor(0xFF888888.toInt())
            })
        }
    }

    private fun playFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSettings() {
        etUrl.setText(Config.url(this))
        etUser.setText(Config.user(this))
        etPass.setText(Config.pass(this))
        cbAuto.isChecked = Config.autoRec(this)
        spRet.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, retOptions.map { "$it days" }
        )
        spRet.setSelection(retOptions.indexOf(Config.retention(this)).coerceAtLeast(0))
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            Config.prefs(this).edit()
                .putString("url", etUrl.text.toString().trim())
                .putString("user", etUser.text.toString().trim())
                .putString("pass", etPass.text.toString())
                .putInt("ret", retOptions[spRet.selectedItemPosition])
                .putBoolean("auto", cbAuto.isChecked)
                .apply()
            Toast.makeText(this, "Saved. Press Reconnect, and Stop/Start REC to apply.", Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { openBattery() }
        findViewById<Button>(R.id.btnFiles).setOnClickListener { openFilesAccess() }
        refreshStorage()
    }

    private fun refreshStorage() {
        val d = Config.dir(this)
        val used = d.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        txtStorage.text = "Folder: ${d.absolutePath}\nUsed by recordings: ${Config.size(used)}\n" +
            "Free on phone: ${Config.size(d.usableSpace)}"
    }
}
