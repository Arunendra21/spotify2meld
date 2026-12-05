package app.spotify2meld

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.spotify2meld.core.Candidate
import app.spotify2meld.core.Library
import app.spotify2meld.core.PrefsProto
import app.spotify2meld.core.Spotify
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile

class MainActivity : Activity() {
    private val meldPackage = "com.meld.app"
    private var inputBackup: File? = null
    private var fresh = false
    private var includeLiked = true
    private var selected: MutableSet<String> = mutableSetOf()
    private var savePrompted = false
    private var resumed = false
    private val stateListener: (Transfer.State) -> Unit = { s -> runOnUiThread { showState(s) } }
    private var meldLogin = "" // what we found about Meld's own Spotify login

    private lateinit var loginStatus: TextView
    private lateinit var loginBtn: Button
    private lateinit var backupStatus: TextView
    private lateinit var freshBox: CheckBox
    private lateinit var libStatus: TextView
    private lateinit var likedBox: CheckBox
    private lateinit var playlistsBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var doneBox: LinearLayout
    private lateinit var doneText: TextView

    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Transfer.init(this)
        Transfer.library = Transfer.library ?: Transfer.loadSavedLibrary(this)
        File(filesDir, "meld_input.backup").takeIf { it.exists() }?.let { inputBackup = it }
        buildUi()
        Transfer.library?.let { onLibrary(it, keepSelection = false) }
        refresh()
        if (Session.token == null) inputBackup?.let { useMeldLogin(it) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Transfer.addListener(stateListener)
        showState(Transfer.state)
    }

    override fun onPause() {
        resumed = false
        Transfer.removeListener(stateListener)
        super.onPause()
    }

