package com.alexmodzofc.tool.browser

import android.app.Activity
import android.app.DownloadManager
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

/**
 * Standalone port of the reference Shortner_1.0 activity.
 *
 * The Aincrad getkey page is a real, multi-tab flow: after "Continue" the
 * shortlink opens an ad in a new window, and the verification gate only
 * appears when the browser returns to the shortlink tab. A single WebView
 * cannot model that, so window.open() gets its own popup WebView instead of
 * replacing the main page.
 */
class ShortnerActivity : Activity() {
    private lateinit var portal: WebView
    private lateinit var root: FrameLayout
    private var injectedExtensionUrl: String? = null
    private var popup: WebView? = null
    private var popupRoot: FrameLayout? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        root = FrameLayout(this)
        portal = createWebView(isPopup = false)
        // The Shortner home UI is intentionally not shown. This screen is
        // the single direct extension/key flow.
        root.addView(portal, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        showPortal()
        startKeySession()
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

    private fun injectKeyScript(webView: WebView, url: String, dedupe: Boolean) {
        val host = runCatching { Uri.parse(url).host }.getOrNull()
        if (!isAincradHost(host)) return
        if (dedupe && injectedExtensionUrl == url) return
        if (dedupe) injectedExtensionUrl = url
        runCatching {
            val script = assets.open("shortner/0.js").bufferedReader().use { it.readText() }
            // 0.js must run in the top-level page context so it can use the
            // gateway's window, cookies, and session state.
            webView.evaluateJavascript(script) {
                webView.evaluateJavascript(brandExtensionUiScript(), null)
            }
        }
    }

    private fun createClient(isPopup: Boolean) = object : WebViewClient() {
        override fun onPageStarted(v: WebView, url: String, icon: Bitmap?) {
            if (!isPopup) injectedExtensionUrl = null
        }

        override fun onPageFinished(v: WebView, url: String) {
            CookieManager.getInstance().flush()
            injectKeyScript(v, url, dedupe = !isPopup)
        }

        override fun onReceivedError(v: WebView, r: WebResourceRequest, e: android.webkit.WebResourceError) {
            if (r.isForMainFrame && !isPopup) {
                Toast.makeText(this@ShortnerActivity, "Network error, tap again", Toast.LENGTH_SHORT).show()
            }
        }

        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
            val scheme = r.url.scheme?.lowercase() ?: return true
            if (scheme in setOf("http", "https", "about", "file", "data", "blob")) return false
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }
            return true
        }
    }

    private fun createChrome() = object : WebChromeClient() {
        override fun onProgressChanged(v: WebView, p: Int) { }

        override fun onCreateWindow(v: WebView, dialog: Boolean, gesture: Boolean, msg: Message): Boolean {
            val transport = msg.obj as? WebView.WebViewTransport ?: return false
            // Reuse an existing popup so ad chains cannot pile up WebViews.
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
                    requestPermissions(arrayOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO"), 502)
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

    private fun showPortal() { portal.visibility = View.VISIBLE }

    private fun isAincradHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "aincradmod.com" || h.endsWith(".aincradmod.com") ||
            h == "aincradmods.com" || h.endsWith(".aincradmods.com") ||
            h == "zxi-file-loader.ah4734536.workers.dev"
    }

    private fun brandExtensionUiScript(): String = """
        (function(){
          if(window.__alexBrandObserver)return;
          window.__alexBrandObserver=true;
          function brand(){
            var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT),n;
            while(n=w.nextNode()){
              if(n.nodeValue.indexOf('XTEAM')>=0)n.nodeValue=n.nodeValue.replace(/XTEAM/g,'THE ALEX MODZ');
              if(n.nodeValue.indexOf('@mehedy4644')>=0)n.nodeValue=n.nodeValue.replace(/@mehedy4644/g,'@alexmodzofc');
            }
            document.querySelectorAll('a').forEach(function(a){
              if((a.innerText||'').toLowerCase().indexOf('telegram')>=0||String(a.href).indexOf('t.me')>=0){a.href='https://t.me/alexmodzofc';}
            });
          }
          brand();
          new MutationObserver(brand).observe(document.documentElement,{childList:true,subtree:true,characterData:true});
          setInterval(brand,700);
        })();
    """.trimIndent()

    private fun closePortal() {
        AincredKeySession.cancel()
        injectedExtensionUrl = null
        portal.stopLoading()
        finish()
    }

    private fun startKeySession() {
        showPortal()
        AincredKeySession.startExtensionOnly(portal)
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
            portal.visibility == View.VISIBLE -> if (portal.canGoBack()) portal.goBack() else closePortal()
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        AincredKeySession.cancel()
        closePopup()
        portal.destroy()
        super.onDestroy()
    }
}
