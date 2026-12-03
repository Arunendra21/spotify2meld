package app.spotify2meld.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    private fun res(name: String) = JSONObject(javaClass.classLoader!!.getResource(name)!!.readText())
    private fun cand(title: String, vararg artists: String, album: String? = null, dur: Int? = null, video: Boolean = false) =
        Candidate("id_" + title.hashCode(), title, artists.map { Artist(it, null) }, album, null, dur, null, false, video)

    @Test fun parsesRealSongSearch() {
        val r = YouTubeMusic.parse(res("yt_songs.json"), videos = false)
        assertTrue(r.size >= 3)
        val first = r[0]
        assertEquals("fsiPzT50ZiM", first.videoId)
        assertEquals("Tum Hi Ho", first.title)
        assertEquals(listOf("Arijit Singh"), first.artists.map { it.name })
        assertTrue(first.artists[0].id!!.startsWith("UC"))
        assertEquals("Aashiqui 2", first.album)
        assertEquals(262, first.durationS)
        assertTrue(first.thumbnail!!.contains("w544-h544"))
    }

    @Test fun parsesRealVideoSearchAndSkipsEpisodes() {
        val r = YouTubeMusic.parse(res("yt_videos.json"), videos = true)
        assertTrue(r.isNotEmpty())
        assertTrue(r.none { it.videoId == "Umqb9KENgmk" }) // podcast-style episode result
        assertTrue(r.all { it.isVideo })
        assertEquals(263, r[0].durationS)
    }

    @Test fun exactAndRemasterMatch() {
        val t = Track("Bohemian Rhapsody - Remastered 2011", listOf("Queen"), "A Night At The Opera (2011 Remaster)")
        assertEquals(Tier.EXACT, Matcher.tier(Matcher.score(t, cand("Bohemian Rhapsody", "Queen", album = "A Night At The Opera"))))
        assertEquals("Hotel California", Matcher.queryTitle("Hotel California - 2013 Remaster"))
        assertEquals("Kesariya", Matcher.queryTitle("Kesariya (From \"Brahmastra\")"))
    }

    @Test fun tributeBandIsNotAccepted() {
        val t = Track("Hotel California - 2013 Remaster", listOf("Eagles"), "Hotel California (2013 Remaster)")
        val tribute = Matcher.score(t, cand("Hotel California (feat. Ken Stewart)", "Eagles Experience"))
        val real = Matcher.score(t, cand("Hotel California", "Eagles", album = "Hotel California"))
        assertTrue("tribute=$tribute", tribute < Matcher.POSSIBLE)
        assertTrue("real=$real", real >= Matcher.HIGH)
    }

    @Test fun versionMismatchPenalised() {
        val studio = Track("Layla", listOf("Derek & The Dominos"), "Layla and Other Assorted Love Songs")
        val live = Matcher.score(studio, cand("Layla (Live)", "Derek & The Dominos"))
        val sped = Matcher.score(Track("Kesariya", listOf("Pritam")), cand("Kesariya (Sped Up)", "Pritam"))
        assertTrue(live < Matcher.HIGH)
        assertTrue(sped < Matcher.HIGH)
    }

    @Test fun multiArtistAndHindi() {
        val t = Track("Kesariya", listOf("Pritam", "Arijit Singh"), "Brahmastra")
        val s = Matcher.score(t, cand("Kesariya (From \"Brahmastra\")", "Amitabh Bhattacharya", "Arijit Singh", "Pritam"))
        assertTrue("s=$s", s >= Matcher.EXACT)
        val hindi = Track("तुम ही हो", listOf("अरिजीत सिंह"))
        assertTrue(Matcher.score(hindi, cand("तुम ही हो", "अरिजीत सिंह")) >= Matcher.EXACT)
        assertEquals(1.0, Matcher.artistSimilarity(listOf("Daft Punk, Pharrell Williams"), listOf("Pharrell Williams")), 0.0)
    }

    @Test fun durationRejectsDifferentRecording() {
        val t = Track("Song", listOf("Artist"), durationS = 200)
        assertTrue(Matcher.score(t, cand("Song", "Artist", dur = 201)) >= Matcher.EXACT)
        assertTrue(Matcher.score(t, cand("Song", "Artist", dur = 260)) < Matcher.POSSIBLE)
    }

    @Test fun ratioMatchesRapidfuzz() {
        // rapidfuzz.fuzz.ratio("eagles", "eagles experience") == 52.17...
        assertEquals(0.5217, Matcher.ratio("eagles", "eagles experience"), 0.001)
    }

    @Test fun parsesSpotifyTrack() {
        val d = JSONObject("""{"__typename":"Track","name":"Tum Hi Ho","artists":{"items":[{"uri":"spotify:artist:x","profile":{"name":"Arijit Singh"}}]},
            "albumOfTrack":{"name":"Aashiqui 2","uri":"spotify:album:y"},"duration":{"totalMilliseconds":262000}}""")
        val t = Spotify.parseTrack(d, "spotify:track:56zZ48jdyY2oDXHVnwg5Di")!!
        assertEquals(Track("Tum Hi Ho", listOf("Arijit Singh"), "Aashiqui 2", 262, "56zZ48jdyY2oDXHVnwg5Di"), t)
        assertNull(Spotify.parseTrack(JSONObject("""{"__typename":"Episode","name":"x"}"""), null))
    }

    @Test fun libraryRoundTrips() {
        val lib = Library(listOf(Track("A", listOf("B"))), listOf(Playlist("p1", "Road", "me", mutableListOf(Track("C", listOf("D"), durationS = 3)))))
        val back = Library.fromJson(JSONObject(lib.toJson().toString()))
        assertEquals(lib.liked, back.liked)
        assertEquals(lib.playlists, back.playlists)
    }
}
