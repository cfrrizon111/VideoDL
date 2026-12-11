package com.example.vdl

import com.example.vdl.Ig.str
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Reads public Instagram posts, reels and carousels WITHOUT logging in.
 * Tries Instagram's public GraphQL endpoint (GET, then POST), then the embed page.
 * Instagram changes these often and limits anonymous requests, so every method can fail.
 */
class InstagramPublic(private val isCancelled: () -> Boolean) {

    private companion object {
        const val DOC_ID = "8845758582119845" // PolarisPostActionLoadPostQueryQuery
    }

    private val cookies = linkedMapOf<String, String>()
    private var lsd: String? = null

    fun post(code: String): List<IgMedia> {
        val attempts = listOf<(String) -> List<IgMedia>>({ graphqlGet(it) }, { graphqlPost(it) }, { embed(it) })
        var rateLimited = false
        for (attempt in attempts) {
            if (isCancelled()) throw IgException("Cancelled")
            try {
                val media = attempt(code)
                if (media.isNotEmpty()) return media
            } catch (e: IgException) {
                if (e.rateLimited) rateLimited = true
            } catch (e: Exception) {
                // try the next method
            }
        }
        throw IgException(
            if (rateLimited) "Instagram is limiting no-login downloads right now"
            else "Couldn't read this post without login (private, deleted, or Instagram changed something)",
            rateLimited
        )
    }

    // ---- Method 1: GraphQL GET (same as yt-dlp) ----

    private fun graphqlGet(code: String): List<IgMedia> {
        prime(code)
        val url = "https://www.instagram.com/graphql/query/?doc_id=$DOC_ID&variables=" +
            URLEncoder.encode(variables(code), "UTF-8")
        val (status, body) = request(url, headers = apiHeaders(code))
        return parseGraphql(status, body, code)
    }

    // ---- Method 2: GraphQL POST with the page's LSD token (same as the instagram.com web app) ----

