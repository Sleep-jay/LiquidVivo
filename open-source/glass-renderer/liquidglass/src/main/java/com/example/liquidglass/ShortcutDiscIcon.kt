package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.widget.ImageView
import java.util.WeakHashMap

/** Measure a private copy, never change the system icon's bounds, alpha, tint or state. */
object ShortcutDiscIcon {
    private data class Footprint(val key: String, val bounds: RectF, val mode: String)
    private val cache = WeakHashMap<Drawable, Footprint>()
    var last: String = "not-measured"
        private set

    fun offset(host: ImageView): FloatArray {
        val icon = host.drawable ?: return floatArrayOf(0f, 0f)
        val bounds = icon.bounds
        if (bounds.isEmpty) return floatArrayOf(0f, 0f)
        val key = "$bounds:${icon.state.contentHashCode()}:${icon.level}"
        val footprint = cache[icon]?.takeIf { it.key == key } ?: run {
            var visual = RectF(bounds)
            var mode = "drawable-bounds"
            try {
                icon.constantState?.newDrawable(host.resources)?.mutate()?.let { copy ->
                    val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                    try {
                        copy.state = icon.state; copy.level = icon.level; copy.alpha = 255
                        copy.setBounds(0, 0, 96, 96)
                        copy.draw(Canvas(bitmap))
                        val pixels = IntArray(96 * 96)
                        bitmap.getPixels(pixels, 0, 96, 0, 0, 96, 96)
                        var left = 96; var top = 96; var right = -1; var bottom = -1
                        for (y in 0 until 96) for (x in 0 until 96) {
                            if ((pixels[y * 96 + x] ushr 24) >= 32) {
                                left = minOf(left, x); top = minOf(top, y)
                                right = maxOf(right, x); bottom = maxOf(bottom, y)
                            }
                        }
                        if (right >= left && bottom >= top) {
                            visual = RectF(bounds.left + left * bounds.width() / 96f,
                                bounds.top + top * bounds.height() / 96f,
                                bounds.left + (right + 1) * bounds.width() / 96f,
                                bounds.top + (bottom + 1) * bounds.height() / 96f)
                            mode = "alpha-bounds"
                        }
                    } finally { bitmap.recycle() }
                }
            } catch (_: Exception) { mode = "drawable-bounds-fallback" }
            if (cache.size >= 8) cache.clear()
            Footprint(key, visual, mode).also { cache[icon] = it }
        }
        last = footprint.mode
        val center = floatArrayOf(footprint.bounds.centerX(), footprint.bounds.centerY())
        host.imageMatrix.mapPoints(center)
        center[0] += host.paddingLeft; center[1] += host.paddingTop
        return floatArrayOf(host.width / 2f - center[0], host.height / 2f - center[1])
    }

    fun draw(host: ImageView, canvas: Canvas): FloatArray {
        val delta = offset(host)
        val save = canvas.save()
        try {
            canvas.translate(delta[0] + host.paddingLeft, delta[1] + host.paddingTop)
            canvas.concat(host.imageMatrix)
            host.drawable?.draw(canvas)
        } finally { canvas.restoreToCount(save) }
        return delta
    }

    fun release(host: ImageView) { host.drawable?.let { cache.remove(it) } }
}
