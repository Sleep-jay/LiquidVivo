package com.LiquidVivo.xposed.hooks.launcher

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Scale only GlobalSearch's launcher blur progress, never app/recents blur. */
internal object GlobalSearchSceneBlurController {
    private var searchInstall = "not-started"
    private var launcherInstall = "not-started"
    private var radiusHits = 0L
    private var clarityHits = 0L
    private var radiusCalls = 0L
    private var lastRadiusHierarchy = "none"
    private var lastRadiusSampleAt = -1000L
    private var lastNative: Float? = null
    private var lastApplied: Float? = null
    private var lastHost = "none"
    private var lastApplyError = "none"
    fun diagnosticState(): String = "searchInstall=$searchInstall launcherInstall=$launcherInstall prefsBound=${listener != null} percent=$percent radiusHosts=${radii.size} transitionHosts=${values.size} radiusCalls=$radiusCalls radiusHits=$radiusHits clarityHits=$clarityHits hierarchy=$lastRadiusHierarchy lastHost=$lastHost native=$lastNative applied=$lastApplied applyError=$lastApplyError nativeTransitionCalls=$nativeTransitionCalls nativeTransition=$lastNativeTransition nativePolicy=preserve-default-100-v1 clarityOnlyInstall=$clarityOnlyInstall clarityOnlyCalls=$clarityOnlyCalls clarityOnlyLast=$clarityOnlyLast nativeSamples=${nativeSamples.joinToString("|")} nativeBoundary=${nativeBoundaries.joinToString("|")}"
    private var percent = 100
    private var active = false
    private var applying = false
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private data class Value(val clarity: Float, val dim: Float)
    private val values = WeakHashMap<View, Value>()
    private var setter: Method? = null
    private var clarityOnlyInstall = "not-started"
    private var clarityOnlyCalls = 0L
    private var clarityOnlyLast: Float? = null
    private val nativeSamples = ArrayDeque<String>()
    private var lastSampleAt = -100L
    private var previousNativeValue: Float? = null
    private val nativeBoundaries = ArrayDeque<String>()
    private var lastBoundaryAt = -500L

    private fun sampleNative(site: String, value: Float?, dim: Float? = null) {
        val now = android.os.SystemClock.uptimeMillis()
        val previous = previousNativeValue
        previousNativeValue = value
        // Preserve transitions across the near-clear boundary even within one
        // animation tick. The former 100ms sampling could omit the entire event.
        if (value != null && previous != null && (value >= .95f) != (previous >= .95f) &&
            now - lastBoundaryAt >= 500L) {
            lastBoundaryAt = now
            val callers = Throwable().stackTrace.asSequence()
                .filter { it.className.startsWith("com.android.quickstep.") ||
                    it.className.startsWith("com.vivo.recents.") ||
                    it.className.startsWith("com.bbk.launcher2.") }
                .take(4).joinToString(">") { "${it.className}.${it.methodName}" }.take(300)
            if (nativeBoundaries.size == 3) nativeBoundaries.removeFirst()
            nativeBoundaries.addLast("$now:$previous>$value:$callers")
        }
        if (now - lastSampleAt < 100L) return
        lastSampleAt = now
        if (nativeSamples.size == 16) nativeSamples.removeFirst()
        nativeSamples.addLast("$now:$site:$value:$dim")
    }

