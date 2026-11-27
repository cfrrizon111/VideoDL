package com.example.vdl

import android.app.Application
import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL

class App : Application() {
    companion object {
        @Volatile
        private var ready = false

        /** Extracts the bundled yt-dlp/python/ffmpeg on first use. Call from a background thread. */
        @Synchronized
        fun ensureInit(ctx: Context) {
            if (ready) return
            YoutubeDL.getInstance().init(ctx.applicationContext)
            FFmpeg.getInstance().init(ctx.applicationContext)
            ready = true
            // The yt-dlp bundled in the library goes stale fast; refresh it once per app start.
            try {
                YoutubeDL.getInstance().updateYoutubeDL(
                    ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE
                )
            } catch (e: Exception) {
                // offline or update failed: keep using the bundled version
            }
        }
    }
}
