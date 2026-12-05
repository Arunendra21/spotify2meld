package app.spotify2meld

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import app.spotify2meld.core.Candidate
import app.spotify2meld.core.Library
import app.spotify2meld.core.MatchResult
import app.spotify2meld.core.Matcher
import app.spotify2meld.core.Spotify
import app.spotify2meld.core.Tier
import app.spotify2meld.core.Track
import app.spotify2meld.core.YouTubeMusic
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What the Spotify login produced. Kept in memory only; never written to disk. */
object Session {
    @Volatile var token: String? = null
    val capturedHashes = java.util.concurrent.ConcurrentHashMap<String, String>()
}

/**
 * Runs the transfer on background threads. While it works, TransferService keeps the app alive
 * with a progress notification, so it continues when you switch to another app or lock the phone.
 * Without uncertain songs it goes all the way to a saved backup by itself.
 */
object Transfer {
    enum class Phase { IDLE, READING, MATCHING, REVIEW, BUILDING, DONE, ERROR }

    val BUSY = setOf(Phase.READING, Phase.MATCHING, Phase.BUILDING)

    data class State(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val done: Int = 0,
        val total: Int = 0,
        val detail: String = "",
    )

    /** What the user asked for in this run. */
    data class Job(val input: File?, val includeLiked: Boolean, val playlistIds: Set<String>)

    @Volatile var state = State()
        private set
    @Volatile var library: Library? = null
    @Volatile var job: Job? = null
    @Volatile var uncertain: List<Pair<Track, MatchResult>> = emptyList()
    @Volatile var reviewShown = false
    @Volatile var report: MeldBackup.Report? = null
    @Volatile var builtFile: File? = null
    @Volatile var savedName: String? = null
    @Volatile private var cancelled = false
    private lateinit var app: Context
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()

    fun init(ctx: Context) { app = ctx.applicationContext }
    fun addListener(l: (State) -> Unit) { listeners += l }
    fun removeListener(l: (State) -> Unit) { listeners -= l }
    val running get() = state.phase in BUSY

    private fun set(s: State) {
        state = s
        if (s.phase in BUSY) TransferService.ensureRunning(app)
        listeners.forEach { it(s) }
    }

    fun cancel() { cancelled = true }

    /** Step A: read the Spotify library. */
    fun readLibrary(onDone: (Library) -> Unit) {
        if (running) return
        val token = Session.token ?: return set(State(Phase.ERROR, "Log in to Spotify first."))
        cancelled = false
        Thread {
            try {
                set(State(Phase.READING, "Reading your Spotify library…"))
                val hashes = Spotify.Hashes(HashMap(Session.capturedHashes)).apply { loadRemote() }
                val sp = Spotify(token, hashes)
                val liked = sp.likedSongs { n, total -> set(State(Phase.READING, "Reading liked songs… $n of $total", n, total)) }
                val pls = sp.playlists()
                pls.forEachIndexed { i, p ->
                    if (cancelled) throw InterruptedException()
                    set(State(Phase.READING, "Reading playlist ${i + 1} of ${pls.size}", i, pls.size, p.name))
                    p.tracks += sp.playlistTracks(p.id)
                }
                val lib = Library(liked, pls)
                File(app.filesDir, "library.json").writeText(lib.toJson().toString())
                library = lib
                set(State(Phase.IDLE, "Found ${liked.size} liked songs and ${pls.size} playlists."))
                onDone(lib)
            } catch (e: InterruptedException) {
                set(State(Phase.IDLE, "Stopped."))
            } catch (e: Exception) {
                set(State(Phase.ERROR, "Could not read Spotify: ${e.message}"))
            }
        }.start()
    }

    fun loadSavedLibrary(ctx: Context): Library? = try {
        File(ctx.filesDir, "library.json").takeIf { it.exists() }?.let { Library.fromJson(JSONObject(it.readText())) }
    } catch (_: Exception) { null }