    private var nativeTransitionCalls = 0L
    private var lastNativeTransition = "not-hit"
    private data class Radius(val method: Method, val value: Float)
    private val radii = WeakHashMap<View, Radius>()
    fun setPercent(value: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { setPercent(value) }; return
        }
        percent = value.coerceIn(0, 100)
        applying = true
        try { values.entries.toList().forEach { (view, original) ->
            runCatching { setter?.invoke(view, 1f - (1f - original.clarity) * percent / 100f, original.dim); view.invalidate() }.onFailure { lastApplyError = it.javaClass.simpleName }
        }
            radii.entries.toList().forEach { (view, original) ->
                runCatching {
                    val scaled = original.value * percent / 100f
                    original.method.invoke(view, scaled)
                    lastNative = original.value; lastApplied = scaled; lastApplyError = "none"
                    view.invalidate()
                }.onFailure { lastApplyError = it.javaClass.simpleName }
            }
        } finally { applying = false }
    }
    fun installSearch(module: HookEntry) {
        searchInstall = "installing"
        try {
            val prefs = module.hookedPrefs
            percent = prefs.getInt(GlobalSearchGlassController.KEY_SCENE, 100).coerceIn(0, 100)
            listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == GlobalSearchGlassController.KEY_SCENE) setPercent(prefs.getInt(key, 100))
            }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
            // Search owns its own WallpaperBgView/VivoBlurSurfaceView. Scaling the
            // launcher's transition alone does not change this persistent blur.
            val method = View::class.java.getDeclaredMethod("setMaterialBlurRadius", Float::class.javaPrimitiveType)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (applying) return chain.proceed()
                    radiusCalls++
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastRadiusSampleAt >= 1000L) {
                        lastRadiusSampleAt = now
                        lastRadiusHierarchy = generateSequence(view as View?) { it.parent as? View }
                            .take(6).joinToString(">") { it.javaClass.name }
                    }
                    if (!generateSequence(view as View?) { it.parent as? View }.take(12).any {
                        it.javaClass.name == "com.vivo.globalsearch.business_common.view.wallpaper.WallpaperBgView"
                    }) return chain.proceed()
                    val native = (chain.args[0] as Number).toFloat()
                    if (!native.isFinite() || native < 0f) return chain.proceed()
                    radiusHits++
                    lastHost = view.javaClass.name
                    lastNative = native
                    radii[view] = Radius(method, native)
                    val scaled = native * percent / 100f
                    lastApplied = scaled
                    com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("search-scene-radius",
                        "[search-scene-radius] native=$native percent=$percent applied=$scaled")
                    return chain.proceed(chain.args.toTypedArray().also { it[0] = scaled })
                }
            })
            searchInstall = "complete"
        } catch (error: Throwable) {
            searchInstall = "failed:${error.javaClass.simpleName}"
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("search-scene-install", searchInstall)
            throw error
        }
    }
    fun install(module: HookEntry, loader: ClassLoader) {
        launcherInstall = "installing"
        val prefs = module.hookedPrefs
        percent = prefs.getInt(GlobalSearchGlassController.KEY_SCENE, 100).coerceIn(0, 100)
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == GlobalSearchGlassController.KEY_SCENE) setPercent(prefs.getInt(key, 100))
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        runCatching {
            val progress = loader.loadClass("com.android.quickstep.globalsearch.GlobalSearchBlurControllerImpl")
                .getDeclaredMethod("onProgressed", Float::class.javaPrimitiveType)
            val clarity = loader.loadClass("com.android.quickstep.views.TransitionBlurView")
                .getDeclaredMethod("setClarity", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            setter = clarity
            module.hook(progress).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val previous = active; active = true
                    return try { chain.proceed() } finally { active = previous }
                }
            })
            module.hook(clarity).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (applying) return chain.proceed()
                    if (!active) {
                        values.remove(view)
                        nativeTransitionCalls++
                        val clarityValue = (chain.args.getOrNull(0) as? Number)?.toFloat()
                        val dimValue = (chain.args.getOrNull(1) as? Number)?.toFloat()
                        lastNativeTransition = "clarity=$clarityValue,dim=$dimValue"
                        if (Looper.myLooper() == Looper.getMainLooper()) sampleNative("clarity", clarityValue, dimValue)
                        return chain.proceed()
                    }
                    val native = (chain.args[0] as Number).toFloat()
                    if (percent == 100 || !native.isFinite()) return chain.proceed()
                    clarityHits++
                    values[view] = Value(native, (chain.args[1] as Number).toFloat())
                    return chain.proceed(chain.args.toTypedArray().also { it[0] = 1f - (1f - native) * percent / 100f })
                }
            })
        }.onSuccess { launcherInstall = "complete" }
            .onFailure { launcherInstall = "failed:${it.javaClass.simpleName}"; module.logE("LiquidVivoSearch", "search scene blur: $it") }
        // Quickstep also writes directly to the native blur view through this entry.
        runCatching {
            val method = loader.loadClass("com.android.quickstep.views.TransitionBlurView")
                .getDeclaredMethod("setClarityOnly", Float::class.javaPrimitiveType)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        clarityOnlyCalls++
                        clarityOnlyLast = (chain.args.getOrNull(0) as? Number)?.toFloat()
                        sampleNative("only", clarityOnlyLast)
                    }
                    return chain.proceed()
                }
            })
        }.onSuccess { clarityOnlyInstall = "complete" }
            .onFailure { clarityOnlyInstall = "unavailable:${it.javaClass.simpleName}" }

    }
}
