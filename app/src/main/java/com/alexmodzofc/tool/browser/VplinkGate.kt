package com.alexmodzofc.tool.browser

import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Resolves a vplink shortlink to the Aincrad "claim" URL it was created for.
 *
 * Why this is needed: Aincrad answers the gateway's `/links/go` with
 * `{"status":"success","url":"#"}` and keeps the getkey loader on `pending`.
 * The reward is only released through the destination that vplink stored for
 * the link, `https://aincradmod.com/getkey?token=<32 hex>`. vplink exposes it
 * in the gate HTML (`eduuniversty=` / `firstp.url`) but only on the origin
 * virtual host, which Cloudflare hides from the mobile browser.
 *
 * So we ask the origin directly, exactly like the reference bypass does: the
 * request goes to the origin IP with `Host: vplink.in`. TLS is trust-all
 * because we are deliberately skipping Cloudflare's edge certificate.
 */
internal object VplinkGate {
    private const val ORIGIN = "82.25.97.148"
    private const val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
    private const val REFERER = "https://pipefitter.in/studyinsurances/"

    private val client: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    /** Returns `https://aincradmod.com/getkey?token=...` or null. */
    fun resolveDestination(alias: String): String? {
        val clean = alias.trim().trim('/')
        if (clean.isEmpty()) return null
        val entry = "https://$ORIGIN/$clean"

        // vplink first serves a "Please Wait / Opening Link" page whose JS
        // target (the ad article) becomes the Referer that unlocks the real
        // gate. Mirror the reference bypass's hops exactly.
        val first = fetch(entry, REFERER) ?: return null
        destinationFromHtml(first)?.let { return it }

        val mirror = jsTarget(first) ?: return null
        val second = fetch(entry, mirror) ?: return null
        destinationFromHtml(second)?.let { return it }

        val target = try {
            fetch(mirror, entry)?.let { jsTarget(it) }
        } catch (_: Throwable) {
            null
        } ?: mirror
        return destinationFromHtml(fetch(entry, target) ?: return null)
    }

    private fun fetch(url: String, referer: String?): String? = try {
        val builder = Request.Builder()
            .url(url)
            .header("Host", "vplink.in")
            .header("User-Agent", UA)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (referer != null) builder.header("Referer", referer)
        client.newCall(builder.build()).execute().use { response ->
            if (response.isSuccessful) response.body?.string() else null
        }
    } catch (_: Throwable) {
        null
    }

    private fun jsTarget(page: String): String? {
        val raw = Regex("""window\.location\.href\s*=\s*["']([^"']+)""").find(page)
            ?.groupValues?.get(1) ?: return null
        val url = raw.replace("\\/", "/").replace("&amp;", "&").trim()
        return if (url.startsWith("http://") || url.startsWith("https://")) url else null
    }

    /** Pure parser, kept separate so it can be reasoned about/tested. */
    fun destinationFromHtml(page: String): String? {
        if (page.isEmpty()) return null

        // 1) Newer/older gates embed the decoded link target in this query value.
        Regex("""eduuniversty=([A-Za-z0-9_\-%+/=]+)""").find(page)
            ?.groupValues?.get(1)
            ?.let { decodeUrl(it)?.let { url -> return url } }

        // 2) `firstp = { url: "https://...?<param>=<base64>" }`.
        Regex("""firstp\s*=\s*\{[\s\S]{0,600}?url\s*:\s*["']([^"']+)""").find(page)
            ?.groupValues?.get(1)
            ?.let { raw ->
                val target = raw.replace("\\/", "/").replace("&amp;", "&").trim()
                Regex("""[?&][^=]+=([A-Za-z0-9_\-%+/=]{20,})""").find(target)
                    ?.groupValues?.get(1)
                    ?.let { decodeUrl(it)?.let { url -> return url } }
                if (target.startsWith("http://") || target.startsWith("https://")) return target
            }

        // 3) Any long base64 blob that decodes to a URL.
        for (match in Regex("""[A-Za-z0-9+/]{40,}={0,2}""").findAll(page)) {
            decodeUrl(match.value)?.let { return it }
        }
        return null
    }

    private fun decodeUrl(value: String): String? {
        var v = value.trim()
            .replace("%3D", "=").replace("%3d", "=")
            .replace("%2B", "+").replace("%2b", "+")
            .replace("%2F", "/").replace("%2f", "/")
            .replace("-", "+").replace("_", "/")
            .replace("\\/", "/")
            .filterNot { it.isWhitespace() }
        if (v.isEmpty()) return null
        return try {
            v += "=".repeat((4 - v.length % 4) % 4)
            val text = String(Base64.decode(v, Base64.DEFAULT), Charsets.UTF_8).trim()
            if (text.startsWith("http://") || text.startsWith("https://")) text else null
        } catch (_: Throwable) {
            null
        }
    }
}
