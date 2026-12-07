package com.cctv.recorderpro

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.File

object Config {
    const val DEFAULT_URL = "rtsp://192.168.100.236/live/ch00_0"

    fun prefs(c: Context) = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    fun url(c: Context): String = prefs(c).getString("url", DEFAULT_URL) ?: DEFAULT_URL
    fun user(c: Context): String = prefs(c).getString("user", "") ?: ""
    fun pass(c: Context): String = prefs(c).getString("pass", "") ?: ""
    fun retention(c: Context): Int = prefs(c).getInt("ret", 7)
    fun autoRec(c: Context): Boolean = prefs(c).getBoolean("auto", true)

    /** Main URL first, then fallback URLs on the same camera. */
    fun urls(c: Context): List<String> {
        val main = url(c)
        val host = Uri.parse(main).host ?: return listOf(main)
        val list = arrayListOf(main)
        for (u in listOf(
            "rtsp://$host/live/ch00_1",
            "rtsp://$host/live/ch00_0",
            "rtsp://$host/h264/ch1/main/av_stream"
        )) if (u !in list) list.add(u)
        return list
    }

    fun withAuth(c: Context, url: String): String {
        val u = user(c)
        if (u.isEmpty() || url.contains("@")) return url
        return url.replaceFirst("rtsp://", "rtsp://${Uri.encode(u)}:${Uri.encode(pass(c))}@")
    }

    fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else true

    /** /storage/emulated/0/CCTV when allowed, otherwise the app's own folder. */
    fun dir(c: Context): File {
        val d = if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager())
            File(c.getExternalFilesDir(null), "CCTV")
        else File(Environment.getExternalStorageDirectory(), "CCTV")
        d.mkdirs()
        return d
    }

    fun cleanup(c: Context) {
        val limit = System.currentTimeMillis() - retention(c) * 86_400_000L
        dir(c).listFiles()?.forEach {
            if (it.isFile && it.extension == "mp4" && it.lastModified() < limit) it.delete()
        }
    }

    fun size(b: Long): String = when {
        b >= 1L shl 30 -> String.format("%.2f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format("%.1f MB", b / 1048576.0)
        else -> "${b / 1024} KB"
    }

    fun hms(ms: Long): String {
        val s = ms / 1000
        return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }
}
