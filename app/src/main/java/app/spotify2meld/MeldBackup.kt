package app.spotify2meld

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.spotify2meld.core.Candidate
import app.spotify2meld.core.Library
import app.spotify2meld.core.Track
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Writes a Meld backup (zip with song.db) that contains the Spotify library as Meld's own
 * local liked songs and local playlists. Nothing is sent to YouTube Music.
 *
 * - With an existing Meld backup: everything already in Meld is kept and the songs are added.
 * - Without one ("fresh"): a new database is created from Meld's schema; restoring it replaces
 *   Meld's library but keeps Meld's settings and logins (the backup holds no settings file).
 *
 * Meld's `spotify_match` table is deliberately not written: Meld's own "Sync liked songs"
 * un-likes local songs whose recorded match it cannot re-resolve.
 */
class MeldBackup(private val ctx: Context) {
    class Report {
        var dbVersion = 0
        var likedAdded = 0
        var likedAlready = 0
        val likedMissing = mutableListOf<Track>()
        var playlistsCreated = 0
        var playlistsUpdated = 0
        var playlistTracks = 0
        val playlistMissing = linkedMapOf<String, MutableList<Track>>()
        var songsInserted = 0
        val playlistCounts = mutableListOf<Pair<String, Pair<Int, Int>>>() // name -> (copied, on Spotify)
    }

    class BackupError(msg: String) : Exception(msg)

