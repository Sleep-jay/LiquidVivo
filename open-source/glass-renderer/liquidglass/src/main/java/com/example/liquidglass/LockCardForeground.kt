package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.lang.ref.WeakReference
import java.time.Duration
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** Small, asynchronous readback from the same ordered background as the lockscreen lenses. */
object LockCardForeground {
    enum class Card { NOTIFICATION, MUSIC }

    private const val WIDTH = 24
    private const val HEIGHT = 16
    private class Sample(val card: Card) {
        var decision = AdaptiveForegroundDecision()
        var bias = -1
        var luma: DoubleArray? = null
        var at = -1000L
        var requestedAt = -1000L
    }
    private val states = WeakHashMap<View, Sample>()
    private val notificationHeightGetters = HashMap<Class<*>, java.lang.reflect.Method?>()
    private val queue = ArrayDeque<WeakReference<View>>()
    private val handler = Handler(Looper.getMainLooper())
    private val worker by lazy { Executors.newSingleThreadExecutor { task ->
        Thread(task, "LiquidVivo-lock-card-tone").apply { isDaemon = true }
    } }
    private var pending = false
    private var epoch = -1L
    @Volatile private var last = "not-requested"
    @Volatile private var notificationReads = 0L
    @Volatile private var musicReads = 0L
    private val advance = Runnable { advanceQueue() }

    fun color(host: View, card: Card, bias: Int, hold: Boolean): Int? {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        if (Build.VERSION.SDK_INT < 34) { last = "readback-unavailable"; return null }
        if (!host.isAttachedToWindow || !host.isShown || host.width <= 0 || host.height <= 0) return null
        val currentEpoch = ScreenBackdropSource.lockCardEpoch
        if (!hold && epoch != currentEpoch) {
            states.clear()
            queue.clear()
            epoch = currentEpoch
        }
        val now = SystemClock.uptimeMillis()
        val state = if (hold) states[host] ?: return null else states.getOrPut(host) { Sample(card) }
        if (state.bias != bias) {
            state.bias = bias
            state.decision = AdaptiveForegroundDecision().apply {
                setBias(bias)
                state.luma?.let { observeTone(it, now) }
            }
        }
        if (!hold) {
            state.requestedAt = now
            if (now - state.at >= 200L && queue.size < 24 && queue.none { it.get() === host }) {
                queue.addLast(WeakReference(host))
                if (!pending && !handler.hasCallbacks(advance)) handler.post(advance)
            }
        }
        return state.luma?.let { state.decision.currentColor() }
    }

    fun release(host: View) {
        if (Looper.myLooper() == Looper.getMainLooper()) states.remove(host)
    }

    private fun advanceQueue() {
        if (pending || epoch != ScreenBackdropSource.lockCardEpoch) return
        val now = SystemClock.uptimeMillis()
        while (queue.isNotEmpty()) {
            val host = queue.removeFirst().get() ?: continue
            val state = states[host] ?: continue
            if (now - state.requestedAt > 500L || now - state.at < 200L ||
                !host.isAttachedToWindow || !host.isShown || host.width <= 0 || host.height <= 0 ||
                GlassSampling.areaOf(host) != GlassSampling.Scene.LOCKSCREEN ||
                !GlassSampling.enabled(GlassSampling.Scene.LOCKSCREEN) ||
                HookGlassController.isUnlockBackdropHeld()) {
                last = "${state.card}/no-longer-visible"
                continue
            }
            state.at = now
            request(host, state, epoch)
            if (!pending && queue.isNotEmpty()) handler.postDelayed(advance, 48L)
            return
        }
    }

    private fun request(host: View, state: Sample, ticket: Long) {
        val root = RenderNode("LiquidVivo-lock-card-tone")
        var buffer: HardwareBuffer? = null
        var renderer: HardwareBufferRenderer? = null
        try {
            root.setPosition(0, 0, WIDTH, HEIGHT)
            val canvas = root.beginRecording(WIDTH, HEIGHT)
            val drawn = try {
                val cardHeight = if (state.card == Card.NOTIFICATION) {
                    val getter = notificationHeightGetters.getOrPut(host.javaClass) {
                        runCatching { host.javaClass.getMethod("getActualHeight") }.getOrNull()
                    }
                    runCatching { getter?.invoke(host) as? Int }.getOrNull()
                        ?.takeIf { it > 0 }?.coerceAtMost(host.height) ?: host.height
                } else host.height
                val sx = WIDTH.toFloat() / host.width
                val sy = HEIGHT.toFloat() / cardHeight
                canvas.scale(sx, sy)
                LockCardBackdrop.draw(canvas, host.rootView, host, minOf(sx, sy))
            } finally { root.endRecording() }
            if (!drawn) {
                root.discardDisplayList()
                last = "${state.card}/scene-pending"
                return
            }
            val ownedBuffer = HardwareBuffer.create(WIDTH, HEIGHT, HardwareBuffer.RGBA_8888, 1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).also { buffer = it }
            val ownedRenderer = HardwareBufferRenderer(ownedBuffer).also { renderer = it }
            ownedRenderer.setContentRoot(root)
            val owner = WeakReference(host)
            pending = true
            ownedRenderer.obtainRenderRequest().draw(worker) { result ->
                val luma = runCatching {
                    result.fence.use { fence ->
                        if (result.status != 0 || !fence.await(Duration.ofSeconds(1))) return@use null
                        val hardware = Bitmap.wrapHardwareBuffer(ownedBuffer, ColorSpace.get(ColorSpace.Named.SRGB))
                            ?: return@use null
                        val readable = try { hardware.copy(Bitmap.Config.ARGB_8888, false) } finally { hardware.recycle() }
                            ?: return@use null
                        try {
                            DoubleArray(48) { index ->
                                val pixel = readable.getPixel(2 + index % 8 * 3, 2 + index / 8 * 2)
                                if (Color.alpha(pixel) < 240) Double.NaN else Color.luminance(pixel).toDouble()
                            }.takeIf { values -> values.count { it.isFinite() } >= 16 }
                        } finally { readable.recycle() }
                    }
                }.getOrNull()
                runCatching { ownedRenderer.close() }
                runCatching { ownedBuffer.close() }
                handler.post {
                    root.discardDisplayList()
                    pending = false
                    val view = owner.get()
                    if (view != null && view.isAttachedToWindow && states[view] === state &&
                        ticket == ScreenBackdropSource.lockCardEpoch && luma != null) {
                        val previous = state.luma?.let { state.decision.currentColor() }
                        state.luma = luma
                        val tone = state.decision.observeTone(luma, SystemClock.uptimeMillis())
                        if (state.card == Card.NOTIFICATION) notificationReads++ else musicReads++
                        last = "${state.card}/" + if (tone == Color.BLACK) "bright-scene" else "dark-scene"
                        if (previous != state.decision.currentColor()) view.postInvalidateOnAnimation()
                    } else last = "${state.card}/sample-discarded"
                    if (queue.isNotEmpty()) handler.postDelayed(advance, 48L)
                }
            }
        } catch (error: RuntimeException) {
            runCatching { renderer?.close() }
            runCatching { buffer?.close() }
            root.discardDisplayList()
            pending = false
            last = "${state.card}/${error.javaClass.simpleName}"
        }
    }

    fun diagnosticState(): String =
        "source=ordered-lock-window notificationSamples=$notificationReads musicSamples=$musicReads last=$last renderVerified=false"
}
