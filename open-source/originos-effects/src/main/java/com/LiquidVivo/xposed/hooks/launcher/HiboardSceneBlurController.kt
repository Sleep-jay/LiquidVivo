package com.LiquidVivo.xposed.hooks.launcher

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Scale only Hiboard's full-screen blur surface, preserving native swipe progress. */
internal object HiboardSceneBlurController {
    private data class Radius(val method: Method, val native: Float)
    private val radii = WeakHashMap<View, Radius>()
    private data class Clarity(val method: Method, val native: Float, val dim: Float)
    private val clarities = WeakHashMap<View, Clarity>()
    private var inLauncherProgress = false
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var launcherState = "not-installed"
    @Volatile private var lastClarity = "not-hit"
    fun diagnosticState() = "installed=$installed prefsBound=${listener != null} percent=$percent launcher=$launcherState clarity={$lastClarity}"

    private fun scaledClarity(native: Float) = if (percent == 100) native else 1f - (1f - native) * percent / 100f
    private var percent = 100
    private var applying = false
    private var installed = false
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun setPercent(value: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { setPercent(value) }; return }
        percent = value.coerceIn(0, 100)
        applying = true
        try {
            radii.entries.toList().forEach { (view, radius) ->
                runCatching { radius.method.invoke(view, radius.native * percent / 100f); view.invalidate() }
            }
            clarities.entries.toList().forEach { (view, clarity) ->
                runCatching { clarity.method.invoke(view, 1f - (1f - clarity.native) * percent / 100f, clarity.dim); view.invalidate() }
            }
        } finally { applying = false }
    }

    /** Launcher 16 owns the blur of Home icons behind Hiboard. Scope this hook
     * to its actual Hiboard progress callback; app/recents/folder blur is shared
     * by TransitionBlurView and must never inherit this setting.
     */
    fun installLauncher(module: HookEntry, loader: ClassLoader, managedPercent: Int? = null) {
        if (installed) return
        installed = true
        if (managedPercent != null) {
            percent = managedPercent.coerceIn(0, 100)
        } else {
            val prefs = module.hookedPrefs
            percent = prefs.getInt(HiboardGlassController.KEY_SCENE_BLUR, 100).coerceIn(0, 100)
            listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == HiboardGlassController.KEY_SCENE_BLUR) setPercent(prefs.getInt(key, 100))
            }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        }
        runCatching {
            val progress = loader.loadClass("com.android.quickstep.hiboard.HiBoardBlurControllerImpl")
                .getDeclaredMethod("onHiBoardProgressed", Float::class.javaPrimitiveType)
            val clarity = loader.loadClass("com.android.quickstep.views.TransitionBlurView")
                .getDeclaredMethod("setClarity", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            check(progress.returnType == Void.TYPE && clarity.returnType == Void.TYPE)
            module.hook(progress).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val wasActive = inLauncherProgress
                    inLauncherProgress = true
                    return try { chain.proceed() } finally { inLauncherProgress = wasActive }
                }
            })
            module.hook(clarity).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (applying) return chain.proceed()
                    if (!inLauncherProgress) {
                        // TransitionBlurView is reused by app and recents transitions.
                        // A later slider change must not replay an old Hiboard value
                        // into a surface that has since changed ownership.
                        clarities.remove(view)
                        return chain.proceed()
                    }
                    val native = (chain.args[0] as Number).toFloat()
                    val dim = (chain.args[1] as Number).toFloat()
                    clarities[view] = Clarity(clarity, native, dim)
                    val submitted = scaledClarity(native)
                    val args = chain.args.toTypedArray().also { it[0] = submitted }
                    lastClarity = "native=$native submitted=$submitted"
                    com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("hiboard-scene-blur",
                        "[hiboard-scene-blur] percent=$percent nativeClarity=$native appliedClarity=${args[0]}")
                    return chain.proceed(args)
                }
            })
        }.onSuccess { launcherState = "ready" }.onFailure {
            launcherState = "unavailable:${it.javaClass.simpleName}"
            module.logE("LiquidVivoHiboard", "launcher scene blur: $it")
        }
    }

    fun install(module: HookEntry, loader: ClassLoader, prefs: SharedPreferences) {
        if (installed) return
        installed = true
        percent = prefs.getInt(HiboardGlassController.KEY_SCENE_BLUR, 100).coerceIn(0, 100)
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == HiboardGlassController.KEY_SCENE_BLUR)
                setPercent(prefs.getInt(key, 100))
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        // f70.d calls View.setMaterialBlurRadius; f70.e calls the old
        // VivoBlurSurfaceView.setBlurRadius. The resource ID is shared by both.
        val methods = View::class.java.declaredMethods.filter {
            it.name == "setMaterialBlurRadius" && it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType))
        }.toMutableSet()
        runCatching { loader.loadClass("com.vivo.blur.VivoBlurSurfaceView") }.getOrNull()?.let { type ->
            generateSequence(type as Class<*>?) { it.superclass }.take(8).forEach { cls ->
                methods.addAll(cls.declaredMethods.filter { it.name == "setBlurRadius" &&
                    it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType)) })
            }
        }
        methods.forEach { method ->
            runCatching { module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (applying || Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (view.id == View.NO_ID || runCatching { view.resources.getResourceEntryName(view.id) }
                            .getOrNull() != "hiboard_blur_view") return chain.proceed()
                    val native = (chain.args[0] as? Number)?.toFloat() ?: return chain.proceed()
                    if (!native.isFinite() || native < 0f) return chain.proceed()
                    radii[view] = Radius(method, native)
                    val args = chain.args.toTypedArray().also { it[0] = native * percent / 100f }
                    applying = true
                    return try { chain.proceed(args) } finally { applying = false }
                }
            }) }.onFailure { module.logE("LiquidVivoHiboard", "scene blur ${method.name}: $it") }
        }
    }
}
