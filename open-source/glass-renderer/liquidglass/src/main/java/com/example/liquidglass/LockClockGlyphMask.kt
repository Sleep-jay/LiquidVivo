package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.text.Spanned
import android.text.Layout
import android.view.View
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** Snapshot only the existing numeral Layout. Distance work never runs on the UI thread. */
object LockClockGlyphMask {
    data class Field(val bitmap: Bitmap, val scale: Float, val interior: Float = 32f)
    private class State(val key: String) {
        var field: Field? = null
        var pending = true
        var listener: View.OnAttachStateChangeListener? = null
    }
    private val states = WeakHashMap<View, State>()
    private val clockFields = WeakHashMap<TextView, Pair<String, Field>>()
    private val pathFields = WeakHashMap<View, Field>()
    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy { Executors.newSingleThreadExecutor { task ->
        Thread(task, "LiquidVivo-glyph-distance").apply { isDaemon = true }
    } }
    private var prepared = 0L
    private var failures = 0L
    private var last = "not-requested"

    fun get(view: TextView): Field? {
        check(Looper.myLooper() == Looper.getMainLooper())
        val layout = view.layout ?: run { last = "native:no-layout"; return null }
        val text = view.text
        // Span rendering/custom paragraphs and scrolling need separate verified adapters.
        if (text is Spanned && text.getSpans(0, text.length, Any::class.java).isNotEmpty() ||
            text.isEmpty() || text.length > 32 || text.any { !it.isDigit() && it != ':' && it != '：' && !it.isWhitespace() } ||
            layout.lineCount != 1 || view.scrollX != 0 || view.scrollY != 0 ||
            view.width !in 1..4096 || view.height !in 1..4096) {
            last = "native:unsupported-glyph-layout"; return null
        }
        val paint = layout.paint
        val key = "$text:${view.width}:${view.height}:${view.baseline}:${view.compoundPaddingLeft}:${layout.width}:${layout.height}:${layout.getLineLeft(0)}:${paint.textSize}:${paint.textScaleX}:${paint.textSkewX}:${paint.letterSpacing}:${paint.typeface?.hashCode()}:${paint.fontVariationSettings}:${view.layoutDirection}"
        val result = obtain(view, key) { canvas ->
            drawLayoutMask(layout, canvas, view.compoundPaddingLeft.toFloat(), (view.baseline - layout.getLineBaseline(0)).toFloat())
        }
        if (result != null) clockFields[view] = text.toString() to result
        return result ?: clockFields[view]?.takeIf { it.first == text.toString() && states[view]?.pending == true }?.second?.also {
            last = "retained:same-text-during-layout-update"
        }
    }

    /** Shared by the host adapter and the isolated rendering contract. Always restores native paint. */
    fun drawLayoutMask(layout: Layout, canvas: Canvas, x: Float, y: Float) {
            val paint = layout.paint
            val save = canvas.save()
            canvas.translate(x, y)
            val savedPaint = Paint(paint)
            try {
                paint.color = Color.WHITE
                paint.alpha = 255
                paint.shader = null
                paint.colorFilter = null
                paint.clearShadowLayer()
                layout.draw(canvas)
            } finally { paint.set(savedPaint); canvas.restoreToCount(save) }
    }

    fun path(view: View, path: Path, key: String): Field? {
        val result = obtain(view, "path:$key") { canvas ->
            canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        }
        if (result != null) pathFields[view] = result
        return result ?: pathFields[view]?.takeIf { states[view]?.pending == true }?.also { last = "retained:path-during-layout-update" }
    }

    private fun obtain(view: View, key: String, draw: (Canvas) -> Unit): Field? {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (view.width !in 1..4096 || view.height !in 1..4096) { last = "native:mask-size"; return null }
        states[view]?.takeIf { it.key == key }?.let {
            last = if (it.pending) "pending:distance-field" else if (it.field != null) "ready:euclidean-glyph" else "native:field-failed"
            return it.field
        }
        if (view !in states && states.size >= 8) { last = "native:glyph-host-budget"; return null }
        // At most one outstanding worker per host; a ticking clock cannot grow its queue.
        if (states[view]?.pending == true) { last = "pending:previous-glyph"; return null }
        discardState(view)
        val scale = minOf(1f, kotlin.math.sqrt(GlyphDistanceField.MAX_PIXELS.toFloat() / (view.width.toFloat() * view.height)))
        val width = (view.width * scale).toInt().coerceAtLeast(1)
        val height = (view.height * scale).toInt().coerceAtLeast(1)
        val state = State(key)
        states[view] = state
        state.listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { release(v) }
        }.also { view.addOnAttachStateChangeListener(it) }
        val reference = WeakReference(view)
        var mask: Bitmap? = null
        try {
            mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(mask)
            canvas.scale(scale, scale)
            draw(canvas)
            val snapshot = checkNotNull(mask)
            worker.execute {
                var field: Field? = null
                var errorName: String? = null
                try {
                    val pixels = IntArray(width * height)
                    snapshot.getPixels(pixels, 0, width, 0, 0, width, height)
                    field = createField(pixels, width, height, scale)
                } catch (error: Exception) { errorName = error.javaClass.simpleName }
                finally { snapshot.recycle() }
                main.post {
                    val host = reference.get()
                    if (host == null || states[host] !== state) { field?.bitmap?.recycle(); return@post }
                    state.pending = false
                    state.field = field
                    if (field != null) { prepared++; last = "ready:euclidean-glyph" }
                    else { failures++; last = "native:field-$errorName" }
                    host.invalidate()
                }
            }
            last = "pending:distance-field"
        } catch (error: Exception) {
            mask?.recycle()
            state.pending = false
            failures++
            last = "native:snapshot-${error.javaClass.simpleName}"
        }
        return null
    }

    private fun discardState(view: View) {
        states.remove(view)?.listener?.let { view.removeOnAttachStateChangeListener(it) }
        // Uploaded BitmapShaders may still be referenced by RenderThread; GC owns their lifetime.
    }
    fun release(view: View) { discardState(view); clockFields.remove(view); pathFields.remove(view) }
    /** Single-channel half-float distance avoids carry/cancellation between two 8-bit channels.
     * R = distance/128 + .5 (bounded to +/-64), G = coverage, A = 1. Input is raw data. */
    fun createField(pixels: IntArray, width: Int, height: Int, scale: Float): Field {
        val encoded = GlyphDistanceField.encode(pixels, width, height)
        val data = java.nio.ByteBuffer.allocateDirect(width * height * 8).order(java.nio.ByteOrder.nativeOrder())
        var interior = 0f
        encoded.forEach { pixel ->
            val distance = (((pixel ushr 8) and 65535) - 32768) / 32f
            interior = maxOf(interior, -distance)
            data.putShort(android.util.Half.toHalf(.5f + distance.coerceIn(-64f, 64f) / 128f))
            data.putShort(android.util.Half.toHalf((pixel and 255) / 255f))
            data.putShort(0)
            data.putShort(android.util.Half.toHalf(1f))
        }
        data.rewind()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_F16)
        bitmap.copyPixelsFromBuffer(data)
        return Field(bitmap, scale, interior)
    }
    fun release() { states.keys.toList().forEach { release(it) } }
    fun diagnosticState() = "glyphAdapter=layout-euclidean-f16-v2 fieldFilter=linear glyphHosts=${states.size} glyphPrepared=$prepared glyphFailures=$failures glyphLast=$last glyphDisplayAcceptance=unverified"
}