    /** Steps B-D: find songs, then (if nothing needs checking) build and save the backup. */
    fun start(j: Job) {
        if (running) return
        val lib = library ?: return set(State(Phase.ERROR, "Read your Spotify library first."))
        job = j
        reviewShown = false; report = null; builtFile = null; savedName = null
        cancelled = false
        val cache = MatchCache(app)
        Thread {
            val tracks = lib.allTracks(j.includeLiked, j.playlistIds).values.toList()
            val done = AtomicInteger(0)
            val pool = Executors.newFixedThreadPool(3)
            try {
                set(State(Phase.MATCHING, "Finding songs on YouTube Music…", 0, tracks.size))
                for (t in tracks) pool.execute {
                    if (cancelled) return@execute
                    try {
                        if (cache.get(t.key) == null) cache.put(t.key, find(t))
                    } catch (_: Exception) { /* left un-cached; retried on the next run */ }
                    val n = done.incrementAndGet()
                    set(State(Phase.MATCHING, "Finding songs on YouTube Music… $n of ${tracks.size}", n, tracks.size,
                        "${t.title} - ${t.artists.joinToString(", ")}"))
                }
                pool.shutdown()
                pool.awaitTermination(7, TimeUnit.DAYS)
                if (cancelled) return@Thread set(State(Phase.IDLE, "Paused. Tap Start transfer to continue where it stopped."))

                val missingSearch = tracks.count { cache.get(it.key) == null }
                if (missingSearch > 0) {
                    return@Thread set(State(Phase.ERROR, "$missingSearch songs could not be searched (no internet?). Tap Start transfer to retry just those."))
                }
                uncertain = tracks.mapNotNull { t -> cache.get(t.key)?.takeIf { it.tier == Tier.POSSIBLE }?.let { t to it } }
                if (uncertain.isEmpty()) {
                    buildAndSave(emptyMap()) // carries on in the background
                } else {
                    val auto = tracks.count { cache.get(it.key)?.isAuto == true }
                    set(State(Phase.REVIEW, "Matched $auto of ${tracks.size} songs. ${uncertain.size} need a quick check.",
                        tracks.size, tracks.size))
                }
            } catch (e: Exception) {
                set(State(Phase.ERROR, "Matching failed: ${e.message}"))
            } finally {
                pool.shutdownNow()
            }
        }.start()
    }

    private fun find(t: Track): MatchResult {
        val q = (Matcher.queryTitle(t.title) + " " + (t.artists.firstOrNull() ?: "")).trim()
        var ranked = Matcher.rank(t, YouTubeMusic.search(q))
        if ((ranked.firstOrNull()?.score ?: 0.0) < Matcher.HIGH) {
            Thread.sleep(250)
            ranked = (ranked + Matcher.rank(t, YouTubeMusic.search(q, videos = true))).sortedByDescending { it.score }
        }
        Thread.sleep(250)
        return MatchResult(ranked.distinctBy { it.cand.videoId }.take(3))
    }

    /** After the review: build and save in the background. */
    fun finish(accepted: Map<String, Candidate>) {
        if (running) return
        Thread { buildAndSave(accepted) }.start()
    }

    private fun buildAndSave(accepted: Map<String, Candidate>) {
        val lib = library ?: return
        val j = job ?: return
        val cache = MatchCache(app)
        try {
            set(State(Phase.BUILDING, "Writing the Meld backup…"))
            val resolve: (Track) -> Candidate? = { t -> accepted[t.key] ?: cache.get(t.key)?.takeIf { it.isAuto }?.best?.cand }
            val out = File(app.cacheDir, "Meld-with-Spotify.backup")
            val tmp = File(app.cacheDir, "out.part")
            report = tmp.outputStream().use { MeldBackup(app).build(j.input, lib, j.includeLiked, j.playlistIds, resolve, it) }
            tmp.renameTo(out)
            builtFile = out
            savedName = saveToDownloads(out)
            set(State(Phase.DONE, if (savedName != null) "Backup saved to $savedName" else "Backup ready. Choose where to save it."))
        } catch (e: Exception) {
            set(State(Phase.ERROR, e.message ?: e.toString()))
        }
    }

    /** Saves into Downloads without asking (Android 10+). Older phones get a save dialog in the app. */
    private fun saveToDownloads(f: File): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val name = "Meld-with-Spotify-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".backup"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            app.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            "Downloads/$name"
        } catch (_: Exception) { null }
    }

    fun openAppIntent(ctx: Context) = Intent(ctx, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
}
