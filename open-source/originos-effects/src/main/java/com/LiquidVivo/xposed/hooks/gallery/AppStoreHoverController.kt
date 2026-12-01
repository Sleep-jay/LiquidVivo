package com.LiquidVivo.xposed.hooks.gallery

import android.app.Activity
import android.view.View
import android.widget.TabHost
import android.widget.TabWidget
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/** Store registers an independent hover plate on TabHost, outside the native
 * navigation row. Suspend only that exact registration while our bar is mounted. */
object AppStoreHoverController {
    private class Registration(effect: Any, parent: TabHost, views: List<View>, val scene: Any,
                               val width: Int, val height: Int, val radius: Int) {
        val effect = WeakReference(effect)
        val parent = WeakReference(parent)
        val views = views.map { WeakReference(it) }
    }
    private var add: Method? = null
    private var clear: Method? = null
    private var registration: Registration? = null
    private var mountedParent = WeakReference<TabHost>(null)
    private var suspended = false
    private var phase = "uninitialized"
    private var captured = 0L
    private var blocked = 0L
    private var cleared = 0L
    private var restored = 0L
    private var failures = 0L
    fun diagnosticState() = "policy=exact-tabhost-hover-v1 phase=$phase suspended=$suspended captured=$captured blocked=$blocked cleared=$cleared restored=$restored failures=$failures"

    fun install(module: HookEntry, loader: ClassLoader) {
        if (add != null) return
        try {
            val type = Class.forName("com.vivo.widget.hover.HoverEffect", false, loader)
            val scene = Class.forName("com.vivo.widget.hover.base.Scene", false, loader)
            val method = type.getMethod("addHoverTargets", List::class.java, View::class.java, scene,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            require(method.returnType == Void.TYPE)
            clear = type.getMethod("clearTargetsByParent", View::class.java)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val parent = chain.args.getOrNull(1) as? TabHost
                    val views = (chain.args.firstOrNull() as? List<*>)?.filterIsInstance<View>()
                    if (parent?.id != android.R.id.tabhost || views == null || views.size !in 3..5 ||
                        views.any { it.javaClass.name != "com.bbk.appstore.ui.tab.TabView" ||
                            (it.parent as? TabWidget)?.id != android.R.id.tabs }) return chain.proceed()
                    val effect = chain.thisObject ?: return chain.proceed()
                    val config = chain.args.getOrNull(2) ?: return chain.proceed()
                    registration = Registration(effect, parent, views, config,
                        chain.args[3] as Int, chain.args[4] as Int, chain.args[5] as Int)
                    captured++
                    if (suspended && mountedParent.get() === parent) { blocked++; return null }
                    return chain.proceed()
                }
            })
            add = method
            phase = "installed-awaiting-tabs"
        } catch (failure: Throwable) { failed("install", failure) }
    }

    fun suspendNative(activity: Activity) {
        if (add == null) return
        val parent = activity.findViewById<TabHost>(android.R.id.tabhost) ?: return
        mountedParent = WeakReference(parent)
        suspended = true
        phase = "mounted-awaiting-native-registration"
        val saved = registration ?: return
        if (saved.parent.get() !== parent) return
        val effect = saved.effect.get() ?: return
        try {
            requireNotNull(clear).invoke(effect, parent)
            suspended = true
            cleared++
            phase = "native-tab-plate-cleared"
        } catch (failure: Throwable) { suspended = false; failed("clear", failure) }
    }

    fun restoreNative() {
        if (!suspended) return
        suspended = false
        mountedParent.clear()
        val saved = registration ?: return
        val parent = saved.parent.get() ?: return
        val effect = saved.effect.get() ?: return
        val views = saved.views.mapNotNull { it.get() }
        if (views.size != saved.views.size || !parent.isAttachedToWindow) return
        try {
            requireNotNull(add).invoke(effect, views, parent, saved.scene, saved.width, saved.height, saved.radius)
            restored++
            phase = "native-tabs-restored"
        } catch (failure: Throwable) { failed("restore", failure) }
    }

    private fun failed(stage: String, failure: Throwable) {
        failures++
        phase = "$stage:${failure.javaClass.simpleName}"
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("appstore", "native-hover $phase")
    }
}
