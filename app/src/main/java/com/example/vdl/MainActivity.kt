package com.example.vdl

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.tabs.TabLayout

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_PASTE = "com.example.vdl.PASTE_AND_DOWNLOAD"
        private val URL_REGEX = Regex("https?://\\S+")
    }

    private data class HistoryItem(val uri: Uri, val mime: String, val label: String)

    private lateinit var urlInput: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var historyList: ListView
    private lateinit var emptyHistory: TextView
    private lateinit var tabs: TabLayout
    private lateinit var panels: List<View>
    private lateinit var usernameInput: EditText
    private lateinit var limitSpinner: Spinner
    private val history = mutableListOf<HistoryItem>()

    private val modes = listOf(
        "Video – best quality (MP4)" to DownloadService.MODE_VIDEO,
        "Video – up to 720p (smaller)" to DownloadService.MODE_720,
        "Audio only (MP3)" to DownloadService.MODE_AUDIO
    )

    private val limits = listOf(
        "Latest 12 posts" to 12,
        "Latest 50 posts" to 50,
        "Latest 200 posts" to 200,
        "All posts (slow)" to Int.MAX_VALUE
    )

    private var pendingPaste = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        modeSpinner = findViewById(R.id.modeSpinner)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        historyList = findViewById(R.id.historyList)
        emptyHistory = findViewById(R.id.emptyHistory)
        usernameInput = findViewById(R.id.usernameInput)
        limitSpinner = findViewById(R.id.limitSpinner)

        tabs = findViewById(R.id.tabs)
        panels = listOf(
            findViewById(R.id.panelQuick),
            findViewById(R.id.panelProfile),
            findViewById(R.id.panelHistory)
        )
        listOf("Download", "Profile", "History").forEach { tabs.addTab(tabs.newTab().setText(it)) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showPanel(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        limitSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, limits.map { it.first }
        )
        findViewById<CheckBox>(R.id.cbPosts).setOnCheckedChangeListener { _, on -> limitSpinner.isEnabled = on }
        findViewById<Button>(R.id.profileBtn).setOnClickListener { startProfileDownload() }

        modeSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, modes.map { it.first }
        )

        findViewById<Button>(R.id.downloadBtn).setOnClickListener {
            startDownload(urlInput.text.toString())
        }
        findViewById<Button>(R.id.cancelBtn).setOnClickListener {
            val msg = if (DownloadService.cancelAll()) "Cancelling…" else "Nothing is downloading"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.overlayBtn).setOnClickListener { toggleOverlay() }
        findViewById<Button>(R.id.instagramBtn).setOnClickListener {
            if (InstagramAuth.isLoggedIn(this)) {
                InstagramAuth.logout(this)
                Toast.makeText(this, "Logged out of Instagram", Toast.LENGTH_SHORT).show()
                updateInstagramButton()
            } else {
                startActivity(Intent(this, InstagramLoginActivity::class.java))
            }
        }

        historyList.setOnItemClickListener { _, _, pos, _ -> openItem(history[pos]) }

        if (savedInstanceState != null) selectTab(savedInstanceState.getInt("tab", 0))

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", tabs.selectedTabPosition)
    }

    private fun showPanel(index: Int) {
        panels.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        if (index == 2) loadHistory()
    }

    private fun selectTab(index: Int) {
        tabs.getTabAt(index)?.select()
        showPanel(index)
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
                progress.isIndeterminate = false
                progress.progress = if (pct >= 0) pct else 0
            }
        }
        DownloadService.onFinished = { runOnUiThread { loadHistory() } }
        loadHistory()
        updateInstagramButton()
    }

    private fun updateInstagramButton() {
        findViewById<Button>(R.id.instagramBtn).text =
            if (InstagramAuth.isLoggedIn(this)) "Instagram: connected ✓ (tap to log out)"
            else "Instagram login (use a spare account)"
    }

    override fun onStop() {
        DownloadService.onStatus = null
        DownloadService.onFinished = null
        super.onStop()
    }

    /** Lists the files this app saved in Downloads/VideoDL, newest first. */
    private fun loadHistory() {
        history.clear()
        val projection = arrayOf(
            MediaStore.Downloads._ID,
            MediaStore.Downloads.DISPLAY_NAME,
            MediaStore.Downloads.MIME_TYPE,
            MediaStore.Downloads.SIZE,
            MediaStore.Downloads.DATE_ADDED
        )
        try {
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("%VideoDL%"),
                "${MediaStore.Downloads.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && history.size < 500) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: "file"
                    val mime = c.getString(2) ?: "*/*"
                    val size = Formatter.formatShortFileSize(this, c.getLong(3))
                    val ago = DateUtils.getRelativeTimeSpanString(c.getLong(4) * 1000)
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    history.add(HistoryItem(uri, mime, "$name\n$size · $ago"))
                }
            }
        } catch (e: Exception) {
            // ignore: list just stays empty
        }
        historyList.adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1, history.map { it.label }
        )
        emptyHistory.visibility = if (history.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openItem(item: HistoryItem) {
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(item.uri, item.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(i)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "No app found to open this file", Toast.LENGTH_SHORT).show()
        }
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
                selectTab(0)
                urlInput.setText(url)
                startDownload(url)
                moveTaskToBack(true)
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                selectTab(0)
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
        // A profile link belongs in the Profile tab.
        if (InstagramAuth.isInstagramUrl(url) && Ig.shortcode(url) == null &&
            !Ig.isStoryUrl(url) && !url.contains("/share/")
        ) {
            Ig.username(url)?.let {
                usernameInput.setText(it)
                selectTab(1)
                Toast.makeText(this, "That's a profile. Choose what to save, then tap Download profile.", Toast.LENGTH_LONG).show()
                return
            }
        }
        val mode = modes[modeSpinner.selectedItemPosition].second
        status.text = "Queued…"
        progress.progress = 0
        val i = Intent(this, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_KIND, DownloadService.KIND_LINK)
            .putExtra(DownloadService.EXTRA_URL, url)
            .putExtra(DownloadService.EXTRA_MODE, mode)
        startForegroundService(i)
    }

    private fun startProfileDownload() {
        if (!InstagramAuth.isLoggedIn(this)) {
            Toast.makeText(this, "Log in to Instagram first (button above)", Toast.LENGTH_LONG).show()
            return
        }
        val raw = usernameInput.text.toString().trim()
        val user = Ig.username(raw)
        if (user == null && !Ig.isContentLink(raw)) {
            Toast.makeText(this, "Enter a username like natgeo, @natgeo, or a profile, post or reel link", Toast.LENGTH_LONG).show()
            return
        }
        val posts = findViewById<CheckBox>(R.id.cbPosts).isChecked
        val stories = findViewById<CheckBox>(R.id.cbStories).isChecked
        val highlights = findViewById<CheckBox>(R.id.cbHighlights).isChecked
        val picture = findViewById<CheckBox>(R.id.cbPicture).isChecked
        if (!posts && !stories && !highlights && !picture) {
            Toast.makeText(this, "Tick at least one thing to download", Toast.LENGTH_SHORT).show()
            return
        }
        status.text = if (user != null) "Queued @$user…" else "Queued: finding who posted this link…"
        progress.progress = 0
        val i = Intent(this, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_KIND, DownloadService.KIND_PROFILE)
            .putExtra(DownloadService.EXTRA_USER, user ?: raw)
            .putExtra(DownloadService.EXTRA_POSTS, posts)
            .putExtra(DownloadService.EXTRA_STORIES, stories)
            .putExtra(DownloadService.EXTRA_HIGHLIGHTS, highlights)
            .putExtra(DownloadService.EXTRA_PICTURE, picture)
            .putExtra(DownloadService.EXTRA_LIMIT, limits[limitSpinner.selectedItemPosition].second)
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
