package com.LiquidVivo.xposed.hooks.launcher

import android.appwidget.AppWidgetHostView
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.GlassSampling
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Replace ROM materials and verified whole-card XML plates; preserve foreground content. */
object WidgetGlassController {
    const val KEY_ENABLED = "enable_launcher_widget_glass"
    const val KEY_BLUR = "launcher_widget_blur_px"
    const val KEY_TINT = "launcher_widget_tint_percent"
    const val KEY_TRANSPARENCY = "launcher_widget_transparency_percent"
    private var bodyTint = 100
    private var bodyTransparency = 0
    private var bodyApplied: String? = null
    fun bodyDiagnosticState() = "tint=$bodyTint transparency=$bodyTransparency last=${bodyApplied ?: "not-applied"} renderVerified=false"
    const val KEY_BRIGHT_TEXT = "launcher_widget_bright_background_color"
    const val KEY_DARK_TEXT = "launcher_widget_dark_background_color"
    const val KEY_AUTO_INVERT = "launcher_widget_auto_invert"
    const val KEY_FOREGROUND_THRESHOLD = "launcher_widget_foreground_threshold_percent"
    private var blur = 0f
    private var enablePreferenceKey = KEY_ENABLED
    private var blurPreferenceKey = KEY_BLUR
    private val main = Handler(Looper.getMainLooper())
    private data class Request(val method: Method, val args: Array<Any?>)
    private class Plate {
        val requests = LinkedHashMap<Method, Request>()
        var material = false
        var radius: Float? = null
        var applied = false
        var foregroundSuppressed = false
        var nativeCleared = false
        var nativeDirty = true
        var backgroundEligible = false
        var contentPrepared = false
        var image: WeakReference<ImageView>? = null
        var imageAlpha = 1f
    }
    private val plates = WeakHashMap<View, Plate>()
    private val pending = WeakHashMap<View, Boolean>()
    private var enabled = true
    private var changing = false
    private var updates = 0L
    private var appliedUpdates = 0L
    private var lastApplication = "not-initialized"
    private var installed = false
    private val hiboardProcess = android.app.Application.getProcessName().substringBefore(':') == HiboardGlassController.PACKAGE
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var clear: Method? = null
    private val clearVibrancy = runCatching { View::class.java.getMethod("clearVibrancyEffect") }.getOrNull()
    private val underlaySetters = View::class.java.declaredMethods.filter {
        it.name in setOf("setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay") &&
            it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
    }
    private data class OwnerCache(val epoch: Long, val parent: WeakReference<android.view.ViewParent>, val owner: WeakReference<View>?)
    private val owners = WeakHashMap<View, OwnerCache>()
    private val widgetBackgrounds = WeakHashMap<AppWidgetHostView, MutableList<WeakReference<View>>>()
    private var ownerEpoch = 0L
    private val drags = WeakHashMap<View, Rect>()
    internal fun activePlateFor(view: View, includeSelf: Boolean = true): View? {
        if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.FOLDERS)) return null
        if (includeSelf) owners[view]?.takeIf { it.epoch == ownerEpoch && it.parent.get() === view.parent }?.let {
            return it.owner?.get()?.takeIf { owner -> plates[owner]?.applied == true && HookGlassController.hasGlassBackground(owner) }
        }
        var node: View? = if (includeSelf) view else view.parent as? View
        repeat(24) {
            val current = node ?: return@repeat
            if (plates[current]?.applied == true && HookGlassController.hasGlassBackground(current)) {
                if (includeSelf) owners[view] = OwnerCache(ownerEpoch, WeakReference(view.parent), WeakReference(current))
                return current
            }
            node = current.parent as? View
        }
        val host = widget(view)
        val candidates = host?.let { widgetBackgrounds[it] }?.mapNotNull { reference ->
            reference.get()?.takeIf { candidate -> plates[candidate]?.applied == true &&
                candidate.isAttachedToWindow && HookGlassController.hasGlassBackground(candidate) }
        }.orEmpty()
        val sibling = WidgetContentScope.siblingOwner(view, candidates) { it.parent as? View }
        if (includeSelf) owners[view] = OwnerCache(ownerEpoch, WeakReference(view.parent), sibling?.let(::WeakReference))
        return sibling
    }

    internal fun contentRootFor(plate: View): View = if (plate is ViewGroup) plate else plate.parent as? View ?: plate

    private fun suppressNative(view: View, plate: Plate) {
        if (plate.foregroundSuppressed && !plate.nativeDirty) return
        changing = true
        try {
            clear?.invoke(view)
            clearVibrancy?.invoke(view)
            // These flags outlive clearMaterial. Leaving them enabled can route TextClock
            // content into a removed hardware-underlay instead of the normal display list.
            underlaySetters.forEach { it.invoke(view, false) }
            plate.foregroundSuppressed = true
            plate.nativeDirty = false
        } finally { changing = false }
    }

    internal fun beforeForegroundDraw(view: View) {
        // MixTextView is a FrameLayout carrying the ROM vibrancy effect; its
        // WidgetCustomTextView children carry the actual digits. Initial RemoteViews
        // setup can precede material discovery, so absence from requests does not
        // mean this foreground has no native effect to clear.
        val plate = plates[view] ?: if ((view is android.widget.TextView ||
                view.javaClass.name == "com.vivo.card.engine.sdk.tempcard.normal.widget.base.MixTextView") &&
            activePlateFor(view, false) != null) plates.getOrPut(view) { Plate() } else return
        if (plate.foregroundSuppressed && !plate.nativeDirty) return
        if (activePlateFor(view, false) != null) suppressNative(view, plate)
    }
    fun diagnosticState() = "installed=$installed enabled=$enabled blur=$blur process=${android.app.Application.getProcessName()} version=${com.LiquidVivo.BuildConfig.VERSION_CODE} updates=$updates appliedUpdates=$appliedUpdates last=$lastApplication candidates=${plates.size} active=${plates.values.count { it.applied }} suppressedForeground=${plates.values.count { it.foregroundSuppressed }} drags=${drags.size} ${HookGlassController.widgetBackdropMappingDiagnosticState()} ${WidgetForegroundController.diagnosticState()}"

    fun applyLivePreference(key: String, value: Int) {
        when (key) {
            KEY_TINT -> if (enablePreferenceKey == KEY_ENABLED) bodyTint = value.coerceIn(0, 100) else return
            KEY_TRANSPARENCY -> if (enablePreferenceKey == KEY_ENABLED) bodyTransparency = value.coerceIn(0, 100) else return
            enablePreferenceKey -> enabled = value != 0
            blurPreferenceKey -> blur = value.coerceIn(0, 80).toFloat()
            else -> return
        }
        refresh()
    }

    fun refresh() {
        plates.keys.toList().forEach(::schedule)
        drags.keys.toList().forEach(::applyBodyAppearance)
        if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.FOLDERS)) {
            drags.keys.toList().forEach { HookGlassController.detach(it) }
            drags.clear()
        }
    }

    private fun applyBodyAppearance(view: View) {
        HookGlassController.setHostBackdropBlur(view, blur)
        if (enablePreferenceKey == KEY_ENABLED &&
            HookGlassController.setHostBodyAppearance(view, bodyTint, bodyTransparency)) {
            bodyApplied = "$bodyTint/$bodyTransparency"
        }
    }

    private fun widget(view: View): AppWidgetHostView? {
        var node: View? = view
        repeat(24) {
            val current = node ?: return null
            if (current is AppWidgetHostView) return current
            node = current.parent as? View
        }
        return null
    }

    private fun schedule(view: View) {
        if (pending.put(view, true) == true) return
        val reference = WeakReference(view)
        main.post {
            reference.get()?.let { host ->
                pending.remove(host)
                runCatching { update(host) }.onFailure {
                    lastApplication = "restore:failure-${it.javaClass.simpleName}"
                    android.util.Log.w("LiquidVivoWidgets", "plate update failed", it)
                    runCatching { restore(host, plates[host] ?: return@onFailure) }
                }
            }
        }
    }

    private fun restore(view: View, plate: Plate, replay: Boolean = true) {
        changing = true
        try {
            val attached = HookGlassController.isGlassHost(view)
            val restoreMaterial = attached || plate.applied || plate.foregroundSuppressed
            plate.applied = false
            widget(view)?.let { host -> widgetBackgrounds[host]?.removeAll { it.get() == null || it.get() === view } }
            ownerEpoch++
            plate.foregroundSuppressed = false
            if (attached) HookGlassController.detach(view)
            plate.image?.get()?.alpha = plate.imageAlpha
            plate.image = null
            if (restoreMaterial && replay) plate.requests.values
                .filter { !plate.nativeCleared || it.method.name !in setOf("setMaterial", "setMaterialCustomized", "setMaterialCornerRadius") }
                .sortedBy { it.method.name == "setMaterialCornerRadius" }
                .forEach { it.method.invoke(view, *it.args) }
        } finally { changing = false }
        WidgetForegroundController.restoreInactive()
    }

    private fun update(view: View) {
        val plate = plates[view] ?: return
        updates++
        val host = widget(view)
        if (hiboardProcess && enabled && view.isAttachedToWindow &&
            GlassSampling.enabled(GlassSampling.Scene.FOLDERS) && !HiboardGlassController.maintenanceVisible(view)) {
            lastApplication = "deferred:hiboard-hidden"
            return
        }
        if (activePlateFor(view, includeSelf = false) != null) {
            suppressNative(view, plate)
            return
        }
        if (!enabled || !plate.material || !GlassSampling.enabled(GlassSampling.Scene.FOLDERS) ||
            !view.isAttachedToWindow || host == null) {
            lastApplication = "native:disabled-detached-or-not-material"
            restore(view, plate)
            return
        }
        // Exclude vibrancy on text/icons and small controls inside a card.
        if (view.width <= 0 || view.height <= 0) return
        if (view is android.widget.TextView || view.width < host.width * .65f || view.height < host.height * .65f) {
            restore(view, plate)
            return
        }
        if (HookGlassController.isGlassHost(view) && !HookGlassController.hasGlassBackground(view)) {
            changing = true
            try {
                if (!HookGlassController.reapplyGlassBackground(view)) restore(view, plate)
            } finally { changing = false }
        }
        if (!HookGlassController.isGlassHost(view)) {
            val radius = plate.radius ?: HookGlassController.cornerRadiusOf(view)
            GlassSampling.setScene(view, GlassSampling.Scene.FOLDERS)
            HookGlassController.attach(view, radius)
            if (!HookGlassController.hasGlassBackground(view)) return
            plate.applied = true
            val backgrounds = widgetBackgrounds.getOrPut(host) { ArrayList() }
            if (backgrounds.none { it.get() === view }) backgrounds.add(WeakReference(view))
            ownerEpoch++
            plate.contentPrepared = false
            plate.backgroundEligible = true
            plate.nativeDirty = true
            HookGlassController.useHomeWallpaperBackdrop(view)
            HookGlassController.followHostLayoutOnly(view)
            HookGlassController.followSystemTheme(view)
            HookGlassController.allowLayoutRerecording(view)
            // Workspace cards have no icons behind them. Use the already captured
            // wallpaper directly; only floating DragViews need a launcher-content pass.
            HookGlassController.includeLauncherScene(view, false)
            val reference = WeakReference(view)
            HookGlassController.setSystemRadiusProvider(view) {
                plate.radius ?: reference.get()?.let(HookGlassController::romRadiusOf)?.takeIf { it > 0f } ?: radius
            }
        }
        HookGlassController.followWidgetScreenTransform(view)
        HookGlassController.followHomeBackdropAtPreDraw(view)
        applyBodyAppearance(view)
        appliedUpdates++
        lastApplication = "applied:blur=$blur"
        // RemoteViews can reapply native material to an already attached glass plate.
        if (plate.nativeDirty) {
            changing = true
            try { clear?.invoke(view); underlaySetters.forEach { it.invoke(view, false) }; plate.nativeDirty = false } finally { changing = false }
        }
        // Verified DevicePower layout: a decorative image above the material plate.
        // Alpha leaves RemoteViews image updates intact and preserves all content siblings.
        if (plate.image == null) {
            val id = view.resources.getIdentifier("background", "id", "com.vivo.devicepower")
            val image = if (id != 0) view.findViewById<View>(id) as? ImageView else null
            if (image != null && image !== view && image.width >= view.width * .9f && image.height >= view.height * .9f) {
                plate.imageAlpha = image.alpha
                plate.image = WeakReference(image)
                image.alpha = 0f
            }
        }
        plate.image?.get()?.let { if (it.alpha != 0f) it.alpha = 0f }
        if (!plate.contentPrepared) {
            plate.contentPrepared = true
            forEachChild(contentRootFor(view)) { child -> if (child !== view && plates.containsKey(child)) update(child) }
            WidgetForegroundController.prepare(view)
        }
        if (hiboardProcess) WidgetForegroundController.resumeSampling(view)
    }

    private fun forEachChild(root: View, action: (View) -> Unit) {
        val queue = ArrayDeque<View>()
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) queue.add(root.getChildAt(i))
        }
        var count = 0
        while (queue.isNotEmpty() && count++ < 256) {
            val view = queue.removeFirst()
            action(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    if (queue.size < 256) queue.add(view.getChildAt(i))
                }
            }
        }
    }

    private fun widgetDrag(view: View): Boolean = runCatching {
        if (view.javaClass.name != "com.bbk.launcher2.ui.dragndrop.j") return false
        val origin = view.javaClass.getMethod("getOriginView").invoke(view) as? View ?: return false
        // Native getOriginView may return a stacked-widget wrapper rather than the host.
        plates.entries.any { (candidate, plate) -> plate.backgroundEligible &&
            (candidate === origin || generateSequence(candidate.parent as? View) { it.parent as? View }.take(24).any { parent -> parent === origin }) }
    }.getOrDefault(false)

    private fun updateDrag(view: View, bounds: Rect, radius: Float) {
        if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.FOLDERS) || !widgetDrag(view)) {
            if (drags.remove(view) != null) HookGlassController.detach(view)
            return
        }
        val clipped = Rect(bounds)
        if (view.width <= 0 || view.height <= 0 || clipped.isEmpty || radius < 0f || !radius.isFinite() ||
            !clipped.intersect(0, 0, view.width, view.height)) return
        drags[view] = clipped
        GlassSampling.setScene(view, GlassSampling.Scene.FOLDERS)
        HookGlassController.attach(view, radius)
        applyBodyAppearance(view)
        HookGlassController.useHomeWallpaperBackdrop(view)
        HookGlassController.followWidgetScreenTransform(view)
        HookGlassController.followHomeBackdropAtPreDraw(view)
        HookGlassController.followSystemTheme(view)
        HookGlassController.allowLayoutRerecording(view)
        HookGlassController.includeLauncherScene(view, true)
        HookGlassController.useStableLauncherSceneViewport(view)
        HookGlassController.setDrawingBounds(view, clipped)
        changing = true
        try { clear?.invoke(view) } finally { changing = false }
    }

    private fun scan(host: View) {
        ownerEpoch++
        val queue = ArrayDeque<View>()
        queue.add(host)
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 256) {
            val view = queue.removeFirst()
            if (host is AppWidgetHostView && WidgetPlateMatcher.matches(view, host)) {
                plates.getOrPut(view) { Plate() }.also {
                    it.material = true
                    it.backgroundEligible = true
                }
            }
            plates[view]?.let { it.contentPrepared = false; schedule(view) }
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                if (queue.size < 256) queue.add(view.getChildAt(index))
            }
        }
    }

    fun install(module: HookEntry, enabledKey: String = KEY_ENABLED, blurKey: String = KEY_BLUR) {
        if (installed) return
        clear = runCatching { View::class.java.getDeclaredMethod("clearMaterial").apply { isAccessible = true } }.getOrNull()
            ?: return
        val prefs = module.hookedPrefs
        enablePreferenceKey = enabledKey
        blurPreferenceKey = blurKey
        enabled = prefs.getBoolean(enablePreferenceKey, true)
        blur = prefs.getInt(blurPreferenceKey, 0).coerceIn(0, 80).toFloat()
        fun readBodyAppearance() {
            if (enablePreferenceKey != KEY_ENABLED) return
            bodyTint = prefs.getInt(KEY_TINT, 100).coerceIn(0, 100)
            bodyTransparency = prefs.getInt(KEY_TRANSPARENCY, 0).coerceIn(0, 100)
        }
        readBodyAppearance()
        WidgetForegroundController.install(module)
        module.hook(View::class.java.getDeclaredMethod("setBackgroundDrawable", android.graphics.drawable.Drawable::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return result
                    if (changing || HookGlassController.isInstalling() || Looper.myLooper() != Looper.getMainLooper()) return result
                    val host = widget(view) ?: return result
                    val plate = plates[view]
                    if (plate != null) {
                        plate.nativeDirty = true
                        schedule(view)
                    } else if (WidgetPlateMatcher.matches(view, host)) scan(host)
                    return result
                }
            })
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == enablePreferenceKey || key == blurPreferenceKey ||
                (enablePreferenceKey == KEY_ENABLED && (key == KEY_TINT || key == KEY_TRANSPARENCY))) main.post {
                enabled = prefs.getBoolean(enablePreferenceKey, true)
                blur = prefs.getInt(blurPreferenceKey, 0).coerceIn(0, 80).toFloat()
                readBodyAppearance()
                refresh()
            }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        View::class.java.declaredMethods.filter {
            it.name in setOf("setMaterial", "setMaterialCustomized", "setMaterialCornerRadius", "clearMaterial", "clearVibrancyEffect", "setVibrancyEffectOptLevel", "setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay") ||
                (it.name == "setVibrancyEffect" && it.parameterTypes.all { type -> type == Int::class.javaPrimitiveType || type == Bundle::class.java })
        }.forEach { method ->
            runCatching {
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (changing || Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                        val view = chain.thisObject as? View ?: return chain.proceed()
                        // Keep unattached material requests until the host lays out RemoteViews.
                        if (widget(view) == null && view.isAttachedToWindow) return chain.proceed()
                        if (method.name == "clearVibrancyEffect") {
                            plates[view]?.requests?.keys?.removeAll { it.name == "setVibrancyEffect" }
                            return chain.proceed()
                        }
                        if (method.name == "clearMaterial") {
                            val plate = plates[view]
                            // ROM clears blur while preparing the long-press bitmap. Keep eligibility
                            // and transparent foreground capture; explicit feature disable still restores it.
                            if (plate?.applied == true || plate?.foregroundSuppressed == true) {
                                plate.nativeCleared = true
                                val result = chain.proceed()
                                schedule(view)
                                return result
                            }
                            plates.remove(view)?.let { restore(view, it, replay = false) }
                            return chain.proceed()
                        }
                        val incoming = chain.args.toTypedArray()
                        val suppressUnderlay = method in underlaySetters && activePlateFor(view) != null
                        // Do not briefly migrate foreground RenderNodes into the
                        // native material layer and clear it after the migration.
                        val suppressVibrancy = method.name == "setVibrancyEffect" && activePlateFor(view) != null
                        val result = when {
                            suppressVibrancy -> if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                            suppressUnderlay -> chain.proceed(incoming.copyOf().also { it[0] = false })
                            else -> chain.proceed()
                        }
                        if (result == false && method.name != "setVibrancyEffect") return result
                        if (plates.size >= 1024 && !plates.containsKey(view)) return result
                        val plate = plates.getOrPut(view) { Plate() }
                        plate.nativeDirty = true
                        val args = incoming.map { if (it is Bundle) Bundle(it) else it }.toTypedArray()
                        if (method.name == "setMaterialCornerRadius") {
                            val radii = args.filterIsInstance<Float>()
                            if (radii.isNotEmpty() && radii.all { it.isFinite() && it >= 0f && it == radii.first() }) {
                                plate.radius = radii.first()
                            }
                        }
                        // Latest material family wins; old overloads must not overwrite it on restore.
                        if (method.name in setOf("setMaterial", "setMaterialCustomized")) {
                            plate.nativeCleared = false
                            plate.requests.keys.removeAll { it.name in setOf("setMaterial", "setMaterialCustomized") }
                        }
                        plate.requests[method] = Request(method, args)
                        if (method.name == "setMaterial" || method.name == "setMaterialCustomized") plate.material = true
                        if (plate.applied && enabled && GlassSampling.enabled(GlassSampling.Scene.FOLDERS)) {
                            // A moving workspace can reuse this host's display list
                            // before the posted update runs. Remove the new native
                            // plane now, retaining the existing glass background.
                            changing = true
                            try {
                                clear?.invoke(view)
                                underlaySetters.forEach { it.invoke(view, false) }
                                plate.nativeDirty = false
                            } finally { changing = false }
                        } else if (activePlateFor(view, false) != null) suppressNative(view, plate)
                        schedule(view)
                        return result
                    }
                })
            }.onFailure { module.logE("LiquidVivoWidgets", "${method.name}: ${it.javaClass.simpleName}") }
        }
        // Same measured region used by the folder DragView adapter, before its bitmap draws.
        View::class.java.declaredMethods.filter { it.name == "setMaterialRegion" &&
            it.parameterTypes.contentEquals(arrayOf(RectF::class.java, Float::class.javaPrimitiveType)) }.forEach { method ->
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return result
                    if (!changing && widgetDrag(view)) runCatching {
                        val rect = Rect().also { (chain.args[0] as RectF).roundOut(it) }
                        updateDrag(view, rect, chain.args[1] as Float)
                    }.onFailure { module.logE("LiquidVivoWidgets", "drag region: ${it.javaClass.simpleName}") }
                    return result
                }
            })
        }
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.thisObject as? View ?: return chain.proceed()
                if (!changing && !HookGlassController.isBackdropRecording()) runCatching {
                    // Software drag-cache capture must see normal foreground and a transparent plate.
                    val plate = plates[view]
                    if (hiboardProcess && plate?.applied == true) WidgetForegroundController.resumeSampling(view)
                    if (plate?.applied == true && (plate.nativeDirty || (hiboardProcess && !plate.contentPrepared) || !HookGlassController.hasGlassBackground(view))) update(view)
                    else if (plate != null && plate.nativeDirty && activePlateFor(view, false) != null) suppressNative(view, plate)
                    if (widgetDrag(view) && !HookGlassController.hasGlassBackground(view))
                        view.javaClass.getMethod("k").invoke(view)
                }.onFailure { module.logE("LiquidVivoWidgets", "draw: ${it.javaClass.simpleName}") }
                return chain.proceed()
            }
        })
        // Hardware display-list drawing bypasses View.draw(Canvas). Apply a
        // pending plate update before that list is recorded/reused, on this
        // actual widget background only; never traverse the whole widget here.
        module.hook(ViewGroup::class.java.getDeclaredMethod("drawChild", Canvas::class.java,
            View::class.java, Long::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val child = chain.args[1] as View
                if (!changing && !HookGlassController.isBackdropRecording()) {
                    val plate = plates[child]
                    if (hiboardProcess && plate?.applied == true) WidgetForegroundController.resumeSampling(child)
                    if (plate?.applied == true && (plate.nativeDirty || (hiboardProcess && !plate.contentPrepared) || !HookGlassController.hasGlassBackground(child)))
                        runCatching { update(child) }.onFailure { module.logE("LiquidVivoWidgets", "hardware plate: $it") }
                    // A cached TextView may never enter onDraw while a page is
                    // translated. Clear its wrapper's native underlay before the
                    // parent consumes that child's existing display list.
                    if (child is android.widget.TextView || child.javaClass.name ==
                        "com.vivo.card.engine.sdk.tempcard.normal.widget.base.MixTextView")
                        runCatching { beforeForegroundDraw(child) }
                }
                return chain.proceed()
            }
        })
        // Framework lifecycle also covers vendor subclasses and asynchronous RemoteViews binds.
        val lifecycle = View::class.java.declaredMethods.filter {
            it.name in setOf("onAttachedToWindow", "onDetachedFromWindow") && it.parameterCount == 0
        } + AppWidgetHostView::class.java.declaredMethods.filter { it.name == "onLayout" && it.parameterCount == 5 }
        lifecycle.forEach { method ->
          runCatching {
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View
                    if (method.name == "onDetachedFromWindow" && view != null) plates[view]?.let { plate ->
                        runCatching { restore(view, plate) }.onFailure {
                            module.logE("LiquidVivoWidgets", "detach: ${it.javaClass.simpleName}")
                        }
                    }
                    if (method.name == "onDetachedFromWindow" && view != null && drags.remove(view) != null) HookGlassController.detach(view)
                    val result = chain.proceed()
                    if (view is AppWidgetHostView && method.name != "onDetachedFromWindow") scan(view)
                    else if (view != null && plates.containsKey(view) && method.name == "onAttachedToWindow") schedule(view)
                    return result
                }
            })
          }.onFailure { module.logE("LiquidVivoWidgets", "${method.name}: ${it.javaClass.simpleName}") }
        }
        installed = true
        android.util.Log.i("LiquidVivoWidgets", "sibling content scope installed version=${com.LiquidVivo.BuildConfig.VERSION_CODE}")
    }
}
