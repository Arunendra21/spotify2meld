package app.spotify2meld.core

import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor

/**
 * Reads a Spotify library (free or Premium) through the web player's own GraphQL API, the
 * same way Meld does. The access token comes from the logged-in web player inside the app.
 *
 * The web player calls queries by "persisted hash", which Spotify rotates. Hashes are tried in
 * this order: ones captured live from the web player during login, Meld's published list,
 * then built-in defaults.
 */
class Spotify(private val token: String, private val hashes: Hashes) {
    class Hashes(val captured: Map<String, String>) {
        private val remote = mutableMapOf<String, MutableList<String>>()

        fun loadRemote() {
            try {
                val o = JSONObject(Http.get(REMOTE_HASHES)).getJSONObject("operations")
                o.keys().forEach { op ->
                    val e = o.getJSONObject(op)
                    remote[op] = listOfNotNull(e.optString("hash").ifEmpty { null },
                        e.optString("previous_hash").ifEmpty { null }).toMutableList()
                }
            } catch (_: Exception) { /* offline or moved: the other sources still apply */ }
        }

        fun candidates(op: String): List<String> =
            (listOfNotNull(captured[op]) + remote[op].orEmpty() + listOfNotNull(DEFAULTS[op])).distinct()
    }

    class SpotifyError(msg: String) : Exception(msg)

    private val working = mutableMapOf<String, String>()

    private fun gql(op: String, vars: JSONObject): JSONObject {
        val tried = mutableListOf<String>()
        val list = listOfNotNull(working[op]) + hashes.candidates(op)
        for (hash in list.distinct()) {
            tried += hash.take(8)
            val body = JSONObject().put("variables", vars).put("operationName", op)
                .put("extensions", JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", hash)))
            val text = try {
                Http.post(GQL_URL, body.toString(), mapOf(
                    "Authorization" to "Bearer $token", "Content-Type" to "application/json;charset=UTF-8",
                    "Accept" to "application/json", "app-platform" to "WebPlayer",
                    "Origin" to "https://open.spotify.com", "Referer" to "https://open.spotify.com/", "User-Agent" to UA,
                ))
            } catch (e: Http.HttpError) {
                if (e.code == 412 || e.body.contains("PersistedQueryNotFound")) continue
                if (e.code == 401) throw SpotifyError("Spotify login expired. Log in again.")
                throw e
            }
            val json = JSONObject(text)
            val errors = json.optJSONArray("errors")
            if (errors != null && errors.length() > 0) {
                val msg = errors.optJSONObject(0)?.optString("message").orEmpty()
                if (msg.contains("PersistedQueryNotFound", true)) continue
                throw SpotifyError("Spotify: $msg")
            }
            working[op] = hash
            return json
        }
        throw SpotifyError("Spotify changed its web player ($op; tried ${tried.joinToString()}). Log in again so the app can pick up the new version.")
    }

    fun likedSongs(progress: (Int, Int) -> Unit): List<Track> {
        val out = mutableListOf<Track>()
        var offset = 0
        while (true) {
            val data = gql("fetchLibraryTracks", JSONObject().put("offset", offset).put("limit", 50))
                .optJSONObject("data")?.optJSONObject("me")?.optJSONObject("library")?.optJSONObject("tracks")
                ?: throw SpotifyError("Unexpected liked-songs response")
            val total = data.optInt("totalCount")
            val items = data.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val w = items.optJSONObject(i)?.optJSONObject("track") ?: continue
                parseTrack(w.optJSONObject("data"), w.optString("_uri").ifEmpty { w.optString("uri") })?.let(out::add)
            }
            offset += items.length()
            progress(offset, total)
            if (items.length() == 0 || offset >= total) break
        }
        return out
    }

