package app.spotify2meld.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * YouTube Music search through the public web endpoint (no login, nothing is written).
 * Same request ytmusicapi and Meld make; parsing mirrors ytmusicapi's search parser.
 */
object YouTubeMusic {
    private const val URL_SEARCH = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val PARAMS_SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
    private const val PARAMS_VIDEOS = "EgWKAQIQAWoMEA4QChADEAQQCRAF"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    private val DURATION = Regex("^\\d+(:\\d{2})+$")

    private fun clientVersion(): String {
        val d = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        return "1.$d.01.00"
    }

    fun search(query: String, videos: Boolean = false): List<Candidate> {
        val body = JSONObject()
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB_REMIX").put("clientVersion", clientVersion()).put("hl", "en")))
            .put("query", query)
            .put("params", if (videos) PARAMS_VIDEOS else PARAMS_SONGS)
        val text = Http.post(URL_SEARCH, body.toString(), mapOf(
            "Content-Type" to "application/json", "Origin" to "https://music.youtube.com",
            "Referer" to "https://music.youtube.com/", "User-Agent" to UA,
        ))
        return parse(JSONObject(text), videos)
    }

    fun parse(root: JSONObject, videos: Boolean): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val sections = root.optJSONObject("contents")?.optJSONObject("tabbedSearchResultsRenderer")
            ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONObject("tabRenderer")?.optJSONObject("content")
            ?.optJSONObject("sectionListRenderer")?.optJSONArray("contents") ?: return out
        for (i in 0 until sections.length()) {
            val items = sections.optJSONObject(i)?.optJSONObject("musicShelfRenderer")?.optJSONArray("contents") ?: continue
            for (j in 0 until items.length()) {
                val r = items.optJSONObject(j)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                parseItem(r, videos)?.let(out::add)
            }
        }
        return out
    }

    private fun runs(r: JSONObject, col: Int): JSONArray? =
        r.optJSONArray("flexColumns")?.optJSONObject(col)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
            ?.optJSONObject("text")?.optJSONArray("runs")

    private fun pageType(run: JSONObject): String? =
        run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
            ?.optJSONObject("browseEndpointContextSupportedConfigs")
            ?.optJSONObject("browseEndpointContextMusicConfig")?.optString("pageType")

    private fun browseId(run: JSONObject): String? =
        run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId")?.ifEmpty { null }

    private fun parseItem(r: JSONObject, videos: Boolean): Candidate? {
        val titleRuns = runs(r, 0) ?: return null
        val titleRun = titleRuns.optJSONObject(0) ?: return null
        if (pageType(titleRun) == "MUSIC_PAGE_TYPE_NON_MUSIC_AUDIO_TRACK_PAGE") return null // podcast episode
        val videoId = r.optJSONObject("playlistItemData")?.optString("videoId")?.ifEmpty { null }
            ?: titleRun.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")?.ifEmpty { null }
            ?: return null
        val title = titleRun.optString("text")

        val artists = mutableListOf<Artist>()
        var album: String? = null
        var albumId: String? = null
        var duration: Int? = null
        val sub = runs(r, 1) ?: JSONArray()
        for (k in 0 until sub.length()) {
            val run = sub.optJSONObject(k) ?: continue
            val text = run.optString("text").trim()
            when (pageType(run)) {
                "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL" -> artists += Artist(text, browseId(run))
                "MUSIC_PAGE_TYPE_ALBUM" -> { album = text; albumId = browseId(run) }
                else -> if (DURATION.matches(text)) {
                    duration = text.split(":").fold(0) { acc, p -> acc * 60 + p.toInt() }
                }
            }
        }
        if (artists.isEmpty()) { // artist shown as plain text (no link): first run before " • "
            val first = sub.optJSONObject(0)?.optString("text")?.trim().orEmpty()
            if (first.isNotEmpty() && first != "Song" && first != "Video" && !first.contains("views") &&
                !DURATION.matches(first) && !Regex("\\d{4}$").containsMatchIn(first)) {
                first.split(" & ", ", ").forEach { artists += Artist(it.trim(), null) }
            }
        }
        val thumbs = r.optJSONObject("thumbnail")?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")
            ?.replace(Regex("=w\\d+-h\\d+"), "=w544-h544")
        var explicit = false
        r.optJSONArray("badges")?.let { b ->
            for (k in 0 until b.length()) {
                if (b.optJSONObject(k)?.optJSONObject("musicInlineBadgeRenderer")?.optJSONObject("icon")
                        ?.optString("iconType") == "MUSIC_EXPLICIT_BADGE") explicit = true
            }
        }
        return Candidate(videoId, title, artists, album, albumId, duration, thumb, explicit, isVideo = videos)
    }
}

/** Tiny HTTP helper with retries and backoff; no third-party libraries. */
object Http {
    class HttpError(val code: Int, val body: String, val retryAfter: Long = 0) : IOException("HTTP $code: ${body.take(200)}")

    fun post(url: String, body: String, headers: Map<String, String>) = request("POST", url, body, headers)
    fun get(url: String, headers: Map<String, String> = emptyMap()) = request("GET", url, null, headers)

    fun request(method: String, url: String, body: String?, headers: Map<String, String>, tries: Int = 4): String {
        var last: Exception? = null
        for (attempt in 0 until tries) {
            try {
                return once(method, url, body, headers)
            } catch (e: HttpError) {
                last = e
                if (e.code != 429 && e.code < 500) throw e // client errors are not retried
                Thread.sleep(maxOf(e.retryAfter * 1000, 2000L shl attempt))
            } catch (e: IOException) {
                last = e
                Thread.sleep(2000L shl attempt)
            }
        }
        throw last ?: IOException("request failed")
    }

    private fun once(method: String, url: String, body: String?, headers: Map<String, String>): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 30000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) {
                val err = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw HttpError(code, err, c.getHeaderField("Retry-After")?.toLongOrNull() ?: 0)
            }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
