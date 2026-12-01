package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Paint
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Journal only exact clock view requests; restore them on disable/fallback, never touch parent/system materials. */
internal object LockClockNativeMaterial {
    private data class Saved(val calls: LinkedHashMap<Method, Array<Any?>> = LinkedHashMap(), var suppressed: Boolean = false)
    private val saved = WeakHashMap<View, Saved>()
    private var changing = false
    private var last = "unseen"
    private var held = 0L
    private var atomicReclears = 0L
    private var wrapperHeld = 0L
    private val wrapperLoaders = HashSet<ClassLoader>()
    private var wrapperState = "not-bound"
    private var activeView: (TextView) -> Boolean = { false }
    private val clear = runCatching { View::class.java.getDeclaredMethod("clearMaterial") }.getOrNull()
    private val clearVibrancy = runCatching { View::class.java.getDeclaredMethod("clearVibrancyEffect") }.getOrNull()
    private val paintVibrancy = runCatching { Paint::class.java.getDeclaredMethod("setVibrancyEffect", Boolean::class.javaPrimitiveType) }.getOrNull()
    private val underlays = View::class.java.declaredMethods.filter {
        it.name in setOf("setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay") &&
            it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
    }
    fun install(module: HookEntry, matches: (TextView) -> Boolean, active: (TextView) -> Boolean) {
        if (!com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings.CLOCK_AVAILABLE) return
        activeView = active
        View::class.java.declaredMethods.filter {
            it.name in setOf("setMaterial", "setMaterialForce", "setMaterialCustomized", "setVibrancyEffect", "setVibrancyBackground",
                "setVibrancyScaleFix", "setMaterialDrawOnHwUnderlay", "setMaterialDrawFullContentOnHwUnderlay", "setDefaultMaterialDrawOnHwUnderlay")
        }.forEach { method ->
            runCatching {
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.thisObject as? TextView
                        if (!changing && Looper.myLooper() == Looper.getMainLooper() && view != null && matches(view)) {
                            val state = saved.getOrPut(view) { Saved() }
                            if (state.calls.size < 24 || method in state.calls) state.calls[method] = chain.args.toTypedArray()
                            // Journal the latest native request, but don't reapply it between glass frames.
                            if (state.suppressed && active(view) && method.returnType == Void.TYPE) {
                                held++; last = "held:native-request-while-glass-active"
                                return null
                            }
                            if (state.suppressed && active(view)) {
                                // Vendor setters can return non-void status. Preserve the real result;
                                // clear the override in the same call rather than guessing a success value.
                                val result = chain.proceed()
                                state.suppressed = false
                                if (suppress(view)) {
                                    atomicReclears++
                                    last = "atomic:reclear-preserved-native-return"
                                } else last = "native:atomic-reclear-unavailable"
                                return result
                            }
                            state.suppressed = false
                        }
                        return chain.proceed()
                    }
                })
            }
        }
    }
    fun bindVoidDelegator(module: HookEntry, view: TextView) {
        val loader = view.javaClass.classLoader ?: return
        if (!wrapperLoaders.add(loader)) return
        runCatching {
            val cls = loader.loadClass("com.vivo.systemuiplugin.keyguard.blur.VivoMaterialBlurDelegator")
            for (name in listOf("setMaterial", "setMaterialForce")) {
                val method = cls.getDeclaredMethod(name, View::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                check(method.returnType == Void.TYPE && java.lang.reflect.Modifier.isStatic(method.modifiers))
                val nativeMethod = View::class.java.getDeclaredMethod(name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val target = chain.args[0] as? TextView ?: return chain.proceed()
                        val state = saved[target]
                        if (!changing && state?.suppressed == true && activeView(target)) {
                            state.calls[nativeMethod] = arrayOf(chain.args[1], chain.args[2])
                            wrapperHeld++; wrapperState = "holding:verified-void-wrapper"
                            return null // The wrapper is void; never invent a boolean native result.
                        }
                        return chain.proceed()
                    }
                })
            }
            val applier = loader.loadClass("com.vivo.systemuiplugin.keyguard.time.material.applier.BlurApplier")
            val callers = applier.declaredMethods.filter { it.name == "apply" && it.returnType == Void.TYPE &&
                it.parameterCount == 6 && it.parameterTypes.firstOrNull() == View::class.java &&
                it.parameterTypes.lastOrNull() == Boolean::class.javaPrimitiveType }
            wrapperState = if (callers.size == 1) "bound:callerDeoptimized=${module.deoptimize(callers.single())}" else "bound:caller-signature-unavailable"
        }.onFailure { wrapperState = "fallback:${it.javaClass.simpleName}" }
    }
    fun suppress(view: TextView): Boolean {
        val state = saved[view] ?: return false // Never clear an unjournaled material that cannot be restored.
        val clearMethod = clear ?: return false
        if (state.calls.keys.none { it.name in setOf("setMaterial", "setMaterialForce", "setMaterialCustomized") }) {
            last = "native:no-restorable-material-request"
            return false
        }
        if (state.suppressed) return true
        changing = true
        return try {
            state.suppressed = true
            clearMethod.invoke(view)
            if (state.calls.keys.any { it.name == "setVibrancyEffect" }) clearVibrancy?.invoke(view)
            underlays.filter { it in state.calls }.forEach { it.invoke(view, false) }
            state.suppressed = true
            true
        } catch (error: Exception) { restore(view); false }
        finally { changing = false }
    }
    fun normalPaint(view: TextView): Paint? {
        if (paintVibrancy == null) return null
        val snapshot = Paint(view.paint)
        paintVibrancy.invoke(view.paint, false)
        return snapshot
    }
    fun isSuppressed(view: View) = saved[view]?.suppressed == true
    fun restore(view: View) {
        val state = saved[view] ?: return
        if (!state.suppressed) return
        changing = true
        try {
            var complete = true
            state.calls.forEach { (method, args) ->
                runCatching { method.invoke(view, *args) }.onFailure { complete = false; last = "restore-failed:${it.javaClass.simpleName}" }
            }
            state.suppressed = !complete
            if (complete) last = "restored"
        } finally { changing = false }
    }
    fun diagnosticState() = "nativeJournal=${saved.size} suppressed=${saved.values.count { it.suppressed }} nativeRequestsHeld=$held nativeAtomicReclears=$atomicReclears nativeWrapperHeld=$wrapperHeld nativeWrapperState=$wrapperState clearAvailable=${clear != null} last=$last"
}