    fun playlists(): List<Playlist> {
        val out = mutableListOf<Playlist>()
        var offset = 0
        while (true) {
            val vars = JSONObject()
                .put("filters", JSONArray().put("Playlists")).put("order", JSONObject.NULL).put("textFilter", "")
                .put("features", JSONArray().put("LIKED_SONGS").put("YOUR_EPISODES_V2").put("PRERELEASES").put("EVENTS"))
                .put("limit", 50).put("offset", offset).put("flatten", true).put("expandedFolders", JSONArray())
                .put("folderUri", JSONObject.NULL).put("includeFoldersWhenFlattening", false)
            val lib = gql("libraryV3", vars).optJSONObject("data")?.optJSONObject("me")?.optJSONObject("libraryV3")
                ?: throw SpotifyError("Unexpected playlists response")
            val total = lib.optInt("totalCount")
            val items = lib.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val w = items.optJSONObject(i)?.optJSONObject("item") ?: continue
                if (!w.optString("__typename").contains("Playlist", true)) continue
                val d = w.optJSONObject("data") ?: continue
                if (d.optString("__typename") != "Playlist") continue
                val uri = w.optString("_uri")
                if (uri.isEmpty()) continue
                val owner = d.optJSONObject("ownerV2")?.optJSONObject("data")?.optString("name")
                out += Playlist(uri.substringAfterLast(":"), d.optString("name").ifEmpty { "Untitled" }, owner)
            }
            offset += items.length()
            if (items.length() == 0 || offset >= total) break
        }
        return out
    }

    fun playlistTracks(id: String): List<Track> {
        val out = mutableListOf<Track>()
        var offset = 0
        while (true) {
            val vars = JSONObject().put("uri", "spotify:playlist:$id").put("offset", offset).put("limit", 100)
                .put("enableWatchFeedEntrypoint", false)
            val content = gql("fetchPlaylist", vars).optJSONObject("data")?.optJSONObject("playlistV2")
                ?.optJSONObject("content") ?: throw SpotifyError("Could not read playlist $id")
            val total = content.optInt("totalCount")
            val items = content.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val w = items.optJSONObject(i)?.optJSONObject("itemV2") ?: continue
                parseTrack(w.optJSONObject("data"), w.optString("_uri").ifEmpty { w.optString("uri") })?.let(out::add)
            }
            offset += items.length()
            if (items.length() == 0 || offset >= total) break
        }
        return out
    }

    companion object {
        const val GQL_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
        const val LOGIN_URL = "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val REMOTE_HASHES = "https://francescograzioso.github.io/Meld/spotify-gql-hashes.json"
        private const val TOTP_GIST = "https://api.github.com/gists/22ed9c6ba463899e933427f7de1f0eef"

        // From Meld's source (2026-11-29); used only if nothing newer is available.
        private val DEFAULTS = mapOf(
            "libraryV3" to "973e511ca44261fda7eebac8b653155e7caee3675abb4fb110cc1b8c78b091c3",
            "fetchPlaylist" to "346811f856fb0b7e4f6c59f8ebea78dd081c6e2fb01b77c954b26259d5fc6763",
            "fetchLibraryTracks" to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
        )

        fun parseTrack(d: JSONObject?, wrapperUri: String?): Track? {
            if (d == null) return null
            val type = d.optString("__typename")
            if (type.isNotEmpty() && type != "Track" && type != "LocalTrack") return null // episodes, unavailable items
            val name = d.optString("name").ifEmpty { return null }
            val artists = mutableListOf<String>()
            d.optJSONObject("artists")?.optJSONArray("items")?.let { a ->
                for (i in 0 until a.length()) {
                    a.optJSONObject(i)?.optJSONObject("profile")?.optString("name")?.ifEmpty { null }?.let(artists::add)
                }
            }
            val uri = wrapperUri?.ifEmpty { null } ?: d.optString("uri")
            val ms = d.optJSONObject("duration")?.optLong("totalMilliseconds") ?: 0L
            return Track(
                title = name, artists = artists,
                album = d.optJSONObject("albumOfTrack")?.optString("name")?.ifEmpty { null },
                durationS = if (ms > 0) Math.round(ms / 1000.0).toInt() else null,
                spotifyId = if (uri.startsWith("spotify:track:")) uri.substringAfterLast(":") else null,
            )
        }

        /** Backup way to get a token from the sp_dc login cookie (Meld's method). */
        fun tokenFromCookie(spDc: String): String {
            val files = JSONObject(Http.get(TOTP_GIST)).getJSONObject("files")
            val content = files.getJSONObject(files.keys().next()).getString("content")
            val arr = JSONArray(content)
            var best: JSONObject? = null
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (best == null || o.getInt("v") > best.getInt("v")) best = o
            }
            val secret = best!!.getString("s")
            val serverTime = JSONObject(Http.get("https://open.spotify.com/api/server-time",
                mapOf("User-Agent" to UA))).getLong("serverTime")
            val totp = totp(secret, serverTime)
            val url = "https://open.spotify.com/api/token?reason=transport&productType=web-player" +
                "&totp=$totp&totpServer=$totp&totpVer=${best.getInt("v")}"
            val t = JSONObject(Http.get(url, mapOf("Cookie" to "sp_dc=$spDc", "User-Agent" to UA)))
            if (t.optBoolean("isAnonymous") || t.optString("accessToken").isEmpty()) {
                throw SpotifyError("Spotify did not accept the login. Log in again.")
            }
            return t.getString("accessToken")
        }

        private fun totp(secret: String, serverTimeSec: Long): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            val bytes = mutableListOf<Byte>()
            var buf = 0
            var bits = 0
            for (ch in secret.uppercase().replace("=", "")) {
                val v = alphabet.indexOf(ch)
                if (v < 0) continue
                buf = (buf shl 5) or v
                bits += 5
                if (bits >= 8) { bits -= 8; bytes += ((buf shr bits) and 0xFF).toByte() }
            }
            var step = floor(serverTimeSec / 30.0).toLong()
            val msg = ByteArray(8)
            for (i in 7 downTo 0) { msg[i] = (step and 0xFF).toByte(); step = step shr 8 }
            val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(bytes.toByteArray(), "HmacSHA1")) }
            val h = mac.doFinal(msg)
            val o = h[h.size - 1].toInt() and 0x0F
            val code = ((h[o].toInt() and 0x7F) shl 24) or ((h[o + 1].toInt() and 0xFF) shl 16) or
                ((h[o + 2].toInt() and 0xFF) shl 8) or (h[o + 3].toInt() and 0xFF)
            return (code % 1_000_000).toString().padStart(6, '0')
        }
    }
}
