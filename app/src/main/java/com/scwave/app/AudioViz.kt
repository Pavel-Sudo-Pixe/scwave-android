package com.scwave.app

import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.pow

class AudioViz(private val web: WebView) {

    private val bands = 64
    private val minHz = 40f
    private val maxHz = 14000f

    private val ui = Handler(Looper.getMainLooper())
    private val pending = AtomicBoolean(false)
    private val values = IntArray(bands)

    private var visualizer: Visualizer? = null
    private var wanted = false
    private var foreground = true
    private var failed = false

    private val listener = object : Visualizer.OnDataCaptureListener {
        override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}

        override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
            if (fft != null) push(fft, samplingRate)
        }
    }

    @Synchronized
    fun setWanted(on: Boolean) {
        wanted = on
        sync()
    }

    @Synchronized
    fun setForeground(on: Boolean) {
        foreground = on
        sync()
    }

    @Synchronized
    fun retry() {
        failed = false
        sync()
    }

    @Synchronized
    fun release() {
        wanted = false
        disable()
        try {
            visualizer?.release()
        } catch (_: Throwable) {}
        visualizer = null
    }

    private fun sync() {
        if (wanted && foreground) enable() else disable()
    }

    private fun enable() {
        if (failed) return
        val existing = visualizer
        if (existing != null) {
            try {
                existing.setEnabled(true)
            } catch (e: Throwable) {
                Log.w(TAG, "enable failed", e)
            }
            return
        }
        var created: Visualizer? = null
        try {
            val v = Visualizer(0)
            created = v
            v.setEnabled(false)
            val size = minOf(Visualizer.getCaptureSizeRange()[1], 1024)
            v.setCaptureSize(size)
            v.setDataCaptureListener(listener, Visualizer.getMaxCaptureRate(), false, true)
            v.setEnabled(true)
            visualizer = v
        } catch (e: Throwable) {
            Log.w(TAG, "visualizer unavailable", e)
            try {
                created?.release()
            } catch (_: Throwable) {}
            visualizer = null
            failed = true
        }
    }

    private fun disable() {
        try {
            visualizer?.setEnabled(false)
        } catch (_: Throwable) {}
    }

    private fun push(fft: ByteArray, samplingRate: Int) {
        if (pending.get()) return
        val n = fft.size
        if (n < 8) return
        val binHz = (samplingRate / 1000f) / n
        if (binHz <= 0f) return
        val maxBin = n / 2 - 1
        val ratio = (maxHz / minHz).toDouble()

        for (i in 0 until bands) {
            val f0 = minHz * ratio.pow(i.toDouble() / bands).toFloat()
            val f1 = minHz * ratio.pow((i + 1).toDouble() / bands).toFloat()
            val k0 = (f0 / binHz).toInt().coerceIn(1, maxBin)
            val k1 = (f1 / binHz).toInt().coerceIn(k0, maxBin)
            var peak = 0f
            for (k in k0..k1) {
                val re = fft[2 * k].toInt().toFloat()
                val im = fft[2 * k + 1].toInt().toFloat()
                val mag = hypot(re, im)
                if (mag > peak) peak = mag
            }
            values[i] = (peak * 2f).toInt().coerceIn(0, 255)
        }

        val sb = StringBuilder(bands * 4 + 40)
        sb.append("window.__fft&&window.__fft([")
        for (i in 0 until bands) {
            if (i > 0) sb.append(',')
            sb.append(values[i])
        }
        sb.append("])")
        val js = sb.toString()

        pending.set(true)
        ui.post {
            try {
                web.evaluateJavascript(js, null)
            } finally {
                pending.set(false)
            }
        }
    }

    private companion object {
        const val TAG = "AudioViz"
    }
}