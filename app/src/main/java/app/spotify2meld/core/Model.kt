package app.spotify2meld.core

import org.json.JSONArray
import org.json.JSONObject

/** A song as the source platform (Spotify) describes it. */
data class Track(
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val durationS: Int? = null,
    val spotifyId: String? = null,
) {
    val key: String
        get() = spotifyId?.let { "sp:$it" }
            ?: ("tx:" + title.lowercase().trim() + "|" + (artists.firstOrNull() ?: "").lowercase().trim())

    fun toJson(): JSONObject = JSONObject()
        .put("title", title).put("artists", JSONArray(artists))
        .put("album", album ?: JSONObject.NULL).put("durationS", durationS ?: JSONObject.NULL)
        .put("spotifyId", spotifyId ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = Track(
            title = o.getString("title"),
            artists = o.getJSONArray("artists").let { a -> List(a.length()) { a.getString(it) } },
            album = o.optStringOrNull("album"),
            durationS = if (o.isNull("durationS")) null else o.getInt("durationS"),
            spotifyId = o.optStringOrNull("spotifyId"),
        )
    }
}

data class Playlist(val id: String, val name: String, val owner: String?, val tracks: MutableList<Track> = mutableListOf())

class Library(val liked: List<Track>, val playlists: List<Playlist>) {
    fun allTracks(includeLiked: Boolean = true, playlistIds: Set<String>? = null): LinkedHashMap<String, Track> {
        val out = LinkedHashMap<String, Track>()
        if (includeLiked) liked.forEach { out.putIfAbsent(it.key, it) }
        playlists.filter { playlistIds == null || it.id in playlistIds }
            .forEach { p -> p.tracks.forEach { out.putIfAbsent(it.key, it) } }
        return out
    }

    fun toJson(): JSONObject = JSONObject()
        .put("liked", JSONArray(liked.map { it.toJson() }))
        .put("playlists", JSONArray(playlists.map { p ->
            JSONObject().put("id", p.id).put("name", p.name).put("owner", p.owner ?: JSONObject.NULL)
                .put("tracks", JSONArray(p.tracks.map { it.toJson() }))
        }))

    companion object {
        fun fromJson(o: JSONObject): Library {
            val liked = o.getJSONArray("liked").let { a -> List(a.length()) { Track.fromJson(a.getJSONObject(it)) } }
            val pls = o.getJSONArray("playlists").let { a ->
                List(a.length()) {
                    val p = a.getJSONObject(it)
                    val ts = p.getJSONArray("tracks")
                    Playlist(p.getString("id"), p.getString("name"), p.optStringOrNull("owner"),
                        MutableList(ts.length()) { i -> Track.fromJson(ts.getJSONObject(i)) })
                }
            }
            return Library(liked, pls)
        }
    }
}

data class Artist(val name: String, val id: String?)

/** A YouTube Music track that Meld can play. */
data class Candidate(
    val videoId: String,
    val title: String,
    val artists: List<Artist>,
    val album: String?,
    val albumId: String?,
    val durationS: Int?,
    val thumbnail: String?,
    val explicit: Boolean,
    val isVideo: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("videoId", videoId).put("title", title)
        .put("artists", JSONArray(artists.map { JSONObject().put("name", it.name).put("id", it.id ?: JSONObject.NULL) }))
        .put("album", album ?: JSONObject.NULL).put("albumId", albumId ?: JSONObject.NULL)
        .put("durationS", durationS ?: JSONObject.NULL).put("thumbnail", thumbnail ?: JSONObject.NULL)
        .put("explicit", explicit).put("isVideo", isVideo)

    fun label(): String = "$title - ${artists.joinToString(", ") { it.name }}" + (album?.let { " · $it" } ?: if (isVideo) " · video" else "")

    companion object {
        fun fromJson(o: JSONObject) = Candidate(
            videoId = o.getString("videoId"), title = o.getString("title"),
            artists = o.getJSONArray("artists").let { a ->
                List(a.length()) { a.getJSONObject(it).let { x -> Artist(x.getString("name"), x.optStringOrNull("id")) } }
            },
            album = o.optStringOrNull("album"), albumId = o.optStringOrNull("albumId"),
            durationS = if (o.isNull("durationS")) null else o.getInt("durationS"),
            thumbnail = o.optStringOrNull("thumbnail"),
            explicit = o.optBoolean("explicit"), isVideo = o.optBoolean("isVideo"),
        )
    }
}

enum class Tier { EXACT, HIGH, POSSIBLE, NONE }

data class Scored(val cand: Candidate, val score: Double, val tier: Tier)

/** Outcome of matching one source track: best first, up to three options. */
data class MatchResult(val options: List<Scored>) {
    val best: Scored? get() = options.firstOrNull()
    val tier: Tier get() = best?.tier ?: Tier.NONE
    val isAuto: Boolean get() = tier == Tier.EXACT || tier == Tier.HIGH

    fun toJson(): JSONArray = JSONArray(options.map {
        JSONObject().put("cand", it.cand.toJson()).put("score", it.score).put("tier", it.tier.name)
    })

    companion object {
        fun fromJson(a: JSONArray) = MatchResult(List(a.length()) {
            val o = a.getJSONObject(it)
            Scored(Candidate.fromJson(o.getJSONObject("cand")), o.getDouble("score"), Tier.valueOf(o.getString("tier")))
        })
    }
}

internal fun JSONObject.optStringOrNull(k: String): String? = if (!has(k) || isNull(k)) null else getString(k)