    // ---------- UI ----------

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (32 * dp).toInt())
        }
        fun h(t: String) = TextView(this).apply {
            text = t; textSize = 18f; setTypeface(null, Typeface.BOLD); setPadding(0, (20 * dp).toInt(), 0, (4 * dp).toInt())
        }.also(col::addView)
        fun p(t: String = "") = TextView(this).apply { text = t; textSize = 15f }.also(col::addView)
        fun b(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { f() } }.also(col::addView)

        TextView(this).apply {
            text = "Copies your Spotify liked songs and playlists into Meld as Meld's own liked songs and playlists. " +
                "Nothing is added to YouTube Music, and nothing on Spotify is changed."
            textSize = 15f
        }.also(col::addView)

        h("1. Your Meld backup")
        p("In Meld, open Settings → Backup & restore → Backup and save the file. Then choose that file here. " +
            "Everything already in Meld is kept, and if Meld is logged in to Spotify, this app uses that login.")
        b("Open Meld") { openMeld() }
        b("Choose Meld backup file") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, REQ_PICK)
        }
        freshBox = CheckBox(this).apply {
            text = "My Meld library is empty, skip this (start fresh)"
            setOnCheckedChangeListener { _, c -> fresh = c; refresh() }
        }.also(col::addView)
        backupStatus = p()

        h("2. Spotify")
        loginStatus = p()
        loginBtn = b("Log in to Spotify") { startActivityForResult(Intent(this, LoginActivity::class.java), REQ_LOGIN) }

        h("3. What to copy")
        libStatus = p("Log in to see your library.")
        likedBox = CheckBox(this).apply {
            isChecked = true
            setOnCheckedChangeListener { _, c -> includeLiked = c; refresh() }
        }.also(col::addView)
        playlistsBtn = b("Choose playlists") { choosePlaylists() }
        b("Read my Spotify library again") { readLibrary() }

        h("4. Transfer")
        startBtn = b("Start transfer") { start() }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false; visibility = View.GONE
        }.also(col::addView)
        status = p()
        stopBtn = b("Stop") { Transfer.cancel() }.apply { visibility = View.GONE }

        doneBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        col.addView(doneBox)
        doneBox.addView(TextView(this).apply {
            text = "5. Restore in Meld"; textSize = 18f; setTypeface(null, Typeface.BOLD); setPadding(0, (20 * dp).toInt(), 0, (4 * dp).toInt())
        })
        doneText = TextView(this).apply { textSize = 15f }.also(doneBox::addView)
        doneBox.addView(Button(this).apply { text = "Open Meld"; isAllCaps = false; setOnClickListener { openMeld() } })
        doneBox.addView(Button(this).apply { text = "Show songs that were not copied"; isAllCaps = false; setOnClickListener { showMissing() } })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun refresh() {
        val loggedIn = Session.token != null
        loginStatus.text = when {
            loggedIn && meldLogin.isNotEmpty() -> meldLogin
            loggedIn -> "Logged in ✓"
            meldLogin.isNotEmpty() -> meldLogin
            else -> "Choose your Meld backup first: if Meld is logged in to Spotify, nothing else is needed here. " +
                "Otherwise log in below (free accounts work). You type your details into Spotify's own page; this app never sees your password."
        }
        loginBtn.text = if (loggedIn) "Log in to Spotify again (separately)" else "Log in to Spotify"
        backupStatus.text = when {
            fresh -> "Starting fresh. Restoring will replace Meld's current library (Meld's settings and logins stay)."
            inputBackup != null -> "Meld backup chosen ✓"
            else -> "No backup chosen yet."
        }
        val lib = Transfer.library
        likedBox.text = "Liked songs" + (lib?.let { " (${it.liked.size})" } ?: "")
        likedBox.isEnabled = lib != null
        playlistsBtn.isEnabled = lib != null
        playlistsBtn.text = if (lib == null) "Choose playlists" else "Choose playlists (${selected.size} of ${lib.playlists.size} selected)"
        val busy = Transfer.state.phase in setOf(Transfer.Phase.READING, Transfer.Phase.MATCHING, Transfer.Phase.BUILDING)
        startBtn.isEnabled = !busy && lib != null && (fresh || inputBackup != null) && (includeLiked || selected.isNotEmpty())
        startBtn.text = when {
            lib == null -> "Start transfer (log in first)"
            !fresh && inputBackup == null -> "Start transfer (choose the Meld backup first)"
            else -> "Start transfer"
        }
    }

    private fun showState(s: Transfer.State) {
        status.text = if (s.detail.isNotEmpty()) "${s.message}\n${s.detail}" else s.message
        val busy = s.phase in setOf(Transfer.Phase.READING, Transfer.Phase.MATCHING, Transfer.Phase.BUILDING)
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        stopBtn.visibility = if (s.phase == Transfer.Phase.MATCHING || s.phase == Transfer.Phase.READING) View.VISIBLE else View.GONE
        if (s.total > 0) { progress.isIndeterminate = false; progress.max = s.total; progress.progress = s.done }
        else progress.isIndeterminate = true
        refresh()
        if (!resumed) return
        if (s.phase == Transfer.Phase.REVIEW && !Transfer.reviewShown) { Transfer.reviewShown = true; review() }
        if (s.phase == Transfer.Phase.DONE) {
            if (Transfer.savedName == null && Transfer.builtFile != null && !savePrompted) { savePrompted = true; askWhereToSave() }
            else if (Transfer.savedName != null) showDone()
        }
    }

    // ---------- steps ----------

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_LOGIN -> if (resultCode == RESULT_OK && Session.token != null) { meldLogin = ""; refresh(); readLibrary() }
            REQ_PICK -> data?.data?.let { pickBackup(it) }
            REQ_SAVE -> data?.data?.let { uri ->
                Transfer.builtFile?.let { f -> contentResolver.openOutputStream(uri)?.use { o -> f.inputStream().use { it.copyTo(o) } } }
                Transfer.savedName = "the file you just saved"
                showDone()
            }
        }
    }

    private fun pickBackup(uri: Uri) {
        val f = File(filesDir, "meld_input.backup")
        try {
            contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
            val ok = ZipFile(f).use { z -> z.getEntry(MeldBackup.DB) != null }
            if (!ok) throw IllegalArgumentException()
            inputBackup = f
            freshBox.isChecked = false
            useMeldLogin(f)
        } catch (e: Exception) {
            f.delete(); inputBackup = null
            AlertDialog.Builder(this).setTitle("Not a Meld backup")
                .setMessage("That file isn't a Meld backup. In Meld use Settings → Backup & restore → Backup, then choose the file it saves.")
                .setPositiveButton("OK", null).show()
        }
        refresh()
    }

    /** Uses the Spotify login Meld keeps in its settings (saved inside its backup). */
    private fun useMeldLogin(f: File) {
        val prefs = try {
            ZipFile(f).use { z ->
                z.getEntry("settings.preferences_pb")?.let { e -> z.getInputStream(e).use { PrefsProto.strings(it.readBytes()) } }
            }
        } catch (_: Exception) { null } ?: emptyMap()
        val spDc = prefs["spotifySpDc"]?.takeIf { it.isNotBlank() }
        val stored = prefs["spotifyAccessToken"]?.takeIf { it.isNotBlank() }
        if (spDc == null && stored == null) {
            meldLogin = "This Meld backup isn't logged in to Spotify. Log in below, or log in inside Meld " +
                "(Settings → Integrations → Spotify), make a new backup and choose it again."
            return refresh()
        }
        meldLogin = "Connecting with Meld's Spotify login…"
        refresh()
        Thread {
            val token = try { spDc?.let { Spotify.tokenFromCookie(it) } } catch (_: Exception) { null } ?: stored
            runOnUiThread {
                if (token != null) {
                    Session.token = token
                    meldLogin = "Using Meld's Spotify login" + (prefs["spotifyUsername"]?.let { " ($it)" } ?: "") + " ✓"
                    refresh()
                    readLibrary()
                } else {
                    meldLogin = "Couldn't use Meld's Spotify login. Log in below instead."
                    refresh()
                }
            }
        }.start()
    }

    private fun readLibrary() {
        if (Session.token == null) { toast("Log in to Spotify first."); return }
        Transfer.readLibrary { lib -> runOnUiThread { onLibrary(lib, keepSelection = false) } }
    }

    private fun onLibrary(lib: Library, keepSelection: Boolean) {
        if (!keepSelection) selected = lib.playlists.map { it.id }.toMutableSet()
        val entries = lib.playlists.sumOf { it.tracks.size }
        libStatus.text = "${lib.liked.size} liked songs · ${lib.playlists.size} playlists ($entries songs in playlists)"
        refresh()
    }

    private fun choosePlaylists() {
        val lib = Transfer.library ?: return
        val names = lib.playlists.map { p -> "${p.name}  (${p.tracks.size})" + (p.owner?.let { " · by $it" } ?: "") }.toTypedArray()
        val checked = lib.playlists.map { it.id in selected }.toBooleanArray()
        AlertDialog.Builder(this).setTitle("Playlists to copy")
            .setMultiChoiceItems(names, checked) { _, i, c -> checked[i] = c }
            .setPositiveButton("Done") { _, _ ->
                selected = lib.playlists.filterIndexed { i, _ -> checked[i] }.map { it.id }.toMutableSet(); refresh()
            }
            .setNeutralButton("Select all") { _, _ -> selected = lib.playlists.map { it.id }.toMutableSet(); refresh() }
            .setNegativeButton("Select none") { _, _ -> selected.clear(); refresh() }
            .show()
    }

    private fun start() {
        doneBox.visibility = View.GONE
        savePrompted = false
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
        Transfer.start(Transfer.Job(if (fresh) null else inputBackup, includeLiked, selected.toSet()))
    }

    private fun review() {
        val items = Transfer.uncertain
        if (items.isEmpty()) return Transfer.finish(emptyMap())
        val labels = items.map { (t, r) ->
            val b = r.best!!
            "${t.title} - ${t.artists.joinToString(", ")}\n→ ${b.cand.label()}  (${(b.score * 100).toInt()}%)"
        }.toTypedArray()
        val checked = BooleanArray(items.size)
        AlertDialog.Builder(this)
            .setTitle("Tick the matches that are right (${items.size})")
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                Transfer.finish(items.filterIndexed { i, _ -> checked[i] }.associate { (t, r) -> t.key to r.best!!.cand })
            }
            .setNeutralButton("Tick all") { _, _ ->
                Transfer.finish(items.associate { (t, r) -> t.key to r.best!!.cand })
            }
            .show()
    }

    /** Only on Android 9 and older, where the app can't write to Downloads by itself. */
    private fun askWhereToSave() {
        val name = "Meld-with-Spotify-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".backup"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"; putExtra(Intent.EXTRA_TITLE, name)
        }, REQ_SAVE)
    }

    private fun showDone() {
        val r = Transfer.report ?: return
        val plMissing = r.playlistMissing.values.sumOf { it.size }
        doneText.text = buildString {
            append("Saved: ${Transfer.savedName}\n\n")
            if (includeLiked) append("Liked songs: ${r.likedAdded} added, ${r.likedAlready} were already liked, ${r.likedMissing.size} not found\n")
            append("Playlists: ${r.playlistsCreated} created, ${r.playlistsUpdated} updated, ${r.playlistTracks} songs placed, $plMissing not found\n")
            r.playlistCounts.forEach { (name, c) -> append("  • $name: ${c.first} of ${c.second} songs\n") }
            append("\n")
            append("Last step, in Meld:\n")
            append("1. Settings → Backup & restore → Restore\n")
            append("2. Choose \"${Transfer.savedName?.substringAfterLast('/')}\" from Downloads\n")
            append("Meld restarts with your Spotify songs.\n\n")
            append("Tip: stay logged out of YouTube Music inside Meld, otherwise Meld copies your likes to YouTube Music.")
        }
        doneBox.visibility = View.VISIBLE
        status.text = "Done ✓"
    }

    private fun showMissing() {
        val r = Transfer.report ?: return
        val text = buildString {
            if (r.likedMissing.isNotEmpty()) {
                append("Liked songs:\n"); r.likedMissing.forEach { append("• ${it.title} - ${it.artists.joinToString(", ")}\n") }; append("\n")
            }
            r.playlistMissing.forEach { (name, ts) ->
                append("$name:\n"); ts.forEach { append("• ${it.title} - ${it.artists.joinToString(", ")}\n") }; append("\n")
            }
            if (isEmpty()) append("Every song was copied.")
        }
        AlertDialog.Builder(this).setTitle("Not copied").setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun openMeld() {
        val i = packageManager.getLaunchIntentForPackage(meldPackage)
        if (i != null) startActivity(i) else toast("Meld isn't installed (looked for $meldPackage).")
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_LOGIN = 1
        private const val REQ_PICK = 2
        private const val REQ_SAVE = 3
        private const val REQ_NOTIFY = 4
    }
}
