package com.alexmodzofc.tool.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONTokener

/**
 * AlexTool's own Aincrad getkey flow.
 *
 * The page flow runs inside one real WebView; the shortlink is created with
 * the same POST the site's own button sends, using the WebView's cookies.
 *
 *   1. open https://aincradmod.com/getkey and send the same POST the page's
 *      own "Continue to Step" button sends (with the WebView's cookies);
 *      if Cloudflare rejects it, the app asks the user to tap that button,
 *   2. the shortlink takes the WebView to the ad article,
 *   3. after the ~80 s the ad provider requires, reopen the shortlink with
 *      that article as Referer,
 *   4. the VPLINK gate runs its own countdown and its script fills
 *      "Get Link" with the real reward URL,
 *   5. that URL lands on Aincrad's completed page, which renders the key.
 *
 * No config worker, no injected asset, no origin-IP bypass. The only script
 * the app evaluates is a tiny read-only snippet that reads text the page
 * already shows.
 */
class ShortnerActivity : Activity() {
    private lateinit var portal: WebView
    private lateinit var root: FrameLayout
    private var popup: WebView? = null
    private var popupRoot: FrameLayout? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var claimJob: Job? = null
    private var pollJob: Job? = null

    private var claimedAlias: String? = null
    private var claimReady = false
    private var gateAttempts = 0
    private var lastGateAttemptAt = 0L
    private var lastAdReferer: String? = null
    private var aliasRequested = false
    private var aliasAttempts = 0
    private var aliasPageFailed = false
    private var hintedManual = false
    private var shownKey: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        root = FrameLayout(this)
        portal = createWebView(isPopup = false)
        root.addView(portal, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        portal.visibility = View.VISIBLE
        startPolling()
        portal.loadUrl(GATEWAY_URL)
    }

    /* ----------------------------- WebView ----------------------------- */

    private fun createWebView(isPopup: Boolean): WebView = WebView(this).apply {
        configure(this)
        webViewClient = createClient(isPopup)
        webChromeClient = createChrome()
        setDownloadListener(createDownloadListener())
        if (!isPopup) visibility = View.GONE
    }

    private fun configure(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString.replace("; wv", "")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
    }

