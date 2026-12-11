package com.example.vdl

import com.example.vdl.Ig.objects
import com.example.vdl.Ig.str
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** What to save from a profile. [limit] caps the number of posts (Int.MAX_VALUE = all). */
data class ProfileOptions(
    val posts: Boolean,
    val stories: Boolean,
    val highlights: Boolean,
    val picture: Boolean,
    val limit: Int
)

/**
 * Uses the logged-in Instagram session (web API) for stories, highlights, private posts
 * you follow, and whole profiles. The API can change without notice.
 */
class InstagramDownloader(
    private val cookie: String,
    private val isCancelled: () -> Boolean
) {
    private val csrf = Regex("csrftoken=([^;]+)").find(cookie)?.groupValues?.get(1).orEmpty()

    // ---- Single links ----

    /** A post/reel/carousel by its shortcode. */
    fun postMedia(code: String): List<IgMedia> {
        val json = apiGet("https://www.instagram.com/api/v1/media/${shortcodeToId(code)}/info/")
        val item = json.optJSONArray("items")?.optJSONObject(0)
            ?: throw IgException("Post not found (deleted, or a private account you don't follow)")
        val owner = Ig.sanitize(item.optJSONObject("user")?.str("username").orEmpty().ifBlank { "instagram" })
        return Ig.fromApiItem(item, "${owner}_$code")
    }

    /** A story or highlight link: stories/<user>/<id?> or stories/highlights/<id>. */
    fun storyLink(url: String): List<IgMedia> {
        val path = URL(url).path.trim('/').split('/').filter { it.isNotEmpty() }
        if (path.getOrNull(1) == "highlights") {
            val hid = path.getOrNull(2) ?: throw IgException("Couldn't read the highlight id")
            val items = reelItems("highlight:$hid")
            val owner = Ig.sanitize(items.firstOrNull()?.optJSONObject("user")?.str("username").orEmpty()
                .ifBlank { "highlight" })
            return items.flatMap { Ig.fromApiItem(it, "${owner}_${it.str("pk")}") }
        }
        val username = path.getOrNull(1) ?: throw IgException("Couldn't read the username from the link")
        val storyId = path.getOrNull(2)?.takeIf { it.all(Char::isDigit) }
        val user = userInfo(username)
        val all = reelItems(user.str("id"))
        if (all.isEmpty()) throw IgException("@$username has no active stories (or they're private)")
        val chosen = if (storyId == null) all else all.filter { it.str("pk") == storyId }
        if (chosen.isEmpty()) throw IgException("That story has expired or was deleted")
        return chosen.flatMap { Ig.fromApiItem(it, "${Ig.sanitize(username)}_story_${it.str("pk")}") }
    }

    /** Username of whoever posted a post/reel/story link. */
    fun ownerOf(link: String): String {
        Ig.shortcode(link)?.let { code ->
            val json = apiGet("https://www.instagram.com/api/v1/media/${shortcodeToId(code)}/info/")
            return json.optJSONArray("items")?.optJSONObject(0)?.optJSONObject("user")?.str("username")
                ?.takeIf { it.isNotBlank() }
                ?: throw IgException("Couldn't find who posted that link")
        }
        val path = URL(link).path.trim('/').split('/').filter { it.isNotEmpty() }
        if (path.getOrNull(0) == "stories" && path.getOrNull(1) != "highlights") {
            path.getOrNull(1)?.let { return it }
        }
        throw IgException("That link isn't a profile, post, reel or story")
    }

    // ---- Whole profile ----

    /**
     * Walks a profile and hands each batch of files to [save] as soon as it is known,
     * so files are saved progressively and a stopped run keeps what it got.
     */
    fun profile(input: String, o: ProfileOptions, status: (String) -> Unit, save: (List<IgMedia>, String) -> Unit) {
        status("Looking up @$input…")
        val user = findUser(input)
        val id = user.str("id")
        val owner = Ig.sanitize(user.str("username").ifBlank { input })
        val locked = user.optBoolean("is_private") && user.has("followed_by_viewer") &&
            !user.optBoolean("followed_by_viewer")

        if (o.picture) {
            status("Reading profile picture…")
            val hd = try {
                apiGet("https://www.instagram.com/api/v1/users/$id/info/")
                    .optJSONObject("user")?.optJSONObject("hd_profile_pic_url_info")?.str("url")
            } catch (e: IgException) {
                if (e.rateLimited) throw e else null
            }
            val url = hd?.takeIf { it.isNotBlank() } ?: user.str("profile_pic_url_hd")
            if (url.isNotBlank()) save(listOf(IgMedia(url, "jpg", "${owner}_profile_picture", owner)), "profile picture")
        }

        if (locked && (o.posts || o.stories || o.highlights)) {
            throw IgException("@$owner is private and your login doesn't follow them")
        }

        if (o.stories && !isCancelled()) {
            status("Reading stories…")
            Ig.pause(1000L..2500L, isCancelled)
            val items = reelItems(id)
            save(items.flatMap { Ig.fromApiItem(it, "${owner}_story_${it.str("pk")}", "$owner/Stories") }, "stories")
        }

        if (o.highlights && !isCancelled()) {
            status("Reading highlights…")
            Ig.pause(1000L..2500L, isCancelled)
            val tray = apiGet("https://www.instagram.com/api/v1/highlights/$id/highlights_tray/")
                .optJSONArray("tray").objects()
            for ((n, h) in tray.withIndex()) {
                if (isCancelled()) break
                val title = h.str("title").ifBlank { "Highlight ${n + 1}" }
                val folder = "$owner/Highlights/${Ig.sanitize(title)}"
                Ig.pause(1500L..3500L, isCancelled)
                val items = reelItems(h.str("id"))
                save(items.flatMap { Ig.fromApiItem(it, "${owner}_${it.str("pk")}", folder) },
                    "highlight ${n + 1}/${tray.size} “$title”")
            }
        }

        if (o.posts && !isCancelled()) {
            var maxId: String? = null
            var count = 0
            do {
                status("Reading posts… ($count so far)")
                Ig.pause(1500L..3500L, isCancelled)
                val page = apiGet(
                    "https://www.instagram.com/api/v1/feed/user/$id/?count=12" +
                        (maxId?.let { "&max_id=" + URLEncoder.encode(it, "UTF-8") } ?: "")
                )
                val items = page.optJSONArray("items").objects().take(o.limit - count)
                count += items.size
                save(items.flatMap { Ig.fromApiItem(it, "${owner}_${it.str("code").ifBlank { it.str("pk") }}", "$owner/Posts") },
                    "posts ($count)")
                maxId = page.str("next_max_id").ifBlank { null }
            } while (page.optBoolean("more_available") && maxId != null && count < o.limit && !isCancelled())
        }
    }

    // ---- API ----

    /** Profile lookup, falling back to Instagram search when the profile endpoint is blocked. */
    private fun findUser(username: String): JSONObject {
        try {
            return userInfo(username)
        } catch (first: IgException) {
            if (!first.rateLimited) throw first
            val found = try {
                apiGet(
                    "https://www.instagram.com/web/search/topsearch/?context=blended&include_reel=false&query=" +
                        URLEncoder.encode(username, "UTF-8")
                ).optJSONArray("users").objects()
                    .mapNotNull { it.optJSONObject("user") }
                    .firstOrNull { it.str("username").equals(username, ignoreCase = true) }
            } catch (e: IgException) {
                null
            } ?: throw first
            val id = found.str("pk").ifBlank { found.str("pk_id") }.ifBlank { found.str("id") }
            if (id.isBlank()) throw first
            return JSONObject()
                .put("id", id)
                .put("username", found.str("username"))
                .put("is_private", found.optBoolean("is_private"))
                .put("profile_pic_url_hd", found.str("profile_pic_url"))
        }
    }

    private fun userInfo(username: String): JSONObject {
        val json = apiGet(
            "https://www.instagram.com/api/v1/users/web_profile_info/?username=" +
                URLEncoder.encode(username, "UTF-8")
        )
        return json.optJSONObject("data")?.optJSONObject("user")?.takeIf { it.str("id").isNotBlank() }
            ?: throw IgException("User @$username not found")
    }

    private fun reelItems(reelId: String): List<JSONObject> {
        val json = apiGet(
            "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=" + URLEncoder.encode(reelId, "UTF-8")
        )
        val reel: JSONObject? = json.optJSONArray("reels_media")?.optJSONObject(0)
            ?: json.optJSONObject("reels")?.let { r ->
                r.keys().asSequence().firstOrNull()?.let { r.optJSONObject(it) }
            }
        return reel?.optJSONArray("items").objects()
    }

    private fun apiGet(url: String): JSONObject {
        if (isCancelled()) throw IgException("Cancelled")
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Cookie", cookie)
            setRequestProperty("X-IG-App-ID", Ig.APP_ID)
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
                code == 429 || body.contains("Please wait a few minutes") -> throw IgException(
                    "HTTP $code: " + (runCatching { JSONObject(body).str("message") }.getOrNull()
                        ?.ifBlank { null } ?: "too many requests"),
                    rateLimited = true
                )
                code == 401 || code == 403 || body.contains("login_required") ->
                    throw IgException("Instagram session expired. Log in again in the Profile tab.")
                code == 404 -> throw IgException("Not found (deleted, expired, or private)")
                code !in 200..299 -> throw IgException(
                    "Instagram error $code" + (runCatching { JSONObject(body).str("message") }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                )
            }
            return try {
                JSONObject(body)
            } catch (e: Exception) {
                throw IgException("Instagram sent an unexpected reply. Try logging in again.")
            }
        } finally {
            c.disconnect()
        }
    }

    private fun shortcodeToId(code: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        var n = BigInteger.ZERO
        val sixtyFour = BigInteger.valueOf(64)
        for (ch in code.take(11)) {
            val i = alphabet.indexOf(ch)
            if (i < 0) throw IgException("Invalid post code in link")
            n = n.multiply(sixtyFour).add(BigInteger.valueOf(i.toLong()))
        }
        return n.toString()
    }
}
