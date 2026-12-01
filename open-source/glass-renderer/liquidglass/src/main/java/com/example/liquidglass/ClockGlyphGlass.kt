package com.example.liquidglass

import android.app.WallpaperManager
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Glyph mask + edge normals. No View effect/background mutation, screen capture, or UI-thread I/O. */
object ClockGlyphGlass {
    init { GlassRimSettings.invalidateLockGlass = ::invalidateRims }
    private class State {
        val node = RenderNode("LiquidVivo-lock-clock")
        val nativeNode = RenderNode("LiquidVivo-lock-native-fallback")
        val backgroundPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val shader = RuntimeShader(LockscreenLensKernel.source)
        var bitmap: Bitmap? = null
        var sampler: BitmapShader? = null
        var opacity = -1f
        var effectKey = ""
        var effect: RenderEffect? = null
        var distanceBitmap: Bitmap? = null
        var distanceSampler: BitmapShader? = null
        val location = IntArray(2)
        val matrix = Matrix()
        val global = Matrix()
        val screenToLocal = Matrix()
        val wallpaperToScreen = Matrix()
        val globalValues = FloatArray(9)
        val inverseValues = FloatArray(9)
        val samplingValues = FloatArray(9)
        var listener: View.OnAttachStateChangeListener? = null
        var failed = false
    }
    private val states = WeakHashMap<View, State>()
    private val waiting = ArrayList<WeakReference<View>>()
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean()
    private val worker by lazy { Executors.newSingleThreadExecutor { task ->
        Thread(task, "LiquidVivo-clock-wallpaper").apply { isDaemon = true }
    } }
    private val wallpaperLock = Any()
    @Volatile private var generation = 0
    @Volatile private var wallpaper: Bitmap? = null
    private var wallpaperKey = ""
    private var requestedAt = -5000L
    private var status = "not-requested"
    private var activeSource = "none"
    private var nativeCacheHits = 0L
    private var maskMode = "glyph"
    private var recorded = 0L
    private var submitted = 0L
    private var effectBuilds = 0L
    private var analyticShapes = 0L
    private var glyphFields = 0L
    private var failures = 0L
    private var lastBlur = 0f
    private var lastMargin = 0
    private var widgetWallpaperFrames = 0L
    private var widgetWallpaperFallbacks = 0L

    fun withWidgetBackdropColors(canvas: Canvas, draw: () -> Boolean): Boolean =
        GlassLensRenderer.withBackdropColors(canvas, draw)

    private fun invalidateRims() {
        states.keys.toList().forEach { it.invalidate() }
    }

