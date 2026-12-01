package com.LiquidVivo.xposed.hooks.launcher

import android.content.SharedPreferences
import android.graphics.Outline
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewOutlineProvider
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.lang.ref.WeakReference

/** Symbols verified against the connected device's launcher 16.0.0.717. */
object FolderGlassController {
    private var installState = "not-started"
    fun diagnosticState(): String = "install=$installState prefsListenerBound=${listener != null} folders=$iconsEnabled panel=$panelEnabled dock=$dockEnabled dockBlur=$dockBlur dockBlurSource=${if (dockBlurOverride == null) "shared-default" else "dock"} dockBlurApplications=$dockBlurApplications dockBlurLastApplied=$dockBlurLastApplied menu=$menuEnabled search=$searchEnabled searchButtonBlur=$searchButtonBlur searchButtonBlurOverride=$searchButtonBlurOverride searchButtonBlurApplications=$searchButtonBlurApplications searchButtonBlurLastApplied=$searchButtonBlurLastApplied desktopPageDotSkips=$desktopPageDotSkips menuSceneBlur=$menuSceneBlur menuCardBlur=$menuCardBlur hosts=${hosts.size} watched=${watched.size} changing=$changing desktopFolderMotionInvalidations=$desktopFolderMotionInvalidations desktopFolderOffscreenSkips=$desktopFolderOffscreenSkips desktopFolderBackdropInvalidations=$desktopFolderBackdropInvalidations continuityPolicy=sample-origin-publication-v2"
    const val KEY_ICONS = "enable_launcher_folder_glass"
    const val KEY_PANEL = "enable_launcher_folder_panel_glass"
    const val KEY_DOCK = "enable_launcher_dock_glass"
    const val KEY_DOCK_BLUR = "launcher_dock_blur_px"
    const val KEY_MENU = "enable_launcher_menu_glass"
    const val KEY_SEARCH = "enable_launcher_search_glass"
    const val KEY_SEARCH_BUTTON_BLUR = "launcher_search_button_blur_px"
    const val KEY_MENU_SCENE_BLUR = "launcher_menu_scene_blur_percent"
    const val KEY_CARD_BLUR = "launcher_card_blur_px"
    const val KEY_MENU_CARD_BLUR = "launcher_menu_card_blur_px"
    const val KEY_MENU_TINT = "launcher_menu_tint_percent"
    const val KEY_MENU_TRANSPARENCY = "launcher_menu_transparency_percent"
    private val POPUP_BLUR get() = if (legacy15) "com.bbk.launcher2.popup.PopupBgBlurView" else "com.bbk.launcher2.launcherBasic.popup.PopupBgBlurView"
    private val MENU get() = if (legacy15) "com.bbk.launcher2.shortcuts.CustomDeepShortcutView" else "com.bbk.launcher2.launcherBasic.shortcut.CustomDeepShortcutView"
    private var desktopPageDotSkips = 0L
    private fun hideDesktopPageDots(view: View): Boolean {
        if (!searchEnabled || !com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.SEARCH))
            return false
        val name = view.javaClass.name
        if (name != "com.bbk.launcher2.ui.indicator.CountIndicator" &&
            name != "com.bbk.launcher2.ui.indicator.ScrollIndicator") return false
        var parent = view.parent as? View
        repeat(8) {
            val owner = parent ?: return false
            if (owner.javaClass.name == "com.bbk.launcher2.ui.indicator.SliderIndicator") {
                val resources = owner.resources
                val folder = resources.getIdentifier("folder_indicator", "id", "com.bbk.launcher2")
                if (folder != 0 && owner.id == folder) return false
                val search = resources.getIdentifier("indicator_search_layout", "id", "com.bbk.launcher2")
                return search != 0 && owner.findViewById<View>(search)?.javaClass?.name == SEARCH
            }
            parent = owner.parent as? View
        }
        return false
    }

    private const val SEARCH = "com.bbk.launcher2.ui.indicator.IndicatorSearchView"
    private const val DOCK = "com.bbk.launcher2.ui.hotseat.NinePatchInsideBlurView"
    private const val DOCK15 = "com.bbk.launcher2.ui.hotseat.HotseatBlurView"
    private fun isDock(view: View) = view.javaClass.name == DOCK || view.javaClass.name == DOCK15
    private var legacy15 = false
    private const val DRAG = "com.bbk.launcher2.ui.dragndrop.j"
    private const val PREVIEW = "com.bbk.launcher2.ui.originfolder.ContainerForPreviewInFolder"
    private const val PREVIEW_ANIM = "com.bbk.launcher2.ui.originfolder.OriginFolderCustomItemIcon"
    private const val SMALL = "com.bbk.launcher2.ui.folder.FolderIcon"
    private const val ORIGIN = "com.bbk.launcher2.ui.originfolder.ContainerForIconInFolder"
    private const val ORIGIN_BLUR = "com.bbk.launcher2.ui.originfolder.OriginFolderIconBlurView"
    private const val TAG = "LiquidVivoFolders"
    private enum class Kind { SMALL, ORIGIN, ORIGIN_BLUR, ORIGIN_MORPH, PANEL, DOCK, DRAG, PREVIEW, PREVIEW_ANIM, MENU, SEARCH, TIP }
    // Only background-only bitmaps emitted by the ROM's two inner-preview
    // animation factories. Other CustomItemIcons contain app icons: preserve them.
    private val previewAnimationBitmaps = java.util.Collections.synchronizedMap(
        WeakHashMap<android.graphics.Bitmap, NativeGeometry>())
    private val previewAnimationShapes = WeakHashMap<View, NativeGeometry>()
    private val hosts = WeakHashMap<View, Kind>()
    private val watched = WeakHashMap<View, Boolean>()
    private val pendingFolderRoots = WeakHashMap<View, Boolean>()
    private val folderDiscoveryRetryAt = WeakHashMap<View, Long>()
    private val folderRootWatches = WeakHashMap<View, FolderRootWatch>()
    private data class Recovery(var width: Int, var height: Int, var attempts: Int = 0,
        var nextAt: Long = 0L, var busy: Boolean = false, var stopped: Boolean = false,
        var reason: String = "not-attempted")
    private val recovery = WeakHashMap<View, Recovery>()
    private var recoveryAttempts = 0L
    private var recoveryDefers = 0L
    private var recoveryStops = 0L
    private var recoveryLastMs = 0L
    private var recoveryMaxMs = 0L


    /** Keep discovery alive through asynchronous model/preview binding. */
    private class FolderRootWatch(root: View) : View.OnAttachStateChangeListener,
        android.view.ViewTreeObserver.OnGlobalLayoutListener,
        android.view.ViewTreeObserver.OnPreDrawListener {
        private val rootRef = WeakReference(root)
        private var observer: android.view.ViewTreeObserver? = null
        private var dirty = true
        private var lastScanAt = -250L
        private var warmUntil = android.os.SystemClock.uptimeMillis() + 10_000L
        private var folders = emptyList<WeakReference<View>>()
        private var startupRetryPosted = false
        private val startupRetry = Runnable {
            startupRetryPosted = false
            val root = rootRef.get()
            if (root != null && root.isAttachedToWindow && observer?.isAlive == true &&
                android.os.SystemClock.uptimeMillis() < warmUntil && iconsEnabled &&
                com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS)) {
                // Geometry can become ready without a new layout or invalidation.
                // Wake one pre-draw, bounded to this startup window; never keep
                // polling a settled launcher for the life of the process.
                root.invalidate()
            }
        }

        fun bind() {
            val root = rootRef.get() ?: return
            val next = root.viewTreeObserver
            if (!next.isAlive || next === observer) return
            unbind()
            observer = next
            next.addOnGlobalLayoutListener(this)
            next.addOnPreDrawListener(this)
            dirty = true
            warmUntil = android.os.SystemClock.uptimeMillis() + 10_000L
        }

        private fun unbind() {
            observer?.takeIf { it.isAlive }?.let {
                it.removeOnGlobalLayoutListener(this)
                it.removeOnPreDrawListener(this)
            }
            observer = null
        }

        override fun onViewAttachedToWindow(v: View) = bind()
        override fun onViewDetachedFromWindow(v: View) {
            unbind()
            folders = emptyList()
            v.removeCallbacks(startupRetry)
            startupRetryPosted = false
            dirty = true
        }
        override fun onGlobalLayout() { dirty = true }

        override fun onPreDraw(): Boolean {
            if (changing || HookGlassController.isBackdropRecording() || !iconsEnabled ||
                !com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS)) return true
            val root = rootRef.get()?.takeIf { it.isAttachedToWindow } ?: return true
            val now = android.os.SystemClock.uptimeMillis()
            // No perpetual tree walk/frame timer. During startup the ROM may
            // publish a preview without changing bounds; afterwards layout events
            // discover new folders and only known missing plates are retried.
            if ((dirty || now < warmUntil) && now - lastScanAt >= 250L) {
                dirty = false
                lastScanAt = now
                val found = ArrayList<WeakReference<View>>()
                val queue = ArrayDeque<View>()
                queue.add(root)
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 4096) {
                    val part = queue.removeFirst()
                    if (runCatching { stationaryFolderKind(part) }.getOrNull() != null) found.add(WeakReference(part))
                    if (part is android.view.ViewGroup) for (i in 0 until part.childCount) {
                        if (queue.size < 4096) queue.add(part.getChildAt(i))
                    }
                }
                folders = found
            }
            folders.forEach { reference ->
                val folder = reference.get() ?: return@forEach
                if (!folder.isAttachedToWindow || !folder.isShown || folder.width <= 0 || folder.height <= 0 ||
                    HookGlassController.hasGlassBackground(folder) || now < (folderDiscoveryRetryAt[folder] ?: 0L)) return@forEach
                val kind = runCatching { stationaryFolderKind(folder) }.getOrNull() ?: return@forEach
                folderDiscoveryRetryAt[folder] = now + 120L
                runCatching { update(folder, kind) }.onFailure {
                    folderProbe(folder, kind, "predraw-recovery-${it.javaClass.simpleName}")
                }
            }
            if (!startupRetryPosted && now < warmUntil && (folders.isEmpty() || folders.any {
                    it.get()?.let { folder -> folder.isShown && !HookGlassController.hasGlassBackground(folder) && recovery[folder]?.stopped != true } == true
                })) {
                startupRetryPosted = root.postDelayed(startupRetry, 250L)
            }
            return true
        }
    }
    private val previewCapabilities = WeakHashMap<Class<*>, Boolean>()
    private var previewShapeSource = "not-read"
    private var previewShapeReads = 0L
    private var previewShapeMisses = 0L
    private var previewBackgroundEvents = 0L
    // Public semantic APIs, not ROM version numbers or obfuscated owner classes.
    private fun isInnerFolderPreview(view: View): Boolean {
        val type = view.javaClass
        if (!type.name.startsWith("com.bbk.launcher2.")) return false
        return previewCapabilities.getOrPut(type) {
            runCatching {
                val background = type.getMethod("getBackgroundPreviewDrawable")
                val owner = type.getMethod("getOriginFolderPreview")
                Drawable::class.java.isAssignableFrom(background.returnType) &&
                    View::class.java.isAssignableFrom(owner.returnType)
            }.getOrDefault(false)
        }
    }

    private fun innerPreviewGeometry(view: View): NativeGeometry? {
        previewShapeReads++
        val background = runCatching { call(view, "getBackgroundPreviewDrawable") as? Drawable }.getOrNull()
        // Read the ROM drawable, never our installed glass outline: that would
        // feed an old radius back into geometry after theme/layout changes.
        val shape = background?.let { drawable -> runCatching {
            val outline = Outline()
            drawable.getOutline(outline)
            val bounds = Rect()
            if (outline.getRect(bounds) && !bounds.isEmpty && outline.radius.isFinite() &&
                outline.radius > 0f && bounds.left >= 0 && bounds.top >= 0 &&
                bounds.right <= view.width && bounds.bottom <= view.height) {
                previewShapeSource = "native-preview-drawable-outline"
                NativeGeometry(bounds, outline.radius)
            } else null
        }.getOrNull() }
        if (shape != null) return shape
        // Some implementations publish the shape through a custom view provider.
        if (view.outlineProvider !== ViewOutlineProvider.BACKGROUND) {
            nativeOutlineGeometry(view)?.let {
                previewShapeSource = "native-custom-view-outline"
                return it
            }
        }
        val ratio = runCatching { previewCornerRatio?.invoke() }.getOrNull()
        if (ratio != null && ratio.isFinite() && ratio > 0f && ratio <= 0.5f) {
            previewShapeSource = "native-corner-interface"
            return NativeGeometry(Rect(0, 0, view.width, view.height), view.width * ratio)
        }
        previewShapeMisses++
        previewShapeSource = "unavailable-preserve-native"
        return null
    }

    private fun stationaryFolderKind(view: View): Kind? = when (view.javaClass.name) {
        SMALL -> Kind.SMALL
        ORIGIN -> Kind.ORIGIN
        ORIGIN_BLUR -> Kind.ORIGIN_BLUR
        PREVIEW -> Kind.PREVIEW
        PREVIEW_ANIM -> if (previewAnimationShapes.containsKey(view)) Kind.PREVIEW_ANIM else null
        else -> if (isInnerFolderPreview(view)) Kind.PREVIEW else if (view.javaClass == View::class.java && originMorphOwner?.invoke(view) != null) Kind.ORIGIN_MORPH else null
    }

    /** Resume can reuse an already recorded Home tree without another attach/layout. */
    private fun discoverFolderRoot(root: View) {
        val watch = folderRootWatches.getOrPut(root) {
            FolderRootWatch(root).also { root.addOnAttachStateChangeListener(it) }
        }
        watch.bind()
        if (pendingFolderRoots.put(root, true) != null) return
        val reference = WeakReference(root)
        root.post {
            val current = reference.get() ?: return@post
            pendingFolderRoots.remove(current)
            if (!current.isAttachedToWindow) return@post
            val queue = ArrayDeque<View>()
            queue.add(current)
            var visited = 0
            while (queue.isNotEmpty() && visited++ < 4096) {
                val view = queue.removeFirst()
                stationaryFolderKind(view)?.let { kind ->
                    if (!HookGlassController.hasGlassBackground(view)) runCatching { update(view, kind) }
                }
                if (view is android.view.ViewGroup) {
                    for (i in 0 until view.childCount) {
                        if (queue.size < 4096) queue.add(view.getChildAt(i))
                    }
                }
            }
        }
    }
    private data class NativeGeometry(val bounds: Rect, val radius: Float)
    /** Use only a measured ROM outline when obfuscated geometry adapters differ. */
    private fun nativeOutlineGeometry(view: View): NativeGeometry? = runCatching {
        val outline = Outline()
        view.outlineProvider?.getOutline(view, outline)
        val rect = Rect()
        val radius = outline.radius
        if (!outline.getRect(rect) || rect.isEmpty || !radius.isFinite() || radius <= 0f ||
            rect.left < 0 || rect.top < 0 || rect.right > view.width || rect.bottom > view.height) null
        else NativeGeometry(rect, radius)
    }.getOrNull()
    private val nativeGeometry = WeakHashMap<View, NativeGeometry>()
    private val movingFolderObservers = WeakHashMap<View, Boolean>()
    private var desktopFolderMotionInvalidations = 0L
    private var desktopFolderOffscreenSkips = 0L
    private var desktopFolderBackdropInvalidations = 0L
    private var desktopFolderOutlineReads = 0L
    private var desktopFolderOutlineReuses = 0L
    /** Parent page transforms can change after Choreographer callbacks, before recording. */
    private fun followFolderScreenPosition(view: View, desktopIcon: Boolean) {
        if (movingFolderObservers.put(view, true) != null) return
        val reference = WeakReference(view)
        val visibleBounds = Rect()
        val position = FloatArray(2)
        val previous = FloatArray(9) { Float.NaN }
        val values = FloatArray(9)
        val matrix = android.graphics.Matrix()
        var previousRevision = -1L
        val screenPosition = IntArray(2)
        var previousX = Int.MIN_VALUE
        var previousY = Int.MIN_VALUE
        var observer: android.view.ViewTreeObserver? = null
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            val host = reference.get()
            if (host != null && host.isShown && HookGlassController.isGlassHost(host) &&
                (!desktopIcon || host.getGlobalVisibleRect(visibleBounds))) {
                val moved = if (desktopIcon) {
                    // Desktop plates sample an integer screen origin. Focus or
                    // scale alone does not change that input.
                    host.getLocationOnScreen(screenPosition)
                    val changed = screenPosition[0] != previousX || screenPosition[1] != previousY
                    previousX = screenPosition[0]
                    previousY = screenPosition[1]
                    changed
                } else {
                    matrix.reset()
                    host.transformMatrixToGlobal(matrix)
                    matrix.getValues(values)
                    !values.contentEquals(previous)
                }
                val revision = HookGlassController.homeBackdropRevision()
                val published = revision != previousRevision
                val repair = HookGlassController.consumeHomeRecordingRepair(host)
                previousRevision = revision
                if (moved || published || repair) {
                    if (!desktopIcon) values.copyInto(previous)
                    // Invalidate the cached View recording, not the wallpaper capture.
                    host.invalidate()
                    if (desktopIcon) {
                        if (moved) desktopFolderMotionInvalidations++
                        if (published || repair) desktopFolderBackdropInvalidations++
                    }
                    position[0] = 0f; position[1] = 0f
                    HookGlassController.recordComposition("folder-motion:${host.javaClass.name}") {
                        if (desktopIcon) {
                            position[0] = previousX.toFloat()
                            position[1] = previousY.toFloat()
                        } else matrix.mapPoints(position)
                        "globalOrigin=${position.joinToString()} size=${host.width}x${host.height} bgSelf=${HookGlassController.hasGlassBackground(host)}"
                    }
                }
            } else if (desktopIcon) {
                desktopFolderOffscreenSkips++
            }
            true
        }
        fun register(host: View) {
            val next = host.viewTreeObserver
            if (observer === next) return
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
            observer = next
            next.addOnPreDrawListener(listener)
            previous.fill(Float.NaN)
            previousX = Int.MIN_VALUE
            previousY = Int.MIN_VALUE
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = register(v)
            override fun onViewDetachedFromWindow(v: View) {
                observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
                observer = null
            }
        })
        if (view.isAttachedToWindow) register(view)
    }
    private var originOutlineSites = 0
    private var originOutlineHits = 0L
    private var originOutlineRejects = 0L
    private var originOutlineLast = "not-hit"
    private var originShapeAdapterState = "not-initialized"
    private val originShapeReports = WeakHashMap<View, String>()
    private val folderProbeTimes = LinkedHashMap<String, Long>()
    private var previewCompositionSites = "not-initialized"
    private val previewComposeCalls = java.util.concurrent.atomic.AtomicLong()
    private val previewComposeWithPlate = java.util.concurrent.atomic.AtomicLong()
    private val nativeFolderDrawablePublications = java.util.concurrent.atomic.AtomicLong()
    private var nativeFolderDrawableSite = "not-resolved"
    private val previewPlateSkips = java.util.concurrent.atomic.AtomicLong()
    private var titleBackgroundSites = "not-resolved"
    private val titleBackgroundCalls = java.util.concurrent.atomic.AtomicLong()
    private val titleBackgroundPlateSkips = java.util.concurrent.atomic.AtomicLong()
    private var componentGeometryStage = "not-initialized"
    private var componentPlateSite = "not-resolved"
    private var componentGeometryFailure = "none"
    private var componentGeometryReads = 0L
    private var componentGeometryHits = 0L
    private var componentGeometryPublications = 0L
    private var componentGeometryLast = "not-hit"
    fun componentGeometryDiagnosticState(): String =
        "process=${android.app.Application.getProcessName()} build=${com.LiquidVivo.BuildConfig.VERSION_CODE} stage=$componentGeometryStage componentPlate=$componentPlateSite previewComposition=$previewCompositionSites composeCalls=${previewComposeCalls.get()} composeWithPlate=${previewComposeWithPlate.get()} nativeDrawableSite=$nativeFolderDrawableSite nativeDrawablePublications=${nativeFolderDrawablePublications.get()} plateSkips=${previewPlateSkips.get()} titleBackgroundPolicy=native-plate-only-v2 titleBackgroundSites=$titleBackgroundSites titleBackgroundCalls=${titleBackgroundCalls.get()} titleBackgroundPlateSkips=${titleBackgroundPlateSkips.get()} failure=$componentGeometryFailure reads=$componentGeometryReads hits=$componentGeometryHits publications=$componentGeometryPublications last={$componentGeometryLast} renderVerified=false"

    private val folderProbeLatest = LinkedHashMap<String, String>()
    fun folderDiagnosticState(): String = synchronized(folderProbeLatest) {
        "desktopFolderOutlineReads=$desktopFolderOutlineReads desktopFolderOutlineReuses=$desktopFolderOutlineReuses\n" +
        "innerPreview={policy=native-outline-capability-v1 shape=$previewShapeSource reads=$previewShapeReads misses=$previewShapeMisses backgroundEvents=$previewBackgroundEvents} originOutline={sites=$originOutlineSites hits=$originOutlineHits rejects=$originOutlineRejects last=$originOutlineLast} originShapeAdapter=$originShapeAdapterState reentryPolicy=query-safe-v1 observerReentrySkips=$observerReentrySkips updateReentrySkips=$updateReentrySkips recoveryPolicy=bounded6-backoff-v1 attempts=$recoveryAttempts defers=$recoveryDefers stops=$recoveryStops lastMs=$recoveryLastMs maxMs=$recoveryMaxMs pending=${recovery.size} stopped=${recovery.values.count { it.stopped }} reasons=${recovery.values.map { it.reason }.distinct().take(8)} originGeometryAdapterReady=${originFolderGeometry != null} geometryAdapterReady=${smallFolderGeometry != null} clearMaterialReady=${clearMaterial != null} legacy15=$legacy15\n" + folderProbeLatest.values.joinToString("\n")
    }
    /** Main-thread probes: no labels, icon pixels, application lists or strong View references. */
    private fun folderProbe(view: View, kind: Kind, reason: String, tree: Boolean = false) {
        if (kind !in setOf(Kind.SMALL, Kind.ORIGIN, Kind.ORIGIN_BLUR, Kind.ORIGIN_MORPH, Kind.PANEL, Kind.PREVIEW)) return
        recovery[view]?.reason = reason
        val key = "$kind:$reason"
        val now = android.os.SystemClock.uptimeMillis()
        if (now - (folderProbeTimes[key] ?: -5000L) < 5000L) return
        if (folderProbeTimes.size >= 32 && key !in folderProbeTimes) folderProbeTimes.remove(folderProbeTimes.keys.first())
        folderProbeTimes[key] = now
        val detail = runCatching {
            // Optional ROM methods must not abort the entire diagnostic snapshot.
            fun optional(name: String): Any? = runCatching { call(view, name) }.getOrNull()
            val out = StringBuilder("uptime=$now kind=$kind reason=$reason cls=${view.javaClass.name} size=${view.width}x${view.height} shown=${view.isShown} alpha=${view.alpha} glassHost=${HookGlassController.isGlassHost(view)} glassBackground=${HookGlassController.hasGlassBackground(view)} native=${nativeGeometry[view]} outline=${nativeOutlineGeometry(view)} eligibility=not-invoked-by-probe colorIndex=${optional("getFolderColorIndex")} icon=${(optional("getIconDrawable") as? Drawable)?.let { "${it.javaClass.name}:${it.intrinsicWidth}x${it.intrinsicHeight}" }}")
            // Observe content without querying ROM eligibility or rebuilding previews.
            // A mounted plate is not evidence that launcher icons finished binding.
            val group = view as? android.view.ViewGroup
            out.append(" contentPolicy=native-preview-preserved visibility=").append(view.visibility)
                .append(" attached=").append(view.isAttachedToWindow)
                .append(" childCount=").append(group?.childCount ?: -1)
            if (group != null) {
                var visible = 0
                var transparent = 0
                val limit = minOf(group.childCount, 64)
                for (index in 0 until limit) {
                    val child = group.getChildAt(index) ?: continue
                    if (child.visibility == View.VISIBLE) visible++
                    if (child.alpha <= 0f) transparent++
                }
                out.append(" childSample=").append(limit)
                    .append(" visibleChildren=").append(visible)
                    .append(" zeroAlphaChildren=").append(transparent)
                    .append(" childrenTruncated=").append(group.childCount > limit)
            }
            if (kind == Kind.PREVIEW) out.append(" previewShape=").append(previewShapeSource)
            if (tree) {
                if (kind == Kind.ORIGIN) out.append(" shapeRead=").append(originShapeReports[view] ?: "not-read")
                val span = optional("getCellAndSpan")
                out.append(" spanClass=${span?.javaClass?.name} spanFields=").append(span?.javaClass?.declaredFields?.take(16)?.joinToString { "${it.name}:${it.type.simpleName}" })
                out.append(" methods=").append(view.javaClass.methods.filter { it.parameterCount == 0 && (it.name.contains("Folder") || it.name.contains("Icon") || it.name.contains("Round") || it.name.contains("Span")) }.take(24).joinToString { "${it.name}:${it.returnType.simpleName}" })
                val queue = ArrayDeque<Pair<View, Int>>()
                queue.add(view to 0)
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 32) {
                    val (part, depth) = queue.removeFirst()
                    val id = runCatching { part.resources.getResourceEntryName(part.id) }.getOrNull()
                    out.append("\nnode depth=$depth cls=${part.javaClass.name} id=$id size=${part.width}x${part.height} pos=${part.left},${part.top} visible=${part.visibility} bg=${part.background?.javaClass?.name} outline=${nativeOutlineGeometry(part)}")
                    if (depth < 4 && part is android.view.ViewGroup) for (index in 0 until minOf(part.childCount, 16)) {
                        if (queue.size < 32) queue.add(part.getChildAt(index) to depth + 1)
                    }
                }
                if (queue.isNotEmpty()) out.append("\ntreeTruncated=true")
            }
            out.toString().take(4000)
        }.getOrElse { "uptime=$now kind=$kind reason=$reason probeError=${it.javaClass.simpleName}" }
        synchronized(folderProbeLatest) {
            folderProbeLatest.remove(key)
            folderProbeLatest[key] = detail
            while (folderProbeLatest.size > 16 || folderProbeLatest.values.sumOf { it.length } > 12000) folderProbeLatest.remove(folderProbeLatest.keys.first())
        }
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-decision-$key", "[folder-decision] $detail")
    }
    private val panelFills15 = WeakHashMap<View, List<WeakReference<View>>>()
    private val panelOriginalFills15 = WeakHashMap<View, Drawable>()
    private val main = Handler(Looper.getMainLooper())
    // Query methods can synchronously enter other hooked ROM methods. Guard the
    // complete observation/update, including eligibility and geometry reads.
    private val observingFolder = ThreadLocal<Boolean>()
    private val updatingFolder = ThreadLocal<Boolean>()
    private var observerReentrySkips = 0L
    private var updateReentrySkips = 0L
    private var changing = false
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var iconsEnabled = true
    private var panelEnabled = true
    private var dockEnabled = true
    private var sharedCardBlur = 0
    private var dockBlurOverride: Int? = null
    private var dockBlurApplications = 0L
    private var dockBlurLastApplied: Int? = null
    private val dockBlur get() = dockBlurOverride ?: sharedCardBlur
    private var searchButtonBlurOverride: Int? = null
    private val searchButtonBlur get() = searchButtonBlurOverride ?: sharedCardBlur
    private var searchButtonBlurApplications = 0L
    private var searchButtonBlurLastApplied: Int? = null
    private var menuEnabled = true
    private var searchEnabled = true
    private var menuSceneBlur = 100
    private var menuCardBlur = 0f
    private var menuTint = 100
    private var menuTransparency = 0
    private var menuBodyApplied: String? = null
    private var menuSceneRadiusApplied: Float? = null
    fun menuBodyDiagnosticState() = "tint=$menuTint transparency=$menuTransparency last=${menuBodyApplied ?: "not-applied"} sceneBlur=$menuSceneBlur lastSceneRadius=$menuSceneRadiusApplied renderVerified=false"
    private var applyingPopupBlur = false
    private val popupBlurRadii = WeakHashMap<View, Float>()
    private val menuTextSamples = WeakHashMap<View, Long>()
    private val originalTextColors = WeakHashMap<android.widget.TextView, android.content.res.ColorStateList>()

    private data class IconTint(val tint: android.content.res.ColorStateList?, val filter: android.graphics.ColorFilter?)
    private val originalIconTints = WeakHashMap<android.widget.ImageView, IconTint>()

    private val systemShortcutRows = WeakHashMap<View, Boolean>()
    private val systemIconForegrounds = WeakHashMap<android.widget.ImageView, Int>()
    private val blackIconFilter = android.graphics.PorterDuffColorFilter(android.graphics.Color.BLACK, android.graphics.PorterDuff.Mode.SRC_IN)
    private val whiteIconFilter = android.graphics.PorterDuffColorFilter(android.graphics.Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
    private val iconNightSetter by lazy {
        runCatching { View::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val canvasNightSetter by lazy {
        runCatching { Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private fun isSystemShortcutIcon(view: View): Boolean {
        val id = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        if (id !in setOf("bubbleItem_icon_first", "bubbleItem_icon_other") &&
            view.javaClass.simpleName != "ShortcutItemImageView") return false
        var node: View? = view
        repeat(16) {
            val current = node ?: return false
            systemShortcutRows[current]?.let { return it }
            if (current.javaClass.simpleName in setOf("PopupContainerFunctionView", "PopupFunctionItemView")) return true
            node = current.parent as? View
        }
        return false
    }

    private fun updateMenuText(host: View) {
        if (!com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.MENU)) return
        val now = android.os.SystemClock.uptimeMillis()
        val interval = if (legacy15) 240L else 80L
        if (now - (menuTextSamples[host.rootView] ?: -interval) < interval) return
        menuTextSamples[host.rootView] = now
        var popup: View? = host
        while (popup != null && popup.javaClass.simpleName != "PopupContainerWithArrow") popup = popup.parent as? View
        val group = ArrayList<View>()
        fun collect(view: View) {
            if (!view.isShown) return
            if (view.javaClass.name == MENU || view.javaClass.simpleName in setOf("PopupContainerFunctionView", "PopupFunctionItemView")) {
                group.add(view)
                return
            }
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        collect(popup ?: host)
        val foreground = (if (legacy15) HookGlassController.adaptiveScreenCardTextColor(host)
            else HookGlassController.adaptiveLauncherCardColor(host, group.ifEmpty { listOf(host) })) ?: return
        // Folder actions use the native folder-color adapter, independent of binder inlining.
        fun hasFolderPalette(view: View): Boolean {
            if (view is android.widget.GridView && view.adapter?.javaClass?.name == "q6.a") return true
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount)
                if (hasFolderPalette(view.getChildAt(i))) return true
            return false
        }
        group.forEach { card -> if (hasFolderPalette(card)) systemShortcutRows[card] = true }
        fun visit(view: View) {
            if (view is android.widget.TextView && view.visibility == View.VISIBLE) {
                originalTextColors.getOrPut(view) { view.textColors }
                if (view.currentTextColor != foreground) view.setTextColor(foreground)
            }
            if (view is android.widget.ImageView) {
                if (isSystemShortcutIcon(view)) {
                    originalIconTints.getOrPut(view) { IconTint(view.imageTintList, view.colorFilter) }
                    systemIconForegrounds[view] = foreground
                    val filter = if (foreground == android.graphics.Color.BLACK) blackIconFilter else whiteIconFilter
                    if (view.colorFilter !== filter) view.colorFilter = filter
                    runCatching { iconNightSetter?.invoke(view, 0) }
                } else {
                    systemIconForegrounds.remove(view)
                    originalIconTints.remove(view)?.let { original ->
                        view.imageTintList = original.tint
                        view.colorFilter = original.filter
                    }
                }
            }
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        group.ifEmpty { listOf(host) }.forEach { visit(it) }
    }
    private var menuRadius: ((View) -> Float)? = null
    private val methods = HashMap<Pair<Class<*>, String>, Method>()
    private var clearMaterial: Method? = null
    private var restoreMaterial: Method? = null
    private var previewCornerRatio: (() -> Float)? = null
    private var smallFolderGeometry: ((View) -> NativeGeometry?)? = null
    private var originFolderGeometry: ((View) -> NativeGeometry?)? = null
    private var originMorphActive: ((View) -> Boolean)? = null
    private var originMorphOwner: ((View) -> View?)? = null
    private var originMorphGeometry: ((View) -> NativeGeometry?)? = null

    private fun readDockBlur(prefs: SharedPreferences) {
        dockBlurOverride = if (prefs.contains(KEY_DOCK_BLUR)) {
            prefs.getInt(KEY_DOCK_BLUR, sharedCardBlur).coerceIn(0, 80)
        } else null
    }

    private fun applyDockBlurToHosts() {
        hosts.entries.toList().forEach { (view, kind) ->
            if (kind == Kind.DOCK) applyDockBlur(view)
        }
    }

    private fun applyDockBlur(view: View) {
        if (!dockEnabled || !view.isAttachedToWindow || !HookGlassController.hasGlassBackground(view)) return
        HookGlassController.setHostBackdropBlur(view, dockBlur.toFloat())
        dockBlurLastApplied = dockBlur
        dockBlurApplications++
    }

    private fun readSearchButtonBlur(prefs: SharedPreferences) {
        searchButtonBlurOverride = if (prefs.contains(KEY_SEARCH_BUTTON_BLUR)) {
            prefs.getInt(KEY_SEARCH_BUTTON_BLUR, sharedCardBlur).coerceIn(0, 80)
        } else null
    }

    private fun applySearchButtonBlurToHosts() {
        hosts.entries.toList().forEach { (view, kind) ->
            if (kind == Kind.SEARCH) applySearchButtonBlur(view)
        }
    }

    private fun applySearchButtonBlur(view: View) {
        if (!searchEnabled || !view.isAttachedToWindow || !HookGlassController.hasGlassBackground(view)) return
        HookGlassController.setHostBackdropBlur(view, searchButtonBlur.toFloat())
        searchButtonBlurLastApplied = searchButtonBlur
        searchButtonBlurApplications++
    }

    /** Direct, bounded updates from the manager, on the host main thread. */
    fun applyLivePreference(key: String, value: Int) {
        RecentsGlassController.applyLivePreference(key, value)
        WidgetGlassController.applyLivePreference(key, value)
        UninstallDialogGlassController.applyLivePreference(key, value)
        when (key) {
            KEY_MENU_SCENE_BLUR -> menuSceneBlur = value.coerceIn(0, 100)
            KEY_CARD_BLUR -> {
                sharedCardBlur = value.coerceIn(0, 80)
                HookGlassController.setBackdropBlur(sharedCardBlur.toFloat())
            }
            KEY_DOCK_BLUR -> {
                dockBlurOverride = value.coerceIn(0, 80)
                applyDockBlurToHosts()
                return
            }
            KEY_SEARCH_BUTTON_BLUR -> {
                searchButtonBlurOverride = value.coerceIn(0, 80)
                applySearchButtonBlurToHosts()
                return
            }
            KEY_MENU_CARD_BLUR -> menuCardBlur = value.coerceIn(0, 80).toFloat()
            KEY_MENU_TINT -> menuTint = value.coerceIn(0, 100)
            KEY_MENU_TRANSPARENCY -> menuTransparency = value.coerceIn(0, 100)
            KEY_ICONS -> iconsEnabled = value != 0
            KEY_PANEL -> panelEnabled = value != 0
            KEY_DOCK -> dockEnabled = value != 0
            KEY_MENU -> menuEnabled = value != 0
            KEY_SEARCH -> searchEnabled = value != 0
            else -> return
        }
        hosts.entries.toList().forEach { (view, kind) -> runCatching { update(view, kind); view.invalidate() } }
        popupBlurRadii.entries.toList().forEach { (view, radius) -> runCatching {
            applyingPopupBlur = true
            try {
                (if (legacy15) view.javaClass.getMethod("setBlurRadius", Float::class.javaPrimitiveType)
                    else View::class.java.getDeclaredMethod("setMaterialBlurRadius", Float::class.javaPrimitiveType))
                    .invoke(view, radius * (if (com.example.liquidglass.GlassSampling.systemDefaultMaterial) 1f else menuSceneBlur / 100f))
                view.invalidate()
            } finally { applyingPopupBlur = false }
        } }
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("launcher-live-$key",
            "[launcher-live-applied] key=$key value=$value hosts=${hosts.size} popupHosts=${popupBlurRadii.size}")
    }

    fun install(module: HookEntry, loader: ClassLoader) {
        installState = "installing"
        runCatching { installHooks(module, loader) }
            .onSuccess { installState = "complete" }
            .onFailure {
                installState = "failed:${it.javaClass.simpleName}:${it.message}"
                module.logE(TAG, installState)
                com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("launcher-install-failed", installState)
            }
    }

    private fun installHooks(module: HookEntry, loader: ClassLoader) {
        legacy15 = com.LiquidVivo.xposed.OriginOsCompatibility.isOs5 && runCatching { loader.loadClass(DOCK15) }.isSuccess
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = module.hookedPrefs
        com.example.liquidglass.GlassSampling.install(prefs)
        com.example.liquidglass.GlassSampling.onMaterialChanged = { _, _ ->
            recovery.clear()
            WidgetGlassController.refresh()
            UninstallDialogGlassController.refresh()
            hosts.entries.toList().forEach { (host, kind) -> runCatching { update(host, kind) } }
        }
        fun readPrefs() {
            recovery.clear() // Explicit configuration changes permit a new bounded attempt window.
            iconsEnabled = prefs.getBoolean(KEY_ICONS, true)
            panelEnabled = prefs.getBoolean(KEY_PANEL, true)
            dockEnabled = prefs.getBoolean(KEY_DOCK, true)
            menuEnabled = prefs.getBoolean(KEY_MENU, true)
            searchEnabled = prefs.getBoolean(KEY_SEARCH, true)
            menuSceneBlur = prefs.getInt(KEY_MENU_SCENE_BLUR, 100).coerceIn(0, 100)
            sharedCardBlur = prefs.getInt(KEY_CARD_BLUR, 0).coerceIn(0, 80)
            readDockBlur(prefs)
            readSearchButtonBlur(prefs)
            HookGlassController.setBackdropBlur(sharedCardBlur.toFloat())
            menuCardBlur = prefs.getInt(KEY_MENU_CARD_BLUR, 0).coerceIn(0, 80).toFloat()
            menuTint = prefs.getInt(KEY_MENU_TINT, 100).coerceIn(0, 100)
            menuTransparency = prefs.getInt(KEY_MENU_TRANSPARENCY, 0).coerceIn(0, 100)
            // Use the notification cards' selected lens profile, including its
            // full bevel displacement and dispersion, for launcher folders.
            HookGlassController.applyStyle(
                prefs.getInt("liquidglass_material", 0),
                prefs.getInt("liquidglass_preset", 1),
            )
        }
        readPrefs()
        // The native B() flag means ROM blur eligibility, not folder visibility.
        // Icon/component layouts can disable ROM blur in night mode. Read the
        // same preview insets and corner calculation without enabling ROM blur.
        smallFolderGeometry = if (legacy15) runCatching {
            // q4.k0.j returns early when Y5() disables ROM blur. Reproduce its
            // geometry without enabling material or depending on that callback.
            val envType = loader.loadClass("com.bbk.launcher2.environment.LauncherEnvironmentManager")
            val modern15 = envType.methods.any { it.name == "J1" && it.parameterCount == 0 && it.returnType == envType }
            val envGetter = envType.getMethod(if (modern15) "J1" else "I1")
            val titleGetter = envType.getMethod(if (modern15) "o2" else "n2")
            val sizeGetter = loader.loadClass("j6.c").getMethod("p")
            val layoutGetter = loader.loadClass("g5.b").getMethod("c")
            val maskType = loader.loadClass("y5.r")
            val maskGetter = maskType.getMethod("c0")
            val offsets = arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
            val offsetX = maskType.getMethod("e0", *offsets)
            val offsetY = maskType.getMethod("B0", *offsets)
            val cornerType = loader.loadClass("w4.b")
            val cornerGetter = cornerType.getMethod("M")
            val corner = cornerType.getMethod("H", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val componentCorner = cornerType.getMethod("I")
            val read: (View) -> NativeGeometry? = read@ { view ->
                val icon = call(view, "getIconDrawable") as? Drawable ?: return@read null
                if (icon.intrinsicWidth <= 0 || icon.intrinsicHeight <= 0) return@read null
                val env = envGetter.invoke(null)
                val size = sizeGetter.invoke(null) as Int
                val layout = layoutGetter.invoke(null) as Int
                val mask = maskGetter.invoke(null)
                val info = call(view, "getInfo") ?: return@read null
                val x = (call(info, "I") as? Number)?.toInt() ?: return@read null
                val y = (call(info, "J") as? Number)?.toInt() ?: return@read null
                if (x <= 0 || y <= 0) return@read null
                val dock = (call(view, "getItemContainer") as? Number)?.toInt() == -101
                val left: Int
                val top: Int
                if (dock) {
                    left = ((envType.getMethod(if (modern15) "C1" else "B1").invoke(env) as Int) - icon.intrinsicWidth) / 2
                    top = ((envType.getMethod(if (modern15) "x1" else "w1").invoke(env) as Int) - icon.intrinsicHeight) / 2
                } else {
                    val title = titleGetter.invoke(env) as Boolean
                    left = offsetX.invoke(mask, size, layout, false, title) as Int
                    top = offsetY.invoke(mask, size, layout, false, title) as Int
                }
                val provider = cornerGetter.invoke(null)
                val radius = if (call(call(view, "getPresenter") ?: view, "y3") == true)
                    componentCorner.invoke(provider) else corner.invoke(provider, x, if (dock) 1 else y)
                val r = (radius as Number).toFloat()
                if (!r.isFinite() || r < 0f) null else NativeGeometry(
                    Rect(left, top, left + icon.intrinsicWidth, top + icon.intrinsicHeight), r)
            }
            read
        }.onFailure { module.logE(TAG, "launcher15 folder geometry: $it") }.getOrNull() else runCatching {
            val q = loader.loadClass("z8.q")
            val iconSize = q.getMethod("i")
            val iconStyle = q.getMethod("j")
            val cornerStyle = q.getMethod("h")
            val layoutStyle = loader.loadClass("z8.m").getMethod("c")
            val environmentProvider = loader.loadClass("z8.d").getMethod("q")
            val factory = loader.loadClass("k4.a")
            val factoryInstance = factory.getMethod("a")
            val maskProvider = factory.getMethod("c")
            val maskGetter = loader.loadClass("r5.b").getMethod("getIIconMaskCalculateUtils")
            val maskType = loader.loadClass("g7.d")
            val offsetTypes = arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
            val offsetX = maskType.getMethod("b", *offsetTypes)
            val offsetY = maskType.getMethod("f", *offsetTypes)
            // JADX's f28132c/f28133d are display aliases; DEX names are c/d.
            val spanX = loader.loadClass("q7.j").getField("c")
            val spanY = loader.loadClass("q7.j").getField("d")
            val corner = loader.loadClass("z8.r").getMethod("D", *Array(6) { Int::class.javaPrimitiveType!! })
            val read: (View) -> NativeGeometry? = read@ { view ->
                val icon = call(view, "getIconDrawable") as? Drawable ?: return@read null
                val span = call(view, "getCellAndSpan") ?: return@read null
                val component = call(view, "N0") == true
                val size = iconSize.invoke(null) as Int
                val style = iconStyle.invoke(null) as Int
                val nativeLayout = layoutStyle.invoke(null) as Int
                val layout = if (component) 5 else nativeLayout
                val environment = environmentProvider.invoke(null) ?: return@read null
                val showTitle = call(environment, "F1") == true
                val mask = maskGetter.invoke(maskProvider.invoke(factoryInstance.invoke(null))) ?: return@read null
                // Match z8.o.b exactly. TextView drawable padding/paddingTop
                // changes during preview publication and is not material origin.
                val left = offsetX.invoke(mask, size, nativeLayout, false, showTitle) as Int
                val top = offsetY.invoke(mask, size, nativeLayout, false, showTitle) as Int
                // z8.g.J is the CHILD PREVIEW clip, not the folder plate.
                // In a wide folder its left/right insets can even be negative.
                // z8.o.b submits the complete Drawable extent at the native
                // icon offset; never shrink the plate to the preview's clip.
                val rect = Rect(left, top, left + icon.intrinsicWidth, top + icon.intrinsicHeight)
                val radius = (corner.invoke(null, cornerStyle.invoke(null), size, layout, style,
                    spanX.getInt(span), spanY.getInt(span)) as Number).toFloat()
                if (rect.isEmpty || !radius.isFinite() || radius < 0f) null else NativeGeometry(rect, radius)
            }
            read
        }.onFailure {
            module.logE(TAG, "folder geometry without ROM blur: $it")
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-adapter-error", "[folder-adapter-error] ${it.javaClass.name}: ${it.message?.take(250)}")
        }.getOrNull()
        runCatching {
            val container = loader.loadClass(ORIGIN)
            val ownerField = container.getDeclaredField("t").apply { isAccessible = true }
            val morphField = loader.loadClass("com.bbk.launcher2.ui.originfolder.OriginFolderIcon")
                .getDeclaredField("j1").apply { isAccessible = true }
            val contentField = loader.loadClass("com.bbk.launcher2.ui.originfolder.OriginFolderIcon")
                .getDeclaredField("k").apply { isAccessible = true }
            originMorphOwner = { plate ->
                (plate.parent as? View)?.takeIf { owner ->
                    owner.javaClass.name == "com.bbk.launcher2.ui.originfolder.OriginFolderIcon" && morphField.get(owner) === plate
                }
            }
            originMorphGeometry = read@ { plate ->
                val owner = originMorphOwner?.invoke(plate) ?: return@read null
                val content = contentField.get(owner) as? View ?: return@read null
                val geometry = originFolderGeometry?.invoke(content) ?: return@read null
                NativeGeometry(Rect(0, 0, plate.width, plate.height), geometry.radius)
            }
            originMorphActive = { view ->
                val owner = ownerField.get(view)
                val plate = owner?.let { morphField.get(it) as? View }
                if (plate != null && plate.visibility == View.VISIBLE && plate.background != null) {
                    // Composite-folder animations transfer the plate to j1.
                    // Adapt that actual sibling before suppressing the container.
                    update(plate, Kind.ORIGIN_MORPH)
                    true
                } else false
            }
        }.onFailure { module.logE(TAG, "optional component morph lookup: $it") }
        runCatching {
            val container = loader.loadClass(ORIGIN)
            val ownerField = runCatching { container.getDeclaredField("t").apply { isAccessible = true } }.getOrNull()
            originShapeAdapterState = "resolving-corner-style"
            val q = loader.loadClass("z8.q")
            val cornerStyle = q.getMethod("h")
            val iconStyle = q.getMethod("j")
            originShapeAdapterState = "resolving-corner-radius"
            val corner = loader.loadClass("z8.r").getMethod("P", *Array(5) { Int::class.javaPrimitiveType!! })
            originShapeAdapterState = "resolving-span-class"
            val spanClass = loader.loadClass("q7.j")
            val spanX = spanClass.getField("c")
            val spanY = spanClass.getField("d")
            originShapeAdapterState = "resolving-grid-class"
            val grid = loader.loadClass("k8.b")
            val gridInstance = grid.getMethod("Q")
            val gridCorner = grid.getMethod("c", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            originFolderGeometry = read@ { view ->
                val owner = runCatching { call(view, "getOriginFolderIcon") }.getOrNull()
                    ?: ownerField?.get(view) ?: return@read null
                val span = call(owner, "getCellAndSpan") ?: return@read null
                val x = spanX.getInt(span)
                val y = spanY.getInt(span)
                val radius = if (call(owner, "P4") == true)
                    (gridCorner.invoke(gridInstance.invoke(null), x, y) as Number).toFloat()
                else (corner.invoke(null, (cornerStyle.invoke(null) as Int).coerceAtLeast(1),
                    if (call(owner, "N0") == true) 5 else call(owner, "getLayoutType"),
                    iconStyle.invoke(null), x, y) as Number).toFloat()
                val rect = (call(view, "getRoundRect") as? Rect)?.takeUnless { it.isEmpty }
                    ?: Rect(0, 0, view.width, view.height)
                if (!radius.isFinite() || radius < 0f) null else NativeGeometry(Rect(rect), radius)
            }
            originShapeAdapterState = "ready"
        }.onFailure {
            originShapeAdapterState = "$originShapeAdapterState:failed-${it.javaClass.simpleName}"
            module.logE(TAG, "component folder shape lookup: $it")
        }
        if (originFolderGeometry == null) installOrigin773Geometry(module, loader)
        // Verified binder: argument 1 is a launcher action type; -1 means an app-supplied shortcut.
        runCatching { loader.loadClass(MENU).declaredMethods.toList() }
            .onFailure { module.logE(TAG, "optional shortcut binder unavailable: $it") }
            .getOrDefault(emptyList()).filter { method ->
            method.name == (if (legacy15) "d" else "l") && method.parameterTypes.size == 7 &&
                method.parameterTypes[0] == android.widget.LinearLayout::class.java &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        }.forEach { binder ->
            runCatching { module.hook(binder).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    (chain.args[0] as? View)?.let { row -> systemShortcutRows[row] = (chain.args[1] as Int) >= 0 }
                    return chain.proceed()
                }
            }) }.onFailure { module.logE(TAG, "optional shortcut binder hook: $it") }
        }
        module.hook(android.widget.ImageView::class.java.getDeclaredMethod("onDraw", Canvas::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val icon = chain.thisObject as? android.widget.ImageView ?: return chain.proceed()
                    val foreground = systemIconForegrounds[icon]
                    if (menuEnabled && foreground != null && isSystemShortcutIcon(icon)) {
                        val filter = if (foreground == android.graphics.Color.BLACK) blackIconFilter else whiteIconFilter
                        if (icon.colorFilter !== filter) icon.colorFilter = filter
                        (chain.args[0] as? Canvas)?.let { canvas ->
                            runCatching { canvasNightSetter?.invoke(canvas, 0) }
                        }
                    }
                    return chain.proceed()
                }
            })
        menuRadius = runCatching {
            val method = loader.loadClass("com.originui.core.utils.VThemeIconUtils")
                .getMethod(if (legacy15) "getFilletByStyle" else "l", android.content.Context::class.java, Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val read: (View) -> Float = { (method.invoke(null, it.context, 101, true, 2) as Number).toFloat() }
            read
        }.getOrNull()
        // Same live corner adapter used by z8.g.u/o0 to bake the native preview.
        previewCornerRatio = runCatching {
            val corner = loader.loadClass("z8.q").getMethod("h")
            val adapterClass = loader.loadClass("a8.c")
            val getAdapter = adapterClass.getMethod("e")
            val ratio = adapterClass.getMethod("b", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            // Hook installation precedes LauncherApplication initialization.
            // Resolve the singleton only when a measured preview is rendered.
            val read: () -> Float = {
                (ratio.invoke(getAdapter.invoke(null), corner.invoke(null), 1, 1) as Number).toFloat()
            }
            read
        }.onFailure { module.logE(TAG, "preview corner adapter lookup: $it") }.getOrNull()
        if (!legacy15) runCatching {
            val utility = loader.loadClass("z8.g")
            val radiusUtility = loader.loadClass("z8.r")
            val corner = radiusUtility.getMethod("D", *Array(6) { Int::class.javaPrimitiveType!! })
            val layout = radiusUtility.getMethod("J")
            val cornerStyle = utility.getMethod("d0", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            utility.declaredMethods.filter { it.name in setOf("m0", "n0") &&
                it.returnType == android.graphics.Bitmap::class.java }.forEach { factory ->
                module.hook(factory).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val bitmap = chain.proceed() as? android.graphics.Bitmap ?: return null
                        runCatching {
                            // These factories draw a rounded background with transparent
                            // icon/title padding. Read the two centre lines once, rather
                            // than expanding the lens to cover the entire icon cell.
                            val row = IntArray(bitmap.width)
                            val column = IntArray(bitmap.height)
                            bitmap.getPixels(row, 0, bitmap.width, 0, bitmap.height / 2, bitmap.width, 1)
                            bitmap.getPixels(column, 0, 1, bitmap.width / 2, 0, 1, bitmap.height)
                            val left = row.indexOfFirst { (it ushr 24) > 8 }
                            val right = row.indexOfLast { (it ushr 24) > 8 } + 1
                            val top = column.indexOfFirst { (it ushr 24) > 8 }
                            val bottom = column.indexOfLast { (it ushr 24) > 8 } + 1
                            if (left >= 0 && top >= 0 && right > left && bottom > top) {
                                val radius = if (factory.name == "m0") {
                                    val style = (chain.args[1] as Number).toInt()
                                    (corner.invoke(null, cornerStyle.invoke(null, style, chain.args[2]),
                                        chain.args[0], layout.invoke(null), style, 1, 1) as Number).toFloat()
                                } else (right - left) * (previewCornerRatio?.invoke() ?: return@runCatching)
                                if (radius.isFinite() && radius >= 0f)
                                    previewAnimationBitmaps[bitmap] = NativeGeometry(Rect(left, top, right, bottom), radius)
                            }
                        }.onFailure { module.logE(TAG, "inner preview animation geometry: $it") }
                        return bitmap
                    }
                })
            }
        }.onFailure { module.logE(TAG, "inner preview animation factories: $it") }
        clearMaterial = runCatching { View::class.java.getDeclaredMethod("clearMaterial").apply { isAccessible = true } }.getOrNull()
        restoreMaterial = runCatching { loader.loadClass(if (legacy15) "q4.k0" else "r7.a")
            .getMethod(if (legacy15) "h" else "i", android.content.Context::class.java, View::class.java) }.getOrNull()
        // Clear folder lenses preserve wallpaper detail beneath the refraction.
        com.LiquidVivo.diagnostics.DiagnosticBridge.setPreferences(prefs)
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_DOCK_BLUR) {
                main.post {
                    readDockBlur(prefs)
                    applyDockBlurToHosts()
                }
            } else if (key == KEY_SEARCH_BUTTON_BLUR) {
                main.post {
                    readSearchButtonBlur(prefs)
                    applySearchButtonBlurToHosts()
                }
            } else if (key == KEY_ICONS || key == KEY_PANEL || key == KEY_DOCK || key == KEY_MENU || key == KEY_SEARCH ||
                key == KEY_MENU_SCENE_BLUR || key == KEY_CARD_BLUR || key == KEY_MENU_CARD_BLUR ||
                key == KEY_MENU_TINT || key == KEY_MENU_TRANSPARENCY ||
                key == "liquidglass_material" || key == "liquidglass_preset") main.post {
                readPrefs()
                hosts.entries.toList().forEach { (view, kind) -> safely(module) { update(view, kind) } }
                popupBlurRadii.entries.toList().forEach { (view, radius) -> safely(module) {
                    applyingPopupBlur = true
                    try {
                        (if (legacy15) view.javaClass.getMethod("setBlurRadius", Float::class.javaPrimitiveType)
                            else View::class.java.getDeclaredMethod("setMaterialBlurRadius", Float::class.javaPrimitiveType))
                            .invoke(view, radius * (if (com.example.liquidglass.GlassSampling.systemDefaultMaterial) 1f else menuSceneBlur / 100f))
                    } finally { applyingPopupBlur = false }
                    view.invalidate()
                } }
            }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }

        var installed = 0
        // Software ViewGroup drawing can call dispatchDraw directly for
        // skip-draw containers, bypassing View.draw and its outline hook.
        // Apply the child outline in the same transformed viewport as drawChild.
        module.hook(android.view.ViewGroup::class.java.getDeclaredMethod("drawChild",
            Canvas::class.java, View::class.java, Long::class.javaPrimitiveType))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val indicatorChild = chain.args.getOrNull(1) as? View
                    if (indicatorChild != null && hideDesktopPageDots(indicatorChild)) {
                        desktopPageDotSkips++
                        return false
                    }
                    if (!HookGlassController.isBackdropRecording()) {
                        // Hardware child drawing can bypass View.draw(Canvas).
                        // Attach before updateDisplayListIfDirty consumes its cache.
                        val child = chain.args[1] as View
                        if (!changing && iconsEnabled &&
                            com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS) &&
                            !HookGlassController.hasGlassBackground(child)) {
                            stationaryFolderKind(child)?.let { kind ->
                                val now = android.os.SystemClock.uptimeMillis()
                                if (HookGlassController.isGlassHost(child) || now >= (folderDiscoveryRetryAt[child] ?: 0L)) {
                                    folderDiscoveryRetryAt[child] = now + 120L
                                    safely(module) { update(child, kind) }
                                    if (HookGlassController.hasGlassBackground(child)) folderDiscoveryRetryAt.remove(child)
                                }
                            }
                        }
                        return chain.proceed()
                    }
                    val canvas = chain.args[0] as Canvas
                    val child = chain.args[1] as View
                    if (!child.clipToOutline) return chain.proceed()
                    val save = canvas.save()
                    try {
                        val matrix = android.graphics.Matrix()
                        @Suppress("DEPRECATION")
                        canvas.getMatrix(matrix)
                        canvas.translate(child.left.toFloat(), child.top.toFloat())
                        canvas.concat(child.matrix)
                        HookGlassController.clipLauncherCapture(child, canvas, contentCoordinates = false)
                        @Suppress("DEPRECATION")
                        canvas.setMatrix(matrix)
                        return chain.proceed()
                    } finally { canvas.restoreToCount(save) }
                }
            })
        // Preserve native opening/closing progress, scaling only the full-screen
        // long-press blur. Card lens blur is independently set above.
        if (legacy15) runCatching {
            val method = loader.loadClass(POPUP_BLUR).getDeclaredMethod("setBlurRadius", Float::class.javaPrimitiveType)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (applyingPopupBlur) return chain.proceed()
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    val radius = (chain.args[0] as Number).toFloat()
                    if (!radius.isFinite() || radius !in 0f..1f) return chain.proceed()
                    popupBlurRadii[view] = radius
                    val args = chain.args.toTypedArray()
                    args[0] = radius * (if (com.example.liquidglass.GlassSampling.systemDefaultMaterial) 1f else menuSceneBlur / 100f)
                    return chain.proceed(args).also { menuSceneRadiusApplied = args[0] as Float }
                }
            })
        }.onFailure { module.logE(TAG, "OS5 popup blur hook: $it") }

        runCatching {
            // Intercept the final framework submission: ROM helper setters may
            // be inlined, and animation frames must always scale the native
            // radius rather than a previously scaled value.
            module.hook(View::class.java.getDeclaredMethod("setMaterialBlurRadius", Float::class.javaPrimitiveType))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.thisObject as? View ?: return chain.proceed()
                        if (legacy15 || applyingPopupBlur || view.javaClass.name != POPUP_BLUR) return chain.proceed()
                        val radius = (chain.args[0] as Number).toFloat()
                        if (!radius.isFinite() || radius < 0f) return chain.proceed()
                        popupBlurRadii[view] = radius
                        val args = chain.args.toTypedArray()
                        args[0] = radius * (if (com.example.liquidglass.GlassSampling.systemDefaultMaterial) 1f else menuSceneBlur / 100f)
                        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
                            "launcher-menu-blur", "[menu-scene-blur-hit] view=${view.javaClass.name} native=$radius percent=$menuSceneBlur applied=${args[0]}")
                        return chain.proceed(args).also { menuSceneRadiusApplied = args[0] as Float }
                    }
                })
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
                "launcher-menu-blur-install", "[menu-scene-blur-install] framework hook installed")
        }.onFailure {
            module.logE(TAG, "menu scene blur: $it")
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
                "launcher-menu-blur-install", "[menu-scene-blur-install] FAILED: $it")
        }
        // Framework draw is also reached when ART has inlined the launcher's
        // tiny setters. Discover only the named ROM folder-background resource.
        var nativeFolderId = 0
        var tipId = 0
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java)).intercept(
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View
                    if (view != null && HookGlassController.isBackdropRecording()) {
                        if (!view.clipToOutline) return chain.proceed()
                        val canvas = chain.args[0] as Canvas
                        val save = HookGlassController.clipLauncherCapture(view, canvas)
                        return try { chain.proceed() } finally { canvas.restoreToCount(save) }
                    }
                    if (view != null && !changing && !HookGlassController.isBackdropRecording()) {
                        if (view.javaClass.name == MENU && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.MENU) }
                        if (view.javaClass.name == SEARCH) safely(module) { updateSearch(view) }
                        if (tipId == 0) tipId = view.resources.getIdentifier("indicator_tip_bg", "id", "com.bbk.launcher2")
                        if (tipId != 0 && view.id == tipId && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.TIP) }
                        if (isInnerFolderPreview(view) && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.PREVIEW) }
                        if (view.javaClass.name == SMALL && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.SMALL) }
                        if (view.javaClass.name == ORIGIN && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.ORIGIN) }
                        if (legacy15 && view.javaClass.name == SMALL && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.SMALL) }
                        if (view.javaClass.name == DRAG && iconsEnabled && !HookGlassController.hasGlassBackground(view) && isFolderDrag(view)) {
                            // Populate native geometry before View.draw paints the lens.
                            safely(module) { call(view, "k") }
                        }
                        if ((view.javaClass.name == DOCK || (legacy15 && view.javaClass.name == DOCK15)) && !HookGlassController.hasGlassBackground(view))
                            safely(module) { update(view, Kind.DOCK) }
                        if (nativeFolderId == 0) nativeFolderId = view.resources.getIdentifier(
                            "origin_folder_icon_blur_view", "id", "com.bbk.launcher2")
                        if (nativeFolderId != 0 && view.id == nativeFolderId && !HookGlassController.isGlassHost(view))
                            safely(module) { update(view, Kind.ORIGIN_BLUR) }
                    }
                    val result = chain.proceed()
                    if (view?.javaClass?.name == MENU && menuEnabled && HookGlassController.hasGlassBackground(view))
                        safely(module) { updateMenuText(view) }
                    return result
                }
            },
        )
        installed++
        // Hardware drawing can bypass View.draw(Canvas) when a display list is
        // reused. Resolve indicator backgrounds at their native lifecycle too.
        runCatching {
            module.hook(loader.loadClass("com.bbk.launcher2.ui.indicator.AnimIndicator")
                .getDeclaredMethod("dispatchDraw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val owner = chain.thisObject as View
                    if (!HookGlassController.isBackdropRecording()) safely(module) {
                        val count = call(owner, "getCountIndicator") as? android.view.ViewGroup
                        val dots = count?.let { call(it, "s") as? View }
                        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("indicator-draw",
                            "[indicator-draw] ownerAlpha=${owner.alpha} countVisible=${count?.visibility} dotsVisible=${dots?.visibility} dotsAlpha=${dots?.alpha}")
                    }
                    return chain.proceed()
                }
            })
        }.onFailure { module.logE(TAG, "indicator draw: $it") }
        // The dock is a background-only sibling of the icon layout. Its onDraw
        // adds ROM paint/material after the background, which would hide the lens.
        runCatching {
            module.hook(loader.loadClass(DOCK).getDeclaredMethod("onDraw", Canvas::class.java))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.thisObject as? View
                        if (view != null && dockEnabled && HookGlassController.hasGlassBackground(view)) return null
                        return chain.proceed()
                    }
                })
            installed++
        }.onFailure { module.logE(TAG, "dock draw hook: $it") }
        runCatching {
            val radiusMethod = loader.loadClass("dj.c").getDeclaredMethod("p", View::class.java, Float::class.javaPrimitiveType)
            module.hook(radiusMethod).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.args[0] as? View ?: return result
                    if (!changing && view.javaClass.name == ORIGIN_BLUR) safely(module) {
                        val radius = chain.args[1] as Float
                        if (radius.isFinite() && radius >= 0f) {
                            nativeGeometry[view] = NativeGeometry(originBlurBounds(view) ?: return@safely, radius)
                            update(view, Kind.ORIGIN_BLUR)
                        }
                    }
                    return result
                }
            })
            installed++
        }.onFailure { module.logE(TAG, "native origin radius hook: $it") }
        restoreMaterial?.let { method ->
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.args[1] as? View ?: return result
                    if (!changing && view.javaClass.name == ORIGIN_BLUR && hosts.containsKey(view))
                        safely(module) { update(view, Kind.ORIGIN_BLUR) }
                    return result
                }
            })
            installed++
        }
        // Smooth-corner outlines are paths (Outline.radius == -1); capture the
        // ROM's radius before it is converted to a path, without estimating it.
        // Audited source ABIs: 717 q7.j1.U0; user-supplied 773 k7.j1.V0.
        // Observe the real invocation, never call the helper with guessed values.
        for ((className, methodName) in listOf("q7.j1" to "U0", "k7.j1" to "V0")) runCatching {
            val outlineMethod = loader.loadClass(className).getDeclaredMethod(methodName, Outline::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, View::class.java)
            check(java.lang.reflect.Modifier.isStatic(outlineMethod.modifiers) &&
                outlineMethod.returnType == Boolean::class.javaPrimitiveType)
            module.hook(outlineMethod).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed() // Preserve ROM calls, side effects and boolean result.
                    val view = chain.args[6] as? View ?: return result
                    if (view.javaClass.name != ORIGIN && view.javaClass.name != ORIGIN_BLUR) return result
                    val radius = chain.args[5] as Float
                    val bounds = Rect(chain.args[1] as Int, chain.args[2] as Int,
                        chain.args[3] as Int, chain.args[4] as Int)
                    if (!radius.isFinite() || radius <= 0f || bounds.isEmpty || bounds.left < 0 || bounds.top < 0 ||
                        bounds.right > view.width || bounds.bottom > view.height) {
                        originOutlineRejects++
                        originOutlineLast = "$className.$methodName:invalid-local-shape"
                        return result
                    }
                    // Even false has a setRoundRect fallback in both audited helpers.
                    nativeGeometry[view] = NativeGeometry(bounds, radius)
                    originOutlineHits++
                    originOutlineLast = "$className.$methodName:captured"
                    // A real shape publication permits recovery after a missing-shape
                    // budget stop. Do not recursively update from outline callbacks.
                    recovery[view]?.takeIf { it.stopped && it.reason.contains("origin-bounds-unavailable") }
                        ?.let { recovery.remove(view) }
                    return result
                }
            })
            originOutlineSites++
            installed++
        }.onFailure { module.logE(TAG, "optional smooth folder outline $className.$methodName: ${it.javaClass.simpleName}") }
        // This is the ROM's actual shape submission, including theme and animation changes.
        for (regionClass in listOf("dj.c", "kj.c")) runCatching {
            val small = loader.loadClass(SMALL)
            val region = loader.loadClass(regionClass).getDeclaredMethod(
                "A", View::class.java, RectF::class.java, Float::class.javaPrimitiveType,
            )
            module.hook(region).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.args[0] as? View ?: return result
                    val drag = view.javaClass.name == DRAG && isFolderDrag(view)
                    if (!changing && (small.isInstance(view) || drag)) safely(module) {
                        val rect = chain.args[1] as? RectF ?: return@safely
                        val radius = chain.args[2] as? Float ?: return@safely
                        if (radius.isFinite() && radius >= 0f) {
                            nativeGeometry[view] = NativeGeometry(Rect().also { rect.roundOut(it) }, radius)
                            update(view, if (drag) Kind.DRAG else Kind.SMALL)
                        }
                    }
                    return result
                }
            })
            installed++
        }.onFailure { module.logE(TAG, "native folder geometry hook $regionClass: ${it.javaClass.simpleName}") }
        fun hookClass(name: String, names: Set<String>, action: (View) -> Unit) {
            runCatching {
                val type = loader.loadClass(name)
                type.declaredMethods.filter { it.name in names }.forEach { method ->
                    module.hook(method).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val result = chain.proceed()
                            if (!changing) (chain.thisObject as? View)?.let { view ->
                                if (observingFolder.get() == true || updatingFolder.get() == true) {
                                    observerReentrySkips++
                                } else {
                                    observingFolder.set(true)
                                    try { safely(module) { action(view) } }
                                    finally { observingFolder.remove() }
                                }
                            }
                            return result
                        }
                    })
                    installed++
                }
            }.onFailure { module.logE(TAG, "hook $name: $it") }
        }
        // This component publishes the exact component plate independently of
        // its title-bearing host layout. Observe that native publication itself.
        componentGeometryStage = "resolving-interfaces"
        runCatching {
            val small = loader.loadClass(SMALL)
            // Match the native publisher and its stored geometry as one interface.
            val matches = listOf(Triple("R", "I3", "J3"), Triple("x0", "H3", "I3")).mapNotNull { (name, bounds, radius) ->
                runCatching {
                    val method = small.getDeclaredMethod(name, RectF::class.java, Float::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    val rect = small.getDeclaredField(bounds)
                    val corner = small.getDeclaredField(radius)
                    check(method.returnType == Void.TYPE && rect.type == Rect::class.java &&
                        corner.type == Float::class.javaPrimitiveType)
                    check(listOf(method, rect, corner).none { java.lang.reflect.Modifier.isStatic(it.modifiers) })
                    Triple(method, rect.apply { isAccessible = true }, corner.apply { isAccessible = true })
                }.getOrNull()
            }
            check(matches.size == 1) { "Expected one native folder plate publisher, found ${matches.size}" }
            val (publish, boundsField, radiusField) = matches.single()
            val readPlate: (View) -> NativeGeometry? = read@ { view ->
                val bounds = boundsField.get(view) as? Rect ?: return@read null
                val radius = radiusField.getFloat(view)
                if (bounds.isEmpty || !radius.isFinite() || radius <= 0f ||
                    bounds.left < 0 || bounds.top < 0 || bounds.right > view.width || bounds.bottom > view.height) return@read null
                NativeGeometry(Rect(bounds), radius)
            }
            val stylePackage = if (publish.name == "x0") "z8" else "u8"
            val publicGeometry = runCatching {
                val nativeStyle = loader.loadClass("$stylePackage.q")
                val corner = loader.loadClass("$stylePackage.r")
                    .getDeclaredMethod("D", *Array(6) { Int::class.javaPrimitiveType!! })
                check(java.lang.reflect.Modifier.isStatic(corner.modifiers) && corner.returnType == Float::class.javaPrimitiveType)
                val layoutStyle: (View) -> Int = if (publish.name == "x0") {
                    val desktopStyle = loader.loadClass("z8.m").getDeclaredMethod("c")
                    val isTaskbar = small.getMethod("N0")
                    check(desktopStyle.returnType == Int::class.javaPrimitiveType &&
                        isTaskbar.returnType == Boolean::class.javaPrimitiveType)
                    val readStyle: (View) -> Int = { view ->
                        if (isTaskbar.invoke(view) == true) 5 else desktopStyle.invoke(null) as Int
                    }
                    readStyle
                } else {
                    val environment = loader.loadClass("u8.d").getDeclaredMethod("D")
                    val layout = environment.returnType.getDeclaredMethod("S")
                    val readStyle: (View) -> Int = { layout.invoke(environment.invoke(null)) as Int }
                    readStyle
                }
                Triple(nativeStyle, corner, layoutStyle)
            }.getOrNull()
            val previousGeometry = smallFolderGeometry
            smallFolderGeometry = read@ { view ->
                componentGeometryReads++
                componentGeometryStage = "read-stored-plate"
                componentGeometryLast = "host=${view.width}x${view.height} attached=${view.isAttachedToWindow} shown=${view.isShown}"
                runCatching { previousGeometry?.invoke(view) }.getOrNull()?.let { return@read it }
                readPlate(view)?.let {
                    componentGeometryHits++
                    return@read it
                }
                val (nativeStyle, corner, readLayoutStyle) = publicGeometry ?: return@read null
                // R() is only called when the native dark-background branch is active.
                // Its public blur rectangle is published independently in both themes.
                componentGeometryStage = "read-public-rect"
                val published = call(view, "getBlurRectF") as? RectF
                val rect = published?.takeIf { !it.isEmpty && it.left.isFinite() && it.top.isFinite() &&
                    it.right.isFinite() && it.bottom.isFinite() } ?: run {
                    // Read-only reconstruction of u8.o.b's actual native rectangle.
                    // Do NOT call b/lb/setFolderIconBlurEffect to publish it: those
                    // mutate material and can reenter native preview binding.
                    componentGeometryStage = "read-native-layout-rect"
                    fun invokeExact(owner: Any, name: String, vararg args: Any): Any? {
                        val candidates = owner.javaClass.methods.filter { method ->
                            method.name == name && method.parameterCount == args.size &&
                                method.parameterTypes.indices.all { index ->
                                    val type = method.parameterTypes[index]
                                    type.isInstance(args[index]) ||
                                        (type == Int::class.javaPrimitiveType && args[index] is Int) ||
                                        (type == Boolean::class.javaPrimitiveType && args[index] is Boolean)
                                }
                        }.distinctBy { it.parameterTypes.toList() }
                        if (candidates.size != 1) return null
                        return candidates.single().invoke(owner, *args)
                    }
                    if (publish.name != "R") return@read null
                    val environmentType = loader.loadClass("u8.d")
                    val env = environmentType.getDeclaredMethod("q").invoke(null) ?: return@read null
                    val size = environmentType.getDeclaredMethod("y").invoke(null) ?: return@read null
                    val iconSize = call(size, "getIconSize") ?: return@read null
                    val layoutStyle = readLayoutStyle(view)
                    val factory = loader.loadClass("e4.a").getDeclaredMethod("a").invoke(null) ?: return@read null
                    val services = call(factory, "c") ?: return@read null
                    val mask = call(services, "getIIconMaskCalculateUtils") ?: return@read null
                    val info = call(view, "getInfo") ?: return@read null
                    val containerId = call(info, "b") as? Number ?: return@read null
                    val dock = containerId.toLong() == -101L
                    val x: Int
                    val y: Int
                    if (dock) {
                        x = (invokeExact(mask, "x", false) as? Number)?.toInt() ?: return@read null
                        y = (invokeExact(mask, "P", false) as? Number)?.toInt() ?: return@read null
                    } else {
                        val metric = call(env, "G1") ?: return@read null
                        x = (invokeExact(mask, "Q", iconSize, layoutStyle, false, metric) as? Number)?.toInt() ?: return@read null
                        y = (invokeExact(mask, "U", iconSize, layoutStyle, false, metric) as? Number)?.toInt() ?: return@read null
                    }
                    val icon = call(view, "getIconDrawable") as? Drawable ?: return@read null
                    if (icon.intrinsicWidth <= 0 || icon.intrinsicHeight <= 0) return@read null
                    componentGeometryLast += " rectSource=native-layout dock=$dock"
                    RectF(x.toFloat(), y.toFloat(), x.toFloat() + icon.intrinsicWidth,
                        y.toFloat() + icon.intrinsicHeight)
                }
                componentGeometryLast += " rect=$rect"
                componentGeometryStage = "validate-public-bounds"
                val bounds = Rect().also { rect.round(it) }
                if (bounds.left < 0 || bounds.top < 0 || bounds.right > view.width || bounds.bottom > view.height) return@read null
                componentGeometryStage = "read-span"
                val info = call(view, "getInfo") ?: return@read null
                val spanX = call(info, "G4") as? Int ?: return@read null
                val spanY = call(info, if (publish.name == "x0") "p4" else "o4") as? Int ?: return@read null
                componentGeometryStage = "resolve-layout-style"
                val layoutStyle = readLayoutStyle(view)
                val args = arrayOf("h", "i", "j").map { nativeStyle.getDeclaredMethod(it).invoke(null) as Int }
                componentGeometryLast += " span=${spanX}x${spanY} layout=$layoutStyle"
                componentGeometryStage = "calculate-native-radius"
                val radius = if (publish.name == "x0" || loader.loadClass("gl.a").getDeclaredMethod("V").invoke(null) == true) {
                    val presenter = call(view, "getPresenter")
                    if (presenter != null && call(presenter, if (publish.name == "x0") "s5" else "p5") == true) {
                        // u8.o.b uses the component corner even when ROM blur is off.
                        val utility = loader.loadClass(if (publish.name == "x0") "k8.b" else "f8.b")
                        val instance = utility.getDeclaredMethod("Q").invoke(null)
                        (utility.getDeclaredMethod("a").invoke(instance) as Number).toFloat()
                    } else {
                        corner.invoke(null, args[0], args[1], layoutStyle, args[2], spanX, spanY) as Float
                    }
                } else {
                    val utility = loader.loadClass("f8.b")
                    val instance = utility.getDeclaredMethod("Q").invoke(null)
                    val icon = call(view, "getIconDrawable") as? Drawable ?: return@read null
                    val method = utility.getDeclaredMethod("K", *Array(4) { Int::class.javaPrimitiveType!! })
                    (method.invoke(instance, icon.intrinsicWidth, icon.intrinsicHeight, spanX, spanY) as Number).toFloat()
                }
                componentGeometryLast += " radius=$radius"
                if (!radius.isFinite() || radius <= 0f) { componentGeometryStage = "invalid-native-radius"; return@read null }
                componentGeometryHits++
                componentGeometryStage = "public-geometry-ready"
                NativeGeometry(bounds, radius)
            }
            val componentReader = smallFolderGeometry
            smallFolderGeometry = { view ->
                try {
                    componentReader?.invoke(view).also { geometry ->
                        if (geometry == null) componentGeometryStage = "unavailable:$componentGeometryStage"
                        else componentGeometryLast += " resolved=${geometry.bounds} radius=${geometry.radius}"
                    }
                } catch (error: Throwable) {
                    componentGeometryFailure = (error as? java.lang.reflect.InvocationTargetException)?.targetException?.javaClass?.simpleName
                        ?: error.javaClass.simpleName
                    componentGeometryStage = "failed:$componentGeometryStage"
                    null
                }
            }
            module.hook(publish).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    componentGeometryPublications++
                    val view = chain.thisObject as? View ?: return result
                    if (!changing) safely(module) {
                        readPlate(view)?.let { geometry ->
                            nativeGeometry[view] = geometry
                            folderProbe(view, Kind.SMALL, "native-component-plate-published")
                            update(view, Kind.SMALL)
                        }
                    }
                    return result
                }
            })
            componentGeometryStage = "interfaces-ready-await-host"
            componentPlateSite = publish.name
            installed++
        }.onFailure {
            componentGeometryFailure = it.javaClass.simpleName
            componentGeometryStage = "interface-resolution-failed"
            module.logE(TAG, "component plate metadata unavailable: ${it.javaClass.simpleName}")
        }
        hookClass(SMALL, setOf("onAttachedToWindow", "onConfigurationChanged", "setBlurRectF", "setFolderIconBlurEffect")) {
            discoverFolderRoot(it.rootView)
            update(it, Kind.SMALL)
        }
        hookClass(SMALL, setOf("cb", "K9", "V6", "O3", "s0")) { folder ->
            // M0 is an eligibility query used by B(), not a publication event.
            // Observing it recursively calls update -> B -> M0 -> update.
            // K9/V6/O3 publish f10511p3, the Drawable returned by getIconDrawable.
            // Re-read geometry after publication even if view bounds never changed.
            val geometry = runCatching { smallFolderGeometry?.invoke(folder) }.getOrNull()
            folderDiscoveryRetryAt.remove(folder)
            if (geometry != null) nativeGeometry[folder] = geometry else nativeGeometry.remove(folder)
            update(folder, Kind.SMALL)
        }
        // OS5 y5.m.C bakes a theme-dependent GradientDrawable into the preview
        // bitmap before drawing its text. Clearing View material cannot undo it.
        if (legacy15) runCatching {
            val pendingPlate = ThreadLocal<Boolean>()
            val utilities = loader.loadClass("y5.m")
            val span = loader.loadClass("p5.p")
            val signature = arrayOf(span, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                String::class.java, Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
            val compose = utilities.getDeclaredMethod("C", *signature)
            module.hook(compose).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (!iconsEnabled || chain.args[1] != 0 ||
                        !com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS))
                        return chain.proceed()
                    val previous = pendingPlate.get()
                    pendingPlate.set(true)
                    try { return chain.proceed() }
                    finally { if (previous == null) pendingPlate.remove() else pendingPlate.set(previous) }
                }
            })
            module.hook(android.graphics.drawable.GradientDrawable::class.java.getDeclaredMethod("draw", android.graphics.Canvas::class.java))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (pendingPlate.get() != true) return chain.proceed()
                        // Only the first gradient is the plate; title rendering
                        // and every unrelated drawable retain their native draw.
                        pendingPlate.set(false)
                        return null
                    }
                })
            installed += 2
        }.onFailure { module.logE(TAG, "launcher15 baked folder plate: $it") }
        // Observe composition without dropping the title-bearing background bitmap.
        // Its plate is removed inside g.D below, before native text is drawn.
        if (!legacy15) {
            val sites = mutableListOf<String>()
            for ((drawableClass, modelClass) in listOf("yb.q" to "i8.d", "ub.q" to "d8.d")) {
                runCatching {
                    val info = loader.loadClass(modelClass)
                    val preview = loader.loadClass(drawableClass)
                    val compose = preview.getDeclaredMethod("l", info,
                        Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    check(compose.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(compose.modifiers))
                    module.hook(compose).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            previewComposeCalls.incrementAndGet()
                            if (chain.args[4] == true) previewComposeWithPlate.incrementAndGet()
                            // D() supplies both the background and title here. Keep
                            // needBg so the native title survives bitmap composition.
                            return chain.proceed()
                        }
                    })
                    installed++
                    sites += "$drawableClass:ready"
                }.onFailure {
                    sites += "$drawableClass:${it.javaClass.simpleName}"
                    module.logE(TAG, "folder preview background composition $drawableClass: ${it.javaClass.simpleName}")
                }
            }
            previewCompositionSites = sites.joinToString(",")
            // Ba -> xc.f.K -> g.z -> g.A uses an Origin drawable, while
            // FolderIconDrawable.l -> g.D uses a gradient. Both then draw text.
            val pendingTitlePlate = ThreadLocal<Class<*>>()
            val backgroundSites = mutableListOf<String>()
            val backgroundMethods = listOf("u8" to "D", "u8" to "A", "z8" to "D", "z8" to "A").mapNotNull { (pkg, name) ->
                runCatching {
                    val signature = mutableListOf<Class<*>>()
                    if (name == "D") signature += loader.loadClass(SMALL)
                    signature += loader.loadClass("$pkg.w")
                    repeat(5) { signature += Int::class.javaPrimitiveType!! }
                    signature += String::class.java
                    signature += Long::class.javaPrimitiveType!!
                    repeat(if (name == "D") 2 else 5) { signature += Boolean::class.javaPrimitiveType!! }
                    val method = loader.loadClass("$pkg.g").getDeclaredMethod(name, *signature.toTypedArray())
                    check(java.lang.reflect.Modifier.isStatic(method.modifiers) &&
                        method.returnType == android.graphics.Bitmap::class.java)
                    val drawable = if (name == "D") android.graphics.drawable.GradientDrawable::class.java
                        else loader.loadClass(if (pkg == "u8") "l7.g0" else "q7.g0")
                    val drawOwner = if (name == "D") drawable else loader.loadClass("com.originui.core.utils.z")
                    check(drawOwner.isAssignableFrom(drawable))
                    val draw = drawOwner.getDeclaredMethod("draw", android.graphics.Canvas::class.java)
                    backgroundSites += "$pkg.g.$name:resolved"
                    Triple(method, draw, drawable)
                }.onFailure { backgroundSites += "$pkg.g.$name:${it.javaClass.simpleName}" }.getOrNull()
            }
            if (backgroundMethods.isNotEmpty()) runCatching {
                for (draw in backgroundMethods.map { it.second }.distinct()) {
                    module.hook(draw).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (pendingTitlePlate.get()?.isInstance(chain.thisObject) != true) return chain.proceed()
                            pendingTitlePlate.remove()
                            titleBackgroundPlateSkips.incrementAndGet()
                            previewPlateSkips.incrementAndGet()
                            return null
                        }
                    })
                    installed++
                }
                for ((method, _, drawable) in backgroundMethods) {
                    module.hook(method).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            titleBackgroundCalls.incrementAndGet()
                            val previous = pendingTitlePlate.get()
                            val colorIndex = if (method.name == "D") 2 else 1
                            val folderMatches = method.name != "D" || (chain.args[0] as? View)?.javaClass?.name == SMALL
                            val enabled = folderMatches && chain.args[colorIndex] == 0 &&
                                iconsEnabled && com.example.liquidglass.GlassSampling.enabled(
                                    com.example.liquidglass.GlassSampling.Scene.FOLDERS)
                            if (enabled) pendingTitlePlate.set(drawable) else pendingTitlePlate.remove()
                            try { return chain.proceed() }
                            finally {
                                if (previous == null) pendingTitlePlate.remove() else pendingTitlePlate.set(previous)
                            }
                        }
                    })
                    installed++
                    backgroundSites += "${method.declaringClass.name}.${method.name}:hooked"
                }
            }.onFailure { backgroundSites += "hook:${it.javaClass.simpleName}" }
            titleBackgroundSites = backgroundSites.joinToString(",")
            // On the observed native path Ba supplies a drawable to s0, while
            // B6 draws the preview separately. Observe before changing either.
            runCatching {
                val folder = loader.loadClass(SMALL)
                val model = loader.loadClass("com.bbk.launcher2.launcherCommon.mode.a")
                val factory = folder.getDeclaredMethod("Ba", model)
                check(Drawable::class.java.isAssignableFrom(factory.returnType) &&
                    !java.lang.reflect.Modifier.isStatic(factory.modifiers))
                module.hook(factory).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        if (result is Drawable) nativeFolderDrawablePublications.incrementAndGet()
                        return result
                    }
                })
                nativeFolderDrawableSite = "Ba:ready"
                installed++
            }.onFailure { nativeFolderDrawableSite = "Ba:${it.javaClass.simpleName}" }
        }
        // The preview Drawable/span may be bound asynchronously after attach and
        // after an unchanged layout. cb is the verified FolderIcon preview binder.
        for (name in listOf("onResume", "onWindowFocusChanged")) {
            android.app.Activity::class.java.declaredMethods.filter { it.name == name }.forEach { method ->
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val activity = chain.thisObject as? android.app.Activity ?: return result
                        if (activity.javaClass.name.startsWith("com.bbk.launcher2.") &&
                            (name != "onWindowFocusChanged" || chain.args.firstOrNull() == true)) {
                            discoverFolderRoot(activity.window.decorView)
                        }
                        return result
                    }
                })
            }
        }
        // A Workspace transition can reapply native material while reusing the
        // folder display list. Clear that parallel plane without re-entering
        // folder update, rebinding the preview, or changing native geometry.
        View::class.java.declaredMethods.filter {
            it.name in setOf("setMaterial", "setMaterialCustomized", "setMaterialForce")
        }.forEach { method ->
            runCatching { module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return result
                    if (!changing && Looper.myLooper() == Looper.getMainLooper() &&
                        hosts[view] in setOf(Kind.SMALL, Kind.ORIGIN_BLUR) && HookGlassController.hasGlassBackground(view)) {
                        changing = true
                        try { runCatching { clearMaterial?.invoke(view) } }
                        finally { changing = false }
                    }
                    return result
                }
            }) }.onFailure { module.logE(TAG, "folder native plane ${method.name}: $it") }
        }
        // Composite-folder close callbacks restore BitmapDrawables (or null)
        // directly, bypassing both material setters and a size/layout change.
        // Reclaim the background synchronously, before the next display list.
        runCatching {
            module.hook(View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val view = chain.thisObject as? View ?: return result
                        if (!changing && !HookGlassController.isInstalling() &&
                            Looper.myLooper() == Looper.getMainLooper() && isInnerFolderPreview(view)) {
                            previewBackgroundEvents++
                            // A real ROM replacement is a new publication, not a
                            // timer retry. Do not reset a currently executing update.
                            if (updatingFolder.get() != true) recovery.remove(view)
                            safely(module) { update(view, Kind.PREVIEW) }
                        }
                        if (!changing && !HookGlassController.isInstalling() && view.javaClass.name == PREVIEW_ANIM) {
                            val bitmap = (chain.args[0] as? android.graphics.drawable.BitmapDrawable)?.bitmap
                            val shape = bitmap?.let { previewAnimationBitmaps[it] }
                            if (shape != null) {
                                previewAnimationShapes[view] = shape
                                safely(module) { update(view, Kind.PREVIEW_ANIM) }
                            }
                        }
                        if (!changing && !HookGlassController.isInstalling() && view.javaClass == View::class.java &&
                            originMorphOwner?.invoke(view) != null) safely(module) { update(view, Kind.ORIGIN_MORPH) }
                        if (!changing && !HookGlassController.isInstalling() &&
                            Looper.myLooper() == Looper.getMainLooper() && iconsEnabled &&
                            com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS) &&
                            HookGlassController.isGlassHost(view) && !HookGlassController.hasGlassBackground(view)) {
                            val kind = hosts[view] ?: return result
                            if (kind == Kind.SMALL || kind == Kind.ORIGIN || kind == Kind.ORIGIN_BLUR || kind == Kind.ORIGIN_MORPH || kind == Kind.PREVIEW || kind == Kind.PREVIEW_ANIM)
                                safely(module) { update(view, kind) }
                        }
                        return result
                    }
                })
        }.onFailure { module.logE(TAG, "folder background handoff: $it") }
        // Legacy geometry adapters still use their verified native callbacks.
        if (legacy15) runCatching {
            hookClass(DOCK15, setOf("r")) { update(it, Kind.DOCK) }
            hookClass("com.bbk.launcher2.ui.hotseat.Hotseat", setOf("onFinishInflate", "m3", "onLayout")) { owner ->
                val field = owner.javaClass.getDeclaredField("f").apply { isAccessible = true }
                (field.get(owner) as? View)?.let { update(it, Kind.DOCK) }
            }
            // 15.0.1.660 submits material geometry through u4.j, not dj.c.
            val blur = loader.loadClass("u4.j")
            for (name in listOf("n", "v")) {
                val params = if (name == "v") arrayOf(View::class.java, RectF::class.java, Float::class.javaPrimitiveType!!)
                    else arrayOf(View::class.java, Float::class.javaPrimitiveType!!)
                module.hook(blur.getDeclaredMethod(name, *params)).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val view = chain.args[0] as? View ?: return result
                        val kind = when (view.javaClass.name) { DOCK15 -> Kind.DOCK; ORIGIN_BLUR -> Kind.ORIGIN_BLUR; SMALL -> Kind.SMALL; else -> return result }
                        if (!changing) safely(module) {
                            val radius = (chain.args.last() as Number).toFloat()
                            val bounds = if (name == "v") Rect().also { (chain.args[1] as RectF).roundOut(it) }
                                else originBlurBounds(view) ?: Rect(0, 0, view.width, view.height)
                            if (radius.isFinite() && radius >= 0f) nativeGeometry[view] = NativeGeometry(bounds, radius)
                            update(view, kind)
                        }
                        return result
                    }
                })
            }
            module.hook(loader.loadClass("y5.l0").getDeclaredMethod("H3", Outline::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, View::class.java))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.args[6] as? View
                        if (view != null && view.javaClass.name in setOf(ORIGIN, ORIGIN_BLUR, SMALL)) {
                            val r = (chain.args[5] as Number).toFloat()
                            if (r.isFinite() && r >= 0f) nativeGeometry[view] = NativeGeometry(Rect(
                                chain.args[1] as Int, chain.args[2] as Int, chain.args[3] as Int, chain.args[4] as Int), r)
                        }
                        return chain.proceed()
                    }
                })
            module.hook(loader.loadClass("q4.k0").getDeclaredMethod("h", android.content.Context::class.java, View::class.java))
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val view = chain.args[1] as? View ?: return result
                        if (!changing && hosts.containsKey(view)) safely(module) { update(view, hosts[view]!!) }
                        return result
                    }
                })
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("launcher15-install", "[launcher15] HotseatBlurView/u4.j/y5.l0 installed")
        }.onFailure {
            module.logE(TAG, "optional launcher15 adapter: $it")
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("launcher15-optional", "[launcher15-optional] $it; framework geometry hooks remain active")
        }
        hookClass(ORIGIN, setOf("onAttachedToWindow", "onLayout", "setRoundRect", "setBackgroundIconDrawable")) { update(it, Kind.ORIGIN) }
        hookClass(PREVIEW, setOf("setBackgroundPreviewDrawable", "setOriginFolderPreview", "c", "onAttachedToWindow", "onLayout")) {
            update(it, Kind.PREVIEW)
        }
        hookClass(SEARCH, setOf("onFinishInflate", "b", "setVisibility", "setIndicatorSearchAlpha")) {
            updateSearch(it)
        }
        hookClass("com.bbk.launcher2.ui.indicator.IndicatorTipView", setOf("onFinishInflate", "b", "a")) { owner ->
            val id = owner.resources.getIdentifier("indicator_tip_bg", "id", "com.bbk.launcher2")
            owner.findViewById<View>(id)?.let { update(it, Kind.TIP) }
        }
        hookClass("com.bbk.launcher2.ui.indicator.ScrollIndicator", setOf("onFinishInflate", "b", "g", "k", "l", "s", "setIndicatorBg")) { owner ->
            val background = if (legacy15) runCatching { owner.javaClass.getField("p").get(owner) as? View }.getOrNull()
                else call(owner, "getIndicatorBg") as? View
            background?.let { update(it, Kind.TIP) }
        }
        // The ROM's W() correction only runs in night mode. With the native
        // indicator plate removed, its daylight dark glyph can vanish on Home.
        // Preserve native selection/animation alpha; correct foreground only.
        hookClass("com.bbk.launcher2.ui.indicator.CountIndicator",
            setOf("onFinishInflate", "V", "W", "q", "r", "setCurrentLevel", "z", "d0", "A")) { root ->
            fun tint(view: View) {
                if (view is android.widget.ImageView) {
                    // Use the ROM's actual opaque white glyph. Tint alone does
                    // not remove its daylight foreground material/blend state.
                    val id = view.resources.getIdentifier("launcher_indicator_selected_light", "drawable", "com.bbk.launcher2")
                    if (view.parent === call(root, "s") && id != 0) {
                        clearMaterial?.invoke(view)
                        view.setImageDrawable(view.resources.getDrawable(id, view.context.theme).mutate())
                    }
                    view.imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
                }
                if (view is android.view.ViewGroup) for (index in 0 until view.childCount) tint(view.getChildAt(index))
            }
            tint(root)
            (call(root, "getmFoldScreenIndicator") as? View)?.let { fold ->
                fold.javaClass.getMethod("setIndicatorColor", Int::class.javaPrimitiveType)
                    .invoke(fold, android.graphics.Color.WHITE)
            }
            val state = StringBuilder()
            fun describe(view: View, depth: Int) {
                state.append(" ${view.javaClass.simpleName}[${view.width}x${view.height},v=${view.visibility},a=${view.alpha},x=${view.translationX}]")
                if (depth > 0 && view is android.view.ViewGroup)
                    for (index in 0 until view.childCount) describe(view.getChildAt(index), depth - 1)
            }
            describe(root, 2)
            var ancestor = root.parent as? View
            repeat(3) { ancestor?.let { describe(it, 0); ancestor = it.parent as? View } }
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
                "indicator-${root.visibility}-${(call(root, "s") as? View)?.visibility}", "[indicator-state]$state")
        }
        hookClass(ORIGIN_BLUR, setOf("onAttachedToWindow", "setRoundRect", "show", "z", "C")) { view ->
            update(view, Kind.ORIGIN_BLUR)
        }
        for (name in listOf("com.bbk.launcher2.ui.folder.FolderMain",
            "com.bbk.launcher2.ui.originfolder.OriginFolderMain",
            "com.bbk.launcher2.ui.folder.Folder", "com.bbk.launcher2.ui.originfolder.OriginFolder")) {
            hookClass(name, setOf("onAttachedToWindow", "onFinishInflate", "G4", "A4")) { owner ->
                val panel = call(owner, "getFolder") as? View ?: return@hookClass
                if (legacy15 && name in setOf("com.bbk.launcher2.ui.folder.Folder", "com.bbk.launcher2.ui.originfolder.OriginFolder")) {
                    // Normal Folder J/K are folder_left_tip/folder_right_tip,
                    // not a background plate. Never derive its lens from tips.
                    val fields = if (name.endsWith("OriginFolder")) listOf("D", "E") else emptyList()
                    val fills = fields.mapNotNull { field ->
                        runCatching { owner.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(owner) as? View }.getOrNull()
                    }
                    panelFills15[panel] = fills.map { WeakReference(it) }
                    val nativeRadius = fills.mapNotNull { fill ->
                        (fill.background as? android.graphics.drawable.GradientDrawable)?.let { it.cornerRadii?.maxOrNull() ?: it.cornerRadius }
                    }.maxOrNull()
                    if (nativeRadius != null && nativeRadius > 0f)
                        nativeGeometry[panel] = NativeGeometry(Rect(0, 0, panel.width, panel.height), nativeRadius)
                }
                if (!hosts.containsKey(panel)) {
                    hosts[panel] = Kind.PANEL
                    panel.addOnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
                        if (!changing) safely(module) { update(changed, Kind.PANEL) }
                    }
                }
                // Apply after inflation/layout; never put a lens on the full-screen drag layer.
                panel.post { safely(module) { update(panel, Kind.PANEL) } }
            }
        }
        module.log(4, TAG, "installed=$installed launcherAdapter=${if (legacy15) "15" else "16"}")
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
            "launcher-install", "[folder] hooks=$installed icons=$iconsEnabled panel=$panelEnabled",
        )
    }

    private fun updateSearch(owner: View) {
        // Search text fades while its owner remains visible above the page dots.
        // Put the lens on that same fading content, not the persistent owner.
        if (HookGlassController.isGlassHost(owner)) HookGlassController.detach(owner)
        val id = owner.resources.getIdentifier("indicator_container", "id", "com.bbk.launcher2")
        val content = owner.findViewById<View>(id) ?: return
        // Disabled search remains native. Do not re-enter adaptation on every
        // search-animation draw; live preference updates already detach hosts.
        if (!searchEnabled && !HookGlassController.isGlassHost(content)) return
        if (searchEnabled && HookGlassController.hasGlassBackground(content)) return
        update(content, Kind.SEARCH)
    }

    private fun call(view: Any, name: String): Any? {
        val key = view.javaClass to name
        val method = methods.getOrPut(key) { view.javaClass.getMethod(name).apply { isAccessible = true } }
        return method.invoke(view)
    }

    /** Exact 773 outline-provider formula, including the ROM's grid/morph interpolation.
     * Only bounds may come from the real background Drawable when getRoundRect is not published.
     * Never estimate a radius from width/height or substitute a generic round rectangle.
     */
    private fun installOrigin773Geometry(module: HookEntry, loader: ClassLoader) {
        runCatching {
            val container = loader.loadClass(ORIGIN)
            val spanClass = loader.loadClass("k7.j")
            val spanX = spanClass.getField("c").also { check(it.type == Int::class.javaPrimitiveType) }
            val spanY = spanClass.getField("d").also { check(it.type == Int::class.javaPrimitiveType) }
            val sourceSpan = container.getField("r")
            val targetSpan = container.getField("s")
            val morphSpan = container.getField("A")
            val fraction = container.getField("z").also { check(it.type == Float::class.javaPrimitiveType) }
            val gridMode = loader.loadClass("el.a").getMethod("V")
            val style = loader.loadClass("t8.q")
            val cornerStyle = style.getMethod("h")
            val iconStyle = style.getMethod("j")
            val corner = loader.loadClass("t8.r").getMethod("P", *Array(5) { Int::class.javaPrimitiveType!! })
            check(corner.returnType == Float::class.javaPrimitiveType)
            val grid = loader.loadClass("e8.b")
            val gridInstance = grid.getMethod("Q")
            val gridCorner = grid.getMethod("c", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val environment = loader.loadClass("t8.d").getMethod("a")
            var hostVersion: String? = null
            fun spans(value: Any?): Pair<Int,Int> {
                if(value == null)return 1 to 1 // Same fallback as the audited native provider.
                return spanX.getInt(value) to spanY.getInt(value)
            }
            fun gridRadius(value: Any?): Float {
                val (x,y)=spans(value)
                return (gridCorner.invoke(gridInstance.invoke(null),x,y) as Number).toFloat()
            }
            originFolderGeometry = read@ { view ->
                if(hostVersion == null) {
                    @Suppress("DEPRECATION")
                    val version=view.context.packageManager.getPackageInfo("com.bbk.launcher2",0).versionName
                    hostVersion=version ?: "unknown"
                }
                if(hostVersion != "16.0.0.773")return@read null
                val owner=call(view,"getOriginFolderIcon")
                val ownerSpan=owner?.let {call(it,"getCellAndSpan")}
                val morph=owner?.let {call(it,"M4") as? Boolean} == true
                val radius=if(gridMode.invoke(null) == true) {
                    val from=sourceSpan.get(view) ?: return@read null
                    val start=gridRadius(from)
                    if(morph) {
                        val to=targetSpan.get(view) ?: return@read null
                        start+(gridRadius(to)-start)*fraction.getFloat(view)
                    }else start
                }else {
                    val (x,y)=spans(ownerSpan)
                    val start=if(morph)gridRadius(ownerSpan) else {
                        val styleValue=cornerStyle.invoke(null) as Int
                        val nativeEnvironment=environment.invoke(null) ?: return@read null
                        val layoutOwner=call(nativeEnvironment,"y") ?: return@read null
                        val layoutType=if(owner?.let {call(it,"M0")} == true)5 else call(layoutOwner,"S") as Int
                        (corner.invoke(null,if(styleValue == 0)1 else styleValue,layoutType,
                            iconStyle.invoke(null),x,y) as Number).toFloat().toInt().toFloat()
                    }
                    if(morph)start+(gridRadius(morphSpan.get(view))-start)*fraction.getFloat(view) else start
                }
                if(!radius.isFinite() || radius <= 0f)return@read null
                val bounds=(call(view,"getRoundRect") as? Rect)?.takeUnless {it.isEmpty}
                    ?: (call(view,"getBackgroundIconDrawable") as? Drawable)?.bounds?.takeUnless {it.isEmpty}
                    ?: return@read null
                if(bounds.left<0 || bounds.top<0 || bounds.right>view.width || bounds.bottom>view.height)return@read null
                originShapeReports[view]="source=773-native-provider-formula bounds=$bounds radius=$radius morph=$morph"
                NativeGeometry(Rect(bounds),radius)
            }
            originShapeAdapterState="ready-773-native-provider-formula-version-gated"
        }.onFailure {
            originShapeAdapterState="773-provider-resolve-failed-${it.javaClass.simpleName}"
            module.logE(TAG,"773 component folder shape lookup: ${it.javaClass.simpleName}")
        }
    }

    // New launcher builds can retain these public shape APIs while changing
    // the obfuscated owner/span classes. Only accept an actual rounded outline;
    // never invent a radius from the container dimensions.
    private fun originPublicGeometry(view: View): NativeGeometry? {
        val report = StringBuilder()
        fun failure(error: Throwable): String =
            ((error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error).javaClass.simpleName
        fun inspect(name: String): Any? = try {
            val value = call(view, name)
            report.append(name).append('=').append(when (value) {
                null -> "null"
                is Rect -> "$value empty=${value.isEmpty}"
                is Drawable -> "${value.javaClass.name} bounds=${value.bounds}"
                else -> value.javaClass.name
            }).append(';')
            value
        } catch (error: Exception) {
            report.append(name).append("=error:").append(failure(error)).append(';')
            null
        }
        try {
            nativeOutlineGeometry(view)?.let {
                report.append("source=host-outline;")
                return it
            }
            nativeGeometry[view]?.takeIf { !it.bounds.isEmpty && it.bounds.left >= 0 && it.bounds.top >= 0 &&
                it.bounds.right <= view.width && it.bounds.bottom <= view.height }?.let {
                report.append("source=native-outline-submission;")
                return it
            }
            // These getters are observed on 811. Do not invoke arbitrary methods
            // on the returned params/owner or interpret unnamed numeric fields.
            inspect("getRoundRect")
            inspect("getOriginFolderIcon")
            inspect("getOriginFolderParams")
            val drawable = inspect("getBackgroundIconDrawable") as? Drawable ?: return null
            val outline = Outline()
            drawable.getOutline(outline)
            val bounds = Rect()
            val hasRect = outline.getRect(bounds)
            report.append("drawableOutline empty=${outline.isEmpty} rect=$hasRect bounds=$bounds radius=${outline.radius};")
            if (outline.isEmpty || !hasRect || bounds.isEmpty || !outline.radius.isFinite() || outline.radius <= 0f) {
                report.append("skip=no-valid-rounded-outline;")
                return null
            }
            if (bounds.left < 0 || bounds.top < 0 || bounds.right > view.width || bounds.bottom > view.height) {
                report.append("skip=outline-outside-host;")
                return null
            }
            report.append("source=drawable-outline;")
            return NativeGeometry(Rect(bounds), outline.radius)
        } catch (error: Exception) {
            report.append("error=").append(failure(error))
            return null
        } finally {
            originShapeReports[view] = report.toString().take(1000)
        }
    }

    private fun originBlurBounds(view: View): Rect? {
        val fields = view.javaClass.declaredFields.filter { it.type == Rect::class.java }
        if (fields.size != 1) return null
        return Rect(fields.single().apply { isAccessible = true }.get(view) as? Rect ?: return null)
    }

    private fun isFolderDrag(view: View): Boolean = runCatching {
        val origin = call(view, "getOriginView") as? View ?: return@runCatching false
        generateSequence(origin.javaClass as Class<*>?) { it.superclass }
            .any { it.name == SMALL || it.name == "com.bbk.launcher2.ui.originfolder.OriginFolderIcon" } &&
            call(origin, "B") == true
    }.getOrDefault(false)

    /** Bound missing-plate recovery across ALL callers, including drawChild and layout.
     * A failed shape lookup leaves native material untouched; no synthetic geometry.
     * Timing is observational: a synchronous ROM call cannot be preempted here.
     */
    private fun update(view: View, kind: Kind) {
        if (updatingFolder.get() == true) { updateReentrySkips++; return }
        updatingFolder.set(true)
        try { updateGuarded(view, kind) }
        finally { updatingFolder.remove() }
    }

    private fun updateGuarded(view: View, kind: Kind) {
        if (recovery[view]?.busy == true) { recoveryDefers++; return }
        val guarded = kind in setOf(Kind.SMALL, Kind.ORIGIN, Kind.ORIGIN_BLUR, Kind.ORIGIN_MORPH, Kind.PREVIEW) &&
            iconsEnabled && com.example.liquidglass.GlassSampling.enabled(com.example.liquidglass.GlassSampling.Scene.FOLDERS) &&
            view.isAttachedToWindow && view.width > 0 && view.height > 0 &&
            !HookGlassController.hasGlassBackground(view)
        if (!guarded) { updateImpl(view, kind); return }
        val state = recovery[view]?.takeIf { it.width == view.width && it.height == view.height }
            ?: Recovery(view.width, view.height).also { recovery[view] = it }
        val now = android.os.SystemClock.uptimeMillis()
        if (state.busy || state.stopped || now < state.nextAt) { recoveryDefers++; return }
        state.busy = true
        state.attempts++
        recoveryAttempts++
        state.reason = "no-background-after-update"
        try {
            updateImpl(view, kind)
        } catch (failure: Exception) {
            state.reason = "exception-${failure.javaClass.simpleName}"
            folderProbe(view, kind, state.reason)
        } finally {
            state.busy = false
            val elapsed = android.os.SystemClock.uptimeMillis() - now
            recoveryLastMs = elapsed
            recoveryMaxMs = maxOf(recoveryMaxMs, elapsed)
            if (HookGlassController.hasGlassBackground(view)) {
                recovery.remove(view)
            } else {
                state.nextAt = android.os.SystemClock.uptimeMillis() +
                    (250L shl (state.attempts - 1).coerceIn(0, 4))
                if (state.attempts >= 6 || elapsed >= 32L) {
                    state.stopped = true
                    recoveryStops++
                    folderProbe(view, kind, "recovery-stopped-${if (elapsed >= 32L) "slow" else "limit"}-${state.reason}")
                }
            }
        }
    }

    private fun updateImpl(view: View, kind: Kind) {
        if (Build.VERSION.SDK_INT < 33) return
        if (watched.put(view, true) == null) {
            // Discovery often runs before measurement. Track layout independently
            // from hosts: a native-radius callback may already have registered it.
            view.addOnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
                if (!changing) runCatching { update(changed, kind) }.onFailure {
                    com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-layout-error", "[folder-layout-error] $it")
                }
            }
        }
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-visit-$kind",
            "[folder-visit] kind=$kind cls=${view.javaClass.name} size=${view.width}x${view.height} bg=${view.background?.javaClass?.name}")
        hosts[view] = kind
        val materialScene = when (kind) {
            Kind.DOCK -> com.example.liquidglass.GlassSampling.Scene.DOCK
            Kind.SEARCH, Kind.TIP -> com.example.liquidglass.GlassSampling.Scene.SEARCH
            Kind.DRAG, Kind.MENU -> com.example.liquidglass.GlassSampling.Scene.MENU
            else -> com.example.liquidglass.GlassSampling.Scene.FOLDERS
        }
        com.example.liquidglass.GlassSampling.setScene(view, materialScene)
        val enabled = com.example.liquidglass.GlassSampling.enabled(materialScene) && when (kind) {
            Kind.DOCK -> dockEnabled
            Kind.MENU -> menuEnabled
            Kind.SEARCH, Kind.TIP -> searchEnabled
            Kind.PANEL -> panelEnabled
            else -> iconsEnabled
        }
        if (!enabled) {
            folderProbe(view, kind, "disabled-by-setting")
            if (legacy15 && kind == Kind.MENU) {
                val queue = ArrayDeque<View>()
                queue.add(view)
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 96) {
                    val part = queue.removeFirst()
                    panelOriginalFills15.remove(part)?.let { part.background = it }
                    if (part is android.view.ViewGroup) for (index in 0 until part.childCount) queue.add(part.getChildAt(index))
                }
            }
            if (kind == Kind.MENU) originalTextColors.entries.toList().forEach { (text, colors) ->
                if (text.rootView === view.rootView) text.setTextColor(colors)
            }
            if (kind == Kind.MENU) originalIconTints.entries.toList().forEach { (icon, original) ->
                if (icon.rootView === view.rootView) { systemIconForegrounds.remove(icon); icon.imageTintList = original.tint; icon.colorFilter = original.filter }
            }
            if (HookGlassController.isGlassHost(view)) {
                changing = true
                try {
                    HookGlassController.detach(view)
                    if (kind == Kind.PANEL) panelFills15[view]?.forEach { reference ->
                        reference.get()?.let { fill -> panelOriginalFills15.remove(fill)?.let { fill.background = it } }
                    }
                    if (kind == Kind.SMALL) {
                        val icon = call(view, "getIconDrawable") as? Drawable
                        view.javaClass.getMethod("setFolderIconBlurEffect", Drawable::class.java).invoke(view, icon)
                    } else if (kind == Kind.DOCK) {
                        call(view, "r")
                    } else if (kind == Kind.DRAG) {
                        // Native onDraw reinstates its material and geometry.
                        call(view, "k")
                    } else if (kind == Kind.ORIGIN_BLUR) {
                        restoreMaterial?.invoke(null, view.context, view)
                        val builder = call(view, "getBuilder")
                        nativeGeometry[view]?.let { shape ->
                            builder?.javaClass?.getMethod(if (legacy15) "j" else "h", Float::class.javaPrimitiveType)?.invoke(builder, shape.radius)
                        }
                    }
                } finally { changing = false }
            }
            return
        }
        if (view.width <= 0 || view.height <= 0) {
            folderProbe(view, kind, "await-layout")
            return
        }
        if (kind == Kind.ORIGIN_MORPH && view.background == null) {
            HookGlassController.detach(view)
            return
        }
        if (kind == Kind.ORIGIN && call(view, "getBackgroundIconDrawable") == null) {
            // No native drawable can also be a stable component/night layout.
            // Only suppress our plate when the ROM has transferred it to a
            // visible morph-button sibling; null alone is not a hide signal.
            if (originMorphActive?.invoke(view) == true) {
                folderProbe(view, kind, "origin-morph-active")
                HookGlassController.detach(view)
                return
            }
        }
        if (kind == Kind.PREVIEW && call(view, "getBackgroundPreviewDrawable") == null) {
            folderProbe(view, kind, "preview-background-absent", true)
            HookGlassController.detach(view)
            return
        }
        val rect = when (kind) {
            Kind.SMALL -> {
                if (clearMaterial == null) { folderProbe(view, kind, "clearMaterial-unavailable", true); return }
                // Native-blur folders keep their preview separate from the background.
                // Coloured/theme folders can bake the background into the preview bitmap.
                if (legacy15) {
                    val colorIndex = call(view, "getFolderColorIndex") as? Number
                    if (colorIndex != null && colorIndex.toInt() != 0) {
                        folderProbe(view, kind, "colored-folder-preserved")
                        HookGlassController.detach(view)
                        return
                    }
                    nativeOutlineGeometry(view)?.let { nativeGeometry[view] = it }
                } else if (call(view, "B") != true) {
                    // Preserve explicitly coloured folders. Default folders must
                    // retain liquid glass even if the ROM's night/widget mode
                    // does not create a material region or invoke dj.c.A.
                    val colorIndex = call(view, "getFolderColorIndex") as? Number
                    if (colorIndex != null && colorIndex.toInt() != 0) {
                        folderProbe(view, kind, "colored-folder-preserved")
                        HookGlassController.detach(view)
                        return
                    }
                    nativeGeometry[view] = runCatching { smallFolderGeometry?.invoke(view) }.getOrElse {
                        folderProbe(view, kind, "geometry-invoke-${it.javaClass.simpleName}", true)
                        null
                    } ?: nativeGeometry[view]?.takeIf { geometry ->
                        val bounds = geometry.bounds
                        !bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 &&
                            bounds.right <= view.width && bounds.bottom <= view.height
                    } ?: nativeOutlineGeometry(view) ?: run { folderProbe(view, kind, "geometry-unavailable", true); return }
                }
                // ROM eligibility B() may be true before its geometry callback runs.
                // Use the same verified adapter/outline rather than waiting forever for that callback.
                val geometry = nativeGeometry[view] ?: nativeOutlineGeometry(view)
                    ?: runCatching { smallFolderGeometry?.invoke(view) }.getOrElse {
                        val cause = (it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it
                        folderProbe(view, kind, "geometry-invoke-${cause.javaClass.simpleName}", true)
                        null
                    }
                    ?: run { folderProbe(view, kind, "geometry-unavailable", true); return }
                nativeGeometry[view] = geometry
                Rect(geometry.bounds)
            }
            Kind.ORIGIN -> {
                val geometry = runCatching { originFolderGeometry?.invoke(view) }.onFailure {
                    val cause = (it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it
                    folderProbe(view, kind, "origin-adapter-invoke-${cause.javaClass.simpleName}")
                }.getOrNull()
                    ?: originPublicGeometry(view)?.also {
                        folderProbe(view, kind, "origin-public-outline-adapter")
                    }
                geometry?.let { nativeGeometry[view] = it }
                val publicBounds = runCatching { call(view, "getRoundRect") as? Rect }.getOrNull()
                    ?.takeUnless { it.isEmpty }
                Rect(nativeGeometry[view]?.bounds ?: publicBounds
                    ?: run { folderProbe(view, kind, "origin-bounds-unavailable", true); return })
            }
            Kind.ORIGIN_BLUR -> {
                val bounds = originBlurBounds(view) ?: Rect(0, 0, view.width, view.height)
                val builder = call(view, "getBuilder") ?: run { folderProbe(view, kind, "origin-builder-unavailable", true); return }
                val fields = builder.javaClass.declaredFields.filter { it.type == Float::class.javaPrimitiveType }
                if (fields.size == 1) {
                    val radius = fields.single().apply { isAccessible = true }.getFloat(builder)
                    if (radius.isFinite() && radius >= 0f) nativeGeometry[view] = NativeGeometry(Rect(bounds), radius)
                }
                bounds
            }
            Kind.ORIGIN_MORPH -> {
                val geometry = originMorphGeometry?.invoke(view) ?: return
                nativeGeometry[view] = geometry
                Rect(geometry.bounds)
            }
            Kind.PANEL -> Rect(0, 0, view.width, view.height)
            Kind.DRAG -> Rect(nativeGeometry[view]?.bounds ?: return)
            Kind.MENU -> {
                val radius = menuRadius?.invoke(view) ?: nativeOutlineGeometry(view)?.radius ?: return
                nativeGeometry[view] = NativeGeometry(Rect(0, 0, view.width, view.height), radius)
                Rect(0, 0, view.width, view.height)
            }
            Kind.SEARCH -> {
                val id = view.resources.getIdentifier("launcher_35dp", "dimen", "com.bbk.launcher2")
                if (id == 0) return
                val radius = view.resources.getDimension(id)
                val bounds = Rect(0, 0, view.width, view.height)
                nativeGeometry[view] = NativeGeometry(bounds, radius)
                bounds
            }
            Kind.TIP -> {
                val id = view.resources.getIdentifier("size_xxhdpi_55px", "dimen", "com.bbk.launcher2")
                if (id == 0 && !legacy15) return
                val radius = if (legacy15) nativeOutlineGeometry(view)?.radius ?: minOf(view.width, view.height) / 2f
                    else view.resources.getDimension(id)
                nativeGeometry[view] = NativeGeometry(Rect(0, 0, view.width, view.height), radius)
                Rect(0, 0, view.width, view.height)
            }
            Kind.PREVIEW -> {
                val shape = innerPreviewGeometry(view) ?: run {
                    folderProbe(view, kind, "inner-preview-geometry-unavailable")
                    return
                }
                nativeGeometry[view] = shape
                Rect(shape.bounds)
            }
            Kind.PREVIEW_ANIM -> {
                val shape = previewAnimationShapes[view] ?: return
                // BitmapDrawable uses the View's drawable bounds. Keep its native
                // transparent padding and let the ROM animate the View transform.
                val bitmap = (view.background as? android.graphics.drawable.BitmapDrawable)?.bitmap
                if (bitmap != null && !bitmap.isRecycled) {
                    val sx = view.width.toFloat() / bitmap.width
                    val sy = view.height.toFloat() / bitmap.height
                    nativeGeometry[view] = NativeGeometry(Rect(
                        (shape.bounds.left * sx).toInt(), (shape.bounds.top * sy).toInt(),
                        (shape.bounds.right * sx).toInt(), (shape.bounds.bottom * sy).toInt()), shape.radius * minOf(sx, sy))
                }
                Rect(nativeGeometry[view]?.bounds ?: return)
            }
            Kind.DOCK -> {
                // q recomputes the ROM radius from current icon style/layout.
                // Prevent its native material callbacks from re-entering update.
                if (view.javaClass.name != DOCK15) {
                    changing = true
                    try { call(view, "q") } finally { changing = false }
                }
                val legacyRadius = if (view.javaClass.name == DOCK15) {
                    val id = view.resources.getIdentifier("hotseat_blur_radius", "dimen", "com.bbk.launcher2")
                    if (id != 0) view.resources.getDimension(id) else null
                } else null
                val radius = legacyRadius ?: (call(view, "getRadius") as? Number)?.toFloat()
                    ?: nativeOutlineGeometry(view)?.radius ?: return
                nativeGeometry[view] = NativeGeometry(Rect(0, 0, view.width, view.height), radius)
                Rect(0, 0, view.width, view.height)
            }
        }
        if (rect.isEmpty || !rect.intersect(0, 0, view.width, view.height)) { folderProbe(view, kind, "invalid-bounds", true); return }
        if (kind == Kind.PANEL && view.height >= view.rootView.height * 0.9f) {
            folderProbe(view, kind, "fullscreen-container-needs-background-child", true)
            return
        }
        val outline = Outline()
        runCatching { view.outlineProvider?.getOutline(view, outline) }
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-shape-$kind",
            "[folder-shape] kind=$kind rect=$rect outlineEmpty=${outline.isEmpty} outlineRadius=${outline.radius} native=${nativeGeometry[view]}")
        if (kind == Kind.ORIGIN_BLUR) nativeGeometry[view]?.let {
            nativeGeometry[view] = NativeGeometry(Rect(rect), it.radius)
        }
        val radius = if (kind != Kind.ORIGIN && kind != Kind.PANEL) nativeGeometry[view]?.radius ?: run { folderProbe(view, kind, "radius-unavailable", true); return }
            else nativeOutlineGeometry(view)?.radius
                ?: nativeGeometry[view]?.radius ?: run { folderProbe(view, kind, "radius-unavailable", true); return }
        changing = true
        try {
            // Folder animation handoff must reuse the warmed lens. Remember
            // the ROM replacement for disable without dropping the RenderNode.
            if (HookGlassController.isGlassHost(view) && !HookGlassController.hasGlassBackground(view)) {
                // The four-icon inner preview has its own background. Closing
                // republishes that bitmap without relaying out the outer folder;
                // retain this lens too, including its warmed RenderNode.
                val retained = (kind == Kind.SMALL || kind == Kind.ORIGIN || kind == Kind.ORIGIN_BLUR || kind == Kind.ORIGIN_MORPH || kind == Kind.PREVIEW || kind == Kind.PREVIEW_ANIM) &&
                    HookGlassController.reapplyGlassBackground(view)
                if (!retained) HookGlassController.detach(view)
            }
            val fresh = !HookGlassController.isGlassHost(view)
            val original = WeakReference(view.background)
            if (legacy15 && kind == Kind.TIP && fresh) runCatching { View::class.java.getMethod("clearMaterial").invoke(view) }
            if (legacy15 && kind == Kind.MENU) {
                // Only this named popup surface: no global material interception.
                if (fresh) runCatching { View::class.java.getMethod("clearMaterial").invoke(view) }
                val queue = ArrayDeque<View>()
                queue.add(view)
                var count = 0
                while (queue.isNotEmpty() && count++ < 96) {
                    val part = queue.removeFirst()
                    if (part !== view && part is android.view.ViewGroup && part.background != null) {
                        panelOriginalFills15.putIfAbsent(part, part.background)
                        part.background = null
                    }
                    if (part is android.view.ViewGroup) for (index in 0 until part.childCount) queue.add(part.getChildAt(index))
                }
            }
            if (fresh) {
                HookGlassController.attach(view, radius)
                HookGlassController.followHostLayoutOnly(view)
                HookGlassController.followSystemTheme(view)
            }
            // A stationary Home folder can have its hardware display list
            // replaced more than once in the same vsync (notably after night
            // mode/material updates). Each recording needs a complete plate:
            // frame-global deduplication skips the second recording and Home
            // then caches that empty result until the next drag/long press.
            // Reusing the lens RenderNode is safe; omitting it from a new
            // recording is not. This also updates already attached hosts.
            // Home can replace Dock/search/folder display lists repeatedly in a
            // single vsync while returning from an app. Every recording needs
            // its plate; the renderer still reuses the same effect/input node.
            HookGlassController.allowLayoutRerecording(view)
            if (kind == Kind.DOCK) {
                HookGlassController.followHomeBackdropAtPreDraw(view)
                applyDockBlur(view)
            }
            if (kind == Kind.SEARCH) applySearchButtonBlur(view)
            val desktopIcon = kind == Kind.SMALL || kind == Kind.ORIGIN || kind == Kind.ORIGIN_BLUR
            if (desktopIcon) HookGlassController.useDesktopFolderMotionAtPreDraw(view)
            if (kind in setOf(Kind.SMALL, Kind.ORIGIN, Kind.ORIGIN_BLUR, Kind.ORIGIN_MORPH, Kind.PREVIEW, Kind.PREVIEW_ANIM)) {
                followFolderScreenPosition(view, desktopIcon)
            }
            HookGlassController.includeLauncherScene(view, kind == Kind.DRAG || kind == Kind.MENU)
            com.example.liquidglass.GlassSampling.setScene(view, when (kind) {
                Kind.DOCK -> com.example.liquidglass.GlassSampling.Scene.DOCK
                Kind.SEARCH, Kind.TIP -> com.example.liquidglass.GlassSampling.Scene.SEARCH
                Kind.DRAG, Kind.MENU -> com.example.liquidglass.GlassSampling.Scene.MENU
                else -> com.example.liquidglass.GlassSampling.Scene.FOLDERS
            })
            if (kind == Kind.DRAG || kind == Kind.MENU) {
                com.LiquidVivo.xposed.hooks.systemui.Os7NativeGlassRim.submitLens(view,
                    if (kind == Kind.DRAG) "launcher-folder-drag" else "launcher-long-press-menu")
                HookGlassController.setHostBackdropBlur(view, menuCardBlur)
                if (HookGlassController.setHostBodyAppearance(view, menuTint, menuTransparency)) {
                    menuBodyApplied = "$menuTint/$menuTransparency"
                }
            }
            if (fresh) {
                val reference = WeakReference(view)
                val provider = WeakReference(view.outlineProvider)
                val nativeOutline = kind == Kind.ORIGIN || kind == Kind.ORIGIN_BLUR
                var cachedShape: NativeGeometry? = null
                var cachedNative: NativeGeometry? = null
                var cachedFrame = -1L
                var cachedWidth = 0
                var cachedHeight = 0
                HookGlassController.setSystemRadiusProvider(view) {
                    val host = reference.get()
                    if (host == null) null else runCatching {
                        val native = nativeGeometry[host]
                        val frame = if (nativeOutline) HookGlassController.geometryFrameToken() else -1L
                        val reusable = cachedShape
                        val shape = if (nativeOutline && frame > 0 && cachedFrame == frame && reusable != null &&
                            cachedNative === native && cachedWidth == host.width && cachedHeight == host.height) {
                            desktopFolderOutlineReuses++
                            reusable
                        } else if (!nativeOutline && kind != Kind.PANEL) native else {
                            if (nativeOutline) desktopFolderOutlineReads++
                            val currentOutline = Outline()
                            if (provider.get() === ViewOutlineProvider.BACKGROUND)
                                original.get()?.getOutline(currentOutline)
                            else provider.get()?.getOutline(host, currentOutline)
                            val bounds = if (kind == Kind.ORIGIN)
                                Rect((runCatching { call(host, "getRoundRect") as? Rect }.getOrNull()
                                    ?.takeUnless { it.isEmpty }) ?: native?.bounds
                                    ?: return@runCatching null)
                                else if (kind == Kind.ORIGIN_BLUR) native?.bounds ?: rect
                                else Rect(0, 0, host.width, host.height)
                            val outlineRect = Rect()
                            if (currentOutline.isEmpty || !currentOutline.getRect(outlineRect) || currentOutline.radius <= 0f) native
                            else NativeGeometry(bounds, currentOutline.radius)
                        }
                        if (nativeOutline) {
                            cachedShape = shape
                            cachedNative = native
                            cachedFrame = frame
                            cachedWidth = host.width
                            cachedHeight = host.height
                        }
                        shape?.let {
                            HookGlassController.setDrawingBounds(host, it.bounds)
                            it.radius
                        }
                    }.getOrNull()
                }
                com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(
                    "launcher-folder", "[folder] kind=$kind bounds=$rect radius=$radius cls=${view.javaClass.name}",
                )
            }
            if (kind != Kind.ORIGIN && kind != Kind.PANEL && kind != Kind.PREVIEW) clearMaterial?.invoke(view)
            if (kind == Kind.PANEL && legacy15 && HookGlassController.hasGlassBackground(view)) {
                panelFills15[view]?.forEach { reference ->
                    reference.get()?.let { fill ->
                        fill.background?.let { original ->
                            panelOriginalFills15[fill] = original
                            fill.background = null
                        }
                        if (fill.foreground != null) fill.foreground = null
                    }
                }
            }
            HookGlassController.setDrawingBounds(view, rect)
            HookGlassController.setMaterialStrength(view, 1f)
            HookGlassController.setBackdropFreshnessWindow(view, 500L)
            folderProbe(view, kind, "attach-completed")
        } finally { changing = false }
    }

    private inline fun safely(module: HookEntry, action: () -> Unit) {
        runCatching(action).onFailure {
            module.logE(TAG, "folder adaptation: $it")
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("folder-error", "[folder-error] $it")
        }
    }
}
