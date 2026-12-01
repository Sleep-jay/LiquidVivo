package com.LiquidVivo.xposed.hooks.systemui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.View
import com.example.liquidglass.LockscreenWakeEpoch
import java.lang.ref.WeakReference

/** Public screen/display events plus the inspected TimeView.inAod boolean; no service mutation. */
internal object LockscreenGlassLifecycle {
    private val state = LockscreenWakeEpoch()
    private val main = Handler(Looper.getMainLooper())
    private val callbacks = linkedMapOf<String, (Boolean) -> Unit>()
    private val aodOwners = ArrayList<WeakReference<View>>()
    private var context: Context? = null
    private var screenOff = false
    private var last = "not-observed"
    private var events = 0L
    private var wakeStarted = 0L
    private var shortcutActive = false
    private var shortcutListener: ((Boolean) -> Unit)? = null
    fun listenShortcut(callback: (Boolean) -> Unit) { shortcutListener = callback }
    private var registration = "not-initialized"
    fun listen(key: String, callback: (Boolean) -> Unit) { callbacks[key] = callback }
    fun observe(view: View) {
        if (context == null) {
            context = view.context.applicationContext
            runCatching {
                val ctx = checkNotNull(context)
                ctx.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent) {
                        screenOff = intent.action == Intent.ACTION_SCREEN_OFF
                        refresh("broadcast:${intent.action}")
                    }
                }, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) }, Context.RECEIVER_NOT_EXPORTED)
                ctx.getSystemService(DisplayManager::class.java).registerDisplayListener(object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(id: Int) = refresh("display-added")
                    override fun onDisplayRemoved(id: Int) = refresh("display-removed")
                    override fun onDisplayChanged(id: Int) = refresh("display-changed")
                }, main)
                registration = "registered"
            }.onFailure { registration = "partial:${it.javaClass.simpleName}" }
        }
        var node: View? = view
        repeat(12) {
            val current = node ?: return@repeat
            if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.time.TimeView" && aodOwners.none { it.get() === current }) {
                if (aodOwners.size < 8) aodOwners.add(WeakReference(current))
            }
            node = current.parent as? View
        }
        refresh("draw")
    }
    private fun refresh(reason: String) {
        val ctx = context ?: return
        aodOwners.removeAll { it.get() == null }
        val aod = aodOwners.any { reference -> reference.get()?.let { owner ->
            if (!owner.isAttachedToWindow) false else runCatching {
                owner.javaClass.getDeclaredField("inAod").takeIf { it.type == Boolean::class.javaPrimitiveType }
                    ?.apply { isAccessible = true }?.getBoolean(owner) ?: true
            }.getOrDefault(true)
        } == true }
        val powerInteractive = runCatching { ctx.getSystemService(PowerManager::class.java).isInteractive }.getOrDefault(false)
        val interactive = !screenOff && powerInteractive
        val on = runCatching { ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON }.getOrDefault(false)
        // SCREEN_ON may arrive after the first visible wake frame; query current state directly.
        val shortcutNext = powerInteractive && on
        if (shortcutNext != shortcutActive) {
            shortcutActive = shortcutNext
            runCatching { shortcutListener?.invoke(shortcutActive) }
        }
        if (state.update(interactive, on, aod)) {
            wakeStarted = if (state.active) android.os.SystemClock.uptimeMillis() else 0L
            events++; last = "$reason:interactive=$interactive,displayOn=$on,aod=$aod"
            callbacks.values.toList().forEach { runCatching { it(state.active) } }
        }
    }
    fun allows(view: View): Boolean { observe(view); return state.active && view.display?.state == Display.STATE_ON }
    fun allowsShortcut(view: View): Boolean { observe(view); return shortcutActive && view.display?.state == Display.STATE_ON }
    val active: Boolean get() = state.active
    /** Fade only the widget background; content and progress remain at their native opacity. */
    fun widgetGlassAlpha(view: View): Int {
        if (!allows(view)) return 0
        val t = ((android.os.SystemClock.uptimeMillis() - wakeStarted) / 240f).coerceIn(0f, 1f)
        if (t < 1f) view.postInvalidateOnAnimation()
        return (255f * t * t * (3f - 2f * t)).toInt()
    }
    fun diagnosticState() = "wakeActive=${state.active} shortcutWakeActive=$shortcutActive shortcutWakePolicy=interactive-display-on wakeEpoch=${state.epoch} wakeTransitions=$events widgetAod=clear-plate widgetWakeFadeMs=240 wakeObserver=$registration wakeLast=$last"
}
