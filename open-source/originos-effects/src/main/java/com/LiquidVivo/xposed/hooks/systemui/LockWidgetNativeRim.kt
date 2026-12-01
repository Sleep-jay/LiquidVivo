package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Own only the ROM's separate border effect on a verified widget foreground. */
internal object LockWidgetNativeRim {
    private data class Owner(val view: WeakReference<View>, val foreground: WeakReference<Drawable>)
    private data class Scan(val foreground: WeakReference<Drawable>, val at: Long)
    private val owners = WeakHashMap<Any, Owner>()
    private val scans = WeakHashMap<View, Scan>()
    private val drawHooks = HashSet<Method>()
    private val failedHooks = HashSet<Method>()
    private val foregroundGetters = HashMap<Class<*>, Method?>()
    private val checkedCallers = HashSet<Class<*>>()
    private val borderOnlyDrawables = WeakHashMap<Drawable, WeakReference<View>>()
    private val drawableHooks = HashSet<Method>()
    private val borderTypes = setOf(
        "com.vivo.systemlighteffect.meshgradient.BorderHighLightEffect",
        "com.vivo.systemlighteffect.meshgradient.v2.TrailInnerStrokeEffect",
    )
    private var module: HookEntry? = null
    private var active: ((View) -> Boolean)? = null
    private var bound = 0L
    private var skipped = 0L
    private var failures = 0L
    private var deoptimized = 0L
    private var last = "not-initialized"

    fun install(entry: HookEntry, enabled: (View) -> Boolean) {
        module = entry
        active = enabled
        last = "waiting-widget-foreground"
    }

    fun observe(view: View) {
        val entry = module ?: return
        val foreground = view.foreground ?: return
        val now = SystemClock.uptimeMillis()
        if (scans[view]?.let { it.foreground.get() === foreground && now - it.at < 250L } == true) return
        scans[view] = Scan(WeakReference(foreground), now)
        val type = foreground.javaClass
        val getter = foregroundGetters.getOrPut(type) {
            val name = when (type.name) {
                "com.vivo.fastrenderengine.canvaseffect.EffectDrawable" -> "getEffect"
                "com.vivo.fastrenderengine.canvaseffect.EffectListDrawable" -> "getEffects"
                else -> return@getOrPut null
            }
            runCatching { type.getMethod(name) }.getOrNull()
        } ?: return
        val value = runCatching { getter.invoke(foreground) }
            .onFailure { failures++; last = "read:${it.javaClass.simpleName}" }.getOrNull()
        val effects = if (value is Array<*>) value.take(16) else listOf(value)
        if (effects.isNotEmpty() && (value !is Array<*> || value.size == effects.size) &&
            effects.all { it != null && it.javaClass.name in borderTypes }) {
            bindBorderDrawable(entry, view, foreground)
        } else borderOnlyDrawables.remove(foreground)
        for (effect in effects) {
            if (effect == null || effect.javaClass.name !in borderTypes) continue
            val method = runCatching { effect.javaClass.getMethod("draw", Canvas::class.java) }.getOrNull()
                ?.takeIf { it.returnType == Void.TYPE } ?: continue
            if (method in failedHooks) continue
            if (method !in drawHooks) {
                val installed = runCatching {
                    entry.hook(method).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            if (Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                            val owner = owners[chain.thisObject] ?: return chain.proceed()
                            val host = owner.view.get() ?: return chain.proceed()
                            val drawable = owner.foreground.get() ?: return chain.proceed()
                            if (host.foreground !== drawable || active?.invoke(host) != true) return chain.proceed()
                            skipped++
                            last = "skipped:${chain.thisObject?.javaClass?.simpleName}"
                            return null
                        }
                    })
                }.onFailure { failures++; last = "hook:${it.javaClass.simpleName}" }.isSuccess
                if (!installed) { failedHooks.add(method); continue }
                drawHooks.add(method)
            }
            val previous = owners[effect]
            if (previous == null || previous.view.get() !== view || previous.foreground.get() !== foreground) {
                owners[effect] = Owner(WeakReference(view), WeakReference(foreground))
                bound++
                last = "bound:${effect.javaClass.simpleName}"
            }
            if (checkedCallers.add(type)) runCatching {
                val caller = type.getDeclaredMethod("draw", Canvas::class.java)
                if (caller.returnType == Void.TYPE && entry.deoptimize(caller)) deoptimized++
            }.onFailure { failures++; last = "caller:${it.javaClass.simpleName}" }
        }
    }

    private fun bindBorderDrawable(entry: HookEntry, view: View, drawable: Drawable) {
        val method = runCatching { drawable.javaClass.getDeclaredMethod("draw", Canvas::class.java) }
            .getOrNull()?.takeIf { it.returnType == Void.TYPE } ?: return
        if (method in failedHooks) return
        if (method !in drawableHooks) {
            val installed = runCatching {
                entry.hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        if (Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                        val foreground = chain.thisObject as? Drawable ?: return chain.proceed()
                        val host = borderOnlyDrawables[foreground]?.get() ?: return chain.proceed()
                        if (host.foreground !== foreground || active?.invoke(host) != true) return chain.proceed()
                        val getter = foregroundGetters[foreground.javaClass] ?: return chain.proceed()
                        val current = runCatching { getter.invoke(foreground) }.getOrNull()
                        val borderOnly = when (current) {
                            is Array<*> -> current.isNotEmpty() && current.size <= 16 &&
                                current.all { it != null && it.javaClass.name in borderTypes }
                            else -> current != null && current.javaClass.name in borderTypes
                        }
                        if (!borderOnly) return chain.proceed()
                        skipped++
                        last = "skipped:border-only-drawable"
                        return null
                    }
                })
            }.onFailure { failures++; last = "drawable-hook:${it.javaClass.simpleName}" }.isSuccess
            if (!installed) { failedHooks.add(method); return }
            drawableHooks.add(method)
        }
        borderOnlyDrawables[drawable] = WeakReference(view)
    }

    fun diagnosticState(): String =
        "widgetNativeRim={policy=observed-foreground-border-only-v2 hooks=${drawHooks.size} drawableHooks=${drawableHooks.size} bound=$bound skipped=$skipped callerDeopts=$deoptimized failures=$failures last=$last}"
}