    private fun request(view: View) {
        val now = SystemClock.uptimeMillis()
        waiting.removeAll { it.get() == null }
        if (waiting.size < 8 && waiting.none { it.get() === view }) waiting.add(WeakReference(view))
        if (now - requestedAt < 2000L || !busy.compareAndSet(false, true)) return
        requestedAt = now
        val ticket = generation
        val context = view.context.applicationContext
        val metrics = view.resources.displayMetrics
        val width = minOf(720, metrics.widthPixels).coerceAtLeast(1)
        val height = (width.toFloat() * metrics.heightPixels / metrics.widthPixels.coerceAtLeast(1)).toInt().coerceIn(1, 1800)
        worker.execute {
            var outcome = "wallpaper-unavailable"
            try {
                val manager = WallpaperManager.getInstance(context)
                val which = if (manager.getWallpaperId(WallpaperManager.FLAG_LOCK) > 0)
                    WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
                // A live source without a static file stays native; never substitute the home image for a lock file.
                val key = "${manager.getWallpaperId(which)}:$which:$width:$height"
                if (wallpaper != null && key == wallpaperKey) outcome = "static-wallpaper-cached"
                else {
                    val file = manager.getWallpaperFile(which)
                    if (file != null) {
                        val decoded = file.use {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, bounds)
                            val options = BitmapFactory.Options()
                            while (bounds.outWidth / options.inSampleSize > width * 2 ||
                                bounds.outHeight / options.inSampleSize > height * 2) options.inSampleSize *= 2
                            BitmapFactory.decodeFileDescriptor(it.fileDescriptor, null, options)
                        }
                        if (decoded != null) {
                            try {
                                val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                val scale = maxOf(width.toFloat() / decoded.width, height.toFloat() / decoded.height)
                                val dx = (width - decoded.width * scale) / 2f
                                val dy = (height - decoded.height * scale) / 2f
                                Canvas(result).drawBitmap(decoded, null, RectF(dx, dy, width - dx, height - dy), Paint(Paint.FILTER_BITMAP_FLAG))
                                synchronized(wallpaperLock) {
                                    if (ticket == generation) { wallpaper = result; wallpaperKey = key }
                                }
                                outcome = "static-wallpaper-ready"
                            } finally { decoded.recycle() }
                        }
                    }
                    if (outcome == "wallpaper-unavailable") synchronized(wallpaperLock) {
                        if (ticket == generation) { wallpaper = null; wallpaperKey = "" }
                    }
                }
            } catch (error: Exception) {
                synchronized(wallpaperLock) { if (ticket == generation) wallpaper = null }
                outcome = "wallpaper-failed:${error.javaClass.simpleName}"
            } finally {
                val finalOutcome = outcome
                main.post {
                    busy.set(false)
                    if (ticket != generation) return@post
                    status = finalOutcome
                    waiting.mapNotNull { it.get() }.filter { it.isAttachedToWindow }.forEach { it.invalidate() }
                    waiting.clear()
                }
            }
        }
    }

    /** Call before native onDraw; preparation failure leaves the original Canvas completely untouched. */
    fun prepare(view: View, canvas: Canvas, transparency: Int,
                glyph: LockClockGlyphMask.Field? = null, shape: FloatArray? = null,
                liveWidget: Boolean = false): Session? {
        return prepareMapped(view, canvas, transparency, glyph, shape, null, liveWidget = liveWidget)
    }

    /** The caller supplies the same local-to-screen transform used for its Canvas. */
    fun prepareMapped(view: View, canvas: Canvas, transparency: Int,
                      glyph: LockClockGlyphMask.Field?, shape: FloatArray?, localToScreen: Matrix?,
                      viewportWidth: Int = view.width, viewportHeight: Int = view.height,
                      liveWidget: Boolean = false, shortcutBlurRadius: Float = .25f): Session? {
        val width = viewportWidth
        val height = viewportHeight
        if (!canvas.isHardwareAccelerated || width !in 1..4096 || height !in 1..4096) {
            status = "native:hw=${canvas.isHardwareAccelerated},size=${width}x${height}"; return null
        }
        // Budget the actual inward sampling reach instead of a fixed 258px border.
        // An oversized border needlessly downsampled thin glyph edges and detailed wallpaper.
        val style = HookGlassController.lockscreenOptics()
        val glyphScale = if (glyph != null) minOf(width.toFloat() / glyph.bitmap.width, height.toFloat() / glyph.bitmap.height) else 1f
        val localBevel = if (glyph != null) glyph.interior * glyphScale * .45f else minOf(width, height) * .12f
        val widgetShortSide = if (liveWidget && shape != null)
            minOf(width.toFloat(), height.toFloat(), shape[3] - shape[1], shape[4] - shape[2]).coerceAtLeast(1f)
        else minOf(width, height).toFloat()
        val widgetRefraction = if (liveWidget)
            minOf(style[1], HookGlassController.standardCardRefractionCap(widgetShortSide, view.resources.displayMetrics.density))
        else 0f
        val shortcutReach = if (shape?.getOrNull(0) == 5f)
            LockscreenLensKernel.shortcutOptics(minOf(shape[3] - shape[1], shape[4] - shape[2]), style).second
        else null
        val maximumReach = shortcutReach ?: if (liveWidget) widgetRefraction
            else minOf(style[1], minOf(style[0], localBevel).coerceAtLeast(2f) * if (view is android.widget.TextView) 1.65f else 2.80f)
        val shortcutBlur = if (shape?.getOrNull(0) == 5f)
            shortcutBlurRadius.takeIf { it.isFinite() }?.coerceIn(0f, 80f) ?: 0f else 0f
        val padding = kotlin.math.ceil(maximumReach + shortcutBlur * 3f + 8f)
        val reduction = minOf(1f, kotlin.math.sqrt(1_048_576f / ((width + 2f * padding) * (height + 2f * padding))))
        val renderWidth = (width * reduction).toInt().coerceAtLeast(1)
        val renderHeight = (height * reduction).toInt().coerceAtLeast(1)
        val keypadWallpaper = if (liveWidget)
            ScreenBackdropSource.lockCardWallpaperCapture(view.context, allowFileRead = false)?.bitmap else null
        val native = if (keypadWallpaper == null) runCatching { LockGlyphBackdropSource.peek(view) }.getOrNull() else null
        val bitmap = if (keypadWallpaper != null) {
            activeSource = "keypad-lock-wallpaper"
            widgetWallpaperFrames++
            keypadWallpaper
        } else if (native != null) {
            activeSource = "isolated-vivo-lock-wallpaper-cache"
            nativeCacheHits++
            native
        } else {
            request(view)
            activeSource = "wallpaper-manager-file"
            wallpaper?.takeUnless { it.isRecycled }
        }
        if (bitmap == null) {
            if (liveWidget) LockscreenGlassFrames.track(view, null, true)
            return null
        }
        if (liveWidget && keypadWallpaper == null) widgetWallpaperFallbacks++
        if (view !in states && states.size >= 8) { status = "native:host-budget"; return null }
        val state = states.getOrPut(view) {
            val created = try {
                State()
            } catch (error: Exception) {
                failures++
                status = "native:shader-init-${error.javaClass.simpleName}"
                return null
            }
            created.also { state ->
                state.listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        LockscreenGlassFrames.release(v)
                        states.remove(v)?.let { it.node.discardDisplayList(); it.nativeNode.discardDisplayList() }
                        v.removeOnAttachStateChangeListener(this)
                    }
                }
                view.addOnAttachStateChangeListener(state.listener!!)
            }
        }
        if (state.failed) return null
        try {
            if (state.bitmap !== bitmap) {
                state.sampler = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                state.bitmap = bitmap
            }
            view.getLocationOnScreen(state.location)
            val metrics = view.resources.displayMetrics
            state.global.reset()
            if (localToScreen != null) state.global.set(localToScreen) else view.transformMatrixToGlobal(state.global)
            state.global.getValues(state.globalValues)
            if (localToScreen == null) LockscreenWallpaperMapping.alignScreenOrigin(state.globalValues, state.location)
            if (!HomeBackdropTransform.invert(state.globalValues, state.inverseValues)) {
                status = "native:invalid-clock-transform"; return null
            }
            state.screenToLocal.setValues(state.inverseValues)
            val wallpaperScale = maxOf(metrics.widthPixels.toFloat() / bitmap.width, metrics.heightPixels.toFloat() / bitmap.height)
            state.wallpaperToScreen.setScale(wallpaperScale, wallpaperScale)
            state.wallpaperToScreen.postTranslate((metrics.widthPixels - bitmap.width * wallpaperScale) / 2f,
                (metrics.heightPixels - bitmap.height * wallpaperScale) / 2f)
            if (keypadWallpaper == null) {
                LockscreenWallpaperMapping.map(view, bitmap, state.wallpaperToScreen)
            }
            state.matrix.setConcat(state.screenToLocal, state.wallpaperToScreen)
            state.matrix.postScale(reduction, reduction)
            state.sampler!!.setLocalMatrix(state.matrix)
            state.matrix.getValues(state.samplingValues)
            val strength = 1f - transparency.coerceIn(0, 90) / 100f
            val blur = (if (liveWidget) 0f else if (shape?.getOrNull(0) == 5f) shortcutBlur
                else if (shape?.getOrNull(0) == 4f) 0.25f
                else HookGlassController.lockscreenBackdropBlur(strength)) * reduction
            val margin = kotlin.math.ceil(padding * reduction).toInt().coerceAtLeast(1)
            if (glyph != null && state.distanceBitmap !== glyph.bitmap) {
                state.distanceBitmap = glyph.bitmap
                state.distanceSampler = BitmapShader(glyph.bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            val distanceX = if (glyph != null) renderWidth.toFloat() / glyph.bitmap.width else 1f
            val distanceY = if (glyph != null) renderHeight.toFloat() / glyph.bitmap.height else 1f
            val distanceScale = minOf(distanceX, distanceY)
            state.distanceSampler?.setLocalMatrix(Matrix().apply { setScale(distanceX, distanceY) })
            val scaledShape = shape?.copyOf()?.apply { for (i in 1 until size) this[i] *= reduction }
            // Scene motion re-records the input plane, not a new effect graph every frame.
            val key = "$renderWidth:$renderHeight:$strength:$blur:$margin:$liveWidget:$widgetRefraction:${style.contentHashCode()}:${System.identityHashCode(glyph?.bitmap)}:${scaledShape?.contentHashCode()}:${GlassRimSettings.enabled}"
            if (state.effectKey != key || state.effect == null) {
                state.effect = LockscreenLensKernel.effect(state.shader, state.sampler!!, renderWidth, renderHeight, strength, style,
                    if (glyph != null) state.distanceSampler else null, distanceScale, scaledShape, reduction,
                    if (glyph != null) glyph.interior * distanceScale * .45f else 0f, true, margin, blur,
                    view is android.widget.TextView, clearWidget = liveWidget, widgetRefraction = widgetRefraction * reduction)
                state.effectKey = key
                state.node.setRenderEffect(state.effect)
                effectBuilds++
            }
            val inputWidth = renderWidth + 2 * margin
            val inputHeight = renderHeight + 2 * margin
            state.node.setPosition(-margin, -margin, renderWidth + margin, renderHeight + margin)
            state.matrix.postTranslate(margin.toFloat(), margin.toFloat())
            state.sampler?.setLocalMatrix(state.matrix)
            state.backgroundPaint.shader = state.sampler
            val backdrop = state.node.beginRecording(inputWidth, inputHeight)
            try {
                GlassLensRenderer.neutralizeRecordingCanvas(backdrop)
                backdrop.drawRect(0f, 0f, inputWidth.toFloat(), inputHeight.toFloat(), state.backgroundPaint)
            }
            finally { state.node.endRecording() }
            state.opacity = strength
            state.nativeNode.setPosition(0, 0, renderWidth, renderHeight)
            val recording = state.nativeNode.beginRecording(renderWidth, renderHeight)
            recording.scale(reduction, reduction)
            lastBlur = blur / reduction; lastMargin = margin
            if (glyph != null) { maskMode = "layout-euclidean"; glyphFields++ }
            else if (shape != null) { maskMode = when (shape[0]) { 5f -> "analytic-shortcut-disc"; 4f -> "analytic-annulus"; 1f -> "analytic-round-rect"; else -> "analytic-ellipse" }; analyticShapes++ }
            status = "ready:hw=true,size=${width}x${height},render=${renderWidth}x${renderHeight},strength=$strength"
            val reference = WeakReference(view)
            return Session(recording, state.node, state.nativeNode, reduction, { state.failed = true; failures++ },
                { reference.get()?.let {
                    LockscreenGlassFrames.track(it, bitmap, liveWidget)
                    state.effect?.let { effect ->
                        LockscreenGlassSnapshots.request(it, transparency, effect, state.backgroundPaint, renderWidth, renderHeight, margin)
                    }
                } })
        } catch (error: Exception) {
            state.failed = true
            failures++
            status = "native:prepare-${error.javaClass.simpleName}"
            return null
        }
    }

    /** Geometry comes from the Drawable itself, never an inferred widget type. */
    fun backgroundShape(drawable: android.graphics.drawable.Drawable): FloatArray? {
        val outline = Outline()
        drawable.getOutline(outline)
        val rect = Rect()
        if (outline.getRect(rect) && !rect.isEmpty) return floatArrayOf(1f,
            rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(), outline.radius.coerceAtLeast(0f))
        if (drawable is android.graphics.drawable.GradientDrawable &&
            drawable.shape == android.graphics.drawable.GradientDrawable.OVAL && !drawable.bounds.isEmpty) {
            val b = drawable.bounds
            return floatArrayOf(2f, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), 0f)
        }
        return null
    }

    /** Native material backgrounds can have zero fill alpha: their outline still defines the plate. */
    fun drawBackgroundMask(drawable: android.graphics.drawable.Drawable, canvas: Canvas) {
        val outline = Outline()
        drawable.getOutline(outline)
        val rect = Rect()
        if (outline.getRect(rect) && !rect.isEmpty) {
            maskMode = "outline-round-rect"
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            canvas.drawRoundRect(RectF(rect), outline.radius.coerceAtLeast(0f), outline.radius.coerceAtLeast(0f), paint)
        } else if (drawable is android.graphics.drawable.GradientDrawable &&
            drawable.shape == android.graphics.drawable.GradientDrawable.OVAL) {
            maskMode = "gradient-oval"
            canvas.drawOval(RectF(drawable.bounds), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        } else {
            maskMode = "native-drawable:${drawable.javaClass.simpleName}"
            // Unknown shapes keep native masking; do not invent a rectangular or oval footprint.
            drawable.draw(canvas)
        }
    }

    class Session internal constructor(val canvas: Canvas, private val node: RenderNode, private val nativeNode: RenderNode, private val reduction: Float, private val fail: () -> Unit, private val onSubmitted: () -> Unit) {
        fun finish() { nativeNode.endRecording(); recorded++ }
        fun draw(target: Canvas, nativeFallback: Boolean = true): Boolean {
            val save = target.save()
            target.scale(1f / reduction, 1f / reduction)
            try { target.drawRenderNode(node); submitted++; runCatching { onSubmitted() }; return true }
            catch (error: Exception) {
                fail()
                status = "native:submit-${error.javaClass.simpleName}"
                if (nativeFallback) target.drawRenderNode(nativeNode) // Never show the unmasked backdrop plane on failure.
                return false
            } finally { target.restoreToCount(save) }
        }
    }
    fun release(view: View) {
        LockscreenGlassSnapshots.release(view)
        LockClockGlyphMask.release(view)
        resetRenderer(view)
    }
    /** Sleep/context loss invalidates GPU state, not the completed same-time glyph mask. */
    fun resetRenderer(view: View) {
        LockscreenGlassFrames.release(view)
        states.remove(view)?.let { state ->
            state.listener?.let { view.removeOnAttachStateChangeListener(it) }
            state.node.discardDisplayList()
            state.nativeNode.discardDisplayList()
        }
        waiting.removeAll { it.get() == null || it.get() === view }
    }
    fun release() {
        LockscreenGlassSnapshots.release()
        LockscreenGlassFrames.release()
        LockClockGlyphMask.release()
        states.entries.toList().forEach { (view, state) ->
            state.listener?.let { view.removeOnAttachStateChangeListener(it) }
            state.node.discardDisplayList()
            state.nativeNode.discardDisplayList()
        }
        states.clear()
        waiting.clear()
        synchronized(wallpaperLock) { generation++; wallpaper = null; wallpaperKey = "" }
        requestedAt = -5000L
    }
    fun diagnosticState() = "kernel=notification-gaussian-then-lens bodyRim=independent-frost-v3 appliedBlur=$lastBlur inputMargin=$lastMargin textureFilter=linear edgeSizing=local-stroke mapping=live-wallpaper-inverse-affine maskMode=$maskMode analyticShapes=$analyticShapes glyphFields=$glyphFields source=$activeSource widgetWallpaperFrames=$widgetWallpaperFrames widgetWallpaperFallbacks=$widgetWallpaperFallbacks nativeCacheHits=$nativeCacheHits state=$status hosts=${states.size} recorded=$recorded effectBuilds=$effectBuilds submitted=$submitted failures=$failures displayAcceptance=unverified ${LockscreenGlassSnapshots.diagnosticState()} ${LockscreenLensKernel.diagnosticState()} ${LockGlyphBackdropSource.diagnosticState()} ${LockClockGlyphMask.diagnosticState()} ${LockscreenGlassFrames.diagnosticState()}"
}
