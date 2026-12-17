package com.scwave.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var bridge: Bridge
    private var loginMode = false

    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101
            )
        }

        web = WebView(this)
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            defaultTextEncodingName = "utf-8"
            userAgentString = userAgentString + " SCWaveAndroid/1.0"
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }

        bridge = Bridge(this, web) { startLogin() }
        web.addJavascriptInterface(bridge, "SCBridge")

        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val resp = assetLoader.shouldInterceptRequest(request.url)
                if (resp != null && request.url.path?.endsWith(".html") == true) {
                    resp.mimeType = "text/html"
                    resp.encoding = "utf-8"
                }
                return resp
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (loginMode) return false
                if (url.startsWith("https://appassets.androidplatform.net")) return false
                if (url.contains("soundcloud.com")) return false
                if (url.contains("sndcdn.com")) return false
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {}

        MediaBus.onCommand = { cmd ->
            web.post {
                web.evaluateJavascript(
                    "window.__mediaCommand && window.__mediaCommand('$cmd')", null
                )
            }
        }

        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    fun startLogin() {
        loginMode = true
        web.post {
            web.loadUrl("https://soundcloud.com/signin")
            web.postDelayed({ pollLogin() }, 2500)
        }
    }

    private fun pollLogin() {
        if (!loginMode) return
        val cookies = CookieManager.getInstance().getCookie("https://soundcloud.com/") ?: ""
        val m = Regex("""oauth_token=([^;]+)""").find(cookies)
        if (m != null) {
            loginMode = false
            CookieManager.getInstance().flush()
            web.post {
                web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
            }
            return
        }
        web.postDelayed({ pollLogin() }, 1200)
    }

    override fun onBackPressed() {
        if (loginMode) {
            loginMode = false
            web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
            return
        }
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        MediaBus.onCommand = null
        CookieManager.getInstance().flush()
        web.destroy()
        super.onDestroy()
    }
}
