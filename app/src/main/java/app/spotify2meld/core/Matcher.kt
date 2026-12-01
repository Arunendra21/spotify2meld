package app.spotify2meld.core

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Scores how likely a YouTube Music result is the same recording as a Spotify track.
 * Port of the tested Python matcher: title + artist + album + duration, with penalties for
 * version mismatches (live, remix, sped up...) and a hard cap when the artist differs.
 */
object Matcher {
    const val EXACT = 0.92
    const val HIGH = 0.80
    const val POSSIBLE = 0.60

    private val HARD_MARKERS = listOf(
        "live", "remix", "acoustic", "instrumental", "karaoke", "cover", "sped up", "speed up",
        "slowed", "reverb", "nightcore", "8d", "demo", "unplugged", "lofi", "lo-fi", "mashup",
        "extended", "reprise", "orchestral", "piano version", "bass boosted", "tribute",
    ).map { it to Regex("\\b" + Regex.escape(it) + "\\b") }

    private val SOFT_PATTERNS = listOf(
        "\\bremaster(ed)?( \\d{4})?( version)?\\b", "\\b\\d{4} remaster(ed)?\\b", "\\bradio edit\\b",
        "\\bfrom [^)\\]]*", "\\boriginal (motion picture )?soundtrack\\b", "\\bofficial (audio|video)\\b",
        "\\bexplicit\\b", "\\bclean\\b", "\\bmono\\b", "\\bstereo\\b", "\\bsingle version\\b", "\\balbum version\\b",
    ).map { Regex(it) }

    private val FEAT = Regex("[(\\[]?\\b(feat\\.?|ft\\.?|featuring|with)\\b[^)\\]]*[)\\]]?", RegexOption.IGNORE_CASE)
    private val NON_WORD = Regex("[^\\p{L}\\p{N}\\p{M}\\s]")
    private val SPACES = Regex("\\s+")
    private val ARTIST_SPLIT = Regex(",|&| and | x |;|/", RegexOption.IGNORE_CASE)

    private fun ascii(s: String): String {
        val a = Normalizer.normalize(s, Normalizer.Form.NFKD).filter { it.code < 128 }
        return if (a.isBlank()) s else a // keep non-Latin scripts (Hindi, etc.) as they are
    }

    fun markers(s: String): Set<String> {
        val low = s.lowercase()
        return HARD_MARKERS.filter { it.second.containsMatchIn(low) }.map { it.first }.toSet()
    }

    private fun isSoft(s: String) = SOFT_PATTERNS.any { it.containsMatchIn(s.lowercase()) }

    fun normTitle(s: String): String {
        var t = s.lowercase()
        t = FEAT.replace(t, " ")
        SOFT_PATTERNS.forEach { t = it.replace(t, " ") }
        t = t.replace(Regex("\\s-\\s.*$"), " ")
        t = ascii(t)
        t = NON_WORD.replace(t, " ")
        return SPACES.replace(t, " ").trim()
    }

    fun normName(s: String): String {
        var t = ascii(s.lowercase())
        t = t.replace(Regex("^the\\s+"), "")
        t = NON_WORD.replace(t, " ")
        return SPACES.replace(t, " ").trim()
    }

    /** Search text: drops "- 2011 Remaster" suffixes and soft parentheticals. */
    fun queryTitle(title: String): String {
        var t = Regex("\\s-\\s(.*)$").replace(title) { m -> if (isSoft(m.groupValues[1])) "" else " " + m.groupValues[1] }
        t = Regex("[(\\[]([^)\\]]*)[)\\]]").replace(t) { m -> if (isSoft(m.groupValues[1])) "" else m.value }
        return SPACES.replace(t, " ").trim()
    }

    // rapidfuzz.fuzz.ratio: normalized InDel similarity = 2*LCS / (len1+len2)
    fun ratio(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val prev = IntArray(b.length + 1)
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else max(prev[j], cur[j - 1])
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return 2.0 * prev[b.length] / (a.length + b.length)
    }

    fun tokenSortRatio(a: String, b: String): Double =
        ratio(a.split(' ').filter { it.isNotEmpty() }.sorted().joinToString(" "),
            b.split(' ').filter { it.isNotEmpty() }.sorted().joinToString(" "))

    fun sim(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        return max(ratio(a, b), tokenSortRatio(a, b) * 0.97)
    }

    /** 1.0 when a candidate artist is one of the source artists ("A, B & C" counts each name). */
    fun artistSimilarity(src: List<String>, cand: List<String>): Double {
        val s = src.filter { it.isNotBlank() }.map(::normName)
        val c = cand.filter { it.isNotBlank() }.map(::normName)
        if (s.isEmpty() || c.isEmpty()) return 0.0
        var best = s.maxOf { a -> c.maxOf { b -> sim(a, b) } }
        val pieces = src.flatMap { it.split(ARTIST_SPLIT) }.filter { it.isNotBlank() }.map(::normName).toSet()
        if (c.any { it in pieces }) best = 1.0
        return best
    }

    fun score(t: Track, c: Candidate): Double {
        val titleSim = sim(normTitle(t.title), normTitle(c.title))
        val artistSim = artistSimilarity(t.artists, c.artists.map { it.name })
        var s = if (!t.album.isNullOrBlank() && !c.album.isNullOrBlank()) {
            0.55 * titleSim + 0.35 * artistSim + 0.10 * sim(normTitle(t.album), normTitle(c.album))
        } else {
            (0.55 * titleSim + 0.35 * artistSim) / 0.90
        }
        val sm = markers(t.title + " " + (t.album ?: ""))
        val cm = markers(c.title + " " + (c.album ?: ""))
        val extra = cm - sm
        val missing = markers(t.title) - cm
        s -= min(0.45, 0.30 * extra.size) + min(0.30, 0.20 * missing.size)

        val d = c.durationS
        if (t.durationS != null && t.durationS > 0 && d != null && d > 0) {
            val diff = abs(t.durationS - d)
            when {
                diff <= 2 -> s += 0.05
                diff > 30 -> s -= 0.5
                diff > 7 -> s -= 0.25
            }
        }
        if (artistSim < 0.75) s = min(s, 0.59) // a different artist is never auto-accepted
        if (c.isVideo) s -= 0.03
        return s.coerceIn(0.0, 1.0)
    }

    fun tier(s: Double): Tier = when {
        s >= EXACT -> Tier.EXACT
        s >= HIGH -> Tier.HIGH
        s >= POSSIBLE -> Tier.POSSIBLE
        else -> Tier.NONE
    }

    fun rank(t: Track, cands: List<Candidate>): List<Scored> =
        cands.distinctBy { it.videoId }.map { val s = score(t, it); Scored(it, s, tier(s)) }
            .sortedByDescending { it.score }
}
