package com.LiquidVivo.xposed.hooks.launcher

import android.appwidget.AppWidgetHostView
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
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

/** Hiboard 7.81.5.0: actual card plates, never the list, action buttons or app icons. */
object HiboardGlassController {
    const val PACKAGE = "com.vivo.hiboard"
    const val KEY_SEARCH = "enable_hiboard_search_glass"
    const val KEY_CARDS = "enable_hiboard_cards_glass"
    const val KEY_SEARCH_BLUR = "hiboard_search_blur_px"
    const val KEY_CARDS_BLUR = "hiboard_cards_blur_px"
    const val KEY_SCENE_BLUR = "hiboard_scene_blur_percent"
    const val KEY_FOREGROUND_THRESHOLD = "hiboard_foreground_threshold_percent"
    private const val SEARCH = "com.vivo.hiboard.news.widget.title.SearchBox"
    private val cardBases = setOf(
        "com.vivo.hiboard.card.cardimpl.recommandcard.BaseRecommandCard",
        "com.vivo.hiboard.card.cardimpl.customcard.common.widget.CardForbiddenFrameLayout",
        "com.vivo.hiboard.card.cardimpl.customcard.common.widget.CardForbiddenLinearLayout",
        "com.vivo.hiboard.card.cardimpl.widgetcard.card.apprecommend.AppRecommendWidgetView",
        "com.vivo.hiboard.card.cardimpl.customcard.quickservices.QuickServicesCard",
        "com.vivo.hiboard.card.cardimpl.customcard.calendar.CalendarCard",
        "com.vivo.hiboard.card.cardimpl.customcard.screentime.ScreenTimeCard",
    )
    private class Plate(val search: Boolean) {
        var applied = false
        var radius = 0f
        var imageAlpha: Int? = null
        var searchEffectReleased = false
        var contentPrepared = false
        var nativeDirty = true
    }
    private val main = Handler(Looper.getMainLooper())
    private val plates = WeakHashMap<View, Plate>()
    private val pending = WeakHashMap<View, Boolean>()
    private val kinds = WeakHashMap<Class<*>, Int>()
    private data class Request(val method: Method, val args: Array<Any?>)
    private val nativeRequests = WeakHashMap<View, MutableMap<Method, Request>>()
    private val suppressedNative = WeakHashMap<View, Boolean>()
    private val foregroundPrepared = WeakHashMap<View, Boolean>()
    private val clearVibrancy = runCatching { View::class.java.getMethod("clearVibrancyEffect") }.getOrNull()
    private val underlaySetters = View::class.java.declaredMethods.filter {
        it.name in setOf("setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay") &&
            it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
    }
    private var installed = false
    private var changing = false
    private var searchEnabled = true
    private var cardsEnabled = true
    private var searchBlur = 0f
    private var cardBlur = 0f
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var cardRadiusField: java.lang.reflect.Field? = null
    private val clear = runCatching { View::class.java.getMethod("clearMaterial") }.getOrNull()
    private var hiddenSkips = 0L
    private var materialClears = 0L
    private var contentPreparations = 0L
    private var lastWork = "not-hit"

    fun diagnosticState() = "installed=$installed process=${android.app.Application.getProcessName()} " +
        "searchEnabled=$searchEnabled cardsEnabled=$cardsEnabled searchBlur=$searchBlur cardBlur=$cardBlur " +
        "plates=${plates.size} pending=${pending.size} hiddenSkips=$hiddenSkips materialClears=$materialClears " +
        "contentPreparations=$contentPreparations clearResolved=${clear != null} lastWork=$lastWork " +
        "policy=visible-dirty-maintenance-v1 renderVerified=false"

    // A hidden window can still receive layout/draw callbacks. Keep its material,
    // but defer maintenance until the real window is visible again.
    internal fun maintenanceVisible(view: View): Boolean =
        view.isAttachedToWindow && view.windowVisibility == View.VISIBLE && view.isShown

    private fun kind(view: View): Int = kinds.getOrPut(view.javaClass) {
        val ancestors = generateSequence(view.javaClass as Class<*>?) { it.superclass }.map { it.name }.toSet()
        when {
            ancestors.any { it == SEARCH || it == "com.vivo.hiboard.news.widget.title.SettingBtn" ||
                it == "com.vivo.hiboard.news.widget.title.AddWidgetBtn" } -> 1
            ancestors.any { it in cardBases } -> 2
            else -> 0
        }
    }

