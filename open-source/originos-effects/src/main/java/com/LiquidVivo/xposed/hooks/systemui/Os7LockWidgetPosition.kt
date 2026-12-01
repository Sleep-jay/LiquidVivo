package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.OriginOsCompatibility
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Direct placement of the original OS7 widget container. The ROM owns backgrounds and animations. */
internal object Os7LockWidgetPosition {
    const val KEY_OFFSET = "os7_lock_widget_offset_dp"
    const val MAX_OFFSET_DP = 48
    private const val HOST = "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer"
    private val main = Handler(Looper.getMainLooper())
    private val retained = WeakHashMap<View, Int>()
    private val observed = WeakHashMap<View, Boolean>()
    private val installed = HashSet<Class<*>>()
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var stage = "waiting-keyguard-plugin"
    private var requested = 0
    private var currentPx = 0
    private var hits = 0L
    private var writes = 0L
    private var component = "unknown"

    fun diagnosticState() = "key=$KEY_OFFSET requestedDp=$requested appliedPx=$currentPx process=${android.app.Application.getProcessName()} " +
        "component=$component stage=$stage sites=${installed.size} hits=$hits writes=$writes material=native renderVerified=false"

    private val layout = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        retained[view] = 0 // Native layout just supplied a new unmodified position.
        apply(view)
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            retained[view] = 0
            view.addOnLayoutChangeListener(layout)
            apply(view)
        }

        override fun onViewDetachedFromWindow(view: View) {
            view.removeOnLayoutChangeListener(layout)
            retained.remove(view)?.takeIf { it != 0 }?.let { view.offsetTopAndBottom(-it) }
        }
    }

    private fun apply(view: View) {
        runCatching {
            val previous = retained[view] ?: return
            if (!view.isAttachedToWindow || !view.isLaidOut) return
            val next = (requested * view.resources.displayMetrics.density).roundToInt()
            if (next != previous) {
                view.offsetTopAndBottom(next - previous)
                retained[view] = next
                writes++
            }
            currentPx = next
            stage = "native-placement-applied"
        }.onFailure { stage = "apply-failed:${it.javaClass.simpleName}" }
    }

    private fun observe(view: View) {
        if (observed.put(view, true) != null) return
        hits++
        component = runCatching { view.context.packageManager.getPackageInfo("com.vivo.systemuiplugin", 0).versionName }
            .getOrNull() ?: "unavailable"
        view.addOnAttachStateChangeListener(attachment)
        if (view.isAttachedToWindow) attachment.onViewAttachedToWindow(view)
    }

    @Synchronized
    fun install(module: HookEntry, loader: ClassLoader) {
        if (!OriginOsCompatibility.isOs7) return
        val host = runCatching { loader.loadClass(HOST) }.getOrNull() ?: return
        if (host in installed) return
        runCatching {
            check(ViewGroup::class.java.isAssignableFrom(host))
            val constructor = host.getDeclaredConstructor(Context::class.java, AttributeSet::class.java)
            val prefs = module.hookedPrefs
            fun read() {
                requested = prefs.getInt(KEY_OFFSET, 0).coerceIn(-MAX_OFFSET_DP, MAX_OFFSET_DP)
                retained.keys.toList().forEach(::apply)
            }
            if (listener == null) {
                listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == null || key == KEY_OFFSET) main.post { runCatching(::read) }
                }.also(prefs::registerOnSharedPreferenceChangeListener)
                main.post { runCatching(::read) }
            }
            module.hook(constructor).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.thisObject as? View ?: return@runCatching
                    observe(view)
                }.onFailure { stage = "host-failed:${it.javaClass.simpleName}" }
                result
            }
            installed += host
            stage = "waiting-widget-container"
            runCatching {
                val align = loader.loadClass("com.vivo.systemuiplugin.keyguard.appwidget.entity.WidgetAlign")
                val update = host.getDeclaredMethod("updateWidgetLayoutParams", align, Int::class.javaPrimitiveType)
                check(update.returnType == Void.TYPE)
                module.hook(update).intercept { chain ->
                    val result = chain.proceed()
                    runCatching { (chain.thisObject as? View)?.let(::observe) }
                        .onFailure { stage = "host-failed:${it.javaClass.simpleName}" }
                    result
                }
            }.onFailure { stage = "waiting-constructor:${it.javaClass.simpleName}" }
        }.onFailure { stage = "native-api-failed:${it.javaClass.simpleName}" }
    }
}
