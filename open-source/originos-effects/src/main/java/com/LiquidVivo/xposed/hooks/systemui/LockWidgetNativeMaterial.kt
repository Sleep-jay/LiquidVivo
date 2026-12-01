package com.LiquidVivo.xposed.hooks.systemui

import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Only exact widget background hosts; replay observed ROM calls, never guessed material arguments. */
internal object LockWidgetNativeMaterial {
    private class Saved(val calls: LinkedHashMap<Method, Array<Any?>> = LinkedHashMap(), var held: Boolean = false)
    private val saved = WeakHashMap<View, Saved>()
    private val clear = runCatching { View::class.java.getDeclaredMethod("clearMaterial").also { check(it.returnType == Void.TYPE) } }.getOrNull()
    private var changing = false
    private var requests = 0L
    private var heldRequests = 0L
    private var failures = 0L
    private var atomicReclears = 0L
    private var last = "not-installed"
    fun install(module: HookEntry, matches: (View) -> Boolean) {
        var sites = 0
        View::class.java.declaredMethods.filter {
            it.name in setOf("setMaterial", "setMaterialForce", "setMaterialCustomized") &&
                it.returnType in setOf(Void.TYPE, Boolean::class.javaPrimitiveType)
        }.forEach { method ->
            runCatching {
                module.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.thisObject as? View ?: return chain.proceed()
                        if (changing || Looper.myLooper() != Looper.getMainLooper() || !matches(view)) return chain.proceed()
                        val state = saved.getOrPut(view) { Saved() }
                        if (state.calls.size < 16 || method in state.calls) state.calls[method] = chain.args.toTypedArray()
                        requests++
                        if (state.held && method.returnType == Void.TYPE) {
                            heldRequests++; last = "holding-observed-request"; return null
                        }
                        if (state.held) {
                            // Boolean ROM setters must run and return their actual status.
                            // Clear their newly applied layer in the same call, never fabricate success.
                            val result = chain.proceed()
                            state.held = false
                            if (suppress(view)) atomicReclears++
                            else last = "native:atomic-reclear-unavailable"
                            return result
                        }
                        return chain.proceed()
                    }
                })
                sites++
            }.onFailure { failures++; last = "hook-failed:${it.javaClass.simpleName}" }
        }
        last = "installed-sites=$sites"
    }
    fun suppress(view: View): Boolean {
        val state = saved[view] ?: run { last = "native-unobserved-no-mutation"; return false }
        if (state.held) return true
        val method = clear ?: run { last = "clear-unavailable"; return false }
        if (state.calls.isEmpty()) return false
        changing = true
        // Mark before invoking: partial failure must still attempt journal replay.
        state.held = true
        return try { method.invoke(view); last = "cleared-observed-material"; true }
        catch (error: Exception) { failures++; restore(view); false }
        finally { changing = false }
    }
    fun restore(view: View) {
        val state = saved[view] ?: return
        if (!state.held) return
        val previous = changing
        changing = true
        try {
            var complete = true
            state.calls.forEach { (method, args) ->
                runCatching { method.invoke(view, *args) }.onFailure { failures++; complete = false }
            }
            state.held = !complete
            last = if (complete) "restored" else "restore-incomplete"
        } finally { changing = previous }
    }
    fun release(view: View) { restore(view); if (saved[view]?.held != true) saved.remove(view) }
    fun diagnosticState() = "widgetNativeMaterial={journal=${saved.size} held=${saved.values.count { it.held }} requests=$requests blocked=$heldRequests atomicReclears=$atomicReclears setterReturns=void-or-boolean-preserved failures=$failures last=$last}"
}
