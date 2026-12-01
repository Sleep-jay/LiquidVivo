package com.LiquidVivo.xposed.hooks.systemui

import android.content.SharedPreferences
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import java.lang.ref.WeakReference
import com.LiquidVivo.xposed.hooks.launcher.Os7HomeGlass
import com.LiquidVivo.xposed.hooks.launcher.HiboardSceneBlurController
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.HookPrefsShards
import com.LiquidVivo.xposed.OriginOsCompatibility
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal object Os7PanelGlass {
    const val KEY_CUSTOMIZATION_ENABLED = "os7_liquidglass_customization_enabled"
    const val CUSTOMIZATION_DEFAULT = true
    const val KEY_BACKGROUND = "os7_panel_glass_background"
    const val KEY_CONTROL_BACKGROUND_TINT = "os7_panel_glass_control_background_tint"
    const val KEY_BLUR = "os7_panel_glass_blur"
    const val KEY_REFRACTION = "os7_panel_glass_refraction"
    const val KEY_REFRACTION_RANGE = "os7_panel_glass_refraction_range"
    const val KEY_LIGHT = "os7_panel_glass_light"
    const val KEY_LIGHT_WIDTH = "os7_panel_glass_light_width"
    const val KEY_VOLUME_BLUR = "os7_volume_glass_blur_percent"
    const val KEY_VOLUME_REFRACTION = "os7_volume_glass_refraction_percent"

    fun settingRange(key: String): IntRange? = when (key) {
        KEY_BACKGROUND -> 0..500
        KEY_CONTROL_BACKGROUND_TINT -> 0..100
        KEY_BLUR, KEY_REFRACTION, KEY_REFRACTION_RANGE, KEY_LIGHT, KEY_LIGHT_WIDTH,
        KEY_VOLUME_BLUR, KEY_VOLUME_REFRACTION -> 0..300
        else -> Os7HomeGlass.Surface.forKey(key)?.settingRange(key)
    }

    private data class HomeFactors(val blur: Float, val refraction: Float, val tint: Float, val opacity: Float)

    private fun Os7HomeGlass.Surface?.maskFactor(home: HomeFactors?): Float? = when {
        home == null -> null
        this == Os7HomeGlass.Surface.RECENTS_MENU -> home.opacity
        this?.tintKey != null -> home.tint
        else -> null
    }

    private data class Factors(
        val background: Float = 1f, val blur: Float = 1f,
        val refraction: Float = 1f, val range: Float = 1f, val light: Float = 1f, val width: Float = 1f,
        val volumeBlur: Float = 1f, val volumeRefraction: Float = 1f,
        val controlBackgroundTint: Float = 1f,
        val home: Map<Os7HomeGlass.Surface, HomeFactors> = emptyMap(),
    )
    private data class Value(val original: Float, val submitted: Float)
    private data class GeometryParam(val name: String, val capped: Boolean, val factor: (Factors) -> Float,
        val tint: Boolean = false, val opacity: Boolean = false)
    private val parameters = listOf(
        GeometryParam("mBlurRadius", false, Factors::blur),
        GeometryParam("mRefractionIntensity", false, Factors::refraction),
        GeometryParam("mRefractionRange", false, Factors::range),
        GeometryParam("mLight1Intensity", true, Factors::light),
        GeometryParam("mLight1StrokeWidth", false, Factors::width),
        GeometryParam("mFinalOpacity", true, { 1f }, opacity = true),
    ) + (1..3).map { GeometryParam("mMaskOpacity_$it", false, { 1f }, tint = true) }
    private data class NativeRequest(val method: Method, val args: Array<Any?>) {
        fun matches(method: Method, incoming: List<Any?>): Boolean =
            this.method == method && args.size == incoming.size &&
                args.indices.all { args[it] == incoming[it] }
    }
    private data class CardRequest(val style: Int, val force: NativeRequest?, val custom: NativeRequest?)
    private data class BackgroundRequest(val method: Method, val container: Field, val active: Field, val radius: Float)
    private interface CardNote { fun format(): String }
    private data class TextCardNote(val text: String) : CardNote {
        override fun format() = text
    }
    private class CustomCardNote(
        val scene: String, val host: String, val style: Int, val blur: Float, val submittedBlur: Float,
        val tint: FloatArray?, val opacity: Value?,
    ) : CardNote {
        override fun format() = buildString {
            append("route=custom scene=$scene host=${host.take(64)} style=$style blur=$blur->$submittedBlur")
            tint?.let { values ->
                append(" tint=")
                for (index in values.indices step 2) {
                    if (index != 0) append(',')
                    append("${values[index]}->${values[index + 1]}")
                }
            }
            opacity?.let { append(" opacity=${it.original}->${it.submitted}") }
        }
    }
    private data class TintDrawable(val drawable: WeakReference<Drawable>, val originalAlpha: Int, val appliedAlpha: Int)
    private val tintDrawables = WeakHashMap<View, TintDrawable>()

    private val geometryValues = WeakHashMap<Any, Array<Value?>>()
    private val cards = WeakHashMap<Any, MutableMap<Int, CardRequest>>()
    private val optics = WeakHashMap<Any, MutableMap<Method, NativeRequest>>()
    private val homeLast = HashMap<String, MutableMap<String, CardNote>>()
    private val changedHomeSurfaces = mutableSetOf<Os7HomeGlass.Surface>()
    private val backgrounds = WeakHashMap<Any, BackgroundRequest>()
    private val backgroundOwners = HashSet<Class<*>>()
    private val installedBackgrounds = linkedSetOf<String>()
    private val controlBackdropTint = Os7ControlBackdropTint { factors.controlBackgroundTint }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val refresh = Runnable(::refreshVisible)
    private val replayRuns = AtomicLong()
    private val replayFailures = AtomicLong()
    @Volatile private var preferences: SharedPreferences? = null
    private val pendingValues = HashMap<String, Int>()
    private val confirmedAt = HashMap<String, Long>()
    private val readPreferences = Runnable { reload() }
    private var refreshQueued = false
    private var pendingBackgrounds = false
    private var pendingControlBackdropTint = false
    private var pendingCards = false
    private var pendingNotificationMusic = false
    private var pendingVolume = false
    private var musicProcess = false
    private var homeProcess = false
    private var deferredRefresh = false
    private var lastDeferredAt = -250L
    @Volatile private var confirmations = 0L
    @Volatile private var preferenceReads = 0L
    @Volatile private var replayState = "waiting-settings"
    @Volatile private var awaitingPreferences = 0
    @Volatile private var pluginConnection = "not-installed"
    private var viewForOwner: (Any?) -> View? = { null }
    private var currentScene: (View) -> String? = { null }
    private val notificationMaterialHost = ThreadLocal<View>()
    private val nativeNotificationCards = WeakHashMap<View, Unit>()
    @Volatile private var notificationMaterialHook = "not-installed"
    @Volatile private var connectionRimHook = "not-installed"
    private val connectionWriters = WeakHashMap<ClassLoader, Unit>()
    @Volatile private var notificationMaterialRequests = 0L
    private val searchProgressHost = ThreadLocal<Boolean>()
    private val folderPopupScope = ThreadLocal<Boolean>()
    private val folderPopupChecks = AtomicLong()
    private val folderPopupOverrides = AtomicLong()
    private val folderBackdropUpdates = AtomicLong()
    @Volatile private var folderPopupState = "not-installed"
    @Volatile private var folderPopupLast = "not-hit"
    @Volatile private var folderBackdropState = "not-installed"
    private var lastSearchProgress: Pair<WeakReference<View>, NativeRequest>? = null
    private data class MaterialCall(val host: View, val scene: String, val style: Int, val position: Int)
    private val forceCall = ThreadLocal<MaterialCall>()
    private val inCustom = ThreadLocal<Boolean>()
    private val inPresetRead = ThreadLocal<Boolean>()
    private val settingRadius = ThreadLocal<Boolean>()
    private val settingPlateColor = ThreadLocal<Boolean>()
    private val refreshHomeOnAttach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            val surface = Os7HomeGlass.Surface.forScene(currentScene(view)) ?: return
            changedHomeSurfaces.add(surface)
            scheduleReplay()
        }

        override fun onViewDetachedFromWindow(view: View) = Unit
    }
    private val backdropScaleHost = ThreadLocal<View?>()
    private val backdropScaleReturns = AtomicLong()
    private val keypadRadiusCalls = AtomicLong()
    @Volatile private var lastKeypadRadiusNoteAt = -200L
    @Volatile private var keypadRadiusLast = 0L
    @Volatile private var keypadBackdropRadiusLast = 0L
    @Volatile private var backdropScaleHooks = "not-installed"
    @Volatile private var backdropScaleInput = Float.NaN
    @Volatile private var backdropScaleFailure = "none"
    private val backgroundHits = AtomicLong()
    private val customHits = AtomicLong()
    private val customArgumentCopies = AtomicLong()
    private val customReplayReuses = AtomicLong()
    private val replayInvalidationCoalesces = AtomicLong()
    private val presetHits = AtomicLong()
    @Volatile private var factors = Factors()
    @Volatile private var installed = "not-installed"
    @Volatile private var component = "not-read"
    @Volatile private var recentsComponent = "not-read"
    @Volatile private var lastBackground = "not-hit"
    @Volatile private var lastCard: CardNote = TextCardNote("not-hit")
    @Volatile private var failure = "none"

    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var ownerPackage = "not-read"
    @Volatile private var customizationAtLoad: Boolean? = null

    fun onNotificationMusicBound() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::onNotificationMusicBound)
            return
        }
        pendingNotificationMusic = true
        scheduleReplay()
    }

    fun acceptSavedSetting(key: String, value: Int, writtenAt: Long) {
        val range = settingRange(key) ?: return
        if (preferences == null || value !in range || writtenAt <= (confirmedAt[key] ?: 0L) ||
            writtenAt > SystemClock.elapsedRealtimeNanos()) return
        confirmedAt[key] = writtenAt
        pendingValues[key] = value
        confirmations++
        reload()
    }

    private fun reload(initial: Boolean = false) {
        val prefs = preferences ?: return
        fun value(key: String, remote: Int): Int {
            val pending = pendingValues[key] ?: return remote
            if (pending == remote) pendingValues.remove(key)
            return pending
        }
        fun percent(key: String) = value(key, runCatching {
            prefs.getInt(key, 100)
        }.getOrDefault(100).coerceIn(checkNotNull(settingRange(key)))) / 100f
        val next = Factors(
            percent(KEY_BACKGROUND), percent(KEY_BLUR),
            percent(KEY_REFRACTION), percent(KEY_REFRACTION_RANGE),
            percent(KEY_LIGHT), percent(KEY_LIGHT_WIDTH),
            percent(KEY_VOLUME_BLUR), percent(KEY_VOLUME_REFRACTION),
            percent(KEY_CONTROL_BACKGROUND_TINT),
            Os7HomeGlass.Surface.entries.filter { ownerPackage in it.hosts }.associateWith {
                HomeFactors(it.blurKey?.let(::percent) ?: 1f, it.refractionKey?.let(::percent) ?: 1f,
                    it.tintKey?.let(::percent) ?: 1f, it.opacityKey?.let(::percent) ?: 1f)
            },
        )
        preferenceReads++
        awaitingPreferences = pendingValues.size
        val previous = factors
        if (previous == next) return
        factors = next
        if (initial) return
        next.home.keys.filterTo(changedHomeSurfaces) { previous.home[it] != next.home[it] }
        if (homeProcess) {
            if (ownerPackage == OriginOsCompatibility.ISLAND_GESTURE_HOST &&
                previous.home[Os7HomeGlass.Surface.HIBOARD_BACKDROP] != next.home[Os7HomeGlass.Surface.HIBOARD_BACKDROP]) {
                HiboardSceneBlurController.setPercent(hiboardBackdropPercent())
            }
            if (changedHomeSurfaces.isNotEmpty()) scheduleReplay()
            return
        }
        pendingBackgrounds = pendingBackgrounds || previous.background != next.background
        pendingControlBackdropTint = pendingControlBackdropTint ||
            previous.controlBackgroundTint != next.controlBackgroundTint
        pendingCards = pendingCards || previous.blur != next.blur || previous.refraction != next.refraction ||
            previous.range != next.range || previous.light != next.light || previous.width != next.width
        pendingVolume = pendingVolume || previous.volumeBlur != next.volumeBlur || previous.volumeRefraction != next.volumeRefraction
        scheduleReplay()
    }

    private fun hiboardBackdropPercent(): Int =
        kotlin.math.round((factors.home[Os7HomeGlass.Surface.HIBOARD_BACKDROP]?.blur ?: 1f) * 100f).toInt()

    fun install(module: HookEntry, loader: ClassLoader, packageName: String, sceneOf: (View) -> String?) {
        if (installed != "not-installed") return
        ownerPackage = packageName
        val enabled = runCatching {
            module.getRemotePreferences(HookPrefsShards.nameFor(KEY_CUSTOMIZATION_ENABLED))
                .getBoolean(KEY_CUSTOMIZATION_ENABLED, CUSTOMIZATION_DEFAULT)
        }
            .getOrElse {
                failure = "customization-preference:${it.javaClass.simpleName}"
                installed = "native-preference-unavailable"
                return
            }
        customizationAtLoad = enabled
        if (!enabled) {
            installed = "native-customization-off"
            return
        }
        musicProcess = packageName == OriginOsCompatibility.MUSIC_CARD_HOST
        homeProcess = packageName in OriginOsCompatibility.os7HomeHosts
        currentScene = sceneOf
        val prefs = module.hookedPrefs
        preferences = prefs
        if (!homeProcess && !musicProcess) Os7VolumeGlass.refreshFill(prefs)
        reload(initial = true)
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!homeProcess && !musicProcess &&
                (key == null || key == Os7VolumeGlass.KEY_FILL_LIGHT || key == Os7VolumeGlass.KEY_FILL_DARK)) {
                main.post { Os7VolumeGlass.refreshFill(prefs) }
            }
            if (key == null || settingRange(key) != null) {
                main.removeCallbacks(readPreferences)
                main.post(readPreferences)
            }
        }.also(prefs::registerOnSharedPreferenceChangeListener)
        val hooks = mutableListOf<String>()
        if (musicProcess) {
            Os7MusicGlass.install(module, loader)
        } else if (packageName == OriginOsCompatibility.ISLAND_GESTURE_HOST) {
            HiboardSceneBlurController.installLauncher(module, loader, managedPercent = hiboardBackdropPercent())
            installLauncherRim(module, loader, hooks)
            runCatching { installIndicatorRim(module, loader) }
                .fold({ hooks += "desktop-search-rim-region" },
                    { hooks += "desktop-search-rim-region:${it.javaClass.simpleName}" })
            runCatching { installFolderPopup(module, loader) }
                .onSuccess { hooks += "folder-popup-native-material" }
                .onFailure { folderPopupState = "unavailable:${it.javaClass.simpleName}" }
            runCatching { installFolderBackdrop(module, loader) }
                .onSuccess { hooks += "folder-backdrop-scene" }
                .onFailure { folderBackdropState = "unavailable:${it.javaClass.simpleName}" }
            runCatching { installSearchTransition(module, loader) }
                .onSuccess { hooks += "search-shared-blur-progress" }
                .onFailure { failure = "search-shared-blur-progress:${it.javaClass.simpleName}" }
        } else if (packageName == OriginOsCompatibility.SEARCH_HOST) {
            runCatching { installSearchCardHosts(module, loader) }
                .onSuccess { hooks += "search-material-card-host" }
                .onFailure { failure = "search-material-card-host:${it.javaClass.simpleName}" }
        } else if (packageName == OriginOsCompatibility.HIBOARD_HOST) {
            installHiboardMissingRims(module, loader, hooks)
            runCatching { installHiboardCardRim(module, loader) }
                .fold({ hooks += "hiboard-card-effect-rim" }, { hooks += "hiboard-card-effect-rim:${it.javaClass.simpleName}" })
        } else if (!homeProcess) {
            Os7ControlGlassStates.install(module, loader)
            Os7DetailSliders.install(module, loader)
            Os7VolumeGlass.install(module, loader)
            installBackdropScale(module)
            installBackgrounds(module, loader)
            if (packageName == "com.android.systemui") {
                installConnectionRim(module, loader)
                installNotificationMaterialHost(module, loader)
                installNotificationRimExtras(module, loader, hooks)
                Os7MusicGlass.installNotification(module, loader)
                installPluginConnection(module, loader)
                Os7VolumeGlass.installSystemUiConnection(module, loader)
            }
        }
        runCatching { installCards(module, loader, sceneOf, hooks) }
            .onFailure { failure = "cards:${it.javaClass.simpleName}" }
        if (packageName == OriginOsCompatibility.SEARCH_HOST ||
            packageName == OriginOsCompatibility.ISLAND_GESTURE_HOST ||
            packageName == OriginOsCompatibility.STATUS_BAR_HOST || packageName == OriginOsCompatibility.ISLAND_PACKAGE) {
            runCatching { installTintDrawables(module) }
                .onSuccess { hooks += "plate-drawable-tint" }
                .onFailure { failure = "plate-drawable-tint:${it.javaClass.simpleName}" }
        }
        installed = hooks.joinToString(",").ifEmpty { "no-compatible-card-entry" }
    }

    private fun installIndicatorRim(module: HookEntry, loader: ClassLoader) {
        val owner = loader.loadClass("com.bbk.launcher2.ui.indicator.IndicatorSearchView\$IndicatorSearchBg")
        val frame = checkNotNull(owner.findField("mContentRegionF"))
        val radius = checkNotNull(owner.findField("mContentRadius"))
        val draw = owner.getDeclaredMethod("draw", android.graphics.Canvas::class.java)
        check(frame.type == android.graphics.RectF::class.java && radius.type == Float::class.javaPrimitiveType &&
            View::class.java.isAssignableFrom(owner) && !Modifier.isStatic(draw.modifiers) && draw.returnType == Void.TYPE)
        hook(module, draw) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View ?: return@hook result
            if ((chain.args[0] as? android.graphics.Canvas)?.isHardwareAccelerated == true && Os7NativeGlassRim.isBound(view)) {
                val rect = frame.get(view) as? android.graphics.RectF ?: return@hook result
                val r = radius.getFloat(view)
                Os7NativeGlassRim.noteMaterialRegion(view, rect, r, r, r, r)
            }
            result
        }
    }

    private fun installHiboardCardRim(module: HookEntry, loader: ClassLoader) {
        val writer = loader.loadClass("com.vivo.hiboard.basemodules.util.q")
        val scene = Os7HomeGlass.Surface.HIBOARD_WIDGET.scene
        // The customized material helper also publishes the card's native fillet.
        runCatching {
            val apply = writer.getDeclaredMethod("a", Float::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                View::class.java)
            check(Modifier.isStatic(apply.modifiers) && apply.returnType == Void.TYPE)
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.args[2] as? View ?: return@hook result
                val radius = chain.args[0] as Float
                if (radius.isFinite() && radius > 0f && currentScene(view) == scene)
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                result
            }
        }.onFailure { failure = "hiboard-card-custom-radius:${it.javaClass.simpleName}" }
        val effect = loader.loadClass("com.vivo.systemlighteffect.sdk.d")
        val apply = writer.getDeclaredMethod("y", Float::class.javaPrimitiveType, View::class.java, Boolean::class.javaPrimitiveType)
        val clear = writer.getDeclaredMethod("f", effect)
        check(Modifier.isStatic(apply.modifiers) && effect.isAssignableFrom(apply.returnType) &&
            Modifier.isStatic(clear.modifiers) && clear.returnType == Void.TYPE)
        val owners = WeakHashMap<Any, WeakReference<View>>()
        hook(module, clear) { chain ->
            val result = chain.proceed()
            if (Looper.myLooper() == Looper.getMainLooper())
                chain.args[0]?.let { owners.remove(it) }?.get()?.let { Os7NativeGlassRim.clear(it, 0) }
            result
        }
        hook(module, apply) { chain ->
            val result = chain.proceed()
            val view = chain.args[1] as? View ?: return@hook result
            if (Looper.myLooper() == Looper.getMainLooper() && result != null && effect.isInstance(result) &&
                currentScene(view) == scene) {
                val radius = chain.args[0] as Float
                if (radius.isFinite() && radius > 0f) {
                    owners[result] = WeakReference(view)
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                    Os7NativeGlassRim.submit(view, 0, scene)
                }
            }
            result
        }
    }

    private fun installHiboardMissingRims(module: HookEntry, loader: ClassLoader, hooks: MutableList<String>) {
        val scene = Os7HomeGlass.Surface.HIBOARD_WIDGET.scene
        for ((name, sizeName) in listOf("SettingBtn" to "getTopSettingSizeRes", "AddWidgetBtn" to "getTopAddcomponetSizeRes"))
            runCatching {
                val owner = loader.loadClass("com.vivo.hiboard.news.widget.title.$name")
                val attach = owner.getDeclaredMethod("onAttachedToWindow")
                val size = owner.getDeclaredMethod(sizeName).apply { isAccessible = true }
                val effect = checkNotNull(owner.findField("mViewEffect"))
                check(View::class.java.isAssignableFrom(owner) && attach.returnType == Void.TYPE &&
                    size.returnType == Int::class.javaPrimitiveType &&
                    effect.type.name == "com.vivo.systemlighteffect.sdk.d")
                hook(module, attach) { chain ->
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return@hook result
                    if (effect.get(view) != null) {
                        val id = size.invoke(view) as Int
                        val radius = view.resources.getDimensionPixelSize(id) * 0.5f
                        if (radius > 0f) {
                            Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                            Os7NativeGlassRim.submit(view, 0, scene)
                        }
                    } else Os7NativeGlassRim.clear(view, null)
                    result
                }
            }.fold({ hooks += "hiboard-$name-rim" }, { hooks += "hiboard-$name-rim:${it.javaClass.simpleName}" })

        runCatching {
            val card = loader.loadClass("com.vivo.hiboard.card.cardimpl.widgetcard.card.apprecommend.AppRecommendWidgetView")
            val writer = loader.loadClass("com.vivo.hiboard.basemodules.util.q")
            val apply = writer.getDeclaredMethod("c", Float::class.javaPrimitiveType, Int::class.javaPrimitiveType, View::class.java)
            val refresh = card.getDeclaredMethod("o", Boolean::class.javaPrimitiveType)
            check(View::class.java.isAssignableFrom(card) && Modifier.isStatic(apply.modifiers) &&
                apply.returnType == Void.TYPE && refresh.returnType == Void.TYPE)
            hook(module, refresh) { chain ->
                (chain.thisObject as? View)?.let { Os7NativeGlassRim.clear(it, null) }
                chain.proceed()
            }
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.args[2] as? View ?: return@hook result
                val radius = chain.args[0] as Float
                if (card.isInstance(view) && radius.isFinite() && radius > 0f) {
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                    Os7NativeGlassRim.submit(view, 0, scene)
                }
                result
            }
        }.fold({ hooks += "hiboard-app-recommend-rim" }, { hooks += "hiboard-app-recommend-rim:${it.javaClass.simpleName}" })
    }

    private fun installLauncherRim(module: HookEntry, loader: ClassLoader, hooks: MutableList<String>) {
        runCatching {
            val popup = loader.loadClass("com.bbk.launcher2.launcherBasic.popup.PopupFusionLayout")
            val setter = View::class.java.getMethod("setLiquidFusionColor", Int::class.javaPrimitiveType)
            check(View::class.java.isAssignableFrom(popup) && !Modifier.isStatic(setter.modifiers) &&
                (setter.returnType == Boolean::class.javaPrimitiveType || setter.returnType == Void.TYPE))
            hook(module, setter) fusionTint@{ chain ->
                val view = chain.thisObject as? View ?: return@fusionTint chain.proceed()
                if (!popup.isInstance(view)) return@fusionTint chain.proceed()
                val surface = Os7HomeGlass.Surface.LAUNCHER_POPUP
                val original = chain.args.firstOrNull() as? Int ?: return@fusionTint chain.proceed()
                val tint = factors.home[surface]?.tint ?: return@fusionTint chain.proceed()
                val originalAlpha = original ushr 24
                val submittedAlpha = (originalAlpha * tint).roundToInt().coerceIn(0, 255)
                val color = (original and 0x00ffffff) or (submittedAlpha shl 24)
                val result = if (color == original) chain.proceed() else chain.proceed(arrayOf<Any>(color))
                if (result != false) {
                    rememberOptics(view, setter, arrayOf(original))
                    noteCard(view, surface.scene, 0, "launcher-popup-fusion-tint",
                        " alpha=$originalAlpha->$submittedAlpha")
                }
                result
            }
        }.fold({ hooks += "launcher-popup-fusion-tint" },
            { hooks += "launcher-popup-fusion-tint:${it.javaClass.simpleName}" })

        val float = Float::class.javaPrimitiveType
        val bool = Boolean::class.javaPrimitiveType
        runCatching {
            val fusion = loader.loadClass("com.bbk.launcher2.launcherBasic.popup.PopupFusionLayout")
            val params = View::class.java.getMethod("setLiquidFusionParams", float, Int::class.javaPrimitiveType,
                FloatArray::class.java)
            check(View::class.java.isAssignableFrom(fusion) &&
                (params.returnType == Void.TYPE || params.returnType == bool))
            hook(module, params) { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return@hook result
                if (fusion.isInstance(view) && result != false) {
                    val values = chain.args[2] as? FloatArray ?: return@hook result
                    Os7NativeGlassRim.noteFusionPlates(view, chain.args[1] as Int, values)
                }
                result
            }
        }.fold({ hooks += "launcher-fusion-rim" }, { hooks += "launcher-fusion-rim:${it.javaClass.simpleName}" })

        for (closeName in listOf("handleClose", "handleCloseAfterPressHome")) runCatching {
            val popup = loader.loadClass("com.bbk.launcher2.launcherBasic.popup.ArrowPopup")
            val fusion = loader.loadClass("com.bbk.launcher2.launcherBasic.popup.PopupFusionLayout")
            val wrapper = checkNotNull(popup.findField("y")).also { check(it.type == fusion) }
            val close = if (closeName == "handleClose")
                popup.getDeclaredMethod(closeName, bool, Runnable::class.java)
            else popup.getDeclaredMethod(closeName)
            check(close.returnType == Void.TYPE && !Modifier.isStatic(close.modifiers))
            hook(module, close) { chain ->
                val view = chain.thisObject as? View ?: return@hook chain.proceed()
                runCatching { Os7NativeGlassRim.beginLauncherPopupClose(view, wrapper.get(view) as? View) }
                chain.proceed()
            }
        }.fold({ hooks += "launcher-popup-rim-close/$closeName" },
            { hooks += "launcher-popup-rim-close/$closeName:${it.javaClass.simpleName}" })

        runCatching {
            val owner = loader.loadClass("com.bbk.launcher2.widget.LauncherAppWidgetViewMain")
            val content = owner.getDeclaredMethod("r0").apply { isAccessible = true }
            check(content.returnType == View::class.java && !Modifier.isStatic(content.modifiers))
            Os7NativeGlassRim.desktopWidgetContent = { view ->
                if (owner.isInstance(view)) content.invoke(view) as? View else null
            }
            val templateIds = java.util.WeakHashMap<android.content.res.Resources, MutableMap<String, Int>>()
            Os7NativeGlassRim.desktopWidgetPlate = plate@{ host, root ->
                val provider = (host as? android.appwidget.AppWidgetHostView)?.appWidgetInfo?.provider
                    ?: return@plate null
                val resources = root.resources
                val id = templateIds.getOrPut(resources) { mutableMapOf() }.getOrPut(provider.packageName) {
                    resources.getIdentifier("template_background", "id", provider.packageName)
                }
                if (id == 0) null else root.findViewById<View>(id)?.takeIf {
                    it.isShown && it.width * 5 >= root.width * 4 && it.height * 5 >= root.height * 4
                }
            }
        }.fold({ hooks += "launcher-widget-content-rim" }, { hooks += "launcher-widget-content-rim:${it.javaClass.simpleName}" })

        runCatching {
            val owner = loader.loadClass("com.bbk.launcher2.folder.OriginFolderIcon")
            val preview = loader.loadClass("com.bbk.launcher2.folder.ContainerForIconInFolder")
            val previewField = checkNotNull(owner.findField("k")).also { check(it.type == preview) }
            val blurField = checkNotNull(owner.findField("m")).also {
                check(it.type.name == "com.bbk.launcher2.folder.OriginFolderIconBlurView")
            }
            val getOwner = preview.getDeclaredMethod("getOriginFolderIcon")
            val getDrawable = preview.getDeclaredMethod("getBackgroundIconDrawable")
            check(Drawable::class.java.isAssignableFrom(getDrawable.returnType) &&
                !Modifier.isStatic(getDrawable.modifiers) && !Modifier.isStatic(getOwner.modifiers))
            Os7NativeGlassRim.folderPreviewDrawable = { view ->
                if (preview.isInstance(view)) getDrawable.invoke(view) as? Drawable else null
            }
            Os7NativeGlassRim.folderPreviewForBlur = { view ->
                if (!blurField.type.isInstance(view)) null else
                    generateSequence(view.parent as? View) { it.parent as? View }.take(8)
                        .firstOrNull(owner::isInstance)?.takeIf { blurField.get(it) === view }
                        ?.let { previewField.get(it) as? View }
            }
            for ((name, parameter) in listOf("setBackgroundIconDrawable" to Drawable::class.java,
                "setRoundRect" to android.graphics.Rect::class.java)) {
                val method = preview.getDeclaredMethod(name, parameter)
                check(method.returnType == Void.TYPE && !Modifier.isStatic(method.modifiers))
                hook(module, method) { chain ->
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return@hook result
                    val icon = getOwner.invoke(view)
                    if (owner.isInstance(icon) && previewField.get(icon) === view)
                        Os7NativeGlassRim.submit(view, 0, "launcherFolder")
                    result
                }
            }
        }.fold({ hooks += "launcher-origin-folder-preview-rim" },
            { hooks += "launcher-origin-folder-preview-rim:${it.javaClass.simpleName}" })

        runCatching {
            val folder = loader.loadClass("com.bbk.launcher2.folder.FolderIcon")
            val writer = loader.loadClass("d9.c").getDeclaredMethod("D", View::class.java,
                float, android.graphics.RectF::class.java)
            check(View::class.java.isAssignableFrom(folder) && !Modifier.isStatic(writer.modifiers) &&
                writer.returnType == Void.TYPE)
            hook(module, writer) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                if (folder.isInstance(view)) {
                    val radius = chain.args[1] as Float
                    val frame = chain.args[2] as? android.graphics.RectF ?: return@hook result
                    Os7NativeGlassRim.noteMaterialRegion(view, frame, radius, radius, radius, radius)
                    if (!frame.isEmpty && radius.isFinite() && radius > 0f)
                        Os7NativeGlassRim.submit(view, 0, Os7HomeGlass.Surface.FOLDER.scene)
                }
                result
            }
        }.fold({ hooks += "launcher-folder-material-writer" },
            { hooks += "launcher-folder-material-writer:${it.javaClass.simpleName}" })

        runCatching {
            val writer = loader.loadClass("d9.c")
            val apply = writer.getDeclaredMethod("L", View::class.java, float, Int::class.javaPrimitiveType, bool, bool)
            check(!Modifier.isStatic(apply.modifiers) && apply.returnType == Void.TYPE)
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                val radius = chain.args[1] as Float
                if (currentScene(view) == Os7HomeGlass.Surface.LAUNCHER_POPUP.scene && radius.isFinite() && radius > 0f) {
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                    Os7NativeGlassRim.submit(view, 0, "launcher-long-press-menu")
                }
                result
            }
        }.fold({ hooks += "launcher-popup-rim" }, { hooks += "launcher-popup-rim:${it.javaClass.simpleName}" })

        runCatching {
            val writer = loader.loadClass("d9.c")
            val apply = writer.getDeclaredMethod("y", View::class.java, float, Int::class.javaPrimitiveType,
                android.graphics.RectF::class.java, bool)
            check(!Modifier.isStatic(apply.modifiers) && apply.returnType == Void.TYPE)
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                if (!Os7HomeGlass.isFolderDrag(view)) return@hook result
                val rect = chain.args[3] as? android.graphics.RectF ?: return@hook result
                val radius = chain.args[1] as Float
                Os7NativeGlassRim.noteMaterialRegion(view, rect, radius, radius, radius, radius)
                if (!rect.isEmpty && radius.isFinite() && radius > 0f)
                    Os7NativeGlassRim.submit(view, 0, "launcher-folder-drag")
                result
            }
        }.fold({ hooks += "launcher-folder-drag-rim" }, { hooks += "launcher-folder-drag-rim:${it.javaClass.simpleName}" })

        for (name in listOf("Y", "Z")) runCatching {
            val sdk = loader.loadClass("dn.l")
            val region = sdk.getDeclaredMethod(name, View::class.java, android.graphics.RectF::class.java, float)
            check(Modifier.isStatic(region.modifiers) && region.returnType == Void.TYPE)
            hook(module, region) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                val rect = chain.args[1] as? android.graphics.RectF ?: return@hook result
                val radius = chain.args[2] as Float
                val scene = currentScene(view)
                if (Os7HomeGlass.isFolderPlate(view) || scene == Os7HomeGlass.Surface.LAUNCHER_POPUP.scene ||
                    scene == Os7HomeGlass.Surface.DESKTOP_WIDGET.scene) {
                    Os7NativeGlassRim.noteMaterialRegion(view, rect, radius, radius, radius, radius)
                    if (Os7HomeGlass.isFolderPlate(view) && !rect.isEmpty && radius.isFinite() && radius > 0f)
                        Os7NativeGlassRim.submit(view, 0, Os7HomeGlass.Surface.FOLDER.scene)
                }
                result
            }
        }.fold({ hooks += "launcher-sdk-region-rim/$name" },
            { hooks += "launcher-sdk-region-rim/$name:${it.javaClass.simpleName}" })

        runCatching {
            val panel = loader.loadClass("com.originui.widget.dialog.VCustomRoundRectLayout")
            val apply = panel.getDeclaredMethod("setBlurEnable", bool)
            val effect = checkNotNull(panel.findField("L")).also { check(it.type.name == "rg.e") }
            val radiusField = checkNotNull(panel.findField("a")).also { check(it.type == Int::class.javaPrimitiveType) }
            check(View::class.java.isAssignableFrom(panel) && !Modifier.isStatic(apply.modifiers) &&
                apply.returnType == Void.TYPE)
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return@hook result
                if (!Os7HomeGlass.isUninstallPlate(view)) return@hook result
                val radius = radiusField.getInt(view).toFloat()
                if (chain.args[0] == true && effect.get(view) != null && radius > 0f) {
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius))
                    Os7NativeGlassRim.submit(view, 0, "launcher-uninstall-dialog")
                } else Os7NativeGlassRim.clear(view, 0)
                result
            }
        }.fold({ hooks += "launcher-uninstall-rim" }, { hooks += "launcher-uninstall-rim:${it.javaClass.simpleName}" })
    }

    private fun installFolderPopup(module: HookEntry, loader: ClassLoader) {
        val popup = loader.loadClass("com.bbk.launcher2.launcherBasic.popup.ArrowPopup")
        val environment = loader.loadClass("com.bbk.launcher2.environment.LauncherEnvironmentManagerMain")
        val configure = popup.getDeclaredMethod("w0", android.graphics.Rect::class.java)
        val icon = popup.getDeclaredMethod("getOriginalIcon").apply { isAccessible = true }
        val excludesWorkspaceMaterial = environment.getDeclaredMethod("T")
        check(View::class.java.isAssignableFrom(popup) && configure.returnType == Void.TYPE &&
            !Modifier.isStatic(configure.modifiers) && !Modifier.isStatic(icon.modifiers) &&
            icon.returnType.isInterface && !Modifier.isStatic(excludesWorkspaceMaterial.modifiers) &&
            excludesWorkspaceMaterial.returnType == Boolean::class.javaPrimitiveType)
        hook(module, excludesWorkspaceMaterial) { chain ->
            val excluded = chain.proceed()
            if (folderPopupScope.get() == true && excluded == true) {
                folderPopupOverrides.incrementAndGet()
                false
            } else excluded
        }
        hook(module, configure) { chain ->
            val view = chain.thisObject as? View ?: return@hook chain.proceed()
            if (!view.isAttachedToWindow) return@hook chain.proceed()
            val anchor = runCatching { icon.invoke(view) as? View }.getOrNull()
            val folder = anchor != null && Os7HomeGlass.isFolderIconAnchor(anchor)
            folderPopupChecks.incrementAndGet()
            folderPopupLast = when {
                anchor == null -> "no-view-anchor"
                folder -> "folder-anchor"
                else -> "outside-folder"
            }
            val previous = folderPopupScope.get()
            if (folder || previous != null) folderPopupScope.set(folder)
            try { chain.proceed() } finally {
                if (previous == null) folderPopupScope.remove() else folderPopupScope.set(previous)
            }
        }
        folderPopupState = "ready"
    }

    private fun installFolderBackdrop(module: HookEntry, loader: ClassLoader) {
        val viewType = loader.loadClass("com.bbk.launcher2.ui.blur.NewVivoDynamicBlurView")
        val scene = viewType.getDeclaredMethod("setBlurSceneType", Int::class.javaPrimitiveType)
        check(View::class.java.isAssignableFrom(viewType) && scene.returnType == Void.TYPE &&
            !Modifier.isStatic(scene.modifiers))
        hook(module, scene) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View ?: return@hook result
            // The folder animators submit scene 0. Other scene assignments clear ownership.
            val folder = chain.args.firstOrNull() == 0
            Os7HomeGlass.setFolderBackdrop(view, folder)
            if (folder) folderBackdropUpdates.incrementAndGet()
            result
        }
        folderBackdropState = "ready"
    }

    private fun installSearchCardHosts(module: HookEntry, loader: ClassLoader) {
        val method = loader.loadClass("ep.m").getDeclaredMethod("b", View::class.java, Boolean::class.javaPrimitiveType)
        check(Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
        hook(module, method) { chain ->
            val view = chain.args[0] as? View ?: return@hook chain.proceed()
            Os7HomeGlass.markSearchCard(view)
            val result = chain.proceed()
            runCatching { updateTintDrawable(view, Os7HomeGlass.Surface.SEARCH_CARD) }
                .onFailure { failure = "search-material-card-host:${it.javaClass.simpleName}" }
            result
        }
    }

    private fun installSearchTransition(module: HookEntry, loader: ClassLoader) {
        val controller = loader.loadClass("com.android.quickstep.globalsearch.GlobalSearchBlurControllerImpl")
        val progress = controller.getDeclaredMethod("onProgressed", Float::class.javaPrimitiveType)
        val hidden = controller.getDeclaredMethod("onHidden")
        val view = loader.loadClass("com.android.quickstep.views.TransitionBlurView")
        val radius = view.getDeclaredMethod("setBlurRadiusWithProgress", Float::class.javaPrimitiveType)
        check(View::class.java.isAssignableFrom(view) && listOf(progress, hidden, radius).all {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE
        })
        hook(module, radius) { chain ->
            val host = chain.thisObject as? View ?: return@hook chain.proceed()
            if (searchProgressHost.get() != true) {
                if (lastSearchProgress?.first?.get() === host) lastSearchProgress = null
                return@hook chain.proceed()
            }
            val native = chain.args[0] as Float
            if (!native.isFinite() || native !in 0f..1f) return@hook chain.proceed()
            val scene = Os7HomeGlass.Surface.SEARCH_BACKDROP
            val adjusted = scale(native, factors.home[scene]?.blur ?: 1f, capped = true)
            val result = if (native == adjusted) chain.proceed() else chain.proceed(arrayOf<Any>(adjusted))
            lastSearchProgress = WeakReference(host) to NativeRequest(radius, arrayOf(native))
            noteCard(host, scene.scene, 0, "search-shared-blur-progress", " blur=$native->$adjusted")
            result
        }
        hook(module, progress) { chain ->
            searchProgressHost.set(true)
            try { chain.proceed() } finally { searchProgressHost.remove() }
        }
        hook(module, hidden) { chain ->
            lastSearchProgress = null
            chain.proceed()
        }
    }

    private fun installTintDrawables(module: HookEntry) {
        val methods = listOf(
            View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java),
            View::class.java.getDeclaredMethod("setBackgroundColor", Int::class.javaPrimitiveType),
        )
        for (method in methods) hook(module, method) { chain ->
            if (settingPlateColor.get() == true) return@hook chain.proceed()
            val view = chain.thisObject as? View ?: return@hook chain.proceed()
            val surface = Os7HomeGlass.Surface.forScene(currentScene(view)) ?: return@hook chain.proceed()
            if (!Os7HomeGlass.ownsTintDrawable(view, surface)) return@hook chain.proceed()
            val colorWasSet = method.name == "setBackgroundColor"
            if (colorWasSet) settingPlateColor.set(true)
            val result = try { chain.proceed() } finally { if (colorWasSet) settingPlateColor.remove() }
            runCatching { updateTintDrawable(view, surface, colorWasSet) }
                .onFailure { failure = "plate-drawable-tint:${it.javaClass.simpleName}" }
            result
        }
        val attach = View::class.java.getDeclaredMethod("onAttachedToWindow")
        hook(module, attach) { chain ->
            val result = chain.proceed()
            val view = chain.thisObject as? View ?: return@hook result
            if (!Os7HomeGlass.isWidgetTemplatePlate(view)) return@hook result
            val surface = Os7HomeGlass.Surface.forScene(currentScene(view))
            if (surface == Os7HomeGlass.Surface.LOCK_WIDGET || surface == Os7HomeGlass.Surface.DESKTOP_WIDGET) {
                runCatching { updateTintDrawable(view, surface) }
                    .onFailure { failure = "widget-template-tint:${it.javaClass.simpleName}" }
            }
            result
        }
    }

    private fun updateTintDrawable(view: View, surface: Os7HomeGlass.Surface, colorWasSet: Boolean = false) {
        val background = view.background
        if (background == null || (!Os7HomeGlass.isWidgetTemplatePlate(view) &&
            background !is ColorDrawable && background !is GradientDrawable &&
            !(surface == Os7HomeGlass.Surface.LOCK_WIDGET && background is InsetDrawable &&
                background.drawable is GradientDrawable))) {
            synchronized(tintDrawables) { tintDrawables.remove(view) }
            return
        }
        synchronized(tintDrawables) {
            val previous = tintDrawables[view]
            val currentAlpha = background.alpha
            val original = if (!colorWasSet && previous != null && previous.drawable.get() === background &&
                previous.appliedAlpha == currentAlpha) previous.originalAlpha else currentAlpha
            val factor = factors.home[surface]?.tint ?: 1f
            val submitted = (original * factor).roundToInt().coerceIn(0, 255)
            if (submitted != currentAlpha) {
                val drawable = background.mutate()
                if (drawable is ColorDrawable) {
                    drawable.color = (drawable.color and 0x00ffffff) or (submitted shl 24)
                } else drawable.alpha = submitted
            }
            tintDrawables[view] = TintDrawable(WeakReference(background), original, submitted)
            noteCard(view, surface.scene, 0, "plate-drawable-tint", " alpha=$original->$submitted")
        }
        if (!view.isAttachedToWindow) {
            view.removeOnAttachStateChangeListener(refreshHomeOnAttach)
            view.addOnAttachStateChangeListener(refreshHomeOnAttach)
        }
    }

    @Synchronized
    private fun installBackgrounds(module: HookEntry, loader: ClassLoader) {
        val names = listOf(
            "com.vivo.systemui.statusbar.panel.background.VivoDynamicBlurBg",
            "com.vivo.systemuiplugin.systemui.statusbar.panel.background.VivoDynamicBlurBg",
        )
        for (name in names) {
            val owner = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
            if (!backgroundOwners.add(owner)) continue
            runCatching {
                val container = checkNotNull(owner.findField("mContainer"))
                check(!Modifier.isStatic(container.modifiers) && View::class.java.isAssignableFrom(container.type))
                val active = owner.findField("mAppliedMaterial")?.takeIf {
                    it.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers)
                }
                runCatching { installBackgroundUpdate(module, owner, container) }
                    .onFailure { backdropScaleFailure = "owner-update:${it.javaClass.simpleName}" }
                val intercept: (Method, (XposedInterface.Chain) -> Any?) -> Unit =
                    { method, callback -> hook(module, method, callback) }
                if (name.startsWith("com.vivo.systemuiplugin.")) controlBackdropTint.install(loader, owner, container, intercept)
                else controlBackdropTint.installShared(loader, owner, container, intercept)
                val method = owner.getDeclaredMethod("setBlurRadius", Float::class.javaPrimitiveType)
                check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
                hook(module, method) { chain ->
                    val raw = chain.args.firstOrNull() as? Float ?: return@hook chain.proceed()
                    val config = factors
                    val radius = Os7PanelBlurRadius.apply(raw, config.background)
                    val result = if (radius == raw) chain.proceed() else chain.proceed(arrayOf<Any>(radius))
                    val receiver = chain.thisObject
                    if (receiver != null && active != null) synchronized(backgrounds) {
                        if (Os7PanelBlurRadius.canReplay(raw)) {
                            backgrounds[receiver] = BackgroundRequest(method, container, active, raw)
                        } else backgrounds.remove(receiver)
                    }
                    val hit = backgroundHits.incrementAndGet()
                    if (hit == 1L || radius != raw) {
                        lastBackground = "input=$raw submitted=$radius zeroGuard=${config.background == 0f && raw > 0f}"
                    }
                    result
                }
                val source = if (name.startsWith("com.vivo.systemui.")) "systemui" else "plugin"
                installedBackgrounds += "$source:replay=${active != null}"
            }.onFailure { failure = "background:${it.javaClass.simpleName}" }
        }
    }


    private fun installBackdropScale(module: HookEntry) {
        val setter = runCatching {
            View::class.java.getDeclaredMethod("setMaterialScale", Float::class.javaPrimitiveType).also {
                check(!Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE)
            }
        }.getOrElse {
            backdropScaleHooks = "setter-unavailable:${it.javaClass.simpleName}"
            return
        }
        runCatching {
            hook(module, setter) { chain ->
                val host = backdropScaleHost.get()
                if (host == null || chain.thisObject !== host) return@hook chain.proceed()
                val raw = chain.args.firstOrNull() as? Float ?: return@hook chain.proceed()
                if (!raw.isFinite() || raw <= 0f) return@hook chain.proceed()
                noteComponent(host)
                val result = if (raw == 1f) chain.proceed() else chain.proceed(arrayOf<Any>(1f))
                backdropScaleInput = raw
                backdropScaleReturns.incrementAndGet()
                result
            }
        }.getOrElse {
            backdropScaleHooks = "setter-hook-failed:${it.javaClass.simpleName}"
            return
        }
        backdropScaleHooks = "setter-ready"
    }

    private fun installBackgroundUpdate(module: HookEntry, owner: Class<*>, container: Field) {
        val update = owner.getDeclaredMethod("updateBgViewAlpha", Float::class.javaPrimitiveType)
        check(!Modifier.isStatic(update.modifiers) && update.returnType == Void.TYPE)
        hook(module, update) { chain ->
            val previous = backdropScaleHost.get()
            val host = runCatching { container.get(chain.thisObject) as? View }.getOrElse {
                backdropScaleFailure = it.javaClass.simpleName
                null
            }
            backdropScaleHost.set(host)
            val result = try { chain.proceed() } finally {
                if (previous == null) backdropScaleHost.remove() else backdropScaleHost.set(previous)
            }
            if (host != null && Looper.myLooper() == Looper.getMainLooper() && deferredRefresh &&
                (chain.args.firstOrNull() as? Float ?: 0f) > 0f) {
                val now = SystemClock.uptimeMillis()
                if (now - lastDeferredAt >= 250L) {
                    lastDeferredAt = now
                    scheduleReplay()
                }
            }
            result
        }
    }

    private fun installPluginConnection(module: HookEntry, loader: ClassLoader) {
        pluginConnection = runCatching {
            val owner = loader.loadClass("com.vivo.systemui.plugin.VivoQSCenterInjector\$1")
            val plugin = loader.loadClass("com.android.systemui.plugins.Plugin")
            val qsPlugin = loader.loadClass("com.android.systemui.plugins.vivo.VivoQSCenterPlugin")
            val connected = owner.getDeclaredMethod("onPluginConnected", plugin, Context::class.java)
            check(!Modifier.isStatic(connected.modifiers) && connected.returnType == Void.TYPE)
            hook(module, connected) { chain ->
                val instance = chain.args.firstOrNull()
                if (qsPlugin.isInstance(instance)) instance?.javaClass?.classLoader?.let { actual ->
                    installBackgrounds(module, actual)
                    Os7ControlGlassStates.install(module, actual)
                    Os7DetailSliders.install(module, actual)
                    Os7VolumeGlass.install(module, actual)
                    pluginConnection = "connected"
                }
                chain.proceed()
            }
            "awaiting-connection"
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
    }

    private fun installConnectionRim(module: HookEntry, loader: ClassLoader) {
        connectionRimHook = runCatching {
            val manager = loader.loadClass("com.vivo.systemui.plugin.VivoIotPluginManager")
            val plugin = loader.loadClass("com.android.systemui.plugins.VivoIotPlugin")
            val widgetModule = loader.loadClass("com.android.systemui.plugins.VivoIotPlugin\$Module")
            val active = checkNotNull(manager.findField("mVivoIotPlugin"))
            val create = manager.getDeclaredMethod("createIotWidget", widgetModule)
            check(plugin.isAssignableFrom(active.type) && !Modifier.isStatic(create.modifiers) &&
                View::class.java.isAssignableFrom(create.returnType))
            hook(module, create) { chain ->
                runCatching { active.get(chain.thisObject)?.javaClass?.classLoader?.let { installConnectionWriter(module, it) } }
                chain.proceed()
            }
            "awaiting-widget"
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
    }

    @Synchronized
    private fun installConnectionWriter(module: HookEntry, loader: ClassLoader) {
        if (connectionWriters.containsKey(loader)) return
        connectionRimHook = runCatching {
            val writer = loader.loadClass("c1.n0")
            val card = loader.loadClass("c1.g")
            val apply = writer.getDeclaredMethod("u", android.view.ViewGroup::class.java, Int::class.javaPrimitiveType)
            val materialEnabled = writer.getDeclaredMethod("r")
            val glassSupported = checkNotNull(loader.loadClass("com.vivo.connectcenter.common.utils.w").findField("c"))
            val weakMode = checkNotNull(loader.loadClass("f1.a").findField("i"))
            check(Modifier.isStatic(apply.modifiers) && apply.returnType == Void.TYPE &&
                View::class.java.isAssignableFrom(card) && Modifier.isStatic(materialEnabled.modifiers) &&
                materialEnabled.returnType == Boolean::class.javaPrimitiveType &&
                glassSupported.type == Boolean::class.javaPrimitiveType && Modifier.isStatic(glassSupported.modifiers) &&
                weakMode.type == Boolean::class.javaPrimitiveType && Modifier.isStatic(weakMode.modifiers))
            materialEnabled.isAccessible = true
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                if (!card.isInstance(view)) return@hook result
                val radius = chain.args[1] as Int
                val glass = runCatching {
                    glassSupported.getBoolean(null) && !weakMode.getBoolean(null) && materialEnabled.invoke(null) == true
                }.getOrDefault(false)
                if (glass && radius > 0) {
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(radius.toFloat()))
                    Os7NativeGlassRim.submit(view, 0, "control-connection")
                } else Os7NativeGlassRim.clear(view, 0)
                result
            }
            "ready"
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
        connectionWriters[loader] = Unit
    }

    private fun installNotificationMaterialHost(module: HookEntry, loader: ClassLoader) {
        notificationMaterialHook = runCatching {
            val background = loader.loadClass("com.android.systemui.statusbar.notification.row.NotificationBackgroundView")
            check(View::class.java.isAssignableFrom(background))
            val radiusHook = runCatching {
                val radius = background.getDeclaredMethod("setRadius", Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType)
                check(!Modifier.isStatic(radius.modifiers) && radius.returnType == Void.TYPE)
                hook(module, radius) { chain ->
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return@hook result
                    Os7NativeGlassRim.noteNotificationRadius(view, chain.args[0] as Float, chain.args[1] as Float)
                    result
                }
            }.fold({ "ready" }, { it.javaClass.simpleName })
            val frameHook = runCatching {
                val draw = background.getDeclaredMethod("draw", android.graphics.Canvas::class.java, Drawable::class.java)
                check(!Modifier.isStatic(draw.modifiers) && draw.returnType == Void.TYPE)
                hook(module, draw) { chain ->
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return@hook result
                    val drawable = chain.args.getOrNull(1) as? Drawable ?: return@hook result
                    Os7NativeGlassRim.noteNotificationFrame(view, drawable.bounds)
                    result
                }
            }.fold({ "ready" }, { it.javaClass.simpleName })
            val controller = loader.loadClass("com.vivo.blur.VivoNotificationBlurController")
            val regionHook = runCatching {
                val float = Float::class.javaPrimitiveType
                val region = controller.getDeclaredMethod("setMaterialRegion", background,
                    android.graphics.RectF::class.java, float, float, float, float)
                check(Modifier.isStatic(region.modifiers) && region.returnType == Void.TYPE)
                hook(module, region) { chain ->
                    val result = chain.proceed()
                    val view = chain.args[0] as? View ?: return@hook result
                    val bounds = chain.args[1] as? android.graphics.RectF ?: return@hook result
                    Os7NativeGlassRim.noteMaterialRegion(view, bounds, chain.args[2] as Float,
                        chain.args[3] as Float, chain.args[4] as Float, chain.args[5] as Float)
                    result
                }
            }.fold({ "ready" }, { it.javaClass.simpleName })
            val update = controller.getDeclaredMethod("updateBlurVisible", background,
                Boolean::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            check(update.returnType == Int::class.javaPrimitiveType)
            val glassMode = runCatching {
                controller.getDeclaredMethod("isShowingGlassMaterialBlur").also { mode ->
                    check(mode.returnType == Boolean::class.javaPrimitiveType)
                    check(Modifier.isStatic(mode.modifiers) || !Modifier.isStatic(update.modifiers))
                    mode.isAccessible = true
                }
            }.getOrNull()
            hook(module, update) notification@{ chain ->
                val view = chain.args.firstOrNull() as? View ?: return@notification chain.proceed()
                val visible = chain.args.getOrNull(1) == true
                val previous = notificationMaterialHost.get()
                if (visible) notificationMaterialHost.set(view) else notificationMaterialHost.remove()
                val result = try { chain.proceed() } finally {
                    if (previous == null) notificationMaterialHost.remove() else notificationMaterialHost.set(previous)
                }
                synchronized(nativeNotificationCards) {
                    if (visible && (result as? Int ?: -1) >= 0) nativeNotificationCards[view] = Unit
                    else nativeNotificationCards.remove(view)
                }
                val glassActive = runCatching { glassMode?.invoke(chain.thisObject) as? Boolean }.getOrNull()
                if (!visible || glassActive == false) Os7NativeGlassRim.clear(view, null)
                else if ((result as? Int ?: -1) >= 0 && glassActive == true)
                    Os7NativeGlassRim.submit(view, 0, currentScene(view) ?: "notifications")
                if (visible) notificationMaterialRequests++
                result
            }
            "shared-notification-card-ready radius=$radiusHook frame=$frameHook region=$regionHook mode=${glassMode != null}"
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
    }

    private fun installNotificationRimExtras(module: HookEntry, loader: ClassLoader, hooks: MutableList<String>) {
        runCatching {
            val group = loader.loadClass("com.android.systemui.statusbar.notification.stack.NotificationChildrenContainer")
            val row = loader.loadClass("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow")
            val attached = group.getMethod("getAttachedChildren")
            val expanded = checkNotNull(group.findField("mChildrenExpanded"))
            val plate = checkNotNull(row.findField("mBackgroundNormal"))
            check(List::class.java.isAssignableFrom(attached.returnType) && expanded.type == Boolean::class.javaPrimitiveType &&
                View::class.java.isAssignableFrom(plate.type))
            Os7NativeGlassRim.notificationFronts = fronts@{ view ->
                val child = view.parent as? View ?: return@fronts emptyList()
                val parent = child.parent as? View ?: return@fronts emptyList()
                if (!row.isInstance(child) || !group.isInstance(parent) || expanded.getBoolean(parent))
                    return@fronts emptyList()
                val rows = attached.invoke(parent) as? List<*> ?: return@fronts emptyList()
                val index = rows.indexOf(child)
                if (index <= 0) return@fronts emptyList()
                rows.take(minOf(index, 8)).mapNotNull { item ->
                    if (row.isInstance(item)) plate.get(item) as? View else null
                }
            }
        }.fold({ hooks += "notification-stack-rim-mask" }, { hooks += "notification-stack-rim-mask:${it.javaClass.simpleName}" })

        runCatching {
            val wrapper = loader.loadClass("com.android.systemui.statusbar.notification.row.wrapper.NotificationHeaderViewWrapper")
            val button = checkNotNull(wrapper.findField("mExpandButton"))
            val active = checkNotNull(wrapper.findField("mIsExpanButtonShowGlassMaterialBlur"))
            val apply = wrapper.getDeclaredMethod("setExpanButtonBackground", Boolean::class.javaPrimitiveType)
            val writer = loader.loadClass("com.vivo.tipshelper.statistics.c")
            val radius = loader.loadClass("com.vivo.aospblur.model.CornerRadius")
            val setRadius = writer.getDeclaredMethod("setBlurRadius", View::class.java, radius)
            val names = listOf("mTopLeft", "mTopRight", "mBottomLeft", "mBottomRight")
            val fields = names.map { checkNotNull(radius.findField(it)) }
            check(button.type.name == "com.android.internal.widget.NotificationExpandButton" &&
                active.type == Boolean::class.javaPrimitiveType && apply.returnType == Void.TYPE &&
                Modifier.isStatic(setRadius.modifiers) && setRadius.returnType == Void.TYPE &&
                fields.all { it.type == Float::class.javaPrimitiveType })
            hook(module, setRadius) { chain ->
                val result = chain.proceed()
                val view = chain.args[0] as? View ?: return@hook result
                val value = chain.args[1] ?: return@hook result
                if (button.type.isInstance(view)) Os7NativeGlassRim.noteMaterialCorners(view, fields.map { it.getFloat(value) })
                result
            }
            hook(module, apply) { chain ->
                val result = chain.proceed()
                val owner = chain.thisObject ?: return@hook result
                val view = button.get(owner) as? View ?: return@hook result
                if (active.getBoolean(owner)) Os7NativeGlassRim.submit(view, 0, "notification-expand-button")
                else Os7NativeGlassRim.clear(view, null)
                result
            }
        }.fold({ hooks += "notification-expand-button-rim" }, { hooks += "notification-expand-button-rim:${it.javaClass.simpleName}" })

        for ((className, scene, drawName) in listOf(
            Triple("com.vivo.systemui.statusbar.ui.NotificationClearAllImageView", "notification-clear-all", "onDraw"),
            Triple("com.vivo.systemui.statusbar.notification.row.VivoNotificationMenuItemView", "notification-group-button", "dispatchDraw"),
        )) runCatching {
            val owner = loader.loadClass(className)
            val box = checkNotNull(owner.findField("mRect"))
            val rounded = checkNotNull(owner.findField("mCornerRadii"))
            val active = checkNotNull(owner.findField("mIsShowingGlassMaterialBlur"))
            val padding = checkNotNull(owner.findField("mIconPadding"))
            val size = if (drawName == "onDraw") checkNotNull(owner.findField("mIconSize")) else null
            val corners = listOf("mTopLeft", "mTopRight", "mBottomLeft", "mBottomRight").map {
                checkNotNull(rounded.type.findField(it)).also { field -> check(field.type == Float::class.javaPrimitiveType) }
            }
            val draw = owner.getDeclaredMethod(drawName, android.graphics.Canvas::class.java)
            check(View::class.java.isAssignableFrom(owner) && box.type == android.graphics.RectF::class.java &&
                active.type == Boolean::class.javaPrimitiveType && padding.type == Int::class.javaPrimitiveType &&
                (size == null || size.type == Int::class.javaPrimitiveType) && draw.returnType == Void.TYPE)
            val local = android.graphics.RectF()
            hook(module, draw) { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return@hook result
                if (Looper.myLooper() != Looper.getMainLooper() ||
                    (chain.args[0] as? android.graphics.Canvas)?.isHardwareAccelerated != true) return@hook result
                if (!active.getBoolean(view)) {
                    if (Os7NativeGlassRim.isBound(view)) Os7NativeGlassRim.clear(view, null)
                    return@hook result
                }
                local.set(box.get(view) as android.graphics.RectF)
                // The group button submits in parent coordinates. Clear-all submits locally.
                if (drawName == "dispatchDraw") local.offset(-view.left.toFloat(), -view.top.toFloat())
                val value = rounded.get(view)
                if (value == null || local.isEmpty || local.left < 0 || local.top < 0 ||
                    local.right > view.width || local.bottom > view.height) {
                    val pad = padding.getInt(view).toFloat()
                    val iconSize = size?.getInt(view)
                    local.set(pad, pad, (iconSize ?: view.width) - pad, (iconSize ?: view.height) - pad)
                    val r = minOf(local.width(), local.height()) * 0.5f
                    if (r > 0f) Os7NativeGlassRim.noteMaterialRegion(view, local, r, r, r, r)
                } else Os7NativeGlassRim.noteMaterialRegion(view, local, corners[0].getFloat(value), corners[1].getFloat(value),
                    corners[2].getFloat(value), corners[3].getFloat(value))
                if (!local.isEmpty) Os7NativeGlassRim.submit(view, 0, scene)
                result
            }
        }.fold({ hooks += "$scene-rim" }, { hooks += "$scene-rim:${it.javaClass.simpleName}" })
    }

    private fun sharedCardScene(view: View): String? = currentScene(view) ?: "notifications".takeIf {
        notificationMaterialHost.get() === view || synchronized(nativeNotificationCards) { view in nativeNotificationCards }
    }

    private fun installCards(
        module: HookEntry, loader: ClassLoader, sceneOf: (View) -> String?, hooks: MutableList<String>,
    ) {
        val impl = Class.forName("android.view.VivoViewImpl", false, View::class.java.classLoader)
        val viewField = impl.findField("mView")?.takeIf { View::class.java.isAssignableFrom(it.type) }
            ?: return
        val force = impl.getDeclaredMethod("setMaterialForce", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val material = Class.forName("android.view.blur.BlurMaterial", false, View::class.java.classLoader)
        val resolver = material.declaredMethods.singleOrNull {
            it.name == "resolveBlurGeometryByStyle" && it.parameterCount == 2 &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: return
        val geometry = resolver.parameterTypes[0]
        val fields = parameters.map { geometry.findField(it.name)?.takeIf { field ->
            field.type == Float::class.javaPrimitiveType && !Modifier.isStatic(field.modifiers)
        } }
        val positionFields = listOf("mBlurGeometry", "mForegroundBlurGeometry", "mBackgroundBlurGeometry",
            "mAfterBackgroundBlurGeometry", "mAfterForegroundBlurGeometry").map { impl.findField(it) }
        val windowGeometry = impl.findField("mSFBlurGeometryCache")
        val contentTypes = impl.findField("mMaterialContentType")
        val styleField = geometry.findField("mStyle")?.takeIf { it.type == Int::class.javaPrimitiveType }
        fun host(owner: Any?): View? = runCatching { viewField.get(owner) as? View }.getOrNull()
        fun sceneFor(view: View): String? =
            if (homeProcess) sceneOf(view) else Os7VolumeGlass.scene(view) ?: sharedCardScene(view)
        fun rimScene(scene: String?): String? {
            val surface = Os7HomeGlass.Surface.forScene(scene)
            // Full-screen backdrop blur has no glass plate perimeter.
            return scene?.takeIf { surface == null || surface.refractionKey != null }
        }
        fun submitRim(view: View, position: Int, scene: String) {
            if (scene == "control-connection") {
                BlurStyleController.os7ConnectionRimRadius(view)?.let {
                    Os7NativeGlassRim.noteMaterialCorners(view, listOf(it))
                }
            }
            Os7NativeGlassRim.submit(view, position, scene)
        }
        viewForOwner = { owner -> owner as? View ?: host(owner) }

        val homeRegion = ownerPackage == OriginOsCompatibility.SEARCH_HOST || ownerPackage == OriginOsCompatibility.HIBOARD_HOST ||
            ownerPackage == OriginOsCompatibility.ISLAND_GESTURE_HOST
        val lockRegion = ownerPackage == OriginOsCompatibility.STATUS_BAR_HOST || ownerPackage == OriginOsCompatibility.ISLAND_PACKAGE
        if (homeRegion || lockRegion) runCatching {
            val float = Float::class.javaPrimitiveType
            val method = impl.getDeclaredMethod("setMaterialRegion", android.graphics.RectF::class.java,
                float, float, float, float, Boolean::class.javaPrimitiveType)
            check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
            hook(module, method) { chain ->
                val result = chain.proceed()
                val view = host(chain.thisObject) ?: return@hook result
                val scene = if (lockRegion) Os7LockGlass.scene(view) else sceneFor(view)
                val usesHomeRegion = homeRegion && (scene == Os7HomeGlass.Surface.SEARCH_CARD.scene ||
                    scene == Os7HomeGlass.Surface.HIBOARD_WIDGET.scene ||
                    scene == Os7HomeGlass.Surface.FOLDER.scene || scene == Os7HomeGlass.Surface.DESKTOP_WIDGET.scene ||
                    scene == Os7HomeGlass.Surface.LAUNCHER_POPUP.scene)
                if (usesHomeRegion || (lockRegion && scene != null && Os7LockGlass.usesLocalRim(scene))) {
                    val rect = chain.args[0] as? android.graphics.RectF ?: return@hook result
                    Os7NativeGlassRim.noteMaterialRegion(view, rect, chain.args[1] as Float,
                        chain.args[2] as Float, chain.args[3] as Float, chain.args[4] as Float)
                }
                result
            }
            hooks += if (lockRegion) "lock-material-region" else "home-card-material-region"
        }.onFailure { hooks += "material-region:${it.javaClass.simpleName}" }

        for (count in listOf(1, 4, 8)) runCatching {
            val method = impl.getDeclaredMethod("setMaterialCornerRadius",
                *Array(count) { Float::class.javaPrimitiveType!! })
            check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
            hook(module, method) { chain ->
                val result = chain.proceed()
                val view = host(chain.thisObject) ?: return@hook result
                if (rimScene(sceneFor(view)) != null) Os7NativeGlassRim.noteMaterialCorners(view, chain.args)
                result
            }
            hooks += "native-rim-radius/$count"
        }.onFailure { /* Outline remains available on builds without this overload. */ }

        runCatching {
            val glass = impl.getDeclaredMethod("setGlassEffectCustomized", Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType)
            check(!Modifier.isStatic(glass.modifiers) && glass.returnType == Void.TYPE)
            hook(module, glass) { chain ->
                val view = host(chain.thisObject) ?: return@hook chain.proceed()
                val scene = sceneFor(view)
                val config = factors
                val volume = scene != null && Os7VolumeGlass.owns(scene)
                if (scene == null) return@hook chain.proceed()
                val home = Os7HomeGlass.Surface.forScene(scene)?.let(config.home::get)
                val strength = chain.args.firstOrNull() as? Float ?: return@hook chain.proceed()
                val span = chain.args.getOrNull(1) as? Float ?: return@hook chain.proceed()
                val submitted = scale(strength, home?.refraction ?: if (volume) config.volumeRefraction else config.refraction)
                val submittedSpan = if (home == null && !volume) scale(span, config.range) else span
                val result = if (submitted == strength && submittedSpan == span) chain.proceed()
                    else chain.proceed(arrayOf<Any>(submitted, submittedSpan))
                if (submitted.isFinite() && submitted > 0f) rimScene(scene)?.let {
                    submitRim(view, forceCall.get()?.takeIf { call -> call.host === view }?.position ?: 0, it)
                }
                if (volume) Os7VolumeGlass.noteRefraction(view, strength, submitted)
                else {
                    noteCard(view, scene, 0, "native-refraction", " intensity=$strength->$submitted range=$span->$submittedSpan")
                    if (!musicProcess) chain.thisObject?.let { owner -> rememberOptics(owner, glass, arrayOf(strength, span)) }
                }
                result
            }
            hooks += "custom-refraction"
        }.onFailure { failure = "custom-refraction:${it.javaClass.simpleName}" }

        fun installRadius(method: Method, viewOwner: Boolean) {
            check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
            hook(module, method) { chain ->
                if (settingRadius.get() == true) return@hook chain.proceed()
                val owner = chain.thisObject ?: return@hook chain.proceed()
                val view = (if (viewOwner) owner as? View else host(owner)) ?: return@hook chain.proceed()
                val scene = sceneFor(view) ?: return@hook chain.proceed()
                val config = factors
                if (Os7VolumeGlass.owns(scene)) return@hook chain.proceed()
                val home = Os7HomeGlass.Surface.forScene(scene)?.let(config.home::get)
                val original = chain.args[0] as Float
                val submitted = scale(original, home?.blur ?: config.blur)
                settingRadius.set(true)
                val result = try {
                    if (submitted == original) chain.proceed() else chain.proceed(arrayOf<Any>(submitted))
                } finally { settingRadius.remove() }
                if (!musicProcess) rememberOptics(owner, method, arrayOf(original))
                if (Os7LockGlass.usesKeypadRadius(scene)) {
                    keypadRadiusCalls.incrementAndGet()
                    val values = (original.toRawBits().toLong() shl 32) or
                        (submitted.toRawBits().toLong() and 0xffffffffL)
                    if (scene == Os7HomeGlass.Surface.LOCK_KEYPAD_BACKDROP.scene) keypadBackdropRadiusLast = values
                    else keypadRadiusLast = values
                    val now = SystemClock.uptimeMillis()
                    if (now - lastKeypadRadiusNoteAt >= 200L) {
                        lastKeypadRadiusNoteAt = now
                        noteCard(view, scene, 0, "native-blur-radius", " blur=$original->$submitted")
                    }
                } else noteCard(view, scene, 0, "native-blur-radius", " blur=$original->$submitted")
                result
            }
            hooks += if (viewOwner) "surface-view-radius" else "native-blur-radius"
        }
        runCatching {
            installRadius(impl.getDeclaredMethod("setMaterialBlurRadius", Float::class.javaPrimitiveType), false)
        }.onFailure { failure = "native-blur-radius:${it.javaClass.simpleName}" }
        if (ownerPackage == OriginOsCompatibility.SEARCH_HOST || ownerPackage == OriginOsCompatibility.HIBOARD_HOST) runCatching {
            val surface = loader.loadClass("com.vivo.blur.VivoBlurSurfaceView")
            check(View::class.java.isAssignableFrom(surface))
            installRadius(surface.getDeclaredMethod("setBlurRadius", Float::class.javaPrimitiveType), true)
        }.onFailure { failure = "surface-view-radius:${it.javaClass.simpleName}" }

        if (Os7HomeGlass.Surface.entries.any { ownerPackage in it.hosts && (it.tintKey != null || it.opacityKey != null) }) {
            val int = Int::class.javaPrimitiveType
            val float = Float::class.javaPrimitiveType
            val masks = listOf(
                Triple("setMaterialDarkenPercent", arrayOf(float), intArrayOf(0)),
                Triple("setMaterialAlpha", arrayOf(float), intArrayOf()),
                Triple("setMaterialMaskColor", arrayOf(int, int, float, int, int), intArrayOf(2)),
                Triple("setMaterialMaskAdd", arrayOf(int, float, int, int, float, int, int, float, int), intArrayOf(1, 4, 7)),
                Triple("setMaterialMaskFusion", arrayOf(float, int, float, int, int, float, int, float, int), intArrayOf(2, 5)),
                Triple("setMaterialMaskFusion", arrayOf(float, int, float, int, int, float, int, int, float, int, float, int),
                    intArrayOf(2, 5, 8)),
            )
            for ((name, signature, slots) in masks) runCatching {
                val method = impl.getDeclaredMethod(name, *signature)
                check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
                hook(module, method) { chain ->
                    if (inCustom.get() == true) return@hook chain.proceed()
                    val owner = chain.thisObject ?: return@hook chain.proceed()
                    val view = host(owner) ?: return@hook chain.proceed()
                    val surface = Os7HomeGlass.Surface.forScene(sceneFor(view)) ?: return@hook chain.proceed()
                    val home = factors.home[surface] ?: return@hook chain.proceed()
                    val opacitySlot = when (name) {
                        "setMaterialAlpha" -> 0
                        "setMaterialMaskFusion" -> signature.size - 2
                        else -> -1
                    }.takeIf { surface.opacityKey != null } ?: -1
                    val maskFactor = surface.maskFactor(home)?.takeIf { slots.isNotEmpty() }
                    if (maskFactor == null && opacitySlot < 0) return@hook chain.proceed()
                    val original = chain.args.toTypedArray()
                    val args = original.copyOf()
                    if (maskFactor != null) {
                        for (slot in slots) args[slot] = scale(original[slot] as Float, maskFactor)
                    }
                    if (opacitySlot >= 0) args[opacitySlot] = scale(original[opacitySlot] as Float, home.opacity, capped = true)
                    inCustom.set(true)
                    val result = try {
                        if (args.contentEquals(original)) chain.proceed() else chain.proceed(args)
                    } finally { inCustom.remove() }
                    rememberOptics(owner, method, original)
                    val tint = if (maskFactor != null) slots.joinToString(prefix = " tint=", separator = ",") {
                        "${original[it]}->${args[it]}"
                    } else ""
                    val opacity = if (opacitySlot >= 0) " opacity=${original[opacitySlot]}->${args[opacitySlot]}" else ""
                    noteCard(view, surface.scene, 0, "native-mask", " method=$name$tint$opacity")
                    result
                }
                hooks += "$name/${signature.size}"
            }.onFailure { failure = "$name:${it.javaClass.simpleName}" }
        }

        runCatching {
            val int = Int::class.javaPrimitiveType
            val float = Float::class.javaPrimitiveType
            val light = impl.getDeclaredMethod("setGlassEffectInnerStrokeLight", int, float, float,
                float, float, int, float)
            check(!Modifier.isStatic(light.modifiers) && light.returnType == Void.TYPE)
            hook(module, light) { chain ->
                val view = host(chain.thisObject) ?: return@hook chain.proceed()
                val config = factors
                val scene = sceneFor(view)
                // Native notification builders can submit stroke parameters after the preset is resolved.
                if (scene == null) return@hook chain.proceed()
                val strength = chain.args[1] as Float
                val width = chain.args[5] as Int
                if (Os7HomeGlass.Surface.forScene(scene) != null || Os7VolumeGlass.owns(scene) ||
                    (!musicProcess && ownerPackage != OriginOsCompatibility.STATUS_BAR_HOST)
                ) return@hook chain.proceed().also {
                    if (strength.isFinite() && strength > 0f && width != 0) rimScene(scene)?.let { route ->
                        submitRim(view, forceCall.get()?.takeIf { it.host === view }?.position ?: 0, route)
                    }
                }
                val submittedStrength = scale(strength, config.light, capped = true)
                val submittedWidth = if (width < 0) width else kotlin.math.round(scale(width.toFloat(), config.width)).toInt()
                val result = if (submittedStrength == strength && submittedWidth == width) chain.proceed()
                else {
                    val args = chain.args.toTypedArray()
                    args[1] = submittedStrength
                    args[5] = submittedWidth
                    chain.proceed(args)
                }
                if (submittedStrength.isFinite() && submittedStrength > 0f && submittedWidth != 0) rimScene(scene)?.let {
                    submitRim(view, forceCall.get()?.takeIf { call -> call.host === view }?.position ?: 0, it)
                }
                noteCard(view, scene, 0, "native-stroke",
                    " intensity=$strength->$submittedStrength width=$width->$submittedWidth")
                if (!musicProcess) chain.thisObject?.let { rememberOptics(it, light, chain.args.toTypedArray()) }
                result
            }
            hooks += "native-stroke"
        }.onFailure { failure = "native-stroke:${it.javaClass.simpleName}" }

        for (clear in impl.declaredMethods.filter { it.name == "clearMaterial" &&
            (it.parameterCount == 0 || it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType)
        }) hook(module, clear) { chain ->
            val result = chain.proceed()
            val owner = chain.thisObject
            host(owner)?.let { Os7NativeGlassRim.clear(it, chain.args.firstOrNull() as? Int) }
            if (owner != null) synchronized(cards) {
                val position = chain.args.firstOrNull() as? Int
                if (position == null) cards.remove(owner) else forget(owner, position)
                if (position == null || position == 0) optics.remove(owner)
            }
            result
        }

        hook(module, force) { chain ->
            val style = chain.args[0] as Int
            val position = chain.args[2] as Int
            val owner = chain.thisObject
            val previous = forceCall.get()
            val view = if (style >= -2 && style != -1) host(owner) else null
            val scene = view?.let(::sceneFor)
            val call = if (view != null && scene != null) MaterialCall(view, scene, style, position) else null
            val before = if (owner != null && call != null) synchronized(cards) { cards[owner]?.get(position) } else null
            if (call != null || previous != null) forceCall.set(call)
            val result = try { chain.proceed() } finally {
                if (previous == null) forceCall.remove() else forceCall.set(previous)
            }
            if (style == -1) host(owner)?.let { Os7NativeGlassRim.clear(it, position) }
            else if (call != null && result == true && style > 0) {
                val scene = rimScene(call.scene)
                if (scene != null && style in 401..434) submitRim(call.host, position, scene)
                else Os7NativeGlassRim.clear(call.host, position)
            }
            if (owner != null) synchronized(cards) {
                if (call != null && (Os7VolumeGlass.owns(call.scene) || Os7MusicGlass.owns(call.scene))) return@hook result
                if (call != null && result == true && position in 0..7) {
                    val request = NativeRequest(force, chain.args.toTypedArray())
                    val positions = cards.getOrPut(owner) { HashMap() }
                    val nested = positions[position]?.takeIf { it !== before && it.style == style }?.custom
                    positions[position] = CardRequest(style, request, nested)
                } else {
                    forget(owner, position)
                    if (position == 0) optics.remove(owner)
                }
            }
            result
        }
        // Some ROM branches enter the backdrop/window material directly.
        // The outer force path above already supplies its own scene and replay request.
        val int = Int::class.javaPrimitiveType
        val bool = Boolean::class.javaPrimitiveType
        for ((name, signature) in listOf(
            "setBackdropBlurEffect" to arrayOf(int, bool, bool, bool, bool, bool, bool, int),
            "setWindowBlurEffect" to arrayOf(int),
        )) runCatching {
            val method = impl.getDeclaredMethod(name, *signature)
            check(!Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE)
            hook(module, method) { chain ->
                if (forceCall.get() != null) return@hook chain.proceed()
                val owner = chain.thisObject ?: return@hook chain.proceed()
                val view = host(owner) ?: return@hook chain.proceed()
                val scene = sceneFor(view) ?: return@hook chain.proceed()
                val style = chain.args[0] as Int
                val position = if (name == "setBackdropBlurEffect") chain.args[7] as Int else 0
                if (style == -1) return@hook chain.proceed().also {
                    Os7NativeGlassRim.clear(view, position)
                    synchronized(cards) {
                        forget(owner, position)
                        if (position == 0) optics.remove(owner)
                    }
                }
                forceCall.set(MaterialCall(view, scene, style, position))
                val result = try { chain.proceed() } finally { forceCall.remove() }
                if (style > 0) {
                    val rim = rimScene(scene)
                    if (rim != null && style in 401..434) submitRim(view, position, rim)
                    else Os7NativeGlassRim.clear(view, position)
                }
                if (style > 0 && position in 0..4 && !musicProcess && !Os7VolumeGlass.owns(scene)) synchronized(cards) {
                    val positions = cards.getOrPut(owner) { HashMap() }
                    positions[position] = CardRequest(style, NativeRequest(method, chain.args.toTypedArray()), null)
                }
                result
            }
            hooks += name
        }.onFailure { failure = "$name:${it.javaClass.simpleName}" }

        hook(module, resolver) { chain ->
            val result = chain.proceed()
            val style = chain.args[1] as Int
            val target = chain.args[0] ?: return@hook result
            if (style <= 0 || inPresetRead.get() == true) return@hook result
            val call = forceCall.get()?.takeIf { it.style == style }
            var applied = ""
            val config = factors
            val surface = Os7HomeGlass.Surface.forScene(call?.scene)
            val home = surface?.let(config.home::get)
            val maskFactor = surface.maskFactor(home)
            val applyOpacity = surface?.opacityKey != null
            synchronized(geometryValues) {
                val previous = geometryValues.remove(target)
                if (call == null && previous == null) return@synchronized
                val next = arrayOfNulls<Value>(fields.size)
                for (index in fields.indices) {
                    val field = fields[index] ?: continue
                    val current = field.getFloat(target)
                    val saved = previous?.get(index)
                    val original = if (saved != null && current == saved.submitted) saved.original else current
                    val parameter = parameters[index]
                    val volume = call != null && Os7VolumeGlass.owns(call.scene)
                    val optical = style in 401..434
                    val factor = when {
                        parameter.tint -> maskFactor ?: 1f
                        parameter.opacity -> if (applyOpacity) home?.opacity ?: 1f else 1f
                        !optical && parameter.name != "mBlurRadius" -> 1f
                        home != null && parameter.name == "mBlurRadius" -> home.blur
                        home != null && parameter.name == "mRefractionIntensity" -> home.refraction
                        home != null -> 1f
                        volume && parameter.name == "mBlurRadius" -> config.volumeBlur
                        volume && parameter.name == "mRefractionIntensity" -> config.volumeRefraction
                        volume -> 1f
                        call != null -> parameter.factor(config)
                        else -> 1f
                    }
                    val submitted = if (volume && parameter.name == "mBlurRadius") safeVolumeBlur(original, factor)
                        else scale(original, factor, parameter.capped)
                    if (current != submitted) field.setFloat(target, submitted)
                    if (submitted != original) next[index] = Value(original, submitted)
                    if (call != null && (!parameter.tint || maskFactor != null) && (!parameter.opacity || applyOpacity)) {
                        applied += " ${parameter.name}=$original->$submitted"
                    }
                }
                if (next.any { it != null }) geometryValues[target] = next
            }
            if (call != null) {
                presetHits.incrementAndGet()
                noteCard(call.host, call.scene, style, "preset", applied)
            }
            result
        }
        hooks += "preset:${fields.count { it != null }}/${fields.size}"

        material.declaredMethods.singleOrNull {
            it.name == "getGlassEffectParamsByStyle" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }?.let { method ->
            hook(module, method) { chain ->
                val previous = inPresetRead.get()
                inPresetRead.set(true)
                try { chain.proceed() } finally { inPresetRead.set(previous) }
            }
        }

        for (method in impl.declaredMethods) {
            val count = method.parameterCount
            if (method.name != "setMaterialCustomized" || count !in listOf(10, 13, 14)) continue
            val alpha = if (count == 10) 8 else 11
            val masks = if (count == 10) intArrayOf(3, 6) else intArrayOf(3, 6, 9)
            if ((intArrayOf(0, 1, alpha) + masks).any {
                    method.parameterTypes[it] != Float::class.javaPrimitiveType
                } || count == 14 && method.parameterTypes[13] != Int::class.javaPrimitiveType) continue
            hook(module, method) { chain ->
                val config = factors
                if (inCustom.get() == true) return@hook chain.proceed()
                val owner = chain.thisObject ?: return@hook chain.proceed()
                val view = host(owner) ?: return@hook chain.proceed()
                val scene = sceneFor(view) ?: return@hook chain.proceed()
                if (count == 13 && scene != Os7HomeGlass.Surface.LAUNCHER_POPUP.scene)
                    return@hook chain.proceed()
                val volume = Os7VolumeGlass.owns(scene)
                val music = Os7MusicGlass.owns(scene)
                val surface = Os7HomeGlass.Surface.forScene(scene)
                val home = surface?.let(config.home::get)
                val position = if (count == 14) chain.args[13] as Int else 0
                val style = runCatching {
                    val content = (contentTypes?.get(owner) as? IntArray)?.getOrNull(position)
                    val field = if (content == 0) windowGeometry else positionFields.getOrNull(position)
                    field?.get(owner)?.let { styleField?.getInt(it) }
                }.getOrNull()?.takeIf { it >= 0 || ((volume || home != null) && it == -2) }
                    ?: forceCall.get()?.takeIf { it.host === view && it.position == position }?.style
                    ?: synchronized(cards) { cards[owner]?.get(position)?.style }
                    ?: -1
                inCustom.set(true)
                try {
                    val incoming = chain.args
                    val rawBlur = incoming[0] as Float
                    val submittedBlur = when {
                        volume -> safeVolumeBlur(rawBlur, config.volumeBlur)
                        home != null -> scale(rawBlur, home.blur)
                        else -> scale(rawBlur, config.blur)
                    }
                    var changed = writeCustomFloat(incoming, null, 0, rawBlur, submittedBlur)
                    val maskFactor = surface.maskFactor(home)
                    val tint = if (maskFactor != null) FloatArray(masks.size * 2) else null
                    if (maskFactor != null && tint != null) for (index in masks.indices) {
                        val slot = masks[index]
                        val raw = incoming[slot] as Float
                        val submitted = scale(raw, maskFactor)
                        changed = writeCustomFloat(incoming, changed, slot, raw, submitted)
                        tint[index * 2] = raw
                        tint[index * 2 + 1] = submitted
                    }
                    val opacity = if (surface?.opacityKey != null) {
                        val raw = incoming[alpha] as Float
                        val submitted = if (home != null) scale(raw, home.opacity, capped = true) else raw
                        changed = writeCustomFloat(incoming, changed, alpha, raw, submitted)
                        Value(raw, submitted)
                    } else null
                    val args = changed
                    if (args != null) customArgumentCopies.incrementAndGet()
                    val result = if (args == null) chain.proceed() else chain.proceed(args)
                    if (style in 401..434) rimScene(scene)?.let { submitRim(view, position, it) }
                    if (volume && style == 0 && position == 0 && rawBlur > 0f && rawBlur.isFinite()) {
                        Os7VolumeGlass.noteCustomBlur(view)
                    }
                    if (!volume && !music && position in 0..7) synchronized(cards) {
                        val positions = cards.getOrPut(owner) { HashMap() }
                        val previous = positions[position]
                        val custom = previous?.custom?.takeIf { it.matches(method, incoming) }?.also {
                            customReplayReuses.incrementAndGet()
                        } ?: NativeRequest(method, incoming.toTypedArray())
                        positions[position] = CardRequest(style, previous?.takeIf { it.style == style }?.force, custom)
                    }
                    customHits.incrementAndGet()
                    noteCard(view, scene, "custom",
                        CustomCardNote(scene, view.javaClass.simpleName, style, rawBlur, submittedBlur, tint, opacity))
                    result
                } finally { inCustom.remove() }
            }
            hooks += "custom$count"
        }
    }

    private fun writeCustomFloat(
        incoming: List<Any?>, adjusted: Array<Any?>?, index: Int, input: Float, output: Float,
    ): Array<Any?>? {
        // Match the equality of the boxed values passed to the framework.
        if (input.toBits() == output.toBits()) return adjusted
        val args = adjusted ?: incoming.toTypedArray()
        args[index] = output
        return args
    }

    private fun rememberOptics(owner: Any, method: Method, args: Array<Any?>) {
        synchronized(cards) {
            optics.getOrPut(owner) { LinkedHashMap() }[method] = NativeRequest(method, args)
        }
    }

    private fun forget(owner: Any, position: Int) {
        val positions = cards[owner] ?: return
        positions.remove(position)
        if (positions.isEmpty()) cards.remove(owner)
    }

    private fun scheduleReplay() {
        if (refreshQueued) return
        refreshQueued = true
        main.postDelayed(refresh, 32L)
    }

    private fun refreshVisible() {
        refreshQueued = false
        val doBackgrounds = pendingBackgrounds
        val doControlBackdropTint = pendingControlBackdropTint
        val dirtyHome = changedHomeSurfaces.toSet()
        changedHomeSurfaces.clear()
        val doSharedCards = pendingCards
        val doNotificationMusic = pendingNotificationMusic
        pendingNotificationMusic = false
        val doCards = doSharedCards || doNotificationMusic || dirtyHome.isNotEmpty()
        fun shouldReplay(scene: String, view: View): Boolean {
            if (scene == Os7MusicGlass.NOTIFICATION_SCENE) return doSharedCards || doNotificationMusic
            val surface = Os7HomeGlass.Surface.forScene(scene)
            if (surface == Os7HomeGlass.Surface.FOLDER_BACKDROP && !isVisible(view)) return false
            return if (surface == null) doSharedCards else surface in dirtyHome
        }
        val doVolume = pendingVolume
        pendingBackgrounds = false
        pendingControlBackdropTint = false
        pendingCards = false
        pendingVolume = false
        if (musicProcess) {
            if (doCards) Os7MusicGlass.refreshVisible()
            replayRuns.incrementAndGet()
            replayState = "music-only"
            return
        }
        if (doVolume && !homeProcess) Os7VolumeGlass.refreshVisible()
        var backgroundReturns = 0
        var cardReturns = 0
        val cardInvalidations = LinkedHashSet<View>()
        if (Os7HomeGlass.Surface.SEARCH_BACKDROP in dirtyHome) {
            lastSearchProgress?.let { (reference, request) ->
                val view = reference.get()
                if (view != null && view.isAttachedToWindow) runCatching {
                    searchProgressHost.set(true)
                    try { request.method.invoke(view, *request.args) } finally { searchProgressHost.remove() }
                    view.postInvalidateOnAnimation()
                    backgroundReturns++
                }.onFailure { replayFailures.incrementAndGet() }
            }
        }
        if (doBackgrounds) {
            val current = synchronized(backgrounds) { backgrounds.entries.map { it.key to it.value } }
            for ((owner, request) in current) runCatching {
                val view = request.container.get(owner) as? View ?: return@runCatching
                if (!request.active.getBoolean(owner) || !view.isAttachedToWindow) return@runCatching
                if (!isVisible(view)) {
                    pendingBackgrounds = true
                    return@runCatching
                }
                if (synchronized(backgrounds) { backgrounds[owner] !== request }) return@runCatching
                request.method.invoke(owner, request.radius)
                view.postInvalidateOnAnimation()
                backgroundReturns++
            }.onFailure { replayFailures.incrementAndGet() }
        }
        if (doControlBackdropTint) pendingControlBackdropTint = controlBackdropTint.refreshVisible()
        if (doCards) {
            val current = synchronized(cards) { cards.entries.map { it.key to it.value.toMap() } }
            for ((owner, positions) in current) runCatching {
                val view = viewForOwner(owner) ?: return@runCatching
                if (!isAttachedForReplay(view)) return@runCatching
                val scene = sharedCardScene(view) ?: return@runCatching
                if (!shouldReplay(scene, view)) return@runCatching
                if (Os7HomeGlass.Surface.forScene(scene) == null && scene != Os7MusicGlass.NOTIFICATION_SCENE &&
                    !isVisible(view)) {
                    pendingCards = true
                    return@runCatching
                }
                for ((position, request) in positions) {
                    if (synchronized(cards) { cards[owner]?.get(position) !== request }) continue
                    val force = request.force
                    // A custom blur update can keep the launcher SDK's native region and style in place.
                    val configurable = Os7HomeGlass.Surface.forScene(scene) != null
                    val replayForce = force != null && (!configurable || request.custom == null || request.style in 401..434)
                    if (replayForce) {
                        val result = force.method.invoke(owner, *force.args)
                        if (force.method.returnType == Boolean::class.javaPrimitiveType && result != true) continue
                    }
                    // Native force can submit a fresh customization while rebuilding.
                    // Replay the saved original only if that did not happen.
                    val custom = request.custom
                    var replayed = replayForce
                    if (custom != null && (!replayForce || synchronized(cards) { cards[owner]?.get(position)?.custom == null })) {
                        custom.method.invoke(owner, *custom.args)
                        replayed = true
                    }
                    if (replayed) {
                        if (!cardInvalidations.add(view)) replayInvalidationCoalesces.incrementAndGet()
                        cardReturns++
                    }
                }
            }.onFailure { replayFailures.incrementAndGet() }
        }
        if (doCards) {
            val plates = synchronized(tintDrawables) { tintDrawables.keys.toList() }
            for (view in plates) runCatching {
                if (!view.isAttachedToWindow) return@runCatching
                val surface = Os7HomeGlass.Surface.forScene(currentScene(view)) ?: return@runCatching
                if (surface in dirtyHome && Os7HomeGlass.ownsTintDrawable(view, surface)) updateTintDrawable(view, surface)
            }.onFailure { replayFailures.incrementAndGet() }
            val entries = synchronized(cards) { optics.entries.map { it.key to it.value.values.toList() } }
            for ((owner, requests) in entries) runCatching {
                val view = viewForOwner(owner) ?: return@runCatching
                val scene = sharedCardScene(view) ?: return@runCatching
                if (!isAttachedForReplay(view) || !shouldReplay(scene, view)) return@runCatching
                if (Os7HomeGlass.Surface.forScene(scene) == null && scene != Os7MusicGlass.NOTIFICATION_SCENE &&
                    !isVisible(view)) {
                    pendingCards = true
                    return@runCatching
                }
                for (request in requests) {
                    if (synchronized(cards) { optics[owner]?.get(request.method) !== request }) continue
                    request.method.invoke(owner, *request.args)
                    if (!cardInvalidations.add(view)) replayInvalidationCoalesces.incrementAndGet()
                    cardReturns++
                }
            }.onFailure { replayFailures.incrementAndGet() }
        }
        for (view in cardInvalidations) {
            runCatching { view.postInvalidateOnAnimation() }.onFailure { replayFailures.incrementAndGet() }
        }
        deferredRefresh = pendingBackgrounds || pendingCards || pendingControlBackdropTint
        replayState = "backgroundReturns=$backgroundReturns cardReturns=$cardReturns deferred=$deferredRefresh"
        replayRuns.incrementAndGet()
    }

    private fun isAttachedForReplay(view: View): Boolean {
        if (view.isAttachedToWindow) return true
        if (homeProcess) {
            view.removeOnAttachStateChangeListener(refreshHomeOnAttach)
            view.addOnAttachStateChangeListener(refreshHomeOnAttach)
        }
        return false
    }

    private fun isVisible(view: View): Boolean = view.isShown && view.windowVisibility == View.VISIBLE

    private fun componentVersion(view: View, pkg: String): String = runCatching {
        val info = view.context.packageManager.getPackageInfo(pkg, 0)
        "$pkg:${info.versionName}/${info.longVersionCode}"
    }.getOrDefault("unreadable")

    private fun noteComponent(view: View) {
        if (component == "not-read") {
            component = componentVersion(view, if (homeProcess) ownerPackage else view.context.packageName)
        }
    }

    private fun noteCard(view: View, scene: String, style: Int, route: String, values: String) {
        noteCard(view, scene, route,
            TextCardNote("route=$route scene=$scene host=${view.javaClass.simpleName.take(64)} style=$style$values"))
    }

    private fun noteCard(view: View, scene: String, route: String, note: CardNote) {
        noteComponent(view)
        if (recentsComponent == "not-read" &&
            scene == Os7HomeGlass.Surface.RECENTS_MENU.scene) {
            recentsComponent = componentVersion(view, "com.vivo.recents")
        }
        synchronized(homeLast) {
            homeLast.getOrPut(scene) { LinkedHashMap() }[route] = note
            lastCard = note
        }
    }

    private fun scale(value: Float, factor: Float, capped: Boolean = false): Float {
        if (factor == 1f || !value.isFinite() || value < 0f) return value
        val result = value * factor
        return if (capped) result.coerceAtMost(1f) else result
    }

    private fun safeVolumeBlur(value: Float, factor: Float): Float =
        if (value > 0f && value.isFinite()) scale(value, factor).coerceIn(minOf(value, 0.0001f), maxOf(value, 1f))
        else value

    private fun Class<*>.findField(name: String): Field? {
        var type: Class<*>? = this
        while (type != null) {
            val candidate = type
            val field = runCatching { candidate.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (field != null) return field
            type = candidate.superclass
        }
        return null
    }

    private fun hook(module: HookEntry, method: Method, block: (XposedInterface.Chain) -> Any?) {
        method.isAccessible = true
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
            })
    }

    private fun homeDiagnostic(): String = factors.home.entries.joinToString(",") { (surface, value) ->
        val hits = synchronized(homeLast) {
            homeLast[surface.scene]?.values?.joinToString(" | ") { it.format() } ?: "not-hit"
        }
        val settings = listOfNotNull(
            surface.blurKey?.let { "$it=${value.blur}" },
            surface.refractionKey?.let { "$it=${value.refraction}" },
            surface.tintKey?.let { "$it=${value.tint}" },
            surface.opacityKey?.let { "$it=${value.opacity}" },
        ).joinToString(",")
        "${surface.scene}:$settings, last={$hits}"
    }.ifEmpty { "not-host" }

    private fun formatRadiusSample(values: Long) =
        "${Float.fromBits((values shr 32).toInt())}->${Float.fromBits(values.toInt())}"

    fun diagnosticState() =
        "process=${android.app.Application.getProcessName()} package=$ownerPackage installed=$installed customizationAtLoad=$customizationAtLoad component=$component recentsComponent=$recentsComponent factors=$factors bgHits=${backgroundHits.get()} " +
            "bgScale={hooks=$backdropScaleHooks owners=${synchronized(this) { installedBackgrounds.joinToString(",") }} returns=${backdropScaleReturns.get()} input=$backdropScaleInput submitted=${if (backdropScaleInput.isNaN()) "not-hit" else "1.0"} failure=$backdropScaleFailure} " +
            "keypadRadius={calls=${keypadRadiusCalls.get()} keys=${formatRadiusSample(keypadRadiusLast)} backdrop=${formatRadiusSample(keypadBackdropRadiusLast)} noteIntervalMs=200} " +
            "controlBackdropTint={key=$KEY_CONTROL_BACKGROUND_TINT ${controlBackdropTint.diagnosticState()}} " +
            "presetHits=${presetHits.get()} customHits=${customHits.get()} customArgumentCopies=${customArgumentCopies.get()} customReplayReuses=${customReplayReuses.get()} replayInvalidationCoalesces=${replayInvalidationCoalesces.get()} bgLast={$lastBackground} " +
            "liveSettings={confirmations=$confirmations reads=$preferenceReads awaitingPrefs=$awaitingPreferences plugin=$pluginConnection $replayState} " +
            "detailSliders={${Os7DetailSliders.diagnosticState()}} " +
            "volumeGlass={blurKey=$KEY_VOLUME_BLUR refractionKey=$KEY_VOLUME_REFRACTION ${Os7VolumeGlass.diagnosticState()}} " +
            "controlMusic={${Os7MusicGlass.diagnosticState()}} " +
            "sharedNotificationCards={hook=$notificationMaterialHook requests=$notificationMaterialRequests} connectionRimHook=$connectionRimHook " +
            "folderPopup={hook=$folderPopupState checks=${folderPopupChecks.get()} overrides=${folderPopupOverrides.get()} last=$folderPopupLast} " +
            "folderBackdrop={hook=$folderBackdropState sceneAssignments=${folderBackdropUpdates.get()}} " +
            "homeSettings={${homeDiagnostic()}} surfaces={${synchronized(homeLast) {
                sequenceOf("notification-popup", "lock-notification", Os7MusicGlass.NOTIFICATION_SCENE)
                    .flatMap { homeLast[it]?.values?.asSequence() ?: emptySequence() }
                    .joinToString(" | ") { it.format() }.ifEmpty { "not-hit" }
            }}} hiboardTransition={${HiboardSceneBlurController.diagnosticState()}} cardLast={${lastCard.format()}} controlStates={${Os7ControlGlassStates.diagnosticState()}} replayRuns=${replayRuns.get()} replayFailures=${replayFailures.get()} failure=$failure renderVerified=false"
}

