package app.spotify2meld

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.spotify2meld.core.Spotify

/**
 * Shows Spotify's real login page. You type your details into Spotify's own page; this app
 * never sees or stores your password. After login, the app takes the access token that
 * Spotify's web player itself creates (and the current query versions), then closes.
 */
class LoginActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var overlay: TextView
    private val main = Handler(Looper.getMainLooper())
    private var finishing = false
    private var waitingSince = 0L
    private var visitedLibrary = false
    private var bridgeAdded = false
    private var desktop = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Log in to Spotify"
        Session.token = null

        web = WebView(this)
        overlay = TextView(this).apply {
            text = "Logged in. Connecting to your library…"
            textSize = 18f
            gravity = Gravity.CENTER
            setBackgroundColor(0xF0FFFFFF.toInt())
            visibility = View.GONE
        }
        val cover = overlay
        val switchBtn = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            text = "Login not working? Try the computer version of the page"
            setOnClickListener {
                desktop = !desktop
                text = if (desktop) "Use the phone version of the page" else "Login not working? Try the computer version of the page"
                startLogin()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(switchBtn, LinearLayout.LayoutParams(-1, -2))
            addView(FrameLayout(this@LoginActivity).apply { addView(web); addView(cover) }, LinearLayout.LayoutParams(-1, 0, 1f))
        })

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, HOOK, setOf("https://open.spotify.com"))
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val url = req.url.toString()
                if (!url.startsWith("http")) return true // "open in Spotify app" links: stay here
                if (url.startsWith("https://open.spotify.com")) addBridge()
                return false
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url.startsWith("https://open.spotify.com")) { addBridge(); view.evaluateJavascript(HOOK, null) }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith("https://open.spotify.com")) {
                    if (!bridgeAdded) { addBridge(); view.reload(); return }
                    view.evaluateJavascript(HOOK, null)
                    if (spDc() != null) startWaiting()
                }
            }
        }
        startLogin()
    }

    /** Fresh, clean login page. The phone version uses the WebView's real identity (only the
     *  "in-app browser" marker removed) so Spotify's bot check sees a consistent phone browser. */
    private fun startLogin() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)
        web.settings.userAgentString = if (desktop) Spotify.UA else
            WebSettings.getDefaultUserAgent(this).replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        waitingSince = 0L
        overlay.visibility = View.GONE
        cm.removeAllCookies { cm.flush(); web.loadUrl(Spotify.LOGIN_URL) }
    }

    /** The page bridge is only added once Spotify's login is done, so the login page itself is untouched. */
    private fun addBridge() {
        if (bridgeAdded) return
        bridgeAdded = true
        web.addJavascriptInterface(Bridge(), "S2M")
    }

    private fun spDc(): String? = CookieManager.getInstance().getCookie("https://open.spotify.com")
        ?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("sp_dc=") }?.substringAfter("=")

    private fun startWaiting() {
        if (waitingSince != 0L) return
        waitingSince = System.currentTimeMillis()
        overlay.visibility = View.VISIBLE
        main.postDelayed(::check, 1000)
    }

    private fun check() {
        if (finishing) return
        val elapsed = System.currentTimeMillis() - waitingSince
        if (Session.token != null) {
            // Visit Liked Songs once so the web player reveals the current query versions too.
            if (!visitedLibrary) {
                visitedLibrary = true
                web.loadUrl("https://open.spotify.com/collection/tracks")
                main.postDelayed(::check, 5000)
                return
            }
            return done()
        }
        if (elapsed < 20000) { main.postDelayed(::check, 1000); return }
        // The web player did not hand out a token: fall back to Meld's cookie method.
        overlay.text = "Still connecting…"
        val cookie = spDc() ?: return fail("Login didn't finish. Please try again.")
        Thread {
            try {
                Session.token = Spotify.tokenFromCookie(cookie)
                main.post { done() }
            } catch (e: Exception) {
                main.post { fail("Could not connect to Spotify: ${e.message}") }
            }
        }.start()
    }

    private fun done() {
        if (finishing) return
        finishing = true
        CookieManager.getInstance().flush()
        setResult(RESULT_OK)
        finish()
    }

    private fun fail(msg: String) {
        finishing = true
        overlay.text = msg
        main.postDelayed({ finish() }, 3000)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface
        fun token(t: String) {
            if (t.length > 20) Session.token = t
        }

        @JavascriptInterface
        fun hash(op: String, h: String) {
            if (h.matches(Regex("[0-9a-f]{64}"))) Session.capturedHashes[op] = h
        }
    }

    companion object {
        /** Watches the web player's own requests for its Bearer token and GraphQL query hashes. */
        private val HOOK = """
            (function(){
              if (window.__s2m) return; window.__s2m = 1;
              function tok(h){ try { if (h && /^Bearer /i.test(h)) S2M.token(String(h).slice(7)); } catch(e){} }
              function gql(url, body){
                try {
                  url = String(url || ''); if (url.indexOf('pathfinder') < 0) return;
                  var op, hash;
                  if (typeof body === 'string' && body.charAt(0) === '{') {
                    var j = JSON.parse(body); op = j.operationName;
                    hash = j.extensions && j.extensions.persistedQuery && j.extensions.persistedQuery.sha256Hash;
                  }
                  if (!op) {
                    var u = new URL(url, location.href); op = u.searchParams.get('operationName');
                    var ex = u.searchParams.get('extensions'); if (ex) hash = JSON.parse(ex).persistedQuery.sha256Hash;
                  }
                  if (op && hash) S2M.hash(op, hash);
                } catch(e){}
              }
              var of = window.fetch;
              if (of) window.fetch = function(input, init){
                try {
                  var url = (typeof input === 'string') ? input : (input && input.url) || '';
                  var h = (init && init.headers) || (input && input.headers);
                  if (h) {
                    if (typeof h.get === 'function') tok(h.get('authorization'));
                    else if (Array.isArray(h)) h.forEach(function(p){ if (String(p[0]).toLowerCase()==='authorization') tok(p[1]); });
                    else for (var k in h) if (k.toLowerCase() === 'authorization') tok(h[k]);
                  }
                  gql(url, init && init.body);
                } catch(e){}
                return of.apply(this, arguments);
              };
              var P = XMLHttpRequest.prototype, oo = P.open, os = P.setRequestHeader, osend = P.send;
              P.open = function(m, u){ this.__s2mu = u; return oo.apply(this, arguments); };
              P.setRequestHeader = function(k, v){ if (String(k).toLowerCase() === 'authorization') tok(v); return os.apply(this, arguments); };
              P.send = function(b){ gql(this.__s2mu, b); return osend.apply(this, arguments); };
            })();
        """.trimIndent()
    }
}
