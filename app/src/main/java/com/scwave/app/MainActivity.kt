package com.scwave.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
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
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), BridgeHost {

    private lateinit var web: WebView
    private lateinit var bridge: Bridge
    private lateinit var audioViz: AudioViz
    private var loginMode = false
    private var lastUpdateCheck = 0L

    @Volatile private var insetPx = intArrayOf(0, 0, 0, 0)

    private val appUrl = "https://appassets.androidplatform.net/assets/index.html"

    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebUpdater.OtaHandler(this))
            .build()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebUpdater.resetIfAppUpdated(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
        }

        requestNeededPermissions()

        web = WebView(this)
        web.setBackgroundColor(0xFF0B0620.toInt())
        setContentView(web)

        WindowCompat.getInsetsController(window, web).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        audioViz = AudioViz(web)

        ViewCompat.setOnApplyWindowInsetsListener(web) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            insetPx = intArrayOf(bars.top, maxOf(bars.bottom, ime.bottom), bars.left, bars.right)
            pushInsets()
            insets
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
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }

        bridge = Bridge(this, web, this)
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
                if (!request.isForMainFrame) return false
                if (loginMode) return false

                val url = request.url.toString()
                if (url.startsWith("https://appassets.androidplatform.net")) return false

                openInExternalApp(url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                pushInsets()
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
        checkForUpdate()
    }

    /** Фоновая проверка новой версии интерфейса. Не чаще раза в 30 секунд */
    private fun checkForUpdate() {
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheck < 30_000) return
        lastUpdateCheck = now
        thread(name = "web-update", isDaemon = true) {
            if (!WebUpdater.check(applicationContext)) return@thread
            runOnUiThread {
                if (isFinishing || isDestroyed || loginMode) return@runOnUiThread
                // Перезагружаем сразу только если музыка не играет, чтобы не прерывать звук
                web.evaluateJavascript("(typeof PLAYING!=='undefined')?String(PLAYING):'false'") { res ->
                    val playing = res?.contains("true") == true
                    if (!playing) {
                        web.loadUrl(appUrl)
                    } else {
                        web.evaluateJavascript(
                            "typeof toast==='function'&&toast('Доступно обновление интерфейса, оно применится при следующем запуске')",
                            null
                        )
                    }
                }
            }
        }
    }

    private fun requestNeededPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.RECORD_AUDIO
        }
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), 101)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val idx = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        if (idx >= 0 && grantResults.getOrNull(idx) == PackageManager.PERMISSION_GRANTED) {
            audioViz.retry()
        }
    }

    override fun onStartLogin() {
        startLogin()
    }

    override fun onViz(on: Boolean) {
        audioViz.setWanted(on)
    }

    override fun insets(): String {
        val d = resources.displayMetrics.density
        val i = insetPx
        return "${i[0] / d},${i[1] / d},${i[2] / d},${i[3] / d}"
    }

    override fun onLightBars(light: Boolean) {
        runOnUiThread {
            WindowCompat.getInsetsController(window, web).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
    }

    private fun pushInsets() {
        if (!::web.isInitialized) return
        val js = "window.__insets&&window.__insets('${insets()}')"
        web.post { web.evaluateJavascript(js, null) }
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

    override fun onResume() {
        super.onResume()
        audioViz.setForeground(true)
        pushInsets()
        checkForUpdate()
    }

    override fun onPause() {
        audioViz.setForeground(false)
        super.onPause()
    }

    override fun onDestroy() {
        MediaBus.onCommand = null
        audioViz.release()
        CookieManager.getInstance().flush()
        web.destroy()
        super.onDestroy()
    }
}
