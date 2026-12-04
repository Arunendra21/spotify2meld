package app.spotify2meld

import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import app.spotify2meld.core.Artist
import app.spotify2meld.core.Candidate
import app.spotify2meld.core.Library
import app.spotify2meld.core.Playlist
import app.spotify2meld.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/** Runs the real backup writer on Android's SQLite (via Robolectric) against a Meld v41 backup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeldBackupTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    private val liked = listOf(
        Track("Blinding Lights", listOf("The Weeknd"), spotifyId = "a"),   // already liked in the fixture
        Track("Tum Hi Ho", listOf("Arijit Singh"), spotifyId = "b"),
        Track("Nope", listOf("Nobody"), spotifyId = "c"),                   // no match
    )
    private val lib = Library(liked, listOf(
        Playlist("pl1", "Road Trip", "me", mutableListOf(
            Track("Kesariya", listOf("Pritam"), spotifyId = "d"), Track("Tum Hi Ho", listOf("Arijit Singh"), spotifyId = "b"))),
        Playlist("pl2", "Skipped", "me", mutableListOf(Track("X", listOf("Y"), spotifyId = "e"))),
    ))
    private val yt = mapOf(
        "sp:a" to cand("J7p4bzqLvCw", "Blinding Lights", "The Weeknd" to "UClYV6hHlupm_S_ObS1W-DYw"),
        "sp:b" to cand("fsiPzT50ZiM", "Tum Hi Ho", "Arijit Singh" to "UCDxKh1gFWeYsqePvgVzmPoQ"),
        "sp:d" to cand("kes123abcde", "Kesariya", "Pritam" to "UCCTN01plFzn4npREHKT2_9Q", "Arijit Singh" to "UCDxKh1gFWeYsqePvgVzmPoQ"),
    )

    private fun cand(id: String, title: String, vararg a: Pair<String, String>) =
        Candidate(id, title, a.map { Artist(it.first, it.second) }, "Album", "MPREb_x", 200, "https://t/w544-h544", false, false)

    private fun run(input: File?): Pair<MeldBackup.Report, File> {
        val out = File.createTempFile("out", ".backup")
        val r = out.outputStream().use { MeldBackup(ctx).build(input, lib, true, setOf("pl1"), { yt[it.key] }, it) }
        return r to out
    }

    private fun openDb(backup: File): SQLiteDatabase {
        val dir = File.createTempFile("dbdir", "").apply { delete(); mkdirs() }
        ZipFile(backup).use { z -> z.getInputStream(z.getEntry("song.db")).use { i -> File(dir, "song.db").outputStream().use { i.copyTo(it) } } }
        return SQLiteDatabase.openDatabase(File(dir, "song.db").path, null, SQLiteDatabase.OPEN_READWRITE)
    }

    private fun SQLiteDatabase.strings(sql: String, vararg a: String) =
        rawQuery(sql, a).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    @Test fun mergesIntoExistingBackupAndIsIdempotent() {
        val input = File.createTempFile("input", ".backup")
        javaClass.classLoader!!.getResourceAsStream("Meld_test.backup").use { i -> input.outputStream().use { i.copyTo(it) } }

        val (r1, out1) = run(input)
        assertEquals(41, r1.dbVersion)
        assertEquals(1, r1.likedAdded); assertEquals(1, r1.likedAlready); assertEquals(1, r1.likedMissing.size)
        assertEquals(1, r1.playlistsCreated); assertEquals(2, r1.playlistTracks)
        ZipFile(out1).use { z -> assertTrue(z.getEntry("settings.preferences_pb") != null) } // Meld settings kept

        val (r2, out2) = run(out1)
        assertEquals(0, r2.likedAdded); assertEquals(2, r2.likedAlready)
        assertEquals(0, r2.playlistsCreated); assertEquals(1, r2.playlistsUpdated); assertEquals(0, r2.songsInserted)

        openDb(out2).use { db ->
            assertEquals(listOf("1700000000000"), db.strings("SELECT likedDate FROM song WHERE id='J7p4bzqLvCw'")) // untouched
            assertEquals(listOf("Blinding Lights", "Tum Hi Ho").sorted(), db.strings("SELECT title FROM song WHERE liked=1").sorted())
            assertEquals(listOf("Road Trip"), db.strings("SELECT name FROM playlist"))
            // the exact query Meld's Library > Playlists screen uses
            assertEquals(listOf("Road Trip"), db.strings("SELECT name FROM playlist WHERE bookmarkedAt IS NOT NULL ORDER BY name"))
            assertEquals(listOf("Kesariya", "Tum Hi Ho"),
                db.strings("SELECT s.title FROM playlist_song_map m JOIN song s ON s.id=m.songId ORDER BY m.position"))
            assertEquals(listOf("Pritam", "Arijit Singh"),
                db.strings("SELECT a.name FROM song_artist_map m JOIN artist a ON a.id=m.artistId WHERE m.songId='kes123abcde' ORDER BY position"))
            assertEquals(listOf("0"), db.strings("SELECT count(*) FROM spotify_match"))
            assertEquals(listOf("9098e6e340620fb02ec9378fb6f682df"), db.strings("SELECT identity_hash FROM room_master_table"))
            assertEquals(listOf("ok"), db.strings("PRAGMA integrity_check"))
            assertTrue(db.strings("SELECT id FROM playlist")[0].matches(Regex("LP[A-Za-z]{8}")))
        }
    }

    @Test fun freshBackupHasMeldSchema() {
        val (r, out) = run(null)
        assertEquals(41, r.dbVersion)
        assertEquals(2, r.likedAdded)
        ZipFile(out).use { z -> assertEquals(listOf("song.db"), z.entries().toList().map { it.name }) }
        openDb(out).use { db ->
            assertEquals(41, db.version)
            assertEquals(listOf("9098e6e340620fb02ec9378fb6f682df"), db.strings("SELECT identity_hash FROM room_master_table"))
            assertTrue(db.strings("SELECT name FROM sqlite_master WHERE type='view'").isNotEmpty())
        }
    }
}
