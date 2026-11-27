package com.example.vdl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class DownloadService : Service() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_MODE = "mode"
        const val MODE_VIDEO = "video"
        const val MODE_720 = "720"
        const val MODE_AUDIO = "audio"
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 42

        /** UI listener: (message, percent or -1). Called from a background thread. */
        @Volatile
        var onStatus: ((String, Int) -> Unit)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_VIDEO

        createChannel()
        startForeground(
            NOTIF_ID,
            buildNotification("Starting…", -1),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        scope.launch {
            try {
                download(url, mode)
            } catch (e: Exception) {
                report("Failed: ${e.message?.take(200) ?: "unknown error"}", -1)
            } finally {
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun download(url: String, mode: String) {
        report("Preparing downloader (first run takes a moment)…", -1)
        App.ensureInit(this)

        val tmp = File(cacheDir, "dl_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("-o", "${tmp.absolutePath}/%(title).80s.%(ext)s")
            when (mode) {
                MODE_AUDIO -> {
                    req.addOption("-x")
                    req.addOption("--audio-format", "mp3")
                }
                MODE_720 -> {
                    req.addOption(
                        "-f",
                        "bv*[height<=720][ext=mp4]+ba[ext=m4a]/b[height<=720][ext=mp4]/bv*[height<=720]+ba/b[height<=720]/b"
                    )
                    req.addOption("--merge-output-format", "mp4")
                }
                else -> {
                    req.addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                    req.addOption("--merge-output-format", "mp4")
                }
            }

            report("Downloading…", 0)
            YoutubeDL.getInstance().execute(req, "job-${tmp.name}") { progress, _, _ ->
                val p = progress.toInt().coerceIn(0, 100)
                report("Downloading… $p%", p)
            }

            report("Saving to Downloads…", 100)
            val media = setOf("mp4", "mkv", "webm", "mp3", "m4a", "opus")
            val files = tmp.listFiles()?.filter { it.extension.lowercase() in media }.orEmpty()
            if (files.isEmpty()) {
                report("Nothing was downloaded (site may be unsupported or DRM-protected).", -1)
                return
            }
            files.forEach { saveToDownloads(it) }
            report("Done ✓ Saved to Downloads/VideoDL: ${files.first().name}", 100)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun saveToDownloads(file: File) {
        val mime = when (file.extension.lowercase()) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            else -> "application/octet-stream"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VideoDL")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file in Downloads")
        contentResolver.openOutputStream(uri)!!.use { out ->
            file.inputStream().use { it.copyTo(out) }
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    private fun report(msg: String, percent: Int) {
        onStatus?.invoke(msg, percent)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(msg, percent))
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("VideoDL")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(percent in 0..99)
        if (percent in 0..99) b.setProgress(100, percent, false)
        return b.build()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
