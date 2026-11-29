package com.example.vdl

import android.content.Context
import android.webkit.CookieManager

/** Stores the Instagram session cookies captured by InstagramLoginActivity. */
object InstagramAuth {
    // Desktop browser identity, used for both the login page and API calls so they match.
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private const val PREFS = "instagram"
    private const val KEY_COOKIE = "cookie"

    fun save(ctx: Context, cookie: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_COOKIE, cookie).apply()
    }

    fun cookie(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_COOKIE, null)
            ?.takeIf { it.contains("sessionid=") }

    fun isLoggedIn(ctx: Context) = cookie(ctx) != null

    fun logout(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }

    fun isInstagramUrl(url: String) =
        Regex("^https?://(www\\.|m\\.)?(instagram\\.com|instagr\\.am)/", RegexOption.IGNORE_CASE)
            .containsMatchIn(url)
}