    fun build(
        input: File?,
        library: Library,
        includeLiked: Boolean,
        playlistIds: Set<String>,
        resolve: (Track) -> Candidate?,
        out: OutputStream,
    ): Report {
        val r = Report()
        val dir = File(ctx.cacheDir, "build").apply { deleteRecursively(); mkdirs() }
        val dbFile = File(dir, DB)
        val keep = mutableListOf<Pair<String, ByteArray>>()

        if (input != null) {
            var found = false
            ZipInputStream(input.inputStream().buffered()).use { z ->
                generateSequence { z.nextEntry }.forEach { e ->
                    val bytes = z.readBytes()
                    when (e.name) {
                        DB -> { dbFile.writeBytes(bytes); found = true }
                        "$DB-wal", "$DB-shm" -> File(dir, e.name).writeBytes(bytes)
                        else -> keep += e.name to bytes
                    }
                }
            }
            if (!found) throw BackupError("That file is not a Meld backup (no song.db inside). Make one in Meld: Settings → Backup & restore → Backup.")
        }

        val db = SQLiteDatabase.openDatabase(dbFile.path, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
        try {
            if (input == null) createSchema(db)
            r.dbVersion = checkSchema(db)
            db.setForeignKeyConstraintsEnabled(true)
            val now = System.currentTimeMillis()

            db.beginTransaction()
            try {
                if (includeLiked) {
                    library.liked.forEachIndexed { i, t ->
                        val m = resolve(t)
                        if (m == null) { r.likedMissing += t; return@forEachIndexed }
                        ensureSong(db, m, now, r)
                        val likedMs = now - i * 1000L // keep Spotify's order: first = most recently liked
                        val liked = db.rawQuery("SELECT liked FROM song WHERE id=?", arrayOf(m.videoId)).use { c ->
                            c.moveToFirst() && c.getInt(0) == 1
                        }
                        if (liked) r.likedAlready++ else {
                            db.execSQL("UPDATE song SET liked=1, likedDate=?, inLibrary=COALESCE(inLibrary, ?) WHERE id=?",
                                arrayOf<Any>(likedMs, likedMs, m.videoId))
                            r.likedAdded++
                        }
                    }
                }
                for (pl in library.playlists) {
                    if (pl.id !in playlistIds) continue
                    val pid = localId("LP", "spotify:playlist:" + pl.id)
                    val exists = db.rawQuery("SELECT 1 FROM playlist WHERE id=?", arrayOf(pid)).use { it.moveToFirst() }
                    if (exists) {
                        db.execSQL("DELETE FROM playlist_song_map WHERE playlistId=?", arrayOf(pid))
                        db.execSQL("UPDATE playlist SET name=?, lastUpdateTime=?, bookmarkedAt=COALESCE(bookmarkedAt, ?) WHERE id=?",
                            arrayOf<Any>(pl.name, now, now, pid))
                        r.playlistsUpdated++
                    } else {
                        // bookmarkedAt must be set: Meld's Library only lists playlists that have it
                        // (its own "Create playlist" sets it to now).
                        db.execSQL("INSERT INTO playlist (id, name, browseId, createdAt, lastUpdateTime, isEditable, bookmarkedAt) " +
                            "VALUES (?,?,NULL,?,?,1,?)", arrayOf<Any>(pid, pl.name, now, now, now))
                        r.playlistsCreated++
                    }
                    var pos = 0
                    for (t in pl.tracks) {
                        val m = resolve(t)
                        if (m == null) { r.playlistMissing.getOrPut(pl.name) { mutableListOf() } += t; continue }
                        ensureSong(db, m, now, r)
                        db.execSQL("INSERT INTO playlist_song_map (playlistId, songId, position) VALUES (?,?,?)",
                            arrayOf<Any>(pid, m.videoId, pos++))
                    }
                    r.playlistTracks += pos
                    r.playlistCounts += pl.name to (pos to pl.tracks.size)
                    db.execSQL("UPDATE playlist SET thumbnailUrl=COALESCE(thumbnailUrl, (SELECT s.thumbnailUrl FROM playlist_song_map m " +
                        "JOIN song s ON s.id=m.songId WHERE m.playlistId=? ORDER BY m.position LIMIT 1)) WHERE id=?", arrayOf(pid, pid))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            val fkProblems = db.rawQuery("PRAGMA foreign_key_check", null).use { it.count }
            val integrity = db.rawQuery("PRAGMA integrity_check", null).use { it.moveToFirst(); it.getString(0) }
            if (fkProblems > 0 || integrity != "ok") throw BackupError("Database check failed ($integrity, $fkProblems link problems). Nothing was saved.")
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        } finally {
            db.close()
        }

        ZipOutputStream(out.buffered()).use { z ->
            for ((name, bytes) in keep) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            z.putNextEntry(ZipEntry(DB)); dbFile.inputStream().use { it.copyTo(z) }; z.closeEntry()
        }
        dir.deleteRecursively()
        return r
    }

    private fun ensureSong(db: SQLiteDatabase, m: Candidate, now: Long, r: Report) {
        val exists = db.rawQuery("SELECT 1 FROM song WHERE id=?", arrayOf(m.videoId)).use { it.moveToFirst() }
        if (exists) return
        db.execSQL("INSERT INTO song (id, title, duration, thumbnailUrl, albumId, albumName, explicit, liked, totalPlayTime, isVideo) " +
            "VALUES (?,?,?,?,?,?,?,0,0,?)",
            arrayOf<Any?>(m.videoId, m.title, m.durationS ?: -1, m.thumbnail, m.albumId, m.album,
                if (m.explicit) 1 else 0, if (m.isVideo) 1 else 0))
        m.artists.forEachIndexed { pos, a ->
            val aid = if (a.id != null && a.id.startsWith("UC")) a.id else localId("LA", a.name.lowercase())
            db.execSQL("INSERT OR IGNORE INTO artist (id, name, channelId, lastUpdateTime) VALUES (?,?,?,?)",
                arrayOf<Any?>(aid, a.name, if (aid.startsWith("UC")) aid else null, now))
            db.execSQL("INSERT OR IGNORE INTO song_artist_map (songId, artistId, position) VALUES (?,?,?)",
                arrayOf<Any>(m.videoId, aid, pos))
        }
        r.songsInserted++
    }

    private fun createSchema(db: SQLiteDatabase) {
        val d = JSONObject(ctx.assets.open("meld_schema_41.json").bufferedReader().readText()).getJSONObject("database")
        val entities = d.getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            val name = e.getString("tableName")
            db.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", name))
            e.optJSONArray("indices")?.let { ix ->
                for (k in 0 until ix.length()) db.execSQL(ix.getJSONObject(k).getString("createSql").replace("\${TABLE_NAME}", name))
            }
        }
        d.optJSONArray("views")?.let { v ->
            for (i in 0 until v.length()) {
                val o = v.getJSONObject(i)
                db.execSQL(o.getString("createSql").replace("\${VIEW_NAME}", o.getString("viewName")))
            }
        }
        val setup = d.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
        db.version = d.getInt("version")
    }

    private fun checkSchema(db: SQLiteDatabase): Int {
        for ((table, cols) in REQUIRED) {
            val have = db.rawQuery("PRAGMA table_info(`$table`)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            if (have.isEmpty()) throw BackupError("This backup has no `$table` table. Is it a Meld backup?")
            val missing = cols - have
            if (missing.isNotEmpty()) throw BackupError("Meld's database layout changed ($table lacks $missing). This app needs an update.")
        }
        return db.version
    }

    companion object {
        const val DB = "song.db"
        private const val ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        private val REQUIRED = mapOf(
            "song" to setOf("id", "title", "duration", "thumbnailUrl", "albumId", "albumName", "explicit", "liked",
                "likedDate", "totalPlayTime", "inLibrary", "isVideo"),
            "artist" to setOf("id", "name", "channelId", "lastUpdateTime"),
            "song_artist_map" to setOf("songId", "artistId", "position"),
            "playlist" to setOf("id", "name", "browseId", "createdAt", "lastUpdateTime", "isEditable", "thumbnailUrl", "bookmarkedAt"),
            "playlist_song_map" to setOf("playlistId", "songId", "position"),
        )

        /** Same shape as Meld's generateLocalId() (prefix + 8 letters) but deterministic, so re-runs update instead of duplicating. */
        fun localId(prefix: String, seed: String): String {
            val h = MessageDigest.getInstance("SHA-256").digest(("spotify2meld:$seed").toByteArray())
            return prefix + (0 until 8).map { ID_CHARS[(h[it].toInt() and 0xFF) % ID_CHARS.length] }.joinToString("")
        }
    }
}