    private fun createClient(isPopup: Boolean) = object : WebViewClient() {
        override fun onPageStarted(v: WebView, url: String, icon: Bitmap?) = Unit

        override fun onPageFinished(v: WebView, url: String) {
            CookieManager.getInstance().flush()
            val host = hostOf(url)
            when {
                isAincradHost(host) -> onAincradPage(url)
                isVplinkHost(host) -> rememberAlias(url)
                isAdPage(host) -> if (v === portal) lastAdReferer = url
            }
        }

        override fun doUpdateVisitedHistory(v: WebView, url: String, isReload: Boolean) {
            val host = hostOf(url)
            if (isVplinkHost(host)) rememberAlias(url)
            if (isAdPage(host) && v === portal) lastAdReferer = url
        }

        override fun onReceivedError(v: WebView, r: WebResourceRequest, e: android.webkit.WebResourceError) {
            if (r.isForMainFrame && !isPopup) {
                Toast.makeText(this@ShortnerActivity, "Network error, tap again", Toast.LENGTH_SHORT).show()
            }
        }

        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
            val scheme = r.url.scheme?.lowercase() ?: return true
            if (scheme in setOf("http", "https", "about", "file", "data", "blob")) {
                rememberAlias(r.url.toString())
                return false
            }
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }
            return true
        }
    }

    private fun createChrome() = object : WebChromeClient() {
        override fun onCreateWindow(v: WebView, dialog: Boolean, gesture: Boolean, msg: Message): Boolean {
            val transport = msg.obj as? WebView.WebViewTransport ?: return false
            val target = popup ?: createPopupWebView()
            transport.webView = target
            msg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            if (window === popup) closePopup()
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
            pendingGeo = origin to cb
            requestPermissions(arrayOf("android.permission.ACCESS_FINE_LOCATION"), 501)
        }

        override fun onPermissionRequest(req: PermissionRequest) {
            runOnUiThread {
                val needs = req.resources.filter {
                    it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                }
                if (needs.isEmpty()) req.grant(req.resources) else {
                    pendingPermissionRequest = req
                    requestPermissions(arrayOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO), 502)
                }
            }
        }

        override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCallback?.onReceiveValue(null); fileCallback = cb
            return runCatching { startActivityForResult(params.createIntent(), 503); true }.getOrDefault(false)
        }

        override fun onShowCustomView(view: View, cb: CustomViewCallback) {
            if (customView != null) { cb.onCustomViewHidden(); return }
            customView = view; customViewCallback = cb
            addContentView(view, ViewGroup.LayoutParams(-1, -1))
        }

        override fun onHideCustomView() {
            customView?.let { (it.parent as? ViewGroup)?.removeView(it) }
            customView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
        }
    }

    private fun createDownloadListener() = DownloadListener { url, ua, disposition, mime, _ ->
        // The key-flow POST reply must be rendered, never saved as a file.
        if (!url.contains("/getkey.data")) {
            runCatching {
                val req = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mime)
                    addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url).orEmpty())
                    addRequestHeader("User-Agent", ua)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, disposition, mime))
                }
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this@ShortnerActivity, "Downloading…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /* ------------------------------ popup ------------------------------ */

    private fun createPopupWebView(): WebView {
        val overlay = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF111827.toInt())
        }
        val title = TextView(this).apply {
            text = "Aincrad step"
            setTextColor(0xFFE5E7EB.toInt())
            textSize = 14f
            setPadding(36, 26, 0, 26)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val close = TextView(this).apply {
            text = "Close  ✕"
            setTextColor(0xFF7DD3FC.toInt())
            textSize = 15f
            setPadding(30, 26, 30, 26)
            setOnClickListener { closePopup() }
        }
        bar.addView(title)
        bar.addView(close)

        val webView = WebView(this)
        configure(webView)
        webView.webViewClient = createClient(isPopup = true)
        webView.webChromeClient = createChrome()
        webView.setDownloadListener(createDownloadListener())

        column.addView(bar, LinearLayout.LayoutParams(-1, -2))
        column.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(column, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        popup = webView
        popupRoot = overlay
        return webView
    }

    private fun closePopup() {
        popup?.let { runCatching { it.stopLoading(); it.destroy() } }
        popupRoot?.let { (it.parent as? ViewGroup)?.removeView(it) }
        popup = null
        popupRoot = null
    }

    /* ------------------------------ flow ------------------------------- */

    private fun onAincradPage(url: String) {
        // WebView fallback: the button's POST result is rendered as text.
        if (url.contains("/getkey.data")) {
            readAliasFromBody()
            return
        }
        probeKey()

        // Start the flow with the same request the page's own button sends:
        // POST /getkey.data with the WebView's cookies. Aincrad ignores
        // synthetic clicks, so the app issues the real request itself.
        if (claimedAlias == null && shownKey == null && !url.contains("token=")) {
            startAliasWhenReady()
        }
    }

    /**
     * Cloudflare's challenge page also finishes loading on this host, so the
     * POST is only sent once the React gateway (not the challenge) is shown.
     */
    private fun startAliasWhenReady() {
        if (aliasRequested || aliasAttempts >= MAX_ALIAS_ATTEMPTS) return
        if ((portal.url ?: "").contains("token=")) return
        runCatching {
            portal.evaluateJavascript(BODY_TEXT_JS) { raw ->
                val text = jsString(raw)
                if (text.contains("First Step") || text.contains("Get a Free Key") ||
                    text.contains("Continue to Step")
                ) {
                    requestAlias()
                }
            }
        }
    }

    private fun requestAlias() {
        if (aliasRequested || claimedAlias != null || shownKey != null) return
        if (aliasAttempts >= MAX_ALIAS_ATTEMPTS) {
            hintManualContinue()
            return
        }
        aliasRequested = true
        aliasPageFailed = false
        aliasAttempts++
        work.launch {
            delay(1_500)
            if (claimedAlias != null || shownKey != null) return@launch
            // The button's handler sends POST /getkey (a Remix fetcher, which
            // issues the same request to /getkey.data). A WebView POST is that
            // exact navigation, using this browser's cookies and network stack
            // instead of any hidden worker or proxy.
            portal.postUrl(GETKEY_DATA_URL, ByteArray(0))
            var waited = 0L
            while (waited < ALIAS_FALLBACK_MS && claimedAlias == null &&
                shownKey == null && !aliasPageFailed
            ) {
                delay(500L)
                waited += 500L
            }
            if (claimedAlias == null && shownKey == null) {
                aliasRequested = false
                aliasPageFailed = false
                hintManualContinue()
                portal.loadUrl(GATEWAY_URL)
            }
        }
    }

    /** If Aincrad/Cloudflare blocks the automatic POST, the site's own button still works. */
    private fun hintManualContinue() {
        if (hintedManual || claimedAlias != null || shownKey != null) return
        hintedManual = true
        Toast.makeText(
            this,
            "Tap “Continue to Step” on the page to start your key.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun readAliasFromBody() {
        runCatching {
            portal.evaluateJavascript(BODY_TEXT_JS) { raw ->
                val text = jsString(raw).replace("\\/", "/")
                val redirect = REDIRECT_RE.find(text)?.groupValues?.getOrNull(1)
                    ?: ALIAS_RE.find(text)?.let { "https://vplink.in/${it.groupValues[1]}" }
                if (redirect != null) {
                    rememberAlias(redirect)
                    portal.loadUrl(redirect)
                } else {
                    // Cloudflare or a cold session answered instead; ask the
                    // waiting request task to reload the gateway now.
                    aliasPageFailed = true
                }
            }
        }
    }

    private fun rememberAlias(url: String) {
        if (url.contains("redirect.php")) return
        val alias = ALIAS_RE.find(url)?.groupValues?.getOrNull(1) ?: return
        if (alias == claimedAlias) return
        claimedAlias = alias
        claimReady = false
        gateAttempts = 0
        claimJob?.cancel()
        claimJob = work.launch {
            Toast.makeText(
                this@ShortnerActivity,
                "Step started — your key will be ready in about a minute.",
                Toast.LENGTH_LONG
            ).show()
            delay(CLAIM_DELAY_MS)
            claimReady = true
            openGate(alias)
        }
    }

    private fun openGate(alias: String) {
        if (gateAttempts >= MAX_GATE_ATTEMPTS) {
            Toast.makeText(
                this,
                "The step did not verify. Tap “Continue to Step” to try again.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        gateAttempts++
        lastGateAttemptAt = System.currentTimeMillis()
        val referer = lastAdReferer ?: GATEWAY_URL
        Toast.makeText(this@ShortnerActivity, "Verifying the step…", Toast.LENGTH_SHORT).show()
        portal.loadUrl("https://vplink.in/$alias", mapOf("Referer" to referer))
        if (gateAttempts == MAX_GATE_ATTEMPTS) {
            work.launch {
                delay(45_000)
                if (claimReady && shownKey == null) {
                    Toast.makeText(
                        this@ShortnerActivity,
                        "The step did not verify. Tap “Continue to Step” to try again.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * One lightweight loop for the whole session. It starts the alias request
     * once the gateway is ready, reads the key/gate link the site already
     * renders, and reopens the shortlink if the gate sent us back to the ad.
     */
    private fun startPolling() {
        pollJob?.cancel()
        pollJob = work.launch {
            while (isActive) {
                delay(POLL_MS)
                val url = portal.url ?: continue
                val host = hostOf(url)
                when {
                    isAincradHost(host) -> {
                        probeKey()
                        startAliasWhenReady()
                    }
                    isVplinkHost(host) ->
                        if (claimReady && !url.contains("redirect.php")) probeGate()
                    claimReady &&
                        gateAttempts < MAX_GATE_ATTEMPTS &&
                        System.currentTimeMillis() - lastGateAttemptAt > REGATE_MS -> {
                        // The shortlink dropped us on an ad page instead of the
                        // gate (or its captcha failed). Reopen the gate with
                        // the ad page as referer.
                        if (isAdPage(host)) lastAdReferer = url
                        claimedAlias?.let { openGate(it) }
                    }
                }
            }
        }
    }

    private fun probeKey() {
        if (shownKey != null) return
        runCatching {
            portal.evaluateJavascript(KEY_JS) { raw ->
                val key = jsString(raw)
                if (key.isNotEmpty() && shownKey != key) showKey(key)
            }
        }
    }

    /** The gate fills "Get Link" with the reward URL after its own submit. */
    private fun probeGate() {
        runCatching {
            portal.evaluateJavascript(GATE_LINK_JS) { raw ->
                val link = jsString(raw)
                if (link.startsWith("http")) {
                    claimReady = false
                    portal.stopLoading()
                    portal.loadUrl(link)
                }
            }
        }
    }

    private fun showKey(key: String) {
        if (!KEY_RE.matches(key)) return
        shownKey = key
        claimJob?.cancel()
        claimReady = false

        AlertDialog.Builder(this)
            .setTitle("AlexTool — your Aincrad key")
            .setMessage(key)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Aincrad key", key))
                Toast.makeText(this, "Key copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /* ----------------------------- helpers ----------------------------- */

    private fun hostOf(url: String?): String? =
        runCatching { Uri.parse(url ?: "").host }.getOrNull()?.lowercase()

    private fun isAincradHost(host: String?): Boolean {
        val h = host ?: return false
        return h == "aincradmod.com" || h.endsWith(".aincradmod.com") ||
            h == "aincradmods.com" || h.endsWith(".aincradmods.com")
    }

    private fun isVplinkHost(host: String?): Boolean {
        val h = host ?: return false
        return h == "vplink.in" || h.endsWith(".vplink.in")
    }

    /** Any page that is neither the gateway nor the shortlink is the ad step. */
    private fun isAdPage(host: String?): Boolean {
        val h = host ?: return false
        return !isAincradHost(h) && !isVplinkHost(h)
    }

    private fun jsString(raw: String?): String {
        if (raw.isNullOrEmpty() || raw == "null") return ""
        return try {
            val value = JSONTokener(raw).nextValue()
            if (value is String) value.trim() else ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun closePortal() {
        work.cancel()
        portal.stopLoading()
        finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 503) {
            fileCallback?.onReceiveValue(
                if (resultCode == RESULT_OK) WebChromeClient.FileChooserParams.parseResult(resultCode, data) else null
            )
            fileCallback = null
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == 501) pendingGeo?.let { it.second.invoke(it.first, results.isNotEmpty() && results[0] == 0, false) }
        if (code == 502) {
            pendingPermissionRequest?.grant(pendingPermissionRequest?.resources)
            pendingPermissionRequest = null
        }
    }

    override fun onBackPressed() {
        when {
            customView != null -> (portal.webChromeClient as? WebChromeClient)?.onHideCustomView()
            popup != null -> closePopup()
            portal.canGoBack() -> portal.goBack()
            else -> closePortal()
        }
    }

    override fun onDestroy() {
        work.cancel()
        closePopup()
        portal.destroy()
        super.onDestroy()
    }

    private companion object {
        const val AINCRAD_ORIGIN = "https://aincradmod.com"
        const val GATEWAY_URL = "$AINCRAD_ORIGIN/getkey"
        const val GETKEY_DATA_URL = "$AINCRAD_ORIGIN/getkey.data"

        /** Aincrad only accepts the reward after the ad step has been shown. */
        const val CLAIM_DELAY_MS = 80_000L
        const val POLL_MS = 1_200L
        const val REGATE_MS = 10_000L

        /** How long the WebView fallback may take to show the POST result. */
        const val ALIAS_FALLBACK_MS = 12_000L
        const val MAX_GATE_ATTEMPTS = 3
        const val MAX_ALIAS_ATTEMPTS = 2

        val ALIAS_RE = Regex("""vplink\.in/([A-Za-z0-9_-]{3,40})""")
        val REDIRECT_RE = Regex("\"redirectUrl\"\\s*[:,]\\s*\"([^\"]+)\"")
        val KEY_RE = Regex("""[A-Za-z0-9][A-Za-z0-9._:-]{5,80}""")

        const val BODY_TEXT_JS = """
            (function () {
              return document.body ? (document.body.innerText || document.body.textContent || '') : '';
            })()
        """

        const val KEY_JS = """
            (function () {
              var c = document.querySelector('code.font-mono');
              return c ? (c.textContent || '').trim() : '';
            })()
        """

        const val GATE_LINK_JS = """
            (function () {
              var a = document.querySelector('a.get-link');
              var h = a ? (a.getAttribute('href') || '') : '';
              if (/^https?:/i.test(h)) return h;
              var s = document.querySelector('.skip-ad a');
              h = s ? (s.getAttribute('href') || '') : '';
              return /^https?:/i.test(h) ? h : '';
            })()
        """
    }
}
