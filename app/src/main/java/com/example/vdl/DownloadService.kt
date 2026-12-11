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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Runs downloads one at a time in the background. Extra requests wait in a queue. */
class DownloadService : Service() {

    companion object {
        const val EXTRA_KIND = "kind"
        const val KIND_LINK = "link"
        const val KIND_PROFILE = "profile"

        const val EXTRA_URL = "url"
        const val EXTRA_MODE = "mode"
        const val MODE_VIDEO = "video"
        const val MODE_720 = "720"
        const val MODE_AUDIO = "audio"

        const val EXTRA_USER = "user"
        const val EXTRA_POSTS = "posts"
        const val EXTRA_STORIES = "stories"
        const val EXTRA_HIGHLIGHTS = "highlights"
        const val EXTRA_PICTURE = "picture"
        const val EXTRA_LIMIT = "limit"

        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 42

        /** UI listener: (message, percent or -1). Called from a background thread. */
        @Volatile
        var onStatus: ((String, Int) -> Unit)? = null

        /** Called when files have been saved, so the history list can refresh. */
        @Volatile
        var onFinished: (() -> Unit)? = null

        /** Bumped by cancelAll(); every job remembers the value it started with. */
        @Volatile
        private var cancelGen = 0

        @Volatile
        private var ytdlpProcess: String? = null

        private val pending = AtomicInteger(0)

        fun isBusy() = pending.get() > 0

        /** Stops the running download and clears the queue. Returns true if something was cancelled. */
        fun cancelAll(): Boolean {
            val busy = pending.get() > 0
            cancelGen++
            ytdlpProcess?.let { id -> runCatching { YoutubeDL.getInstance().destroyProcessById(id) } }
            return busy
        }
    }

    private class Tally {
        var saved = 0
        var skipped = 0
        var lastName = ""
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Mutex()