    private fun widget(view: View): AppWidgetHostView? =
        generateSequence(view as View?) { it.parent as? View }.take(24).filterIsInstance<AppWidgetHostView>().firstOrNull()

    private fun candidate(view: View): Boolean {
        val type = kind(view)
        if (type != 0) return true
        if (view is ViewGroup && view !is AppWidgetHostView) {
            // XML RemoteViews plates are now discovered by WidgetGlassController
            // in BOTH Home and HiBoard. Give each plate a single lifecycle owner.
            return false
        }
        // RemoteViews with a plain rounded background need adaptation too, even
        // when their provider never calls setMaterial. Restrict to background IDs.
        if (view.id == View.NO_ID || (view !is ImageView && view.javaClass != View::class.java)) return false
        val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
        if (name !in setOf("iv_widget_bg", "widget_background", "widget_bg", "background")) return false
        val host = widget(view) ?: return false
        return view.width >= host.width * .65f && view.height >= host.height * .65f && view.background != null
    }

    private fun cardRadius(view: View, plate: Plate): Float {
        if (kind(view) == 2) {
            // Verified mutable ROM radius: initialized from card_view_radius_new
            // and updated from launcher_widget_radius by Hiboard itself.
            val native = runCatching {
                val field = cardRadiusField ?: view.javaClass.classLoader
                    ?.loadClass("com.vivo.hiboard.ui.a0")?.getField("c")?.also { cardRadiusField = it }
                field?.getFloat(null)?.takeIf { it.isFinite() && it > 0f }
            }.getOrNull()
            if (native != null) return native
        }
        return HookGlassController.romRadiusOf(view) ?: plate.radius.takeIf { it > 0f }
            ?: HookGlassController.cornerRadiusOf(view)
    }

    internal fun activePlateFor(view: View): View? {
        if (!cardsEnabled && !searchEnabled) return null
        generateSequence(view as View?) { it.parent as? View }.take(24).forEach { node ->
            if (plates[node]?.applied == true && HookGlassController.hasGlassBackground(node)) return node
        }
        val host = widget(view) ?: return null
        val backgrounds = plates.keys.filter { plates[it]?.applied == true && widget(it) === host }
        // RemoteViews text can be a sibling of an ImageView background, as on Home.
        return WidgetContentScope.siblingOwner(view, backgrounds) { it.parent as? View }
    }

    internal fun contentRootFor(plate: View): View =
        if (plate is ViewGroup) plate else plate.parent as? View ?: plate

    internal fun beforeForegroundDraw(view: View) {
        val owner = activePlateFor(view) ?: return
        if (owner === view || foregroundPrepared.put(view, true) != null) return
        changing = true
        try {
            runCatching { clearVibrancy?.invoke(view) }
            underlaySetters.forEach { runCatching { it.invoke(view, false) } }
        } finally { changing = false }
    }

    private fun schedule(view: View) {
        if (pending.put(view, true) != null) return
        val reference = WeakReference(view)
        main.post {
            reference.get()?.let { host ->
                pending.remove(host)
                runCatching { update(host) }.onFailure { android.util.Log.w("LiquidVivoHiboard", "plate: ${it.javaClass.simpleName}") }
            }
        }
    }

    private fun releaseSearchEffect(view: View, plate: Plate) {
        if (!plate.search || plate.searchEffectReleased) return
        // SearchBox's optional OriginUI light-effect SDK owns a parallel native
        // backdrop. Release only its two verified fields; keep touch/click handlers.
        for ((name, release) in listOf("mRouter" to "f", "mViewEffect" to "e")) {
            runCatching {
                val field = view.javaClass.getDeclaredField(name).apply { isAccessible = true }
                val value = field.get(view) ?: return@runCatching
                value.javaClass.getMethod(release).invoke(value)
                field.set(view, null)
                plate.searchEffectReleased = true
            }
        }
    }

