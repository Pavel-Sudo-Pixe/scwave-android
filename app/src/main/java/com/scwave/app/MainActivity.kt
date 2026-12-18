package com.scwave.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat

class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var bridge: Bridge
    private var loginMode = false

    private val appUrl = "https://appassets.androidplatform.net/assets/index.html"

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
        web.setBackgroundColor(0xFF0B0620.toInt())
        setContentView(web)

        // Отступы под статус-бар, навигацию, вырез и клавиатуру задаём здесь.
        // Инсеты потребляем, чтобы CSS env(safe-area-inset-*) не добавил отступ второй раз.
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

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
            // Без этих двух флагов window.open() не вызывает onCreateWindow
            // и страница плеера подменяется сайтом SoundCloud
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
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
                // Подфреймы (iframe виджета SoundCloud) не трогаем никогда
                if (!request.isForMainFrame) return false
                if (loginMode) return false

                val url = request.url.toString()
                if (url.startsWith("https://appassets.androidplatform.net")) return false

                // Главный фрейм никогда не уходит с плеера на внешние сайты:
                // открываем их в браузере/приложении SoundCloud
                openInExternalApp(url)
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (resultMsg == null) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(view.context)
                var handled = false

                fun handle(url: String?) {
                    if (handled) return
                    handled = true
                    if (!url.isNullOrEmpty()) openInExternalApp(url)
                    popup.post { popup.destroy() }
                }

                popup.webViewClient = object : WebViewClientCompat() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        handle(request.url.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String?, favicon: Bitmap?) {
                        // about:blank пропускаем: настоящий URL придёт следующим запросом
                        if (url != null && url.startsWith("http")) handle(url)
                    }
                }
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }

        MediaBus.onCommand = { cmd ->
            web.post {
                web.evaluateJavascript(
                    "window.__mediaCommand && window.__mediaCommand('$cmd')", null
                )
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    loginMode -> {
                        loginMode = false
                        web.loadUrl(appUrl)
                    }
                    web.canGoBack() -> web.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        web.loadUrl(appUrl)
    }

    fun startLogin() {
        loginMode = true
        web.post {
            web.loadUrl("https://soundcloud.com/signin")
            web.postDelayed({ pollLogin() }, 2500)
        }
    }

    private fun openInExternalApp(url: String) {
        if (url.isEmpty() || url == "#" || !url.startsWith("http")) return
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("MainActivity", "openInExternalApp failed: $url", e)
        }
    }

    private fun pollLogin() {
        if (!loginMode) return
        val cookies = CookieManager.getInstance().getCookie("https://soundcloud.com/") ?: ""
        val m = Regex("""oauth_token=([^;]+)""").find(cookies)
        if (m != null) {
            loginMode = false
            CookieManager.getInstance().flush()
            web.post { web.loadUrl(appUrl) }
            return
        }
        web.postDelayed({ pollLogin() }, 1200)
    }

    override fun onDestroy() {
        MediaBus.onCommand = null
        CookieManager.getInstance().flush()
        web.destroy()
        super.onDestroy()
    }
}