    @Volatile
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        createChannel()
        // Every startForegroundService() call must be answered with startForeground().
        startForeground(NOTIF_ID, buildNotification("Starting…", -1), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        if (intent == null) {
            if (pending.get() == 0) finish(startId)
            return START_NOT_STICKY
        }

        val gen = cancelGen
        val ahead = pending.getAndIncrement()
        if (ahead > 0) report("Added to queue ($ahead ahead)", -1)

        scope.launch {
            try {
                queue.withLock {
                    if (gen != cancelGen) return@withLock
                    val cancelled = { gen != cancelGen }
                    when (intent.getStringExtra(EXTRA_KIND) ?: KIND_LINK) {
                        KIND_PROFILE -> runProfile(intent, cancelled)
                        else -> runLink(
                            intent.getStringExtra(EXTRA_URL).orEmpty(),
                            intent.getStringExtra(EXTRA_MODE) ?: MODE_VIDEO,
                            cancelled
                        )
                    }
                }
            } catch (e: Exception) {
                if (gen != cancelGen) report("Cancelled", -1)
                else report("Failed: ${e.message?.take(200) ?: "unknown error"}", -1)
            } finally {
                if (pending.decrementAndGet() == 0) finish(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    private fun finish(startId: Int) {
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf(startId)
    }

    // ---------------------------------------------------------------- Single link

    private fun runLink(url: String, mode: String, cancelled: () -> Boolean) {
        if (url.isBlank()) return
        val tmp = newTmp()
        try {
            if (InstagramAuth.isInstagramUrl(url) && mode != MODE_AUDIO) {
                if (instagramLink(url, tmp, cancelled)) return
            }
            ytdlp(url, mode, tmp, cancelled)
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Returns true if handled; false means "let yt-dlp try". */
    private fun instagramLink(url: String, tmp: File, cancelled: () -> Boolean): Boolean {
        val cookie = InstagramAuth.cookie(this)
        val resolved = if (url.contains("/share/")) Ig.resolveRedirect(url, cookie) else url

        if (Ig.isStoryUrl(resolved)) {
            if (cookie == null) {
                report("Stories need an Instagram login. Open the Profile tab and tap “Instagram login”.", -1)
                return true
            }
            report("Reading story…", -1)
            finishLink(InstagramDownloader(cookie, cancelled).storyLink(resolved), tmp, cancelled)
            return true
        }

        val code = Ig.shortcode(resolved) ?: return false
        report("Reading Instagram post (no login)…", -1)
        var limited = false
        val media = try {
            InstagramPublic(cancelled).post(code)
        } catch (e: IgException) {
            limited = e.rateLimited
            if (cookie != null) {
                report("Trying with your Instagram login…", -1)
                runCatching { InstagramDownloader(cookie, cancelled).postMedia(code) }.getOrNull()
            } else null
        }
        if (cancelled()) throw IgException("Cancelled")
        if (media.isNullOrEmpty()) {
            if (limited) report("Instagram is limiting no-login downloads. Trying yt-dlp…", -1)
            return false
        }
        finishLink(media, tmp, cancelled)
        return true
    }

    private fun finishLink(media: List<IgMedia>, tmp: File, cancelled: () -> Boolean) {
        val t = Tally()
        saveMedia(media, tmp, cancelled, "files", t)
        if (cancelled()) { report("Cancelled", -1); return }
        val msg = when {
            t.saved == 0 && t.skipped > 0 -> "Already downloaded ✓ (in Downloads/VideoDL)"
            t.saved == 1 -> "Done ✓ Saved to Downloads/VideoDL: ${t.lastName}"
            else -> "Done ✓ Saved ${t.saved} files to Downloads/VideoDL"
        }
        report(msg, 100)
        onFinished?.invoke()
    }

    private fun ytdlp(url: String, mode: String, tmp: File, cancelled: () -> Boolean) {
        report("Preparing downloader (first run takes a moment)…", -1)
        App.ensureInit(this)
        if (cancelled()) { report("Cancelled", -1); return }

        val req = YoutubeDLRequest(url)
        req.addOption("--no-playlist")
        req.addOption("-o", "${tmp.absolutePath}/%(title).80s.%(ext)s")
        when (mode) {
            MODE_AUDIO -> {
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
            }
            MODE_720 -> {
                req.addOption("-f", "bv*[height<=720][ext=mp4]+ba[ext=m4a]/b[height<=720][ext=mp4]/bv*[height<=720]+ba/b[height<=720]/b")
                req.addOption("--merge-output-format", "mp4")
            }
            else -> {
                req.addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                req.addOption("--merge-output-format", "mp4")
            }
        }

        report("Downloading…", 0)
        val processId = "job-${tmp.name}"
        ytdlpProcess = processId
        try {
            YoutubeDL.getInstance().execute(req, processId) { progress, _, _ ->
                val p = progress.toInt().coerceIn(0, 100)
                report("Downloading… $p%", p)
            }
        } catch (e: Exception) {
            if (cancelled()) { report("Cancelled", -1); return }
            val text = e.message.orEmpty()
            when {
                InstagramAuth.isInstagramUrl(url) -> throw IgException(
                    "Instagram blocked the no-login download. Wait a few minutes and try again, " +
                        "or log in in the Profile tab."
                )
                url.contains("facebook.com") || url.contains("fb.watch") ->
                    if (text.contains("login", true) || text.contains("Cannot parse", true)) throw IgException(
                        "Facebook didn't allow this without login (private, friends-only, or a photo post)."
                    ) else throw e
                else -> throw e
            }
        } finally {
            ytdlpProcess = null
        }

        saveFolder(tmp)
    }

    private fun saveFolder(tmp: File) {
        report("Saving to Downloads…", 100)
        val types = setOf("mp4", "mkv", "webm", "mp3", "m4a", "opus", "jpg", "jpeg", "png", "webp", "heic")
        val files = tmp.listFiles()?.filter { it.extension.lowercase() in types }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) {
            report("Nothing was downloaded (site may be unsupported or DRM-protected).", -1)
            return
        }
        files.forEach { saveToDownloads(it, "") }
        val what = if (files.size == 1) files.first().name else "${files.size} files"
        report("Done ✓ Saved to Downloads/VideoDL: $what", 100)
        onFinished?.invoke()
    }

    // ---------------------------------------------------------------- Whole profile

    private fun runProfile(intent: Intent, cancelled: () -> Boolean) {
        val cookie = InstagramAuth.cookie(this) ?: run {
            report("Log in to Instagram first (Profile tab → Instagram login).", -1)
            return
        }
        val raw = intent.getStringExtra(EXTRA_USER).orEmpty().trim()
        val opts = ProfileOptions(
            posts = intent.getBooleanExtra(EXTRA_POSTS, true),
            stories = intent.getBooleanExtra(EXTRA_STORIES, true),
            highlights = intent.getBooleanExtra(EXTRA_HIGHLIGHTS, false),
            picture = intent.getBooleanExtra(EXTRA_PICTURE, true),
            limit = intent.getIntExtra(EXTRA_LIMIT, 12)
        )

        val t = Tally()
        val tmp = newTmp()
        var stopReason: String? = null
        var user = Ig.username(raw) ?: raw
        try {
            val dl = InstagramDownloader(cookie, cancelled)
            if (Ig.username(raw) == null) {
                if (!Ig.isContentLink(raw)) {
                    report("Enter a valid Instagram username or profile link.", -1)
                    return
                }
                report("Finding who posted this link…", -1)
                val link = if (raw.contains("/share/")) Ig.resolveRedirect(raw, cookie) else raw
                user = dl.ownerOf(link)
            }
            report("Opening @$user…", -1)
            dl.profile(
                user, opts,
                status = { report(it, -1) },
                save = { media, label -> saveMedia(media, tmp, cancelled, label, t) }
            )
        } catch (e: IgException) {
            if (!cancelled()) {
                stopReason = if (e.rateLimited)
                    "Instagram is limiting this account's requests (while working on @$user), so I stopped to protect it. " +
                        "Try again in 1–2 hours. [Instagram replied: ${e.message}]"
                else e.message
            }
        } finally {
            tmp.deleteRecursively()
        }

        val summary = "${t.saved} new file(s) saved" + if (t.skipped > 0) ", ${t.skipped} already downloaded" else ""
        report(
            when {
                cancelled() -> "Cancelled. $summary."
                stopReason != null -> "Stopped: $stopReason. $summary. Run it again later. Saved files are skipped."
                else -> "Done ✓ @$user: $summary. Saved in Downloads/VideoDL/$user"
            },
            if (stopReason == null && !cancelled()) 100 else -1
        )
        if (t.saved > 0) onFinished?.invoke()
    }

    // ---------------------------------------------------------------- Saving

    /** Downloads each file into [tmp], moves it to Downloads, and skips files saved before. */
    private fun saveMedia(media: List<IgMedia>, tmp: File, cancelled: () -> Boolean, label: String, t: Tally) {
        for ((i, m) in media.withIndex()) {
            if (cancelled()) return
            val fileName = "${m.name}.${m.ext}"
            report("Saving $label: ${i + 1}/${media.size}", (i * 100 / media.size.coerceAtLeast(1)))
            if (existsInDownloads(fileName, m.subdir)) {
                t.skipped++
                continue
            }
            val f = File(tmp, fileName)
            Ig.fetchFile(m.url, f)
            saveToDownloads(f, m.subdir)
            f.delete()
            t.saved++
            t.lastName = fileName
            if (media.size > 1) Ig.pause(300L..900L, cancelled)
        }
    }

    private fun relativePath(subdir: String) =
        Environment.DIRECTORY_DOWNLOADS + "/VideoDL" + (if (subdir.isNotEmpty()) "/$subdir" else "") + "/"

    private fun existsInDownloads(name: String, subdir: String): Boolean = try {
        contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?",
            arrayOf(relativePath(subdir), name),
            null
        )?.use { it.count > 0 } ?: false
    } catch (e: Exception) {
        false
    }

    private fun saveToDownloads(file: File, subdir: String) {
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
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath(subdir))
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file in Downloads")
        try {
            contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { contentResolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun newTmp() = File(cacheDir, "dl_${System.nanoTime()}").apply { mkdirs() }

    // ---------------------------------------------------------------- Notifications

    private fun report(msg: String, percent: Int) {
        onStatus?.invoke(msg, percent)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(msg, percent))
    }

    private fun buildNotification(text: String, percent: Int): Notification {
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("VideoDL")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setOngoing(pending.get() > 0)
        if (percent in 0..99) b.setProgress(100, percent, false)
        return b.build()
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