    private fun restore(view: View, plate: Plate) {
        if (!plate.applied) return
        plate.applied = false
        plate.contentPrepared = false
        plate.nativeDirty = true
        changing = true
        try {
            HookGlassController.detach(view)
            if (view is ImageView) plate.imageAlpha?.let { view.imageAlpha = it }
            nativeRequests[view]?.values?.forEach { request -> runCatching { request.method.invoke(view, *request.args) } }
            suppressedNative.remove(view)
            foregroundPrepared.remove(view)
            if (plate.searchEffectReleased && view.isAttachedToWindow) {
                plate.searchEffectReleased = false
                runCatching { view.javaClass.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }.invoke(view) }
            }
        } finally { changing = false }
        WidgetForegroundController.restoreInactive()
    }

    private fun update(view: View) {
        val plate = plates[view] ?: return
        val scene = if (plate.search) GlassSampling.Scene.SEARCH else GlassSampling.Scene.FOLDERS
        if (!view.isAttachedToWindow || !(if (plate.search) searchEnabled else cardsEnabled) || !GlassSampling.enabled(scene)) {
            lastWork = "restore-disabled-or-detached"
            restore(view, plate)
            return
        }
        if (!maintenanceVisible(view)) { hiddenSkips++; lastWork = "deferred-hidden"; return }
        if (view.width <= 0 || view.height <= 0) return
        // Don't stack a second lens above a native RemoteViews plate already
        // managed by WidgetGlassController in this same process.
        if (WidgetGlassController.activePlateFor(view) != null && !plate.applied) return
        changing = true
        try {
            releaseSearchEffect(view, plate)
            if (plate.nativeDirty) {
                clear?.let { it.invoke(view); materialClears++ }
                plate.nativeDirty = false
            }
            if (HookGlassController.isGlassHost(view) && !HookGlassController.hasGlassBackground(view))
                HookGlassController.reapplyGlassBackground(view)
            val radius = if (plate.search) view.height / 2f else cardRadius(view, plate)
            if (!HookGlassController.hasGlassBackground(view) || plate.radius != radius) {
                GlassSampling.setScene(view, scene)
                HookGlassController.attach(view, radius)
                HookGlassController.followHostLayoutOnly(view)
                HookGlassController.followSystemTheme(view)
                HookGlassController.allowLayoutRerecording(view)
                HookGlassController.useHomeWallpaperBackdrop(view)
                // No global display capture: it would contain these same cards.
                HookGlassController.includeLauncherScene(view, false)
                plate.radius = radius
            }
            plate.applied = HookGlassController.hasGlassBackground(view)
            HookGlassController.setHostBackdropBlur(view, if (plate.search) searchBlur else cardBlur)
            if (plate.applied && !plate.search && view is ImageView) {
                if (plate.imageAlpha == null) plate.imageAlpha = view.imageAlpha
                if (view.imageAlpha != 0) view.imageAlpha = 0 // background image only; sibling text/icons stay intact
            }
        } catch (failure: Throwable) {
            lastWork = "material-failed-${failure.javaClass.simpleName}"
            throw failure
        } finally { changing = false }
        if (plate.applied && !plate.contentPrepared) {
            lastWork = "preparing-content"
            WidgetForegroundController.prepare(view)
            plate.contentPrepared = true
            contentPreparations++
        }
        if (plate.applied) WidgetForegroundController.resumeSampling(view)
        lastWork = if (plate.applied) "applied" else "background-not-applied"
    }

    fun refresh() {
        plates.keys.toList().forEach(::schedule)
        WidgetGlassController.refresh()
        main.post {
            if (suppressedNative.isNotEmpty()) {
                changing = true
                try {
                    suppressedNative.keys.toList().filter { activePlateFor(it) == null && WidgetGlassController.activePlateFor(it) == null }
                        .forEach { view -> nativeRequests[view]?.values?.forEach { request ->
                            runCatching { request.method.invoke(view, *request.args) }
                        }; foregroundPrepared.remove(view); suppressedNative.remove(view) }
                } finally { changing = false }
                WidgetForegroundController.restoreInactive()
            }
        }
    }

    fun applyLivePreference(key: String, value: Int) {
        if (key == KEY_FOREGROUND_THRESHOLD) { HookGlassController.setHiboardForegroundBias(value); return }
        if (key == KEY_SCENE_BLUR) { HiboardSceneBlurController.setPercent(value); return }
        WidgetGlassController.applyLivePreference(key, value)
        when (key) {
            KEY_SEARCH -> searchEnabled = value != 0
            KEY_SEARCH_BLUR -> searchBlur = value.coerceIn(0, 80).toFloat()
            KEY_CARDS -> cardsEnabled = value != 0
            KEY_CARDS_BLUR -> cardBlur = value.coerceIn(0, 80).toFloat()
            else -> return
        }
        refresh()
    }

    fun install(module: HookEntry, loader: ClassLoader) {
        if (installed || !HookGlassController.isSupported()) return
        installed = true
        val prefs = module.hookedPrefs
        HiboardSceneBlurController.install(module, loader, prefs)
        GlassSampling.install(prefs)
        fun readPrefs() {
            HookGlassController.setHiboardForegroundBias(prefs.getInt(KEY_FOREGROUND_THRESHOLD, 50))
            searchEnabled = prefs.getBoolean(KEY_SEARCH, true)
            cardsEnabled = prefs.getBoolean(KEY_CARDS, true)
            searchBlur = prefs.getInt(KEY_SEARCH_BLUR, 0).coerceIn(0, 80).toFloat()
            cardBlur = prefs.getInt(KEY_CARDS_BLUR, 0).coerceIn(0, 80).toFloat()
            HookGlassController.applyStyle(prefs.getInt("liquidglass_material", 0), prefs.getInt("liquidglass_preset", 1))
            refresh()
        }
        WidgetGlassController.install(module, KEY_CARDS, KEY_CARDS_BLUR)
        com.LiquidVivo.diagnostics.DiagnosticBridge.setPreferences(prefs)
        readPrefs()
        GlassSampling.onMaterialChanged = { _, _ -> refresh() }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in setOf(KEY_SEARCH, KEY_SEARCH_BLUR, KEY_CARDS, KEY_CARDS_BLUR, KEY_FOREGROUND_THRESHOLD,
                    "liquidglass_material", "liquidglass_preset")) main.post { readPrefs() }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        View::class.java.declaredMethods.filter { method ->
            method.returnType == Void.TYPE && method.name in setOf("setMaterial", "setMaterialCustomized", "setVibrancyEffect",
                "setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay")
        }.forEach { method ->
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (changing || Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                    val nativeCard = generateSequence(view as View?) { it.parent as? View }.take(24).any { kind(it) != 0 }
                    if (!nativeCard) return chain.proceed()
                    nativeRequests.getOrPut(view) { LinkedHashMap() }[method] = Request(method, chain.args.toTypedArray())
                    if (activePlateFor(view) != null) { suppressedNative[view] = true; return null }
                    plates[view]?.nativeDirty = true
                    return chain.proceed()
                }
            })
        }
        module.hook(View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    val plate = plates[view]
                    val result = chain.proceed()
                    if (!changing && !HookGlassController.isInstalling() && plate != null) {
                        plate.nativeDirty = true
                        if (plate.applied) runCatching { update(view) }
                        else schedule(view)
                    }
                    return result
                }
            })
        module.hook(View::class.java.getDeclaredMethod("layout", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return result
                if (!changing && candidate(view)) {
                    val plate = plates.getOrPut(view) { Plate(kind(view) == 1) }
                    plate.contentPrepared = false // recycled/newly added card content
                    schedule(view)
                }
                return result
            }
        })
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.thisObject as? View
                if (!changing && view != null && plates.containsKey(view) && !HookGlassController.isBackdropRecording())
                    runCatching { update(view) }
                return chain.proceed()
            }
        })
        module.hook(ViewGroup::class.java.getDeclaredMethod("drawChild", Canvas::class.java,
            View::class.java, Long::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val child = chain.args[1] as View
                val plate = plates[child]
                if (!changing && !HookGlassController.isBackdropRecording() && plate?.applied == true)
                    WidgetForegroundController.resumeSampling(child)
                if (!changing && !HookGlassController.isBackdropRecording() && plate != null &&
                    (if (plate.search) searchEnabled else cardsEnabled) &&
                    (!plate.applied || !plate.contentPrepared || !HookGlassController.hasGlassBackground(child))) runCatching { update(child) }
                return chain.proceed()
            }
        })
    }
}
