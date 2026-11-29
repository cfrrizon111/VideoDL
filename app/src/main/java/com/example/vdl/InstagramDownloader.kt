package com.example.vdl

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Downloads every photo and video in an Instagram post, carousel, reel, story or highlight,
 * using the logged-in session. Uses Instagram's web API, which can change without notice.
 */
class InstagramDownloader(
    private val cookie: String,
    private val isCancelled: () -> Boolean,
    private val progress: (String, Int) -> Unit
) {

    class InstagramException(msg: String) : IOException(msg)

    private data class Media(val url: String, val ext: String)

    private val csrf = Regex("csrftoken=([^;]+)").find(cookie)?.groupValues?.get(1).orEmpty()

    /** Downloads into [dir]. Returns the number of files saved. */
    fun download(rawUrl: String, dir: File): Int {
        val url = resolveShareLink(rawUrl)
        val path = URL(url).path.trim('/').split('/').filter { it.isNotEmpty() }
        if (path.isEmpty()) throw InstagramException("That Instagram link isn't a post or story")

        val (owner, tag, items) = when (path[0]) {
            "stories" -> stories(path)
            "p", "reel", "reels", "tv" -> post(path.getOrNull(1))
            else -> {
                // e.g. instagram.com/username/p/CODE/
                val i = path.indexOfFirst { it == "p" || it == "reel" || it == "reels" || it == "tv" }
                if (i >= 0) post(path.getOrNull(i + 1))
                else throw InstagramException(
                    "Profiles aren't supported yet. Share a post, reel or story link."
                )
            }
        }

        val media = items.flatMap { mediaOf(it) }
        if (media.isEmpty()) throw InstagramException("No photos or videos found in that link")

        media.forEachIndexed { i, m ->
            if (isCancelled()) return i
            val n = i + 1
            progress("Downloading $n/${media.size}…", i * 100 / media.size)
            val name = sanitize("${owner}_${tag}_$n") + "." + m.ext
            fetchFile(m.url, File(dir, name))
        }
        return media.size
    }

    // ---- Posts, carousels, reels ----

    private fun post(shortcode: String?): Triple<String, String, List<JSONObject>> {
        if (shortcode.isNullOrBlank()) throw InstagramException("Couldn't read the post code from the link")
        val id = shortcodeToId(shortcode)
        val json = apiGet("https://www.instagram.com/api/v1/media/$id/info/")
        val item = json.optJSONArray("items")?.optJSONObject(0)
            ?: throw InstagramException("Post not found (deleted, or a private account you don't follow)")
        val owner = item.optJSONObject("user")?.optString("username").orEmpty().ifBlank { "instagram" }
        return Triple(owner, shortcode, listOf(item))
    }

    // ---- Stories and highlights ----

    private fun stories(path: List<String>): Triple<String, String, List<JSONObject>> {
        // stories/highlights/<id>   or   stories/<username>/<storyId?>
        if (path.getOrNull(1) == "highlights") {
            val hid = path.getOrNull(2) ?: throw InstagramException("Couldn't read the highlight id")
            val items = reelItems("highlight:$hid")
            val owner = items.firstOrNull()?.optJSONObject("user")?.optString("username").orEmpty()
                .ifBlank { "highlight" }
            return Triple(owner, "highlight_$hid", items)
        }

        val username = path.getOrNull(1) ?: throw InstagramException("Couldn't read the username from the link")
        val storyId = path.getOrNull(2)?.takeIf { it.all(Char::isDigit) }

        val profile = apiGet(
            "https://www.instagram.com/api/v1/users/web_profile_info/?username=" +
                URLEncoder.encode(username, "UTF-8")
        )
        val userId = profile.optJSONObject("data")?.optJSONObject("user")?.optString("id")
            ?.takeIf { it.isNotBlank() }
            ?: throw InstagramException("User @$username not found")

        val all = reelItems(userId)
        if (all.isEmpty()) throw InstagramException("@$username has no active stories (or they're private)")

        if (storyId != null) {
            val one = all.filter { it.optString("pk") == storyId || it.optString("id").startsWith(storyId) }
            if (one.isEmpty()) throw InstagramException("That story has expired or was deleted")
            return Triple(username, "story_$storyId", one)
        }
        return Triple(username, "stories", all)
    }

    private fun reelItems(reelId: String): List<JSONObject> {
        val json = apiGet(
            "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=" +
                URLEncoder.encode(reelId, "UTF-8")
        )
        val reel: JSONObject? = json.optJSONArray("reels_media")?.optJSONObject(0)
            ?: json.optJSONObject("reels")?.let { r ->
                r.keys().asSequence().firstOrNull()?.let { r.optJSONObject(it) }
            }
        return reel?.optJSONArray("items").toObjects()
    }

    // ---- Media extraction ----

    private fun mediaOf(item: JSONObject): List<Media> {
        val carousel = item.optJSONArray("carousel_media")
        if (carousel != null && carousel.length() > 0) {
            return carousel.toObjects().flatMap { mediaOf(it) }
        }
        val video = item.optJSONArray("video_versions")?.optJSONObject(0)?.optString("url")
        if (!video.isNullOrBlank()) return listOf(Media(video, "mp4"))

        val image = item.optJSONObject("image_versions2")
            ?.optJSONArray("candidates")?.optJSONObject(0)?.optString("url")
        if (!image.isNullOrBlank()) return listOf(Media(image, "jpg"))
        return emptyList()
    }

    // ---- Networking ----

    private fun apiGet(url: String): JSONObject {
        if (isCancelled()) throw InstagramException("Cancelled")
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Cookie", cookie)
            setRequestProperty("X-IG-App-ID", "936619743392459")
            setRequestProperty("X-ASBD-ID", "129477")
            setRequestProperty("X-CSRFToken", csrf)
            setRequestProperty("X-Requested-With", "XMLHttpRequest")
            setRequestProperty("Referer", "https://www.instagram.com/")
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            when {
                code == 401 || code == 403 || body.contains("login_required") ->
                    throw InstagramException("Instagram session expired. Tap “Instagram login” and log in again.")
                code == 429 || body.contains("Please wait a few minutes") ->
                    throw InstagramException("Instagram is limiting requests. Wait 15–30 minutes and try again.")
                code == 404 -> throw InstagramException("Not found (deleted, expired, or private)")
                code !in 200..299 -> throw InstagramException("Instagram error $code")
            }
            return try {
                JSONObject(body)
            } catch (e: Exception) {
                throw InstagramException("Instagram sent an unexpected reply. Try logging in again.")
            }
        } finally {
            c.disconnect()
        }
    }

    private fun fetchFile(url: String, out: File) {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Referer", "https://www.instagram.com/")
        }
        try {
            if (c.responseCode !in 200..299) throw InstagramException("Couldn't download a file (${c.responseCode})")
            c.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
    }

    /** instagram.com/share/... links redirect to the real post/reel/story URL. */
    private fun resolveShareLink(url: String): String {
        if (!url.contains("/share/")) return url
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Cookie", cookie)
        }
        return try {
            c.inputStream.close()
            c.url.toString()
        } catch (e: Exception) {
            url
        } finally {
            c.disconnect()
        }
    }

    // ---- Helpers ----

    private fun shortcodeToId(code: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        var n = BigInteger.ZERO
        val sixtyFour = BigInteger.valueOf(64)
        for (ch in code.take(11)) {
            val i = alphabet.indexOf(ch)
            if (i < 0) throw InstagramException("Invalid post code in link")
            n = n.multiply(sixtyFour).add(BigInteger.valueOf(i.toLong()))
        }
        return n.toString()
    }

    private fun sanitize(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    private fun JSONArray?.toObjects(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }
}
