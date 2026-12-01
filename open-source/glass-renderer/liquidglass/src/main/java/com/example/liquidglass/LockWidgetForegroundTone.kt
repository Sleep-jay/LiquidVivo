package com.example.liquidglass

import android.graphics.Color
import android.graphics.Matrix
import android.os.SystemClock
import android.view.View
import java.util.WeakHashMap

/** Local lock-wallpaper pixels only; never sample the widget's own text or another window. */
object LockWidgetForegroundTone {
    private class Sample {
        val decision = AdaptiveForegroundDecision()
        var at = -1000L
        var tone: Int? = null
    }
    private val samples = WeakHashMap<View, Sample>()
    var last = "not-sampled"
        private set
    fun tone(host: View): Int? {
        val state = samples[host] ?: Sample().also {
            if (samples.size >= 16) samples.clear()
            samples[host] = it
        }
        val now = SystemClock.uptimeMillis()
        if (now - state.at < 120L) return state.tone
        state.at = now
        state.tone = null
        return runCatching {
            val bitmap = LockGlyphBackdropSource.peek(host) ?: run { last = "no-lock-wallpaper"; return null }
            val mapping = Matrix()
            if (!LockscreenWallpaperMapping.map(host, bitmap, mapping)) {
                val metrics = host.resources.displayMetrics
                val scale = maxOf(metrics.widthPixels.toFloat() / bitmap.width, metrics.heightPixels.toFloat() / bitmap.height)
                mapping.setScale(scale, scale)
                mapping.postTranslate((metrics.widthPixels - bitmap.width * scale) / 2f,
                    (metrics.heightPixels - bitmap.height * scale) / 2f)
            }
            val inverse = Matrix()
            if (!mapping.invert(inverse)) { last = "invalid-wallpaper-mapping"; return null }
            val global = Matrix(); host.transformMatrixToGlobal(global)
            val points = FloatArray(72)
            for (y in 0 until 6) for (x in 0 until 6) {
                val i = (y * 6 + x) * 2
                points[i] = host.width * (x + .5f) / 6f
                points[i + 1] = host.height * (y + .5f) / 6f
            }
            global.mapPoints(points); inverse.mapPoints(points)
            fun linear(value: Int): Double {
                val v = value / 255.0
                return if (v <= .04045) v / 12.92 else Math.pow((v + .055) / 1.055, 2.4)
            }
            val luminance = DoubleArray(36) { i ->
                val pixel = bitmap.getPixel(points[i * 2].toInt().coerceIn(0, bitmap.width - 1),
                    points[i * 2 + 1].toInt().coerceIn(0, bitmap.height - 1))
                .2126 * linear(Color.red(pixel)) + .7152 * linear(Color.green(pixel)) + .0722 * linear(Color.blue(pixel))
            }
            state.decision.observeTone(luminance, now).also { state.tone = it; last = "sampled-local-lock-wallpaper" }
        }.getOrElse { last = "sample-failed:${it.javaClass.simpleName}"; null }
    }
}