    private fun graphqlPost(code: String): List<IgMedia> {
        prime(code)
        val token = lsd ?: throw IgException("no lsd token")
        val form = mapOf(
            "av" to "0", "__d" to "www", "__user" to "0", "__a" to "1", "__comet_req" to "7",
            "lsd" to token,
            "fb_api_caller_class" to "RelayModern",
            "fb_api_req_friendly_name" to "PolarisPostActionLoadPostQueryQuery",
            "variables" to variables(code),
            "server_timestamps" to "true",
            "doc_id" to DOC_ID
        ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val (status, body) = request(
            "https://www.instagram.com/graphql/query",
            headers = apiHeaders(code) + mapOf(
                "X-FB-LSD" to token,
                "X-FB-Friendly-Name" to "PolarisPostActionLoadPostQueryQuery",
                "Content-Type" to "application/x-www-form-urlencoded"
            ),
            postBody = form
        )
        return parseGraphql(status, body, code)
    }

    // ---- Method 3: the embed page (works for many public posts even when the API refuses) ----

    private fun embed(code: String): List<IgMedia> {
        val (status, html) = request(
            "https://www.instagram.com/p/$code/embed/captioned/",
            headers = mapOf("Accept" to "text/html")
        )
        if (status == 429) throw IgException("limited", rateLimited = true)
        if (status !in 200..299) throw IgException("embed $status")

        // Newer embed pages carry the full post JSON (all carousel items).
        Regex(""""contextJSON":"((?:\\.|[^"\\])*)"""").find(html)?.let { match ->
            try {
                val ctx = JSONObject(unescape(match.groupValues[1]))
                val m = ctx.optJSONObject("gql_data")?.optJSONObject("shortcode_media")
                    ?: ctx.optJSONObject("context")?.optJSONObject("media")
                if (m != null) {
                    val media = Ig.fromGraphql(m, code)
                    if (media.isNotEmpty()) return media
                }
            } catch (e: Exception) {
                // fall through to the simple parse
            }
        }

        // Older layout: one photo and maybe one video URL in the HTML.
        val owner = Ig.sanitize(
            Regex("""class="UsernameText"[^>]*>([^<]+)<""").find(html)?.groupValues?.get(1)?.trim()
                ?: "instagram"
        )
        val video = Regex(""""video_url":"((?:\\.|[^"\\])*)"""").find(html)?.groupValues?.get(1)
            ?.let { unescape(it) }
        if (!video.isNullOrBlank()) return listOf(IgMedia(video, "mp4", "${owner}_$code"))
        val image = Regex("""class="EmbeddedMediaImage"[^>]*?\ssrc="([^"]+)"""").find(html)
            ?.groupValues?.get(1)?.replace("&amp;", "&")
        if (!image.isNullOrBlank()) return listOf(IgMedia(image, "jpg", "${owner}_$code"))
        return emptyList()
    }

    // ---- Helpers ----

    private fun parseGraphql(status: Int, body: String, code: String): List<IgMedia> {
        if (status == 429 || body.contains("Please wait a few minutes")) throw IgException("limited", rateLimited = true)
        if (status !in 200..299) throw IgException("graphql $status")
        val data = JSONObject(body).optJSONObject("data")
        val m = data?.optJSONObject("xdt_shortcode_media") ?: data?.optJSONObject("shortcode_media")
            ?: throw IgException("no media")
        return Ig.fromGraphql(m, code)
    }

    /** Loads the post page once to get the anonymous cookies (csrftoken) and LSD token. */
    private fun prime(code: String) {
        if (cookies.containsKey("csrftoken") || lsd != null) return
        val (_, html) = request("https://www.instagram.com/p/$code/", headers = mapOf("Accept" to "text/html"))
        lsd = Regex(""""LSD",\[\],\{"token":"([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex(""""lsd":"([^"]+)"""").find(html)?.groupValues?.get(1)
        if (!cookies.containsKey("csrftoken")) {
            Regex(""""csrf_token":"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { cookies["csrftoken"] = it }
        }
    }

    private fun variables(code: String) = JSONObject()
        .put("shortcode", code)
        .put("fetch_tagged_user_count", JSONObject.NULL)
        .put("hoisted_comment_id", JSONObject.NULL)
        .put("hoisted_reply_id", JSONObject.NULL)
        .toString()

    private fun apiHeaders(code: String) = mapOf(
        "X-IG-App-ID" to Ig.APP_ID,
        "X-ASBD-ID" to "129477",
        "X-IG-WWW-Claim" to "0",
        "X-Requested-With" to "XMLHttpRequest",
        "X-CSRFToken" to (cookies["csrftoken"] ?: ""),
        "Origin" to "https://www.instagram.com",
        "Referer" to "https://www.instagram.com/p/$code/",
        "Accept" to "*/*"
    )

    private fun unescape(jsonStringBody: String): String =
        JSONObject("{\"s\":\"$jsonStringBody\"}").getString("s")

    private fun request(url: String, headers: Map<String, String>, postBody: String? = null): Pair<Int, String> {
        if (isCancelled()) throw IgException("Cancelled")
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", InstagramAuth.USER_AGENT)
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (cookies.isNotEmpty()) {
                setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (postBody != null) {
                requestMethod = "POST"
                doOutput = true
            }
        }
        try {
            if (postBody != null) c.outputStream.use { it.write(postBody.toByteArray()) }
            val status = c.responseCode
            c.headerFields.entries
                .filter { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                .flatMap { it.value }
                .forEach { sc ->
                    val kv = sc.substringBefore(';')
                    val k = kv.substringBefore('=').trim()
                    val v = kv.substringAfter('=', "")
                    if (k.isNotEmpty() && v.isNotEmpty() && v != "\"\"") cookies[k] = v
                }
            val body = (if (status in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            return status to body
        } finally {
            c.disconnect()
        }
    }
}
