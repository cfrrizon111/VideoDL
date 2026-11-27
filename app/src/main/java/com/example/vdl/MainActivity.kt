package com.example.vdl

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_PASTE = "com.example.vdl.PASTE_AND_DOWNLOAD"
        private val URL_REGEX = Regex("https?://\\S+")
    }

    private lateinit var urlInput: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView

    private val modes = listOf(
        "Video – best quality (MP4)" to DownloadService.MODE_VIDEO,
        "Video – up to 720p (smaller)" to DownloadService.MODE_720,
        "Audio only (MP3)" to DownloadService.MODE_AUDIO
    )

    private var pendingPaste = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        modeSpinner = findViewById(R.id.modeSpinner)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)

        modeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, modes.map { it.first }
        )

        findViewById<Button>(R.id.downloadBtn).setOnClickListener {
            startDownload(urlInput.text.toString())
        }
        findViewById<Button>(R.id.overlayBtn).setOnClickListener { toggleOverlay() }

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        DownloadService.onStatus = { msg, pct ->
            runOnUiThread {
                status.text = msg
                if (pct >= 0) {
                    progress.isIndeterminate = false
                    progress.progress = pct
                } else {
                    progress.isIndeterminate = false
                    progress.progress = 0
                }
            }
        }
    }

    override fun onStop() {
        DownloadService.onStatus = null
        super.onStop()
    }

    // The clipboard can only be read once our window has focus (Android 10+ rule).
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingPaste) {
            pendingPaste = false
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            val url = URL_REGEX.find(text)?.value
            if (url == null) {
                Toast.makeText(this, "No link found in clipboard. Copy a video link first.", Toast.LENGTH_LONG).show()
            } else {
                urlInput.setText(url)
                startDownload(url)
                // go back to the app the user was in
                moveTaskToBack(true)
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                val url = URL_REGEX.find(shared)?.value
                if (url != null) {
                    urlInput.setText(url)
                    startDownload(url)
                } else {
                    Toast.makeText(this, "No link found in shared text", Toast.LENGTH_LONG).show()
                }
            }
            ACTION_PASTE -> pendingPaste = true
        }
    }

    private fun startDownload(raw: String) {
        val url = URL_REGEX.find(raw.trim())?.value
        if (url == null) {
            Toast.makeText(this, "Enter a valid link (http/https)", Toast.LENGTH_SHORT).show()
            return
        }
        val mode = modes[modeSpinner.selectedItemPosition].second
        status.text = "Queued…"
        progress.progress = 0
        val i = Intent(this, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_URL, url)
            .putExtra(DownloadService.EXTRA_MODE, mode)
        startForegroundService(i)
    }

    private fun toggleOverlay() {
        if (OverlayService.running) {
            stopService(Intent(this, OverlayService::class.java))
            Toast.makeText(this, "Floating button off", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Allow “Display over other apps”, then tap again", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        startService(Intent(this, OverlayService::class.java))
        Toast.makeText(this, "Floating button on", Toast.LENGTH_SHORT).show()
    }
}
