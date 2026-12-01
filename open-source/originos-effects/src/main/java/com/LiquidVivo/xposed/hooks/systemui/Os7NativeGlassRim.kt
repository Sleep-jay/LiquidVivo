package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.example.liquidglass.DirectionalRimOverlay
import com.example.liquidglass.GlassRimSettings
import com.example.liquidglass.HookGlassController
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** An additive drawing layer on confirmed native glass hosts. It owns no material. */
internal object Os7NativeGlassRim : View.OnAttachStateChangeListener, View.OnLayoutChangeListener {
    private data class Corners(val tl: Float, val tr: Float, val br: Float, val bl: Float)
    private class MaterialRegion(val frame: Rect = Rect(), var corners: Corners? = null)
    private data class FusionPlate(val frame: RectF, val radius: Float)
    private data class Occluder(val frame: Rect, val corners: Corners, val matrix: Matrix)
    private data class CleanContourMethods(val radius: Method, val path: Method)
    private const val CLEAN_ROOT = "com.vivo.cleanwidget.view.CleanWidgetRootLayout"
    private const val CLEAN_PACKAGE = "com.vivo.widget.cleanspeed"

    private class Binding(view: View) {
        var positions = 0
        var mounted = false
        val drawable = Shadow(view)
    }

    private val bindings = WeakHashMap<View, Binding>()
    private val radii = WeakHashMap<View, Corners>()
    private val materialRegions = WeakHashMap<View, MaterialRegion>()
    private val notificationFrames = WeakHashMap<View, Rect>()
    private val fusionPlates = WeakHashMap<View, List<FusionPlate>>()
    private val closingPopups = WeakHashMap<View, Unit>()
    private val popupReuse = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            closingPopups.remove(view)
            view.removeOnAttachStateChangeListener(this)
        }
        override fun onViewDetachedFromWindow(view: View) {
            fusionPlates.remove(view)
        }
    }
    private val scrollingTypes = WeakHashMap<Class<*>, Boolean>()
    private val cleanContourMethods = WeakHashMap<Class<*>, CleanContourMethods?>()
    private val drawnScenes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    init { GlassRimSettings.addChangeListener { bindings.values.toList().forEach { it.drawable.invalidateSelf() } } }
    @Volatile private var mounts = 0L
    @Volatile private var removals = 0L
    @Volatile private var submitted = 0L
    @Volatile private var last = "not-hit"
    @Volatile private var lensSubmissions = 0L
    @Volatile private var regionChanges = 0L
    @Volatile private var fusionChanges = 0L
    @Volatile private var scrollClipSkips = 0L
    @Volatile private var stackOcclusions = 0L
    @Volatile private var popupCloseSuppressions = 0L
    @Volatile private var workspaceGeometryMisses = 0L
    @Volatile private var workspaceContentDraws = 0L
    @Volatile private var workspacePathDraws = 0L
    @Volatile private var workspaceNativeFallbacks = 0L
    @Volatile private var cleanContourDraws = 0L
    @Volatile private var cleanGeometry = "not-hit"
    @Volatile private var musicOverlayMounts = 0L
    @Volatile private var shortcutLocalMounts = 0L
    @Volatile private var keypadLocalMounts = 0L
    @Volatile private var lockLocalDraws = 0L
    @Volatile private var lockLocalLast = "not-hit"
    var notificationFronts: ((View) -> List<View>)? = null
    var desktopWidgetContent: ((View) -> View?)? = null
    var desktopWidgetPlate: ((View, View) -> View?)? = null
    var folderPreviewDrawable: ((View) -> Drawable?)? = null
    var folderPreviewForBlur: ((View) -> View?)? = null
    private val outlinePathField by lazy {
        runCatching { Outline::class.java.getDeclaredField("mPath").apply {
            check(type == Path::class.java && !java.lang.reflect.Modifier.isStatic(modifiers))
            isAccessible = true
        } }.getOrNull()
    }

    private fun belongsToClosingPopup(view: View): Boolean =
        closingPopups.isNotEmpty() && generateSequence(view) { it.parent as? View }.any(closingPopups::containsKey)

    fun beginLauncherPopupClose(popup: View, fusion: View?) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        for (root in listOfNotNull(popup, fusion)) {
            if (!root.isAttachedToWindow || closingPopups.put(root, Unit) != null) continue
            root.addOnAttachStateChangeListener(popupReuse)
            fusionPlates.remove(root)
            popupCloseSuppressions++
        }
        bindings.forEach { (host, state) ->
            if (belongsToClosingPopup(host)) state.drawable.invalidateSelf()
        }
    }

    fun submit(view: View, position: Int, scene: String) {
        if (position !in 0..7 || Looper.myLooper() != Looper.getMainLooper()) return
        val state = binding(view)
        if (state.drawable.scene != scene) {
            if (Os7LockGlass.usesLocalRim(state.drawable.scene) != Os7LockGlass.usesLocalRim(scene)) unmount(state)
            state.drawable.scene = scene
            state.drawable.syncPosition()
            state.drawable.invalidateSelf()
        }
        state.positions = state.positions or (1 shl position)
        mount(view, state)
    }

    fun isBound(view: View): Boolean = Looper.myLooper() == Looper.getMainLooper() && bindings.containsKey(view)

    fun submitLens(view: View, scene: String) {
        if (Looper.myLooper() != Looper.getMainLooper() || !HookGlassController.hasGlassBackground(view)) return
        val state = binding(view)
        if (state.drawable.lensScene != scene) {
            state.drawable.lensScene = scene
            lensSubmissions++
        }
        mount(view, state)
        state.drawable.invalidateSelf()
    }

    private fun binding(view: View): Binding = bindings[view] ?: Binding(view).also {
        bindings[view] = it
        view.addOnAttachStateChangeListener(this)
        view.addOnLayoutChangeListener(this)
    }

    private fun clearLens(view: View) {
        val state = bindings[view] ?: return
        state.drawable.lensScene = null
        if (state.positions == 0) release(view, state)
    }

    fun clear(view: View, position: Int?) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        if (position != null && position !in 0..7) return
        if (position == null) {
            radii.remove(view)
            materialRegions.remove(view)
            notificationFrames.remove(view)
        }
        val state = bindings[view] ?: return
        state.positions = if (position == null) 0 else state.positions and (1 shl position).inv()
        if (state.positions == 0) fusionPlates.remove(view)
        if (state.positions == 0 && state.drawable.lensScene == null) release(view, state)
        else state.drawable.invalidateSelf()
    }

    private fun release(view: View, state: Binding) {
        unmount(state)
        bindings.remove(view)
        view.removeOnLayoutChangeListener(this)
        view.removeOnAttachStateChangeListener(this)
    }

    fun noteMaterialCorners(view: View, args: List<Any?>) {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        val radius = readCorners(args) ?: return
        val previous = radii.put(view, radius)
        if (previous != radius) bindings[view]?.drawable?.invalidateSelf()
    }

    fun noteNotificationRadius(view: View, top: Float, bottom: Float) {
        noteMaterialCorners(view, listOf(top, top, bottom, bottom))
    }

    fun noteNotificationFrame(view: View, rect: Rect) {
        if (Looper.myLooper() != Looper.getMainLooper() || rect.isEmpty || materialRegions.containsKey(view)) return
        val saved = notificationFrames[view]
        if (saved == rect) return
        if (saved == null) notificationFrames[view] = Rect(rect)
        else saved.set(rect)
        bindings[view]?.drawable?.invalidateSelf()
    }

    fun noteMaterialRegion(view: View, rect: RectF, tl: Float, tr: Float, bl: Float, br: Float) {
        if (Looper.myLooper() != Looper.getMainLooper() ||
            !rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() || !rect.bottom.isFinite()
        ) return
        val corners = readCorners(listOf(tl, tr, bl, br))
        val region = materialRegions.getOrPut(view) { MaterialRegion() }
        val frame = region.frame
        val left = kotlin.math.round(rect.left).toInt()
        val top = kotlin.math.round(rect.top).toInt()
        val right = kotlin.math.round(rect.right).toInt()
        val bottom = kotlin.math.round(rect.bottom).toInt()
        if (frame.left == left && frame.top == top && frame.right == right && frame.bottom == bottom &&
            region.corners == corners) return
        frame.set(left, top, right, bottom)
        region.corners = corners
        regionChanges++
        bindings[view]?.drawable?.invalidateSelf()
    }

    fun noteFusionPlates(view: View, count: Int, values: FloatArray) {
        if (Looper.myLooper() != Looper.getMainLooper() || belongsToClosingPopup(view) ||
            count !in 0..3 || values.size < count * 5) return
        val plates = buildList {
            for (index in 0 until count) {
                val start = index * 5
                val left = values[start]
                val top = values[start + 1]
                val right = values[start + 2]
                val bottom = values[start + 3]
                val radius = values[start + 4]
                if (left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
                    left < right && top < bottom && radius.isFinite() && radius > 0f
                ) add(FusionPlate(RectF(left, top, right, bottom), radius))
            }
        }
        if (fusionPlates[view] != plates) {
            fusionPlates[view] = plates
            fusionChanges++
            bindings[view]?.drawable?.invalidateSelf()
        }
        if (plates.isNotEmpty()) submit(view, 0, "launcher-long-press-fusion")
    }

    private fun readCorners(args: List<Any?>): Corners? {
        if (args.size != 1 && args.size != 4 && args.size != 8) return null
        fun value(index: Int) = (args[index] as? Float)?.takeIf { it.isFinite() && it >= 0f }
        val tl = value(0) ?: return null
        val corners = when (args.size) {
            1 -> Corners(tl, tl, tl, tl)
            // The View material overload takes TL, TR, BL, BR.
            4 -> Corners(tl, value(1) ?: return null, value(3) ?: return null, value(2) ?: return null)
            8 -> {
                val tr = value(2) ?: return null
                val br = value(4) ?: return null
                val bl = value(6) ?: return null
                if (tl != value(1) || tr != value(3) || br != value(5) || bl != value(7)) return null
                Corners(tl, tr, br, bl)
            }
            else -> return null
        }
        return corners
    }

    private fun mount(view: View, state: Binding) {
        if (state.mounted || !view.isAttachedToWindow || !view.isHardwareAccelerated) return
        runCatching {
            state.drawable.mountOn(view)
            state.mounted = true
            mounts++
        }.onFailure {
            runCatching { state.drawable.unmount() }
            last = "mount-failed:${it.javaClass.simpleName}"
        }
    }

    private fun unmount(state: Binding) {
        if (!state.mounted) return
        state.drawable.unmount()
        state.mounted = false
        removals++
    }

    override fun onViewAttachedToWindow(view: View) { bindings[view]?.let { mount(view, it) } }
    override fun onViewDetachedFromWindow(view: View) { bindings[view]?.let(::unmount) }
    override fun onLayoutChange(view: View, l: Int, t: Int, r: Int, b: Int, oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
        bindings[view]?.let {
            mount(view, it)
            it.drawable.syncPosition()
        }
    }

    private class Shadow(view: View) : Drawable(), ViewTreeObserver.OnPreDrawListener {
        var scene = "unknown"
        var lensScene: String? = null
        private val host = WeakReference(view)
        private val rim = DirectionalRimOverlay()
        private val outline = Outline()
        private val overlapPath = Path()
        private val coverRadii = FloatArray(8)
        private var occluders = emptyList<Occluder>()
        private val frame = Rect()
        private val localBounds = Rect()
        private val mappedBounds = RectF()
        private val transform = Matrix()
        private val nextTransform = Matrix()
        private val step = Matrix()
        private val viewport = RectF()
        private val nextViewport = RectF()
        private val layerBounds = RectF()
        private val workspaceFrame = Rect()
        private val workspaceTransform = Matrix()
        private val contentFrame = Rect()
        private val contentTransform = Matrix()
        private val contourBounds = RectF()
        private var readContour: Path? = null
        private var workspaceContourKey: FloatArray? = null
        private var workspaceCorners: Corners? = null
        private var workspaceAlpha = 0
        private var workspaceSource = "not-hit"
        private var cleanContour: Path? = null
        private var cleanWidth = 0
        private var cleanHeight = 0
        private var cleanRadius = 0f
        private var cleanSettingKey: String? = null
        private var cleanSettingRadius = 0f
        private var cleanSettingReadAt = -1000L
        private var overlayHost = WeakReference<View>(null)
        private var tree = WeakReference<ViewTreeObserver>(null)
        private var hostAlpha = 0

        fun mountOn(view: View) {
            if (Os7LockGlass.usesLocalRim(scene)) {
                overlayHost = WeakReference(view)
                syncPosition()
                view.overlay.add(this)
                if (scene == Os7LockGlass.shortcutScene) shortcutLocalMounts++ else keypadLocalMounts++
                return
            }
            val layer = findOverlayHost(view)
            overlayHost = WeakReference(layer)
            if (scene == "control-music" && layer !== view) musicOverlayMounts++
            syncPosition()
            layer.overlay.add(this)
            tree = WeakReference(view.viewTreeObserver.also { it.addOnPreDrawListener(this) })
        }

        fun unmount() {
            tree.get()?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            tree.clear()
            overlayHost.get()?.overlay?.remove(this)
            overlayHost.clear()
        }

        override fun onPreDraw(): Boolean {
            val view = host.get() ?: return true
            if (lensScene != null && !HookGlassController.hasGlassBackground(view)) clearLens(view)
            if (GlassRimSettings.enabled) {
                syncPosition()
                if (scene in notificationScenes) syncOcclusion(view)
                if (scene == "launcherFolder" || scene == "desktopWidget") syncWorkspaceGeometry(view)
            }
            return true
        }

        private fun syncOcclusion(view: View) {
            val layer = overlayHost.get() ?: return
            val fronts = notificationFronts?.let { runCatching { it(view) }.getOrNull() }.orEmpty()
            val next = fronts.mapNotNull { front ->
                if (!front.isAttachedToWindow || !front.isShown || front.alpha <= 0f || front.rootView !== view.rootView)
                    return@mapNotNull null
                val region = materialRegions[front]
                val frame = region?.frame ?: notificationFrames[front] ?: return@mapNotNull null
                val corners = region?.corners ?: radii[front] ?: return@mapNotNull null
                if (frame.isEmpty) return@mapNotNull null
                val mapping = Matrix()
                front.transformMatrixToGlobal(mapping)
                layer.transformMatrixToLocal(mapping)
                mapping.postTranslate(layer.scrollX.toFloat(), layer.scrollY.toFloat())
                Occluder(Rect(frame), corners, mapping)
            }
            if (next != occluders) {
                occluders = next
                if (next.isNotEmpty()) stackOcclusions++
                invalidateSelf()
            }
        }

        private fun clipCoveredRim(canvas: Canvas) {
            for ((frame, corners, matrix) in occluders) {
                val limit = minOf(frame.width(), frame.height()) * 0.5f
                coverRadii[0] = corners.tl.coerceAtMost(limit)
                coverRadii[1] = coverRadii[0]
                coverRadii[2] = corners.tr.coerceAtMost(limit)
                coverRadii[3] = coverRadii[2]
                coverRadii[4] = corners.br.coerceAtMost(limit)
                coverRadii[5] = coverRadii[4]
                coverRadii[6] = corners.bl.coerceAtMost(limit)
                coverRadii[7] = coverRadii[6]
                overlapPath.rewind()
                overlapPath.addRoundRect(frame.left.toFloat(), frame.top.toFloat(), frame.right.toFloat(),
                    frame.bottom.toFloat(), coverRadii, Path.Direction.CW)
                overlapPath.transform(matrix)
                canvas.clipOutPath(overlapPath)
            }
        }

        private fun findOverlayHost(view: View): View {
            val scrollCard = scene in scrollingScenes
            val needsExteriorRoom = scrollCard || scene == "control-music" ||
                scene == "launcherFolder" || scene == "desktopWidget"
            var child = view
            layerBounds.set(-2f, 0f, view.width + 2f, view.height.toFloat())
            repeat(if (needsExteriorRoom) 12 else 3) {
                val parent = child.parent as? ViewGroup ?: return child
                if (needsExteriorRoom) {
                    child.matrix.mapRect(layerBounds)
                    layerBounds.offset((child.left - parent.scrollX).toFloat(), (child.top - parent.scrollY).toFloat())
                    if (layerBounds.left >= 0f && layerBounds.right <= parent.width &&
                        !parent.clipToOutline) return parent
                    child = parent
                    return@repeat
                }
                // Step past flush wrappers, but stay inside the first parent
                // with horizontal room so scrolling and higher clips still apply.
                if (parent.scrollX != 0 || parent.scrollY != 0 ||
                    child.left >= 2 && parent.width - child.right >= 2) return parent
                child = parent
            }
            return child
        }

        private fun isScrollViewport(parent: ViewGroup): Boolean {
            if (parent is android.widget.ScrollView || parent.scrollY != 0) return true
            return scrollingTypes.getOrPut(parent.javaClass) {
                generateSequence<Class<*>>(parent.javaClass) { it.superclass }
                    .takeWhile { it != ViewGroup::class.java }.any {
                        it.name == "androidx.recyclerview.widget.RecyclerView" ||
                            it.name == "androidx.core.widget.NestedScrollView"
                    }
            }
        }

        fun syncPosition() {
            val view = host.get() ?: return
            var layer = overlayHost.get() ?: return
            if (Os7LockGlass.usesLocalRim(scene)) {
                if (localBounds.right != view.width || localBounds.bottom != view.height ||
                    bounds.left != 0 || bounds.top != 0 || bounds.right != view.width || bounds.bottom != view.height) {
                    localBounds.set(0, 0, view.width, view.height)
                    setBounds(0, 0, view.width, view.height)
                }
                return
            }
            val desiredLayer = findOverlayHost(view)
            if (layer !== desiredLayer) {
                layer.overlay.remove(this)
                layer = desiredLayer
                layer.overlay.add(this)
                overlayHost = WeakReference(layer)
                if (scene == "control-music") musicOverlayMounts++
            }
            nextTransform.reset()
            val scrollCard = scene in scrollingScenes
            nextViewport.set(-2f, -2f, view.width + 2f, view.height + 2f)
            var opacity = if (view.isShown) 1f else 0f
            var child = view
            while (child !== layer) {
                val parent = child.parent as? View ?: return
                opacity *= child.alpha
                step.set(child.matrix)
                // The overlay RenderNode already inherits the selected host's own scroll.
                val scrollX = if (parent === layer) 0 else parent.scrollX
                val scrollY = if (parent === layer) 0 else parent.scrollY
                step.postTranslate((child.left - scrollX).toFloat(), (child.top - scrollY).toFloat())
                nextTransform.postConcat(step)
                if (scrollCard) {
                    step.mapRect(nextViewport)
                    if (parent is ViewGroup && isScrollViewport(parent)) {
                        val origin = if (parent === layer) parent.scrollY else 0
                        val top = origin + if (parent.clipToPadding) parent.paddingTop else 0
                        val bottom = origin + parent.height - if (parent.clipToPadding) parent.paddingBottom else 0
                        nextViewport.top = maxOf(nextViewport.top, top.toFloat())
                        nextViewport.bottom = minOf(nextViewport.bottom, bottom.toFloat())
                    }
                }
                child = parent
            }
            val alpha = (opacity * 255f).toInt().coerceIn(0, 255)
            if (alpha == hostAlpha && nextTransform == transform && viewport == nextViewport && localBounds.right == view.width &&
                localBounds.bottom == view.height
            ) return
            // Invalidate the old and new areas when a native animation moves the glass.
            invalidateSelf()
            hostAlpha = alpha
            transform.set(nextTransform)
            viewport.set(nextViewport)
            localBounds.set(0, 0, view.width, view.height)
            mappedBounds.set(-2f, -2f, view.width + 2f, view.height + 2f)
            transform.mapRect(mappedBounds)
            mappedBounds.roundOut(frame)
            setBounds(frame)
            invalidateSelf()
        }

        private fun roundedOutlineRadius(): Float? =
            outline.radius.takeIf { it.isFinite() && it > 0f && outline.getRect(frame) && localBounds.contains(frame) }

        private fun workspaceOutline(view: View, drawable: Drawable? = view.background,
            nativePreview: Boolean = false, allowClip: Boolean = true): Corners? {
            fun readRadius(): Corners? {
                val r = outline.radius
                if (outline.getRect(contentFrame)) {
                    if (!r.isFinite() || r <= 0f || contentFrame.isEmpty ||
                        contentFrame.right <= 0 || contentFrame.bottom <= 0 ||
                        contentFrame.left >= view.width || contentFrame.top >= view.height) return null
                    return Corners(r, r, r, r)
                }
                val path = outlinePathField?.get(outline) as? Path ?: return null
                @Suppress("DEPRECATION")
                if (path.isEmpty || !path.isConvex) return null
                path.computeBounds(contourBounds)
                if (contourBounds.isEmpty || contourBounds.left < -1f || contourBounds.top < -1f ||
                    contourBounds.right > view.width + 1f || contourBounds.bottom > view.height + 1f) return null
                contourBounds.roundOut(contentFrame)
                readContour = path
                return Corners(0f, 0f, 0f, 0f)
            }
            // The visible drawable can have a larger radius than the launcher host's safety clip.
            outline.setEmpty()
            drawable?.takeIf { it.alpha > 0 }?.getOutline(outline)
            readRadius()?.let { return it }
            if (allowClip && (view.clipToOutline || nativePreview)) {
                outline.setEmpty()
                view.outlineProvider?.getOutline(view, outline)
                return readRadius()
            }
            return null
        }

        private fun cleanWidgetOutline(view: View): Corners? {
            if (view.javaClass.name != CLEAN_ROOT || view.width <= 0 || view.height <= 0) return null
            val widget = generateSequence(view.parent as? View) { it.parent as? View }.take(8)
                .filterIsInstance<android.appwidget.AppWidgetHostView>().firstOrNull()
            val provider = widget?.appWidgetInfo?.provider?.takeIf { it.packageName == CLEAN_PACKAGE }
            val key = provider?.className?.let { "$it.widget.radius" }
            val now = android.os.SystemClock.uptimeMillis()
            if (key != cleanSettingKey || now - cleanSettingReadAt >= 1000L) {
                cleanSettingKey = key
                cleanSettingReadAt = now
                cleanSettingRadius = key?.let {
                    runCatching { Settings.Secure.getFloat(view.context.contentResolver, it, 0f) }.getOrDefault(0f)
                } ?: 0f
            }
            val type = view.javaClass
            if (!cleanContourMethods.containsKey(type)) cleanContourMethods[type] = runCatching {
                val loader = checkNotNull(type.classLoader)
                val radius = loader.loadClass("m.e").getDeclaredMethod("f")
                val float = Float::class.javaPrimitiveType!!
                val path = loader.loadClass("com.originui.core.utils.b").getDeclaredMethod("a", float, float, float)
                check(Modifier.isStatic(radius.modifiers) && radius.returnType == float &&
                    Modifier.isStatic(path.modifiers) && path.returnType == Path::class.java)
                radius.isAccessible = true
                path.isAccessible = true
                CleanContourMethods(radius, path)
            }.getOrNull()
            val methods = cleanContourMethods[type]
            val configured = cleanSettingRadius.takeIf { it.isFinite() && it > 0f }
            val radius = configured ?: runCatching { methods?.radius?.invoke(null) as? Float }.getOrNull()
                ?.takeIf { it.isFinite() && it > 0f } ?: run { cleanGeometry = "radius-unavailable"; return null }
            val corners = Corners(radius, radius, radius, radius)
            contentFrame.set(0, 0, view.width, view.height)
            if (cleanWidth != view.width || cleanHeight != view.height || cleanRadius != radius) {
                cleanContour = runCatching {
                    (methods?.path?.invoke(null, view.width.toFloat(), view.height.toFloat(), radius) as? Path)?.let(::Path)
                }.getOrNull()
                cleanWidth = view.width
                cleanHeight = view.height
                cleanRadius = radius
            }
            cleanContour?.let { path ->
                path.computeBounds(contourBounds)
                if (!contourBounds.isEmpty && contourBounds.left >= -1f && contourBounds.top >= -1f &&
                    contourBounds.right <= view.width + 1f && contourBounds.bottom <= view.height + 1f) readContour = path
            }
            cleanGeometry = "source=${if (configured != null) "provider-setting" else "component"} " +
                "size=${view.width}x${view.height} radius=$radius path=${readContour != null}"
            return corners
        }

        private fun syncWorkspaceGeometry(view: View) {
            contentFrame.setEmpty()
            contentTransform.reset()
            readContour = null
            var alpha = 255
            var source = "workspace-plate-unavailable"
            val corners = runCatching {
                if (scene == "launcherFolder") {
                    val peer = folderPreviewForBlur?.invoke(view)
                    if (peer != null && peer.isShown &&
                        bindings[peer]?.drawable?.workspaceSource == "workspace-folder-preview") {
                        source = "workspace-folder-preview-owns-rim"
                        return@runCatching null
                    }
                    val preview = folderPreviewDrawable?.invoke(view)
                    if (preview != null && preview.alpha > 0) {
                        workspaceOutline(view, preview, nativePreview = true)?.let {
                            source = "workspace-folder-preview"
                            return@runCatching it
                        }
                    } else if (preview == null && view.javaClass.name ==
                        "com.bbk.launcher2.folder.ContainerForIconInFolder" && view.background == null) {
                        return@runCatching null
                    }
                }
                if (scene == "desktopWidget") {
                    if (view.javaClass.name == CLEAN_ROOT) {
                        cleanWidgetOutline(view)?.let {
                            source = "workspace-clean-native-contour"
                            return@runCatching it
                        }
                    }
                    val root = runCatching { desktopWidgetContent?.invoke(view) }.getOrNull()
                        ?: (view as? android.appwidget.AppWidgetHostView)?.takeIf { it.childCount == 1 }?.getChildAt(0)
                    val plate = root?.let { desktopWidgetPlate?.invoke(view, it) }
                    for (content in if (plate != null && plate !== root) listOfNotNull(plate, root) else listOfNotNull(root)) {
                        if (content === view || !content.isAttachedToWindow || !content.isShown) continue
                        val clean = runCatching { cleanWidgetOutline(content) }.getOrNull()
                        val clip = clean ?: workspaceOutline(content, allowClip = false)
                            ?: materialRegions[content]?.takeUnless { it.frame.isEmpty }?.let {
                                contentFrame.set(it.frame)
                                it.corners
                            }
                            ?: workspaceOutline(content, drawable = null)
                        if (clip != null && !contentFrame.isEmpty) {
                            if (bindings[content]?.drawable?.let {
                                    it.scene == scene && it.workspaceCorners != null &&
                                        (clean == null || it.workspaceSource == "workspace-clean-native-contour")
                                } == true) {
                                source = "workspace-content-owns-rim"
                                return@runCatching null
                            }
                            content.transformMatrixToGlobal(contentTransform)
                            view.transformMatrixToLocal(contentTransform)
                            alpha = (generateSequence(content) { it.parent as? View }.takeWhile { it !== view }
                                .fold(255f) { value, child -> value * child.alpha }).toInt().coerceIn(0, 255)
                            source = if (clean != null) "workspace-clean-native-contour" else "workspace-widget-content"
                            return@runCatching clip
                        }
                    }
                }
                val region = materialRegions[view]
                if (region != null) {
                    source = if (region.frame.isEmpty) "workspace-material-empty" else "workspace-material-region"
                    contentFrame.set(region.frame)
                    return@runCatching region.corners
                }
                workspaceOutline(view)?.also { source = "workspace-native-outline" }
            }.getOrElse { source = "workspace-outline:${it.javaClass.simpleName}"; null }
            val contour = readContour?.takeIf { corners != null }
            val contourKey = contour?.let { runCatching { it.approximate(.4f) }.getOrNull() }
            val sameContour = workspaceContourKey.contentEquals(contourKey)
            if (!sameContour) {
                rim.setNativeContour(contour.takeIf { contourKey != null }, contourBounds)
                workspaceContourKey = contourKey
            }
            readContour = null
            if (corners == workspaceCorners && contentFrame == workspaceFrame &&
                contentTransform == workspaceTransform && source == workspaceSource && alpha == workspaceAlpha &&
                sameContour) return
            workspaceFrame.set(contentFrame)
            workspaceTransform.set(contentTransform)
            workspaceCorners = corners
            workspaceAlpha = alpha
            workspaceSource = source
            if (corners == null && source != "workspace-content-owns-rim") workspaceGeometryMisses++
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            if (!GlassRimSettings.enabled || !canvas.isHardwareAccelerated) return
            val view = host.get() ?: return
            if (!view.isAttachedToWindow || localBounds.isEmpty) return
            if (Os7LockGlass.usesLocalRim(scene)) {
                drawLockLocalRim(canvas, view)
                return
            }
            if (hostAlpha == 0) return
            if (belongsToClosingPopup(view)) return
            if (scene in scrollingScenes) {
                if (viewport.isEmpty) {
                    scrollClipSkips++
                    return
                }
                val save = canvas.save()
                try {
                    if (canvas.clipRect(viewport)) drawRim(canvas, view)
                } finally { canvas.restoreToCount(save) }
            } else drawRim(canvas, view)
        }

        private fun drawLockLocalRim(canvas: Canvas, view: View) {
            val region = materialRegions[view]
            if (region?.frame?.isEmpty == true) {
                lockLocalLast = "native-region-empty"
                return
            }
            var source = "material-region"
            val corners = if (region != null && localBounds.contains(region.frame) && region.corners != null) {
                frame.set(region.frame)
                region.corners
            } else {
                val radius = runCatching {
                    outline.setEmpty()
                    view.background?.takeIf { it.alpha > 0 }?.getOutline(outline)
                    source = "background-outline"
                    roundedOutlineRadius() ?: run {
                        outline.setEmpty()
                        source = "native-outline"
                        view.outlineProvider?.getOutline(view, outline)
                        roundedOutlineRadius()
                    }
                }.getOrNull()?.takeIf { it > 0f }
                if (radius != null) Corners(radius, radius, radius, radius) else {
                    val shortcutRadius = Os7LockGlass.shortcutClipRadius(view)
                    source = "material-corners"
                    frame.set(localBounds)
                    if (shortcutRadius != null) {
                        source = "shortcut-oval-clip"
                        Corners(shortcutRadius, shortcutRadius, shortcutRadius, shortcutRadius)
                    } else radii[view]
                }
            }
            val drawn = corners != null && maxOf(corners.tl, corners.tr, corners.br, corners.bl) > 0f &&
                rim.drawInsetNativeShadow(canvas, frame, corners.tl, corners.tr, corners.br, corners.bl)
            lockLocalLast = if (drawn) "inset:$source" else "native-contour-unavailable"
            if (drawn) {
                lockLocalDraws++
                submitted++
                drawnScenes.add(scene)
            }
        }

        private fun drawRim(canvas: Canvas, view: View) {
            fusionPlates[view]?.let { plates ->
                val saved = canvas.save()
                try {
                    canvas.concat(transform)
                    for (plate in plates) {
                        val plateSave = canvas.save()
                        try {
                            for (other in plates) {
                                if (other === plate || !RectF.intersects(plate.frame, other.frame)) continue
                                overlapPath.rewind()
                                overlapPath.addRoundRect(other.frame, other.radius, other.radius, Path.Direction.CW)
                                canvas.clipOutPath(overlapPath)
                            }
                            val frame = plate.frame
                            val r = plate.radius
                            if (rim.drawNativeShadow(canvas, frame.left, frame.top, frame.width(), frame.height(),
                                    r, r, r, r, hostAlpha)) {
                                submitted++
                                drawnScenes.add("launcher-long-press-fusion")
                                last = "fusion-plate-frame"
                            }
                        } finally { canvas.restoreToCount(plateSave) }
                    }
                } finally { canvas.restoreToCount(saved) }
                return
            }
            lensScene?.let { route ->
                val radius = HookGlassController.copyBackgroundRimGeometry(view, frame)
                if (radius != null) {
                    val saved = canvas.save()
                    try {
                        canvas.concat(transform)
                        if (rim.drawExteriorShadow(canvas, frame, radius, hostAlpha)) {
                            submitted++
                            drawnScenes.add(route)
                            last = "lens-background-frame"
                        }
                    } finally { canvas.restoreToCount(saved) }
                    return
                }
                if (bindings[view]?.positions == 0) {
                    last = "lens-background-unavailable"
                    return
                }
            }
            val workspace = scene == "launcherFolder" || scene == "desktopWidget"
            if (workspace) {
                last = workspaceSource
                if (workspaceSource == "workspace-folder-preview-owns-rim" ||
                    workspaceSource == "workspace-content-owns-rim" || workspaceSource == "workspace-material-empty") return
                val corners = workspaceCorners
                val path = workspaceContourKey != null
                if (corners != null && !workspaceFrame.isEmpty &&
                    (path || maxOf(corners.tl, corners.tr, corners.br, corners.bl) > 0f)) {
                    val save = canvas.save()
                    try {
                        canvas.concat(transform)
                        canvas.concat(workspaceTransform)
                        val frameAlpha = hostAlpha * workspaceAlpha / 255
                        val pathDrawn = path && rim.drawNativeContour(canvas, frameAlpha)
                        val drawn = pathDrawn || (maxOf(corners.tl, corners.tr, corners.br, corners.bl) > 0f &&
                            rim.drawNativeShadow(canvas, workspaceFrame.left.toFloat(), workspaceFrame.top.toFloat(),
                            workspaceFrame.width().toFloat(), workspaceFrame.height().toFloat(),
                            corners.tl, corners.tr, corners.br, corners.bl, frameAlpha))
                        if (drawn) {
                            submitted++
                            if (pathDrawn) workspacePathDraws++
                            drawnScenes.add(scene)
                            if (workspaceSource == "workspace-widget-content") workspaceContentDraws++
                            if (workspaceSource == "workspace-clean-native-contour") cleanContourDraws++
                            return
                        }
                    } finally {
                        canvas.restoreToCount(save)
                    }
                }
            }
            val region = materialRegions[view]
            if (region == null && scene == "desktopSearchButton") {
                last = "indicator-region-unavailable"
                return
            }
            val notificationFrame = region?.frame ?: notificationFrames[view]
            if (notificationFrame != null && (notificationFrame.isEmpty ||
                    !android.graphics.Rect.intersects(localBounds, notificationFrame))) {
                last = "material-region-empty"
                return
            }
            val materialCorners = if (region != null) region.corners else radii[view]
            val useNotificationFrame = notificationFrame != null && materialCorners != null
            val nativeRadius = if (useNotificationFrame) null else runCatching {
                outline.setEmpty()
                view.outlineProvider?.getOutline(view, outline)
                roundedOutlineRadius() ?: run {
                    outline.setEmpty()
                    view.background?.getOutline(outline)
                    roundedOutlineRadius()
                }
            }.getOrNull()
            val corners = if (nativeRadius == null) materialCorners?.takeIf {
                notificationFrame != null || scene !in notificationScenes
            }?.also { frame.set(notificationFrame ?: localBounds) } else null
            if (nativeRadius != null && notificationFrame != null) frame.set(notificationFrame)
            val maxRadius = nativeRadius ?: corners?.let { maxOf(it.tl, it.tr, it.br, it.bl) }
            if (maxRadius == null || maxRadius <= 0f || frame.isEmpty) {
                last = "native-rounded-outline-unavailable"
                return
            }
            val left = frame.left.toFloat()
            val top = frame.top.toFloat()
            val width = frame.width().toFloat()
            val height = frame.height().toFloat()
            val saved = canvas.save()
            val drawn = try {
                if (scene in notificationScenes) clipCoveredRim(canvas)
                canvas.concat(transform)
                if (corners == null) rim.drawNativeShadow(canvas, left, top, width, height,
                    maxRadius, maxRadius, maxRadius, maxRadius, hostAlpha)
                else rim.drawNativeShadow(canvas, left, top, width, height,
                    corners.tl, corners.tr, corners.br, corners.bl, hostAlpha)
            } finally {
                canvas.restoreToCount(saved)
            }
            if (drawn) {
                submitted++
                if (workspace) workspaceNativeFallbacks++
                if (scene !in drawnScenes) drawnScenes.add(scene)
                last = when {
                    region != null -> "material-region"
                    notificationFrame != null -> "notification-drawable-frame"
                    nativeRadius != null -> "outline"
                    else -> "material-radius"
                }
            } else last = "draw-unavailable"
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated by Android")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private val notificationScenes = setOf("notifications", "lock-notification", "notification-popup")
    private val scrollingScenes = setOf("homeSearch", "hiboardWidget")

    fun diagnosticState() = "enabled=${GlassRimSettings.enabled} mounts=$mounts removals=$removals submitted=$submitted lensBindings=$lensSubmissions materialRegionChanges=$regionChanges fusionChanges=$fusionChanges scrollClipSkips=$scrollClipSkips stackOcclusions=$stackOcclusions workspaceContentResolver=${desktopWidgetContent != null} folderPreviewResolver=${folderPreviewDrawable != null} workspaceContentDraws=$workspaceContentDraws workspacePathDraws=$workspacePathDraws workspaceNativeFallbacks=$workspaceNativeFallbacks cleanContourDraws=$cleanContourDraws cleanGeometry={$cleanGeometry} workspaceGeometryMisses=$workspaceGeometryMisses musicOverlayMounts=$musicOverlayMounts popupCloseSuppressions=$popupCloseSuppressions shortcutLocalMounts=$shortcutLocalMounts keypadLocalMounts=$keypadLocalMounts lockLocalDraws=$lockLocalDraws lockLocalLast=$lockLocalLast scenes=${drawnScenes.sorted()} last=$last renderVerified=false"
}
