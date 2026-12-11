package com.example.vdl

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Errors with a message that can be shown to the user as-is. */
class IgException(msg: String, val rateLimited: Boolean = false) : IOException(msg)

/** One file to download. [name] has no extension; [subdir] is inside Downloads/VideoDL. */
data class IgMedia(val url: String, val ext: String, val name: String, val subdir: String = "")

/** Shared Instagram helpers used by the no-login and logged-in downloaders. */
object Ig {
    const val APP_ID = "936619743392459"

    private val SHORTCODE = Regex("/(?:p|reels?|tv)/([A-Za-z0-9_-]+)")
    private val USERNAME = Regex("^[A-Za-z0-9._]{1,30}$")

    /** First path parts that are Instagram pages, not usernames. */
    private val RESERVED = setOf(
        "p", "reel", "reels", "tv", "stories", "explore", "share", "accounts", "direct", "about", "legal"
    )

    fun shortcode(url: String): String? = SHORTCODE.find(url)?.groupValues?.get(1)

    fun isStoryUrl(url: String) = url.contains("/stories/")

    /** True for post, reel, story and share links, whose owner the Profile tab can look up. */
    fun isContentLink(s: String) = s.contains("instagram.com", ignoreCase = true) &&
        (shortcode(s) != null || isStoryUrl(s) || s.contains("/share/"))

    /** Accepts "name", "@name" or an instagram.com/name link. */
    fun username(input: String?): String? {
        var s = input?.trim().orEmpty().removePrefix("@")
        if (s.contains("instagram.com", ignoreCase = true)) {
            s = s.substringAfter("instagram.com/").substringBefore('?').trim('/').substringBefore('/')
        }
        return s.takeIf { USERNAME.matches(it) && it.lowercase() !in RESERVED }
    }

    fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    /** optString that returns "" for JSON null (org.json would return the text "null"). */
    fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

    fun JSONArray?.objects(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

    /** Media from a logged-in API item (post, carousel, reel, story). */
    fun fromApiItem(item: JSONObject, prefix: String, subdir: String = ""): List<IgMedia> {
        val children = item.optJSONArray("carousel_media").objects()
        val nodes = children.ifEmpty { listOf(item) }
        return nodes.mapIndexedNotNull { i, n ->
            val name = if (nodes.size > 1) "${prefix}_${i + 1}" else prefix
            val video = n.optJSONArray("video_versions")?.optJSONObject(0)?.str("url").orEmpty()
            if (video.isNotBlank()) return@mapIndexedNotNull IgMedia(video, "mp4", name, subdir)
            val image = n.optJSONObject("image_versions2")?.optJSONArray("candidates")
                ?.optJSONObject(0)?.str("url").orEmpty()
            if (image.isNotBlank()) IgMedia(image, "jpg", name, subdir) else null
        }
    }

    /** Media from the public (no-login) GraphQL "shortcode_media" object. */
    fun fromGraphql(m: JSONObject, code: String): List<IgMedia> {
        val owner = sanitize(m.optJSONObject("owner")?.str("username").orEmpty().ifBlank { "instagram" })
        val prefix = "${owner}_$code"
        val children = m.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges").objects()
            .mapNotNull { it.optJSONObject("node") }
        val nodes = children.ifEmpty { listOf(m) }
        return nodes.mapIndexedNotNull { i, n ->
            val name = if (nodes.size > 1) "${prefix}_${i + 1}" else prefix
            val video = n.str("video_url")
            if (n.optBoolean("is_video") && video.isNotBlank()) return@mapIndexedNotNull IgMedia(video, "mp4", name)
            val image = n.str("display_url")
            if (image.isNotBlank()) IgMedia(image, "jpg", name) else null
        }
    }

    fun fetchFile(url: String, out: File) {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Referer", "https://www.instagram.com/")
        }
        try {
            if (c.responseCode == 429) throw IgException("Instagram is limiting downloads", rateLimited = true)
            if (c.responseCode !in 200..299) throw IgException("Couldn't download a file (${c.responseCode})")
            c.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
    }

    /** instagram.com/share/... links redirect to the real post/reel/story URL. */
    fun resolveRedirect(url: String, cookie: String?): String {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            if (cookie != null) setRequestProperty("Cookie", cookie)
        }
        return try {
            c.inputStream.close()
            c.url.toString().takeUnless { it.contains("/accounts/login") } ?: url
        } catch (e: Exception) {
            url
        } finally {
            c.disconnect()
        }
    }

    /** Sleeps a random time in [ms], returning early if cancelled. Keeps request rates human-like. */
    fun pause(ms: LongRange, isCancelled: () -> Boolean) {
        val end = System.currentTimeMillis() + ms.random()
        while (System.currentTimeMillis() < end && !isCancelled()) Thread.sleep(100)
    }
}
