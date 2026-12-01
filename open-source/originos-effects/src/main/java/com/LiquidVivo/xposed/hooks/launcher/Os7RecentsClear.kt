package com.LiquidVivo.xposed.hooks.launcher

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.WeakHashMap

internal object Os7RecentsClear {
    const val KEY_HIDDEN = "os7_recents_clear_hidden"
    private const val PACKAGE = "com.vivo.recents"
    private const val RECENTS_VIEW = "$PACKAGE.views.RecentsView"
    private const val ACTIONS = "$PACKAGE.actions."

    private val main = Handler(Looper.getMainLooper())
    private val buttons = WeakHashMap<View, Int>()
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var applying = false
    @Volatile private var hidden = false
    @Volatile private var hook = "not-installed"
    @Volatile private var component = "not-read"
    @Volatile private var matches = 0L
    @Volatile private var suppressed = 0L
    @Volatile private var restores = 0L
    @Volatile private var last = "no-recents-view"

    private fun field(owner: Class<*>, name: String): Field? = runCatching {
        owner.getDeclaredField(name).apply {
            check(!Modifier.isStatic(modifiers))
            isAccessible = true
        }
    }.getOrNull()

    private fun bind(recents: View, type: Class<*>) {
        val controllerField = field(type, "mBottomActionsController")
        val controller = controllerField?.takeIf { it.type.name == "${ACTIONS}RecentsBottomActionsController" }
            ?.get(recents) ?: run { last = "actions-controller-unavailable"; return }
        var found = 0
        for (name in arrayOf("mBottomActions", "mStackBottomActions",
            "mCombinedRecentsBottomActions", "mSeparateRecentsBottomActions")) {
            val owner = field(controller.javaClass, name)?.get(controller) ?: continue
            val targetFields = when (owner.javaClass.name) {
                "${ACTIONS}SingleRecentsBottomActions" -> listOf("mActionsContainer")
                "${ACTIONS}SingleLayoutModeBottomActions" -> listOf("mLayoutContainer")
                "${ACTIONS}SeparateRecentsBottomActions" -> listOf("mCleanContainer")
                "${ACTIONS}CombinedRecentsBottomActions" -> listOf("mPortCleanContainer", "mLandCleanContainer")
                else -> continue
            }
            for (target in targetFields) {
                val button = field(owner.javaClass, target)?.takeIf { it.type == View::class.java }
                    ?.get(owner) as? View ?: continue
                if (buttons.putIfAbsent(button, button.visibility) == null) {
                    matches++
                    if (hidden) applyVisibility(button, button.visibility)
                }
                found++
            }
        }
        if (component == "not-read") component = runCatching {
            recents.context.packageManager.getPackageInfo(PACKAGE, 0).versionName ?: "unknown"
        }.getOrDefault("unavailable")
        last = if (found > 0) "bound:$found hidden=$hidden" else "clear-container-unavailable"
    }

    private fun applyVisibility(button: View, requested: Int) {
        val visibility = if (hidden && requested == View.VISIBLE) View.INVISIBLE else requested
        if (button.visibility == visibility) return
        applying = true
        try {
            button.visibility = visibility
            if (hidden) suppressed++ else restores++
        } finally {
            applying = false
        }
    }

    @Synchronized
    fun install(module: HookEntry) {
        if (hook != "not-installed") return
        hook = "installing"
        installHooks(module).onFailure { hook = "unavailable:${it.javaClass.simpleName}" }
    }

    private fun installHooks(module: HookEntry) = runCatching {
        val prefs = module.hookedPrefs
        fun reload() {
            val next = runCatching { prefs.getBoolean(KEY_HIDDEN, false) }.getOrDefault(false)
            if (next == hidden) return
            if (next) buttons.entries.forEach { it.setValue(it.key.visibility) }
            hidden = next
            buttons.entries.map { it.key to it.value }.forEach { (button, requested) ->
                runCatching { applyVisibility(button, requested) }
                    .onFailure { last = "refresh:${it.javaClass.simpleName}" }
            }
        }
        reload()
        module.hook(View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType))
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val button = chain.thisObject as? View
                if (!hidden || applying || button == null || Looper.myLooper() != Looper.getMainLooper() ||
                    !buttons.containsKey(button)) return@intercept chain.proceed()
                val requested = chain.args[0] as Int
                buttons[button] = requested
                if (requested == View.VISIBLE) {
                    suppressed++
                    chain.proceed(arrayOf<Any?>(View.INVISIBLE))
                } else chain.proceed()
            }
        // Recents can be loaded by a separate plugin loader inside the launcher.
        // The verified RecentsView calls this superclass method after its action owners are built.
        module.hook(View::class.java.getDeclaredMethod("onAttachedToWindow"))
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return@intercept result
                if (Looper.myLooper() == Looper.getMainLooper() && view.javaClass.name.startsWith("$PACKAGE.")) {
                    val type = generateSequence(view.javaClass as Class<*>) { it.superclass }
                        .firstOrNull { it.name == RECENTS_VIEW }
                    if (type != null) runCatching { bind(view, type) }
                        .onFailure { last = "bind:${it.javaClass.simpleName}" }
                }
                result
            }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_HIDDEN) main.post { reload() }
        }.also(prefs::registerOnSharedPreferenceChangeListener)
        hook = "ready"
    }

    fun diagnosticState() = "process=${android.app.Application.getProcessName()} component=$component " +
        "hook=$hook key=$KEY_HIDDEN hidden=$hidden matches=$matches suppressed=$suppressed " +
        "restores=$restores last=$last renderVerified=false"
}
