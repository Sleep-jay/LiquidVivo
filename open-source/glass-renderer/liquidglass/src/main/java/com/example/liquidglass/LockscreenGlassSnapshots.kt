package com.example.liquidglass

import android.graphics.*
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** Rasterize only our own isolated lens plane for the ROM's software/AOD snapshot Canvas. */
object LockscreenGlassSnapshots {
    private data class Frame(val key: String, val bitmap: Bitmap, val at: Long)
    private val frames = WeakHashMap<View, Frame>()
    private val tickets = WeakHashMap<View, Long>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "LiquidVivo-lock-snapshot").apply { isDaemon = true } }
    private var busy = false
    private var sequence = 0L
    private var prepared = 0L
    private var drawn = 0L
    private var failures = 0L
    private var last = "not-requested"
    private fun key(view: View, transparency: Int) =
        "${transparency.coerceIn(0, 90)}:${GlassRimSettings.enabled}:${if (view is TextView) view.text.toString() else "shape"}"
    fun ready(view: View, transparency: Int) = frames[view]?.key == key(view, transparency)
    fun draw(view: View, canvas: Canvas, transparency: Int): Boolean {
        val frame = frames[view]?.takeIf { it.key == key(view, transparency) } ?: return false
        canvas.drawBitmap(frame.bitmap, null, RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        drawn++; last = "drawn:software=${!canvas.isHardwareAccelerated}"
        return true
    }
    fun request(view: View, transparency: Int, effect: RenderEffect, paint: Paint, width: Int, height: Int, margin: Int) {
        if (Build.VERSION.SDK_INT < 34 || busy || width <= 0 || height <= 0 || width.toLong() * height > 1_048_576) return
        val frameKey = key(view, transparency)
        val now = SystemClock.uptimeMillis()
        if (frames[view]?.let { it.key == frameKey && now - it.at < 750 } == true) return
        val ticket = ++sequence
        tickets[view] = ticket
        val reference = WeakReference(view)
        val input = RenderNode("LiquidVivo-snapshot-input")
        val root = RenderNode("LiquidVivo-snapshot-output")
        var buffer: HardwareBuffer? = null
        var renderer: HardwareBufferRenderer? = null
        try {
            // Dedicated display lists: live-host reset/detach cannot discard an in-flight capture.
            input.setPosition(-margin, -margin, width + margin, height + margin)
            input.setRenderEffect(effect)
            val source = input.beginRecording(width + 2 * margin, height + 2 * margin)
            GlassLensRenderer.neutralizeRecordingCanvas(source)
            source.drawRect(0f, 0f, (width + 2 * margin).toFloat(), (height + 2 * margin).toFloat(), Paint(paint))
            input.endRecording()
            root.setPosition(0, 0, width, height)
            root.beginRecording().also { it.drawRenderNode(input) }
            root.endRecording()
            buffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            renderer = HardwareBufferRenderer(buffer)
            renderer.setContentRoot(root)
            val ownedBuffer = checkNotNull(buffer)
            val ownedRenderer = checkNotNull(renderer)
            busy = true
            renderer.obtainRenderRequest().draw(worker) { result ->
                var raster: Bitmap? = null
                var outcome = "failed:gpu-status=${result.status}"
                try {
                    result.fence.use { fence ->
                        if (fence.await(java.time.Duration.ofSeconds(3)) && result.status == 0) {
                            val hardware = Bitmap.wrapHardwareBuffer(ownedBuffer, ColorSpace.get(ColorSpace.Named.SRGB))
                            try { raster = hardware?.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware?.recycle() }
                            outcome = if (raster != null) "ready:isolated-lens-raster" else "failed:bitmap-copy"
                        }
                    }
                } catch (error: Exception) { outcome = "failed:${error.javaClass.simpleName}" }
                finally {
                    runCatching { ownedRenderer.close() }; runCatching { ownedBuffer.close() }
                    runCatching { root.discardDisplayList() }; runCatching { input.discardDisplayList() }
                    val ready = raster
                    val resultState = outcome
                    main.post {
                        busy = false; last = resultState
                        val host = reference.get()
                        if (host != null && tickets[host] == ticket && ready != null && key(host, transparency) == frameKey) {
                            while (frames.size >= 8 || frames.values.sumOf { it.bitmap.byteCount.toLong() } + ready.byteCount > 16L * 1024 * 1024) {
                                val oldest = frames.minByOrNull { it.value.at }?.key ?: break
                                frames.remove(oldest)
                            }
                            frames[host] = Frame(frameKey, ready, SystemClock.uptimeMillis()); prepared++
                            host.postInvalidateOnAnimation()
                        } else if (ready == null) failures++
                    }
                }
            }
        } catch (error: Exception) {
            busy = false; failures++; last = "failed:${error.javaClass.simpleName}"
            runCatching { renderer?.close() }; runCatching { buffer?.close() }
            runCatching { root.discardDisplayList() }; runCatching { input.discardDisplayList() }
        }
    }
    fun release(view: View) { tickets.remove(view); frames.remove(view) }
    fun release() { tickets.clear(); frames.clear() }
    fun diagnosticState() = "softwareGlassFrames=${frames.size} softwareGlassPrepared=$prepared softwareGlassDrawn=$drawn softwareGlassBusy=$busy softwareGlassFailures=$failures softwareGlassLast=$last"
}
