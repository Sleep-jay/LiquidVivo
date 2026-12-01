package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import java.util.WeakHashMap

/** Replays the current window's layers behind a lock-screen card. */
internal object LockCardBackdrop {
    const val FRAME_INTERVAL_MS = 32L
    private const val SURFACE_MAX_AGE_MS = 120L
    private const val SURFACE_IN_FLIGHT_HOLD_MS = 180L
    private const val MAX_VIEWS = 256
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val surfaces = WeakHashMap<SurfaceView, SurfaceFrame>()
    private var copyPending = false
    private var copying = false
    @Volatile private var recorded = 0L
    @Volatile private var widgetClockSkips = 0L
    @Volatile private var rejected = 0L
    @Volatile private var last = "not-hit"
    @Volatile private var sourceClass = "none"
    @Volatile private var lastScale = 0f
    @Volatile private var sampledSurfaceAge = -1L
    @Volatile private var surfaceState = "not-requested"

    private class SurfaceFrame : android.view.SurfaceHolder.Callback {
        var bitmap: Bitmap? = null
        var requestedAt = -1000L
        var sampledAt = -1000L
        var surface: android.view.Surface? = null
        var generation = 0
        var epoch = -1L
        var opaque = false
        var width = 0
        var height = 0

        override fun surfaceCreated(holder: android.view.SurfaceHolder) = invalidate()
        override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) = invalidate()
        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = invalidate()

