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

        /** Called when a file has been saved, so the history list can refresh. */
        @Volatile
        var onFinished: (() -> Unit)? = null

        private val activeJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val cancelledJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun isBusy() = activeJobs.isNotEmpty()

        /** Stops every running download. Returns true if something was cancelled. */
        fun cancelAll(): Boolean {
            val jobs = activeJobs.toList()
            for (id in jobs) {
                cancelledJobs.add(id)
                if (id.startsWith("job-")) YoutubeDL.getInstance().destroyProcessById(id)
            }
            return jobs.isNotEmpty()
        }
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
        val tmp = File(cacheDir, "dl_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // Instagram: photos, carousels, stories and highlights need the logged-in session.
            if (InstagramAuth.isInstagramUrl(url) && mode != MODE_AUDIO) {
                val cookie = InstagramAuth.cookie(this)
                if (cookie != null) {
                    downloadInstagram(url, cookie, tmp)
                    return
                }
                if (url.contains("/stories/") || url.contains("/p/")) {
                    report("Log in first: open VideoDL and tap “Instagram login”.", -1)
                    return
                }
                // Not logged in: reels may still work through yt-dlp below.
            }

            report("Preparing downloader (first run takes a moment)…", -1)
            App.ensureInit(this)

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
            val jobId = "job-${tmp.name}"
            activeJobs.add(jobId)
            try {
                YoutubeDL.getInstance().execute(req, jobId) { progress, _, _ ->
                    val p = progress.toInt().coerceIn(0, 100)
                    report("Downloading… $p%", p)
                }
            } catch (e: Exception) {
                if (cancelledJobs.remove(jobId)) {
                    report("Cancelled", -1)
                    return
                }
                throw e
            } finally {
                activeJobs.remove(jobId)
            }

            saveAll(tmp)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun downloadInstagram(url: String, cookie: String, tmp: File) {
        report("Reading Instagram link…", -1)
        val jobId = "ig-${tmp.name}"
        activeJobs.add(jobId)
        try {
            InstagramDownloader(cookie, { cancelledJobs.contains(jobId) }, this::report)
                .download(url, tmp)
        } catch (e: Exception) {
            if (cancelledJobs.remove(jobId)) {
                report("Cancelled", -1)
                return
            }
            throw e
        } finally {
            activeJobs.remove(jobId)
        }
        if (cancelledJobs.remove(jobId)) {
            report("Cancelled", -1)
            return
        }
        saveAll(tmp)
    }

    private fun saveAll(tmp: File) {
        report("Saving to Downloads…", 100)
        val media = setOf("mp4", "mkv", "webm", "mp3", "m4a", "opus", "jpg", "jpeg", "png", "webp", "heic")
        val files = tmp.listFiles()?.filter { it.extension.lowercase() in media }
            ?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) {
            report("Nothing was downloaded (site may be unsupported or DRM-protected).", -1)
            return
        }
        files.forEach { saveToDownloads(it) }
        val what = if (files.size == 1) files.first().name else "${files.size} files"
        report("Done ✓ Saved to Downloads/VideoDL: $what", 100)
        onFinished?.invoke()
    }

    private fun saveToDownloads(file: File) {
        val mime = when (file.extension.lowercase()) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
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
