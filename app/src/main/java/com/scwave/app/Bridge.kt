package com.scwave.app

import android.content.Context
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

interface BridgeHost {
    fun onStartLogin()
    fun onViz(on: Boolean)
    fun insets(): String
    fun onLightBars(light: Boolean)
}

class Bridge(
    private val ctx: Context,
    private val web: WebView,
    private val host: BridgeHost
) {
    private val pool = Executors.newCachedThreadPool()

    @JavascriptInterface
    fun request(id: String, method: String, path: String, paramsJson: String, bodyJson: String) {
        pool.execute {
            var conn: HttpURLConnection? = null
            try {
                val params = JSONObject(paramsJson)
                val base = if (path.startsWith("http")) path else "https://api-v2.soundcloud.com$path"

                val q = StringBuilder()
                val cid = params.optString("client_id", "")
                if (cid.isNotEmpty()) {
                    q.append("client_id=").append(URLEncoder.encode(cid, "UTF-8"))
                }
                val keys = params.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k != "client_id" && k != "Authorization") {
                        if (q.isNotEmpty()) q.append("&")
                        q.append(URLEncoder.encode(k, "UTF-8"))
                            .append("=").append(URLEncoder.encode(params.getString(k), "UTF-8"))
                    }
                }
                val url = if (q.isEmpty()) base else base + (if (base.contains("?")) "&" else "?") + q

                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 25_000
                    readTimeout = 25_000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    setRequestProperty("Accept", "application/json")
                    val auth = params.optString("Authorization", "")
                    if (auth.isNotEmpty()) setRequestProperty("Authorization", auth)
                }

                if (method == "POST" || method == "PUT") {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    val bytes = if (bodyJson != "null" && bodyJson.isNotEmpty())
                        bodyJson.toByteArray(Charsets.UTF_8)
                    else ByteArray(0)
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText) ?: ""
                deliver(id, code, text)
            } catch (e: Exception) {
                deliver(id, 0, JSONObject().put("error", e.message ?: "network").toString())
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun deliver(id: String, code: Int, body: String) {
        val payload = JSONObject()
            .put("status", code)
            .put("body", body)
            .toString()
        web.post {
            web.evaluateJavascript(
                "window.__bridgeResult && window.__bridgeResult(${JSONObject.quote(id)}, $payload)",
                null
            )
        }
    }

    @JavascriptInterface
    fun fetchClientId(id: String) {
        pool.execute {
            try {
                val page = httpGet("https://soundcloud.com/")
                val assetRe = Regex("""src="(https://a-v2\.sndcdn\.com/assets/[^"]+\.js)"""")
                val assets = assetRe.findAll(page).map { it.groupValues[1] }.toList()
                var cid = ""
                for (a in assets.reversed()) {
                    try {
                        val js = httpGet(a)
                        val m = Regex("""client_id\s*[:=]\s*"([A-Za-z0-9]{32})"""").find(js)
                        if (m != null) {
                            cid = m.groupValues[1]
                            break
                        }
                    } catch (_: Exception) {}
                }
                val body = JSONObject().put("client_id", cid).toString()
                deliver(id, 200, body)
            } catch (e: Exception) {
                deliver(id, 500, JSONObject().put("error", e.message ?: "net").toString())
            }
        }
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        try {
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use(BufferedReader::readText)
        } finally {
            conn.disconnect()
        }
    }

    @JavascriptInterface
    fun getToken(id: String) {
        val cookies = CookieManager.getInstance().getCookie("https://soundcloud.com/") ?: ""
        val tok = Regex("""oauth_token=([^;]+)""").find(cookies)?.groupValues?.get(1) ?: ""
        deliver(id, 200, JSONObject().put("token", tok).toString())
    }

    @JavascriptInterface
    fun startLogin() {
        host.onStartLogin()
    }

    @JavascriptInterface
    fun clearCookies() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }

    @JavascriptInterface
    fun updateMedia(
        title: String,
        artist: String,
        artUrl: String,
        durationMs: Double,
        liked: Boolean,
        playing: Boolean
    ) {
        MediaService.updateState(ctx, title, artist, artUrl, durationMs, liked, playing)
    }

    @JavascriptInterface
    fun setViz(on: Boolean) {
        host.onViz(on)
    }

    @JavascriptInterface
    fun getInsets(): String = host.insets()

    @JavascriptInterface
    fun setLightBars(light: Boolean) {
        host.onLightBars(light)
    }
}