        private fun invalidate() {
            generation++
            bitmap = null
        }
    }

    fun diagnosticState(): String = "policy=ordered-live-window-wallpaper-v2 scene=lockscreen " +
        "configuredScale=${GlassSampling.scale(GlassSampling.Scene.LOCKSCREEN)} appliedScale=$lastScale " +
        "records=$recorded rejects=$rejected widgetClockSkips=$widgetClockSkips state=$last source=$sourceClass " +
        "surface=$surfaceState surfaceAgeMs=$sampledSurfaceAge renderVerified=false"

    fun draw(canvas: Canvas, root: View, card: View, scale: Float, widget: Boolean = false): Boolean {
        if (copying) return false
        copying = true
        sourceClass = "none"
        sampledSurfaceAge = -1L
        lastScale = scale
        return try {
            val liveReason = record(canvas, root, card, scale, widget)
            val reason = if (liveReason == "no-covering-live-layer" && drawWallpaper(canvas, card)) null else liveReason
            last = reason ?: "recorded"
            if (reason == null) recorded++ else rejected++
            reason == null
        } catch (error: RuntimeException) {
            rejected++
            last = error.javaClass.simpleName
            false
        } finally {
            copying = false
        }
    }

    private fun drawWallpaper(canvas: Canvas, card: View): Boolean {
        val mapped = LockscreenWallpaperMapping.bitmap(card)
        val live = if (mapped == null) ScreenBackdropSource.lockCardWallpaperCapture(card.context, allowFileRead = false)?.bitmap else null
        val bitmap = mapped ?: live ?: LockGlyphBackdropSource.peek(card) ?: run {
            surfaceState = "wallpaper-unavailable:${LockGlyphBackdropSource.diagnosticState()}"
            return false
        }
        val mapping = Matrix()
        if (mapped != null) {
            if (!LockscreenWallpaperMapping.map(card, bitmap, mapping)) return false
        } else {
            val metrics = card.resources.displayMetrics
            if (live != null) {
                mapping.setScale(metrics.widthPixels.toFloat() / bitmap.width, metrics.heightPixels.toFloat() / bitmap.height)
            } else {
                val scale = maxOf(metrics.widthPixels.toFloat() / bitmap.width, metrics.heightPixels.toFloat() / bitmap.height)
                mapping.setScale(scale, scale)
                mapping.postTranslate((metrics.widthPixels - bitmap.width * scale) / 2f,
                    (metrics.heightPixels - bitmap.height * scale) / 2f)
            }
        }
        val global = Matrix()
        card.transformMatrixToGlobal(global)
        val local = Matrix()
        if (!global.invert(local)) return false
        mapping.postConcat(local)
        canvas.drawBitmap(bitmap, mapping, paint)
        sourceClass = if (mapped != null) "mapped-lock-wallpaper" else if (live != null) "live-lock-wallpaper-frame" else "raw-lock-wallpaper-center-crop"
        return true
    }

    private fun record(canvas: Canvas, root: View, card: View, scale: Float, widget: Boolean): String? {
        val path = generateSequence(card) { it.parent as? View }.take(32).toList()
        if (path.lastOrNull() !== root) return "no-shared-window"
        // A child row can sit inside a summary row. Use the same background
        // boundary for both so the summary's material never feeds the child.
        val boundary = if (widget) path.lastOrNull(::isWidgetContainer) ?: card
            else path.lastOrNull(::isCardContainer) ?: card
        val rootToCard = Matrix()
        card.transformMatrixToGlobal(rootToCard)
        root.transformMatrixToLocal(rootToCard)
        val inverse = Matrix()
        if (!rootToCard.invert(inverse)) return "invalid-card-transform"

        val frame = canvas.save()
        try {
            canvas.concat(inverse)
            if (!canvas.clipRect(0, 0, root.width, root.height)) return "outside-window"
            val replay = Replay(canvas, scale, widget)
            replay.paint(root, path.toSet(), boundary, canCover = true)
            return when {
                replay.budget < 0 -> "view-budget"
                replay.surfaceMissing -> "surface-frame-pending"
                !replay.covered -> "no-covering-live-layer"
                else -> null
            }
        } finally {
            canvas.restoreToCount(frame)
        }
    }

    private fun isCardContainer(view: View): Boolean =
        generateSequence(view.javaClass as Class<*>?) { it.superclass }.any {
            it.simpleName == "ExpandableNotificationRow" || it.simpleName == "MusicSwipeView" ||
                it.simpleName.startsWith("LockScreenMusicWidget")
        }

    private fun isWidgetContainer(view: View): Boolean =
        view.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer"

    private fun isWidgetClockLayer(view: View): Boolean {
        val type = view.javaClass
        if (type.name.startsWith("com.vivo.systemuiplugin.keyguard.time.")) return true
        val name = type.simpleName.lowercase()
        if (("keyguard" in name && "clock" in name) || "vivoclock" in name) return true
        if (view.id == View.NO_ID || view.id == 0) return false
        return runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()?.let {
            when (it) {
                "clock_view", "clock_container", "digital_clock", "lockscreen_clock" -> true
                else -> it.startsWith("keyguard_clock")
            }
        } == true
    }

    private class Replay(private val canvas: Canvas, private val scale: Float, private val widget: Boolean) {
        var budget = MAX_VIEWS
        var covered = false
        var surfaceMissing = false
        // Canvas reports integer clip bounds after downsampling. A round-out
        // of one input pixel can straddle the viewport even after clipRect.
        private val clipTolerance = kotlin.math.ceil(1f / scale).toInt()

        private fun containsClip(clip: Rect, left: Int, top: Int, right: Int, bottom: Int): Boolean =
            clip.left >= left - clipTolerance && clip.top >= top - clipTolerance &&
                clip.right <= right + clipTolerance && clip.bottom <= bottom + clipTolerance

        @Suppress("DEPRECATION")
        fun paint(view: View, path: Set<View>, boundary: View, canCover: Boolean) {
            if (view === boundary || view.visibility != View.VISIBLE || view.alpha <= 0f ||
                view.width <= 0 || view.height <= 0 ||
                view !in path && (HookGlassController.isGlassHost(view) || isCardContainer(view) || isWidgetContainer(view)) ||
                canvas.quickReject(0f, 0f, view.width.toFloat(), view.height.toFloat()) || --budget < 0) return
            if (widget && view !in path && isWidgetClockLayer(view)) {
                widgetClockSkips++
                return
            }
            val clip = canvas.clipBounds
            val covers = canCover && view.alpha == 1f && !view.clipToOutline &&
                containsClip(clip, 0, 0, view.width, view.height)
            if (view is SurfaceView) {
                val bitmap = surfaceBitmap(view, scale)
                if (bitmap == null) {
                    surfaceMissing = true
                } else {
                    canvas.drawBitmap(bitmap, null, Rect(0, 0, view.width, view.height), paint)
                    if (covers && (surfaces[view]?.opaque == true || opaqueInClip(bitmap, view, clip)))
                        markCovered(view)
                }
                return
            }
            if (view !is ViewGroup || view !in path && covers && view.isOpaque && safeSubtree(view)) {
                val saved = canvas.save()
                try {
                    canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
                    view.draw(canvas)
                    if (covers && view.isOpaque) markCovered(view)
                } finally { canvas.restoreToCount(saved) }
                return
            }
            // Draw backgrounds and ordered children only. Calling ViewGroup.draw here
            // can re-enter a parent currently recording this card's RenderNode.
            val background = view.background
            if (background != null && !HookGlassController.isGlassHost(view)) {
                background.draw(canvas)
                if (covers && background.opacity == android.graphics.PixelFormat.OPAQUE &&
                    view !in path) markCovered(view)
            }
            if (view.childCount > MAX_VIEWS) { budget = -1; return }
            val children = (0 until view.childCount).map { view.getChildAt(view.getChildDrawingOrder(it)) }
                .sortedBy { it.z }
            for (child in children) {
                val save = canvas.save()
                val previouslyCovered = covered
                val previouslyMissing = surfaceMissing
                try {
                    val paddingContainsClip = !view.clipToPadding ||
                        containsClip(clip, view.paddingLeft, view.paddingTop,
                            view.width - view.paddingRight, view.height - view.paddingBottom)
                    if (view.clipToPadding) canvas.clipRect(view.paddingLeft, view.paddingTop,
                        view.width - view.paddingRight, view.height - view.paddingBottom)
                    canvas.translate((child.left - view.scrollX).toFloat(), (child.top - view.scrollY).toFloat())
                    canvas.concat(child.matrix)
                    val childClip = canvas.clipBounds
                    val childCovers = containsClip(childClip, 0, 0, child.width, child.height)
                    if (!view.clipChildren || canvas.clipRect(0, 0, child.width, child.height)) {
                        if (child.alpha < 1f) canvas.saveLayerAlpha(null, (child.alpha * 255).toInt())
                        paint(child, path, boundary, canCover && paddingContainsClip && childCovers && !view.clipToOutline)
                    }
                    if (child.alpha < 1f) {
                        covered = previouslyCovered
                        surfaceMissing = previouslyMissing || surfaceMissing
                    }
                } finally { canvas.restoreToCount(save) }
                if (child in path || budget < 0) break
            }
        }

        private fun opaqueInClip(bitmap: Bitmap, view: SurfaceView, clip: Rect): Boolean {
            fun sample(position: Int, dimension: Int, bitmapDimension: Int): Int =
                (position.toLong() * bitmapDimension / dimension).toInt().coerceIn(0, bitmapDimension - 1)
            val left = sample(clip.left, view.width, bitmap.width)
            val right = sample(clip.right - 1, view.width, bitmap.width)
            val top = sample(clip.top, view.height, bitmap.height)
            val bottom = sample(clip.bottom - 1, view.height, bitmap.height)
            return (0..4).all { y -> (0..4).all { x ->
                bitmap.getPixel(left + x * (right - left) / 4, top + y * (bottom - top) / 4) ushr 24 == 255
            } }
        }

        private fun safeSubtree(group: ViewGroup): Boolean {
            if (group.childCount > budget) return false
            for (index in 0 until group.childCount) {
                val child = group.getChildAt(index)
                if (--budget < 0 || child is SurfaceView || HookGlassController.isGlassHost(child) ||
                    isCardContainer(child) || isWidgetContainer(child) ||
                    widget && isWidgetClockLayer(child) || child is ViewGroup && !safeSubtree(child)) return false
            }
            return true
        }

        private fun markCovered(view: View) {
            covered = true
            surfaceMissing = false
            sourceClass = view.javaClass.simpleName
        }
    }

    private fun surfaceBitmap(view: SurfaceView, scale: Float): Bitmap? {
        val surface = view.holder.surface
        if (!surface.isValid) {
            surfaceState = "surface-invalid"
            return null
        }
        val state = surfaces.getOrPut(view) { SurfaceFrame().also(view.holder::addCallback) }
        val generation = state.generation
        val epoch = ScreenBackdropSource.lockCardEpoch
        val now = SystemClock.uptimeMillis()
        val bounded = SamplingBudget.scale(view.width, view.height, scale.coerceAtMost(0.5f))
        val requestedWidth = (view.width * bounded).toInt().coerceAtLeast(1)
        val requestedHeight = (view.height * bounded).toInt().coerceAtLeast(1)
        val sameScene = state.surface === surface && state.epoch == epoch
        // The tiny album contrast read must not evict the full-size frame used by glass.
        val width = if (sameScene) maxOf(state.width, requestedWidth) else requestedWidth
        val height = if (sameScene) maxOf(state.height, requestedHeight) else requestedHeight
        if (state.surface !== surface || state.epoch != epoch || state.width != width || state.height != height) {
            state.bitmap = null
            state.surface = surface
            state.epoch = epoch
            state.width = width
            state.height = height
        }
        if (!copyPending && now - state.requestedAt >= FRAME_INTERVAL_MS) {
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val owner = java.lang.ref.WeakReference(view)
            state.requestedAt = now
            copyPending = true
            surfaceState = "requested"
            try {
                PixelCopy.request(surface, output, { result ->
                    copyPending = false
                    if (result == PixelCopy.SUCCESS && owner.get()?.isAttachedToWindow == true &&
                        state.generation == generation && surface.isValid &&
                        ScreenBackdropSource.lockCardEpoch == epoch &&
                        state.width == width && state.height == height &&
                        !ScreenBackdropSource.isUnlockBackdropHeld() &&
                        SystemClock.uptimeMillis() - now < SURFACE_MAX_AGE_MS) {
                        state.bitmap = output
                        state.sampledAt = now
                        state.opaque = (0..4).all { y -> (0..4).all { x ->
                            output.getPixel(x * (width - 1) / 4, y * (height - 1) / 4) ushr 24 == 255
                        } }
                        surfaceState = "fresh"
                    } else {
                        surfaceState = if (result == PixelCopy.SUCCESS) "discarded-old-scene" else "pixel-copy-$result"
                        output.recycle()
                    }
                }, handler)
            } catch (error: RuntimeException) {
                copyPending = false
                surfaceState = error.javaClass.simpleName
                output.recycle()
                throw error
            }
        }
        val age = now - state.sampledAt
        val ageLimit = if (copyPending) SURFACE_IN_FLIGHT_HOLD_MS else SURFACE_MAX_AGE_MS
        return state.bitmap?.takeIf { age in 0 until ageLimit }?.also {
            sampledSurfaceAge = age
        }
    }
}
