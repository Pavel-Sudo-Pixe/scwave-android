package com.scwave.app

import android.content.Context
import android.util.Log
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

object WebUpdater {

    // Адрес index.html в репозитории. Поправь, если файл лежит в другом месте или ветка другая.
    const val URL =
        "https://raw.githubusercontent.com/Pavel-Sudo-Pixe/scwave-android/fix-bridge-button/app/src/main/assets/index.html"

    private const val TAG = "WebUpdater"
    private const val PREFS = "webupdater"

    fun cacheFile(ctx: Context): File = File(File(ctx.filesDir, "www"), "index.html")

    /** После установки нового APK сбрасываем скачанную версию, чтобы вшитая не оказалась старее */
    fun resetIfAppUpdated(ctx: Context) {
        val code = try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Exception) { 0L }
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = sp.getLong("app_version", -1L)
        val stamp = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        } catch (_: Exception) { 0L }
        val lastStamp = sp.getLong("app_stamp", -1L)
        if (last != code || lastStamp != stamp) {
            cacheFile(ctx).delete()
            sp.edit().remove("etag").putLong("app_version", code).putLong("app_stamp", stamp).apply()
        }
    }

    /** Проверка обновления. Вызывать не из главного потока. Вернёт true, если скачана новая версия */
    fun check(ctx: Context): Boolean {
        var conn: HttpURLConnection? = null
        try {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val etag = sp.getString("etag", null)
            conn = (URL(URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 12_000
                setRequestProperty("User-Agent", "SCWave")
                setRequestProperty("Cache-Control", "no-cache")
                if (etag != null && cacheFile(ctx).exists()) setRequestProperty("If-None-Match", etag)
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) return false
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "http $code")
                return false
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }

            // Простая проверка, что пришёл настоящий файл, а не страница ошибки
            if (text.length < 5_000 || !text.contains("</html>") || !text.contains("SCBridge")) {
                Log.w(TAG, "downloaded file looks wrong, ignored")
                return false
            }

            val target = cacheFile(ctx)
            target.parentFile?.mkdirs()
            if (target.exists() && target.readText(Charsets.UTF_8) == text) {
                sp.edit().putString("etag", conn.getHeaderField("ETag")).apply()
                return false
            }
            val tmp = File(target.parentFile, "index.html.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) return false
            }
            sp.edit().putString("etag", conn.getHeaderField("ETag")).apply()
            return true
        } catch (e: Exception) {
            Log.w(TAG, "update check failed", e)
            return false
        } finally {
            conn?.disconnect()
        }
    }

    /** Отдаёт скачанный index.html, если он есть, иначе вшитый из assets */
    class OtaHandler(private val ctx: Context) : WebViewAssetLoader.PathHandler {
        private val assets = WebViewAssetLoader.AssetsPathHandler(ctx)

        override fun handle(path: String): WebResourceResponse? {
            if (path == "index.html") {
                val f = cacheFile(ctx)
                if (f.exists() && f.length() > 0) {
                    try {
                        return WebResourceResponse("text/html", "utf-8", FileInputStream(f))
                    } catch (e: Exception) {
                        Log.w(TAG, "cache read failed", e)
                    }
                }
            }
            return assets.handle(path)
        }
    }
}