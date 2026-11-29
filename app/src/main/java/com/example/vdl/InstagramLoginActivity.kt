package com.example.vdl

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Shows Instagram's own login page; once a session cookie appears, saves it and closes. */
class InstagramLoginActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var done = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Log in to Instagram"
        web = WebView(this)
        setContentView(web)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)

        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString = InstagramAuth.USER_AGENT
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                checkLogin()
            }
        }
        web.loadUrl("https://www.instagram.com/accounts/login/")
    }

    private fun checkLogin() {
        if (done) return
        val cookie = CookieManager.getInstance().getCookie("https://www.instagram.com") ?: return
        if (cookie.contains("sessionid=")) {
            done = true
            CookieManager.getInstance().flush()
            InstagramAuth.save(this, cookie)
            Toast.makeText(this, "Instagram connected ✓", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
