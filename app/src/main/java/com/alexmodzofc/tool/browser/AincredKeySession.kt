package com.alexmodzofc.tool.browser

import android.webkit.WebView

/**
 * Aincrad getkey gateway session.
 *
 * The gateway moved from aincradmods.com to aincradmod.com and is now served
 * behind Cloudflare. The WebView has to perform the full navigation itself
 * (including the challenge), so we only start the page here — proxying the
 * requests from native code breaks Cloudflare's challenge and the session.
 */
internal object AincredKeySession {
    private const val GATEWAY_URL = "https://aincradmod.com/getkey"

    fun startExtensionOnly(webView: WebView) {
        // Navigate exactly like a real browser (no spoofed Referer): the page
        // runs its own Cloudflare challenge and shortlink flow in the WebView.
        webView.loadUrl(GATEWAY_URL)
    }

    fun cancel() {
        // The WebView owns the session now; nothing to cancel.
    }
}
