package com.LiquidVivo.xposed.hooks.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.GlassSampling
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** Runtime matching also covers recents plugins loaded after the launcher. */
object RecentsGlassController {
    const val KEY_MENU = "launcher_recents_menu_glass"
    const val KEY_CLEAR = "launcher_recents_clear_visible"
    private enum class Kind { MENU, CLEAR }
    private data class Original(val visibility: Int, val clickable: Boolean, val accessibility: Int)
    private val hosts = WeakHashMap<View, Kind>()
    private val originals = WeakHashMap<View, Original>()
    private val hidden = WeakHashMap<View, Boolean>()
    private val nativeVisibility = WeakHashMap<View, Int>()
    private var liveUpdates = 0L
    private var visibilityRequests = 0L
    private var suppressedShows = 0L
    private var visibilityRestores = 0L
    private var lastVisibility = "not-hit"
    private var preferenceSource = "not-initialized"
    private val textColors = WeakHashMap<TextView, android.content.res.ColorStateList>()
    private val foregroundAt = WeakHashMap<View, Long>()
    private val watched = WeakHashMap<View, Boolean>()
    private val validTaskScenes = WeakHashMap<View, Boolean>()
    private val taskScenes = WeakHashMap<View, Long>()
    private val sceneGenerations = WeakHashMap<View, Int>()
    private var configGeneration = 0
    private val taskSceneBusy = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val sceneWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread(task, "LiquidVivo-recent-scene").apply { isDaemon = true } }
    private data class TaskImage(
        val source: java.lang.ref.WeakReference<View>, val bitmap: android.graphics.Bitmap,
        val matrix: android.graphics.Matrix, val shaderMatrix: android.graphics.Matrix,
        val drawRect: android.graphics.RectF, val clipRect: android.graphics.RectF, val radius: Float,
        val paint: android.graphics.Paint, val alpha: Float,
    )
    private data class TaskScene(val bitmap: android.graphics.Bitmap, val ink: Int, val coverage: Int)
    private val menuInk = WeakHashMap<View, Int>()
    private val sceneOwners = WeakHashMap<View, java.lang.ref.WeakReference<View>>()
    private val sceneBitmaps = WeakHashMap<View, java.lang.ref.WeakReference<android.graphics.Bitmap>>()
    private data class IconTint(val colors: android.content.res.ColorStateList?)
    private val iconTints = WeakHashMap<android.widget.ImageView, IconTint>()
    private var contrastHits = 0L
    private var contrastColor = "not-applied"
    private var sceneSourceState = "not-hit"
    private var menuMaterialClears = 0L
    private var menuCoverage = "not-hit"
    private val nativeMenus = WeakHashMap<View, Boolean>()
    private val nativeClear = runCatching { View::class.java.getMethod("clearMaterial") }.getOrNull()
    private fun restoreNativeMenu(view: View) {
        if (nativeMenus.remove(view) != true || !view.isAttachedToWindow) return
        runCatching {
            view.javaClass.getDeclaredMethod("setBlurView").apply { isAccessible = true }.invoke(view)
        }.onFailure { lastFailure = "native-restore:${it.javaClass.simpleName}" }
    }
    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        repeat(12) {
            val current = type ?: throw NoSuchFieldException(name)
            val found = runCatching { current.getDeclaredField(name) }.getOrNull()
            if (found != null) return found.apply { isAccessible = true }.get(owner)
            type = current.superclass
        }
        throw NoSuchFieldException(name)
    }

    /** Verified QuickstepPlugin 16.0.2.323 normal task path. Never enumerate other
     * tasks/windows: their thumbnails can overlap and overwrite the selected card. */
    private fun selectedThumbnail(host: View): View? {
        var node: View? = host
        repeat(8) {
            val current = node ?: return null
            if (current.javaClass.name == "com.vivo.recents.views.VivoTaskMenuView") {
                val taskView = field(current, "mTaskView") as? View ?: return null
                return taskView.javaClass.getMethod("getThumbnail").invoke(taskView) as? View
            }
            node = current.parent as? View
        }
        return null
    }
    private fun taskImage(host: View, rootLocation: IntArray): TaskImage? {
        val view = selectedThumbnail(host) ?: return null
        if (view.javaClass.name != "com.vivo.recents.views.TaskThumbnailView" || !view.isShown) return null
        val task = field(view, "mTask") ?: return null
        val ext = field(task, "ext") ?: return null
        if (ext.javaClass.getMethod("isBlurTask").invoke(ext) == true ||
            ext.javaClass.getMethod("isMirroring").invoke(ext) == true) return null
        val utils = view.javaClass.classLoader!!.loadClass("com.vivo.recents.recents.utils.TaskUtils")
        if (utils.getMethod("isPairTask", view.javaClass.classLoader!!.loadClass("com.vivo.recents.shared.model.Task")).invoke(null, task) == true) return null
        if (field(view, "mIsFreeFormTask") == true || field(view, "mIsFlipOutTask") == true) return null
        val bitmap = view.javaClass.getMethod("getThumbnail").invoke(view) as? android.graphics.Bitmap ?: return null
        if (bitmap.isRecycled) return null
        val shader = field(view, "mBitmapShader") as? android.graphics.BitmapShader ?: return null
        val shaderMatrix = android.graphics.Matrix().also { shader.getLocalMatrix(it) }
        val params = view.javaClass.getMethod("getFullscreenParams").invoke(view) ?: return null
        val insets = field(params, "mCurrentDrawnInsets") as android.graphics.RectF
        val scale = field(params, "mScale") as Float
        val radius = field(params, "mCurrentDrawnCornerRadius") as Float
        if (!scale.isFinite() || scale <= 0f || !radius.isFinite()) return null
        val matrix = android.graphics.Matrix()
        view.transformMatrixToGlobal(matrix)
        matrix.postTranslate(-rootLocation[0].toFloat(), -rootLocation[1].toFloat())
        // Same order as TaskThumbnailView.onDraw; snapshot pixels use the ROM's
        // shader crop/rotation, not a stretch to the thumbnail view dimensions.
        matrix.preTranslate(insets.left, insets.top)
        matrix.preScale(scale, scale)
        var alpha = 1f
        var parent: View? = view
        repeat(24) { parent?.let { alpha *= it.alpha; parent = it.parent as? View } }
        return TaskImage(java.lang.ref.WeakReference(view), bitmap, matrix, shaderMatrix,
            android.graphics.RectF(field(view, "mDrawRect") as android.graphics.RectF),
            android.graphics.RectF(field(view, "mClipRect") as android.graphics.RectF), radius,
            android.graphics.Paint(field(view, "mPaint") as android.graphics.Paint).apply { this.shader = null }, alpha)
    }
    private fun updateTaskScene(host: View) {
        val now = android.os.SystemClock.uptimeMillis()
        if (validTaskScenes[host] == true && !runCatching {
                val thumbnail = selectedThumbnail(host)
                thumbnail != null && thumbnail === sceneOwners[host]?.get() &&
                    thumbnail.javaClass.getMethod("getThumbnail").invoke(thumbnail) === sceneBitmaps[host]?.get()
            }.getOrDefault(false)) {
            validTaskScenes.remove(host)
            sceneGenerations[host] = (sceneGenerations[host] ?: 0) + 1
            HookGlassController.detach(host)
            restoreText(host)
            restoreNativeMenu(host)
            menuState = "retired-task-owner-changed"
        }
        if (host in taskSceneBusy || now - (taskScenes[host] ?: -300L) < 300L) return
        taskScenes[host] = now
        val root = host.rootView
        val menuLocation = IntArray(2); host.getLocationOnScreen(menuLocation)
        val rootLocation = IntArray(2); root.getLocationOnScreen(rootLocation)
        val width = root.width; val height = root.height
        if (width <= 0 || height <= 0) return
        val image = runCatching { taskImage(host, rootLocation) }.onFailure {
            sceneSourceState = "adapter-failed:${it.javaClass.simpleName}"
        }.getOrNull()
        if (image == null) {
            menuState = "waiting-selected-thumbnail-or-unsupported-native-path"
            validTaskScenes.remove(host)
            HookGlassController.detach(host)
            restoreText(host)
            restoreNativeMenu(host)
            return
        }
        sceneSourceState = "selected-task-native-shader"
        val menuArea = android.graphics.Rect(menuLocation[0] - rootLocation[0], menuLocation[1] - rootLocation[1],
            menuLocation[0] - rootLocation[0] + host.width, menuLocation[1] - rootLocation[1] + host.height)
        taskSceneBusy.add(host)
        val weak = java.lang.ref.WeakReference(host)
        val hostGeneration = sceneGenerations[host] ?: 0
        val prefsGeneration = configGeneration
        val sample = com.example.liquidglass.SamplingBudget.scale(width, height, .5f)
        sceneWorker.execute {
            var failure = "none"
            var allocated: android.graphics.Bitmap? = null
            val result = runCatching {
                val bitmap = android.graphics.Bitmap.createBitmap((width * sample).toInt().coerceAtLeast(1),
                    (height * sample).toInt().coerceAtLeast(1), android.graphics.Bitmap.Config.ARGB_8888).also { allocated = it }
                val canvas = Canvas(bitmap); canvas.scale(sample, sample)
                if (image.bitmap.isRecycled) error("Retired thumbnail")
                val readable = if (image.bitmap.config == android.graphics.Bitmap.Config.HARDWARE)
                    image.bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else image.bitmap
                if (readable == null) error("Thumbnail readback unavailable")
                val save = canvas.save()
                try {
                    canvas.concat(image.matrix)
                    canvas.clipRect(image.clipRect)
                    val shader = android.graphics.BitmapShader(readable, android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP)
                    shader.setLocalMatrix(image.shaderMatrix)
                    val paint = android.graphics.Paint(image.paint).apply {
                        this.shader = shader
                        alpha = (alpha * image.alpha).toInt().coerceIn(0, 255)
                    }
                    canvas.drawRoundRect(image.drawRect, image.radius, image.radius, paint)
                } finally {
                    canvas.restoreToCount(save)
                    if (readable !== image.bitmap) readable.recycle()
                }
                // An empty/transparent composition becomes black in the runtime
                // shader. Validate the actual menu footprint before publishing.
                var covered = 0
                var total = 0
                var luminance = 0.0
                for (row in 0 until 8) for (col in 0 until 6) {
                    val x = ((menuArea.left + menuArea.width() * (col + .5f) / 6f) * sample).toInt()
                    val y = ((menuArea.top + menuArea.height() * (row + .5f) / 8f) * sample).toInt()
                    total++
                    if (x in 0 until bitmap.width && y in 0 until bitmap.height &&
                        android.graphics.Color.alpha(bitmap.getPixel(x, y)) >= 240) {
                        covered++
                        val pixel = bitmap.getPixel(x, y)
                        fun linear(channel: Int): Double {
                            val value = channel / 255.0
                            return if (value <= .04045) value / 12.92 else Math.pow((value + .055) / 1.055, 2.4)
                        }
                        luminance += .2126 * linear(Color.red(pixel)) + .7152 * linear(Color.green(pixel)) + .0722 * linear(Color.blue(pixel))
                    }
                }
                if (covered < total * .9f) {
                    bitmap.recycle()
                    error("Task composition does not cover menu: $covered/$total")
                }
                TaskScene(bitmap, if (luminance / covered > .179) Color.BLACK else Color.WHITE, covered)
            }.onFailure { allocated?.takeUnless { it.isRecycled }?.recycle(); failure = it.javaClass.simpleName }.getOrNull()
            Handler(Looper.getMainLooper()).post {
                val view = weak.get()
                if (view != null) taskSceneBusy.remove(view)
                if (result != null) {
                    if (view != null && view.isAttachedToWindow && view.isShown && menuEnabled && !GlassSampling.systemDefaultMaterial && hosts[view] == Kind.MENU &&
                        prefsGeneration == configGeneration && hostGeneration == (sceneGenerations[view] ?: 0) &&
                        runCatching { selectedThumbnail(view) === image.source.get() &&
                            taskImage(view, rootLocation)?.let { current -> current.bitmap === image.bitmap && current.matrix == image.matrix } == true
                        }.getOrDefault(false)) {
                        validTaskScenes[view] = true
                        ensureMenuGlass(view)
                        if (!HookGlassController.hasGlassBackground(view)) {
                            result.bitmap.recycle()
                            validTaskScenes.remove(view)
                            menuState = "native-fallback-glass-not-attached"
                            return@post
                        }
                        menuCoverage = "${result.coverage}/48"
                        HookGlassController.useBitmapBackdrop(view, result.bitmap, 1f / sample, rootLocation[0], rootLocation[1])
                        menuInk[view] = result.ink
                        sceneOwners[view] = image.source
                        sceneBitmaps[view] = java.lang.ref.WeakReference(image.bitmap)
                        foregroundAt.remove(view)
                        updateText(view)
                        menuState = "backdrop-published-not-render-verified"
                        scenePublishes++
                    } else { result.bitmap.recycle(); menuState = "discarded-task-or-transform-changed" }
                } else if (view != null) {
                    menuState = "composition-failed:$failure"
                    if (validTaskScenes[view] != true) {
                        HookGlassController.detach(view)
                        restoreText(view)
                        restoreNativeMenu(view)
                    }
                }
            }
        }
    }
    private val kinds = WeakHashMap<Class<*>, Kind?>()
    private var menuEnabled = true
    private var clearVisible = true
    private var changing = false
    private var clearHits = 0L
    private var menuHits = 0L
    private var scenePublishes = 0L
    private var clearState = "not-initialized"
    private var menuState = "not-initialized"
    private var lastFailure = "none"
    private var clearHostClass = "none"
    private var componentVersion = "unknown"
    private var clearBackgroundReclaims = 0L

    private val clearSurfaces = WeakHashMap<View, java.lang.ref.WeakReference<View>>()
    private val cleanDescriptions = WeakHashMap<android.content.res.Resources, Int>()
    private val resourcePackages = WeakHashMap<android.content.res.Resources, LinkedHashMap<Int, String?>>()
    private var resourcePackageReads = 0L
    private var resourcePackageCacheHits = 0L
    private var generatedIdSkips = 0L
    private var resourcePackageFailures = 0L
    private fun resourcePackage(view: View): String? {
        val id = view.id
        // View.generateViewId() occupies the range below compiled resource IDs.
        if (id <= 0 || id ushr 24 == 0) {
            generatedIdSkips++
            return null
        }
        val resources = view.resources
        val cache = resourcePackages.getOrPut(resources) { LinkedHashMap() }
        if (cache.containsKey(id)) {
            resourcePackageCacheHits++
            return cache[id]
        }
        resourcePackageReads++
        val name = try {
            resources.getResourcePackageName(id)
        } catch (_: android.content.res.Resources.NotFoundException) {
            resourcePackageFailures++
            null
        }
        if (cache.size >= 256) cache.remove(cache.keys.first())
        // Store misses too, so an unavailable ID cannot throw on every draw.
        cache[id] = name
        return name
    }
    fun diagnosticState() = "installed=$installed prefsBound=${listener != null} targetProcess=com.bbk.launcher2 moduleVersion=${com.LiquidVivo.BuildConfig.VERSION_CODE} componentVersion=$componentVersion visibilityPolicy=live-native-visibility-v2 preferenceSource=$preferenceSource liveUpdates=$liveUpdates visibilityRequests=$visibilityRequests suppressedShows=$suppressedShows visibilityRestores=$visibilityRestores lastVisibility=$lastVisibility policy=selected-task-exact-overload-v4 menuMaterialClears=$menuMaterialClears menuCoverage=$menuCoverage sceneSource=$sceneSourceState contrastBasis=published-menu-scene contrastHits=$contrastHits contrastColor=$contrastColor menuEnabled=$menuEnabled clearVisible=$clearVisible systemMaterial=${GlassSampling.systemDefaultMaterial} hosts=${hosts.size} watched=${watched.size} hidden=${hidden.size} clearHits=$clearHits menuHits=$menuHits clearState=$clearState clearBackgroundReclaims=$clearBackgroundReclaims menuState=$menuState clearHostClass=$clearHostClass scenePublishes=$scenePublishes failure=$lastFailure resourceLookupPolicy=bounded-id-cache-v1 resourcePackageReads=$resourcePackageReads resourcePackageCacheHits=$resourcePackageCacheHits generatedIdSkips=$generatedIdSkips resourcePackageFailures=$resourcePackageFailures renderVerified=false"
    private var installed = false
    private var listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private fun resourceName(view: View): String? = if (view.id == View.NO_ID) null else
        runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()

    private fun kind(view: View): Kind? {
        hosts[view]?.let { return it }
        // These layouts use FrameLayout/RecentsHoverFrameLayout, not ClearAllView.
        // Match per instance BEFORE the class cache; unrelated FrameLayouts must
        // never inherit a cached CLEAR result. The description is the ROM string,
        // not a hard-coded translation or user-provided text.
        if (view.context.packageName == "com.vivo.recents" ||
            view.javaClass.name == "com.vivo.recents.views.RecentsHoverFrameLayout" ||
            resourcePackage(view) == "com.vivo.recents") {
            if (resourceName(view) == "action_clean") return Kind.CLEAR
            val res = view.resources
            if (!cleanDescriptions.containsKey(res)) {
                val id = res.getIdentifier("speech_clean_tasks_description", "string", "com.vivo.recents")
                cleanDescriptions[res] = id
            }
            val description = cleanDescriptions[res]?.takeIf { it != 0 }?.let { res.getString(it) }
            if (description != null && view.contentDescription?.toString() == description && view is ViewGroup)
                return Kind.CLEAR
        }
        val cls = view.javaClass
        if (kinds.containsKey(cls)) return kinds[cls]
        var type: Class<*>? = cls
        var found: Kind? = null
        while (type != null && type != View::class.java && type != ViewGroup::class.java) {
            val name = type.name.lowercase()
            if (name.startsWith("com.vivo.recents.") || name.startsWith("com.android.quickstep.")) {
                val simple = type.simpleName.lowercase()
                if (simple.contains("clearall") || simple.contains("cleanall")) found = Kind.CLEAR
                else if (view is ViewGroup && (simple.contains("taskmenu") || simple.contains("taskcardmenu") ||
                    simple.contains("recentsmenu") || simple.contains("taskoption"))) found = Kind.MENU
            }
            if (found != null) break
            type = type.superclass
        }
        kinds[cls] = found
        return found
    }
    private fun update(view: View, kind: Kind) {
        if (changing || HookGlassController.isBackdropRecording()) return
        changing = true
        try {
            if (kind == Kind.MENU) {
                var ancestor = view.parent as? View
                repeat(8) {
                    val node = ancestor ?: return@repeat
                    if (this.kind(node) == Kind.MENU) { HookGlassController.detach(view); return }
                    ancestor = node.parent as? View
                }
            }
            if (hosts.put(view, kind) == null) {
                if (kind == Kind.CLEAR) { clearHits++; clearHostClass = view.javaClass.name.take(160) }
                else menuHits++
                componentVersion = runCatching {
                    view.context.packageManager.getPackageInfo("com.vivo.recents", 0).versionName ?: "unknown"
                }.getOrDefault("unavailable")
            }
            val surface = if (kind == Kind.CLEAR) {
                val id = view.resources.getIdentifier("action_container", "id", "com.vivo.recents")
                (if (id != 0) view.findViewById<View>(id) else null) ?: view
            } else view
            if (kind == Kind.CLEAR) clearSurfaces[view] = java.lang.ref.WeakReference(surface)
            if (kind == Kind.CLEAR && !clearVisible) {
                // Snapshot at the hide transition, not the first draw of this host.
                if (hidden[view] != true) {
                    originals[view] = Original(view.visibility, view.isClickable, view.importantForAccessibility)
                    nativeVisibility[view] = view.visibility
                }
                HookGlassController.detach(surface)
                clearState = "hidden"
                hidden[view] = true
                view.visibility = View.INVISIBLE
                view.isClickable = false
                view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                return
            }
            if (hidden.remove(view) == true && kind == Kind.CLEAR) originals[view]?.let {
                val restored = nativeVisibility.remove(view) ?: it.visibility
                view.visibility = restored
                view.isClickable = it.clickable
                view.importantForAccessibility = it.accessibility
                originals.remove(view)
                visibilityRestores++
                lastVisibility = "restored:$restored"
                clearState = "visibility-restored"
            }
            if (GlassSampling.systemDefaultMaterial || kind == Kind.MENU && !menuEnabled) {
                HookGlassController.detach(surface)
                restoreText(view)
                if (kind == Kind.CLEAR) clearState = "native-material" else menuState = "disabled-or-native-material"
                validTaskScenes.remove(view)
                if (kind == Kind.MENU) restoreNativeMenu(view)
                return
            }
            if (!view.isAttachedToWindow || surface.width <= 0 || surface.height <= 0) {
                if (kind == Kind.CLEAR) clearState = "waiting-layout" else menuState = "waiting-layout"
                return
            }
            // Reject full-window task surfaces; only adapt the bounded menu/button.
            if (kind == Kind.MENU && (view.width > view.resources.displayMetrics.widthPixels * .8f ||
                view.height > view.resources.displayMetrics.heightPixels * .8f)) return
            if (kind == Kind.MENU && validTaskScenes[view] != true) {
                updateTaskScene(view)
                return
            }
            if (kind == Kind.MENU) ensureMenuGlass(view)
            if (kind == Kind.CLEAR && HookGlassController.isGlassHost(surface) &&
                !HookGlassController.hasGlassBackground(surface) &&
                HookGlassController.reapplyGlassBackground(surface)) {
                clearBackgroundReclaims++
                clearState = "glass-reapplied"
            }
            if (!HookGlassController.hasGlassBackground(surface)) {
                GlassSampling.setScene(surface, GlassSampling.Scene.MENU)
                val outline = android.graphics.Outline()
                val rect = Rect()
                surface.outlineProvider?.getOutline(surface, outline)
                val nativeRadius = if (outline.getRect(rect)) outline.radius else 0f
                val radius = if (kind == Kind.CLEAR) minOf(surface.width, surface.height) / 2f
                    else nativeRadius.takeIf { it > 0f } ?: 24f * view.resources.displayMetrics.density
                HookGlassController.attach(surface, radius, alignRomRadius = kind == Kind.MENU)
                if (kind == Kind.CLEAR) {
                    HookGlassController.useHomeWallpaperBackdrop(surface)
                    clearState = if (HookGlassController.hasGlassBackground(surface)) "glass-attached-not-render-verified" else "glass-not-attached"
                }
                // Recent task screenshots belong in the scene, not just Home wallpaper.
                // Use the immutable screen source. Recording the live recents
                // tree from its own draw can form a cyclic RenderNode graph.
            }
            if (kind == Kind.MENU) { updateTaskScene(view); updateText(view) }
        } finally { changing = false }
    }
    private fun ensureMenuGlass(view: View) {
        if (HookGlassController.hasGlassBackground(view)) return
        GlassSampling.setScene(view, GlassSampling.Scene.MENU)
        val outline = android.graphics.Outline()
        val rect = Rect()
        view.outlineProvider?.getOutline(view, outline)
        val radius = if (outline.getRect(rect) && outline.radius > 0f) outline.radius
            else 24f * view.resources.displayMetrics.density
        HookGlassController.attach(view, radius, alignRomRadius = true)
        if (HookGlassController.hasGlassBackground(view)) {
            // ROM setBlurView installs a native material plane over backgrounds.
            // Clear only this verified menu after the replacement is ready.
            runCatching {
                checkNotNull(nativeClear).invoke(view)
                nativeMenus[view] = true
                menuMaterialClears++
                HookGlassController.followWidgetScreenTransform(view)
            }.onFailure {
                HookGlassController.detach(view)
                lastFailure = "native-clear:${it.javaClass.simpleName}"
            }
        }
    }
    private fun restoreText(view: View) {
        menuInk.remove(view)
        sceneOwners.remove(view)
        sceneBitmaps.remove(view)
        foregroundAt.remove(view)
        if (view is TextView) textColors.remove(view)?.let { view.setTextColor(it) }
        if (view is android.widget.ImageView) iconTints.remove(view)?.let { view.imageTintList = it.colors }
        if (view is ViewGroup) for (i in 0 until view.childCount) restoreText(view.getChildAt(i))
    }
    private fun updateText(host: View) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - (foregroundAt[host] ?: -200L) < 200L) return
        foregroundAt[host] = now
        val color = menuInk[host] ?: return
        contrastHits++
        contrastColor = Integer.toHexString(color)
        val queue = ArrayDeque<View>(); queue.add(host)
        var count = 0
        while (queue.isNotEmpty() && count++ < 96) {
            val child = queue.removeFirst()
            if (child is TextView) {
                textColors.getOrPut(child) { child.textColors }
                if (child.currentTextColor != color) child.setTextColor(color)
            }
            if (child is android.widget.ImageView && resourceName(child) == "option_icon") {
                iconTints.getOrPut(child) { IconTint(child.imageTintList) }
                child.imageTintList = android.content.res.ColorStateList.valueOf(color)
            }
            if (child is ViewGroup) for (i in 0 until child.childCount) queue.add(child.getChildAt(i))
        }
    }
    private fun observe(view: View, kind: Kind) {
        if (watched.put(view, true) != null) return
        val weak = java.lang.ref.WeakReference(view)
        var observer: android.view.ViewTreeObserver? = null
        val preDraw = android.view.ViewTreeObserver.OnPreDrawListener {
            weak.get()?.let { host -> runCatching { update(host, kind) }.onFailure { lastFailure = it.javaClass.simpleName } }
            true
        }
        fun register() {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
            observer = view.viewTreeObserver
            observer?.addOnPreDrawListener(preDraw)
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = register()
            override fun onViewDetachedFromWindow(v: View) {
                observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
                observer = null
                restoreText(v)
                val surface = clearSurfaces.remove(v)?.get() ?: v
                HookGlassController.detach(surface)
                nativeMenus.remove(v)
                validTaskScenes.remove(v)
                taskScenes.remove(v)
                sceneGenerations[v] = (sceneGenerations[v] ?: 0) + 1
            }
        })
        // Do not replace materials from draw/drawChild while HWUI records a node.
        view.post { if (view.isAttachedToWindow) { register(); view.invalidate() } }
    }
    private fun refreshHosts() {
        hosts.entries.toList().forEach { (host, kind) ->
            runCatching { update(host, kind); host.invalidate() }
                .onFailure { lastFailure = "refresh:${it.javaClass.simpleName}" }
        }
    }

    /** Authenticated manager broadcast already verified by DiagnosticBridge. */
    fun applyLivePreference(key: String, value: Int) {
        if (!installed || key != KEY_CLEAR && key != KEY_MENU) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { applyLivePreference(key, value) }
            return
        }
        when (key) {
            KEY_CLEAR -> clearVisible = value != 0
            KEY_MENU -> menuEnabled = value != 0
        }
        liveUpdates++
        preferenceSource = "manager-broadcast"
        configGeneration++
        refreshHosts()
    }

    fun install(module: HookEntry) {
        if (installed) return
        installed = true
        clearState = "waiting-host"
        menuState = "waiting-host"
        val prefs = module.hookedPrefs
        fun reload() {
            configGeneration++
            cleanDescriptions.clear()
            menuEnabled = prefs.getBoolean(KEY_MENU, true)
            clearVisible = prefs.getBoolean(KEY_CLEAR, true)
            preferenceSource = "shared-preferences"
            refreshHosts()
        }
        reload()
        listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_MENU || key == KEY_CLEAR || key == "liquidglass_material" || key == null) Handler(Looper.getMainLooper()).post { reload() }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        // ROM show/dismiss animations may set visibility while our host is hidden.
        // Keep the native intent so re-enabling never revives a dismissed scene.
        module.hook(View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View
                    if (changing || view == null || hosts[view] != Kind.CLEAR ||
                        Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                    val requested = chain.args.firstOrNull() as? Int ?: return chain.proceed()
                    visibilityRequests++
                    lastVisibility = "native:$requested"
                    if (!clearVisible && hidden[view] == true) {
                        nativeVisibility[view] = requested
                        if (requested == View.VISIBLE) {
                            suppressedShows++
                            return chain.proceed(chain.args.toTypedArray().also { it[0] = View.INVISIBLE })
                        }
                    }
                    return chain.proceed()
                }
            })
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.thisObject as? View
                if (view != null && !HookGlassController.isBackdropRecording()) kind(view)?.let {
                    runCatching { observe(view, it) }.onFailure { error -> module.logE("RecentsGlass", error.toString()) }
                    if (it == Kind.CLEAR && !clearVisible) return null
                }
                return chain.proceed()
            }
        })
        module.hook(ViewGroup::class.java.getDeclaredMethod("drawChild", Canvas::class.java, View::class.java,
            Long::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.args.getOrNull(1) as? View
                if (view != null && !HookGlassController.isBackdropRecording()) kind(view)?.let {
                    runCatching { observe(view, it) }.onFailure { lastFailure = it.javaClass.simpleName }
                    if (it == Kind.CLEAR && !clearVisible) return false
                }
                return chain.proceed()
            }
        })
    }
}
