package com.LiquidVivo.xposed.hooks.systemui

import android.content.SharedPreferences
import android.graphics.*
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings as Settings
import com.example.liquidglass.LockWidgetForegroundTone
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Foreground-only layer: restore the Canvas after each draw, never tint glass/backgrounds. */
internal object LockWidgetForegroundController {
    private data class Target(val parent: WeakReference<android.view.ViewParent>, val at: Long, val host: WeakReference<View>)
    private val targets = WeakHashMap<View, Target>()
    private var prefs: SharedPreferences? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val live = HashMap<String, Int>()
    private var installed = false
    private var hits = 0L
    private var disabledSkips = 0L
    private var last = "not-initialized"
    private var lastColor: Int? = null
    private var bright = Color.BLACK
    private var dark = Color.WHITE
    private var lockCheckedAt = -1000L
    private var locked = false
    private fun refresh() {
        bright = (live[Settings.KEY_WIDGET_BRIGHT_COLOR] ?: prefs?.getInt(Settings.KEY_WIDGET_BRIGHT_COLOR, Color.BLACK) ?: Color.BLACK) or Color.BLACK
        dark = (live[Settings.KEY_WIDGET_DARK_COLOR] ?: prefs?.getInt(Settings.KEY_WIDGET_DARK_COLOR, Color.WHITE) ?: Color.WHITE) or Color.BLACK
        targets.keys.toList().forEach { it.invalidate() }
    }
    fun applyLivePreference(key: String, value: Int): Boolean {
        if (key !in Settings.widgetColorKeys) return false
        live[key] = value; refresh(); return true
    }
    private fun owner(view: View): View? {
        val now = SystemClock.uptimeMillis()
        targets[view]?.takeIf { it.parent.get() === view.parent && now - it.at < 2000L }?.let { return it.host.get() }
        var node = view.parent as? View
        var widget: View? = null
        var found: View? = null
        for (i in 0 until 16) {
            val current = node ?: break
            if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.KeyguardAppWidgetHostView") widget = current
            if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer") { found = widget; break }
            node = current.parent as? View
        }
        if (targets.size >= 256) targets.clear()
        targets[view] = Target(WeakReference(view.parent), now, WeakReference(found))
        return found
    }
    fun draw(view: View, canvas: Canvas, original: () -> Any?): Any? {
        if (Looper.myLooper() != Looper.getMainLooper()) return original()
        val p = prefs ?: return original()
        // owner() only admits KeyguardAppWidgetHostView. Read the live switch
        // before traversing unrelated shade labels/icons or filling its cache.
        if (!p.getBoolean(Settings.KEY_WIDGET, false)) {
            disabledSkips++
            return original()
        }
        val host = owner(view) ?: return original()
        val now = SystemClock.uptimeMillis()
        if (now - lockCheckedAt >= 120L) {
            lockCheckedAt = now
            locked = runCatching { view.context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked }.getOrDefault(false)
        }
        if (!locked || !view.isAttachedToWindow) { last = "native:unlocked-or-detached"; return original() }
        if (!LockscreenGlassLifecycle.allows(view)) { last = "native:aod-or-screen-off"; return original() }
        val tone = LockWidgetForegroundTone.tone(host) ?: run { last = LockWidgetForegroundTone.last; return original() }
        val color = if (tone == Color.BLACK) bright else dark
        val paint = Paint().apply { colorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN) }
        // onDraw contains foreground only; View.draw handles its background outside this scope.
        val save = try { canvas.saveLayer(0f, 0f, view.width.toFloat(), view.height.toFloat(), paint) }
            catch (error: Exception) { last = "native:layer-failed:${error.javaClass.simpleName}"; return original() }
        return try {
            original().also {
                hits++; lastColor = color; last = if (tone == Color.BLACK) "draw-returned:bright" else "draw-returned:dark"
                DiagnosticRecorder.record("lock-widget-foreground", "[lockWidgetForeground] ${diagnosticState()}")
            }
        } finally { canvas.restoreToCount(save) }
    }
    fun install(module: HookEntry) {
        if (installed) return
        prefs = module.hookedPrefs; refresh()
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in Settings.widgetColorKeys) android.os.Handler(Looper.getMainLooper()).post { live.remove(key); refresh() }
        }.also { module.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
        for (type in listOf(TextView::class.java, ImageView::class.java)) {
            module.hook(type.getDeclaredMethod("onDraw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    val canvas = chain.args[0] as Canvas
                    return draw(view, canvas) { chain.proceed() }
                }
            })
        }
        installed = true; last = "initialized:no-hit"
    }
    fun reportInstallFailure(error: Throwable) { last = "install-failed:${error.javaClass.simpleName}" }
    fun diagnosticState() = "installed=$installed process=${android.app.Application.getProcessName()} scope=lock-widget-foreground policy=disabled-before-owner-v4 disabledSkips=$disabledSkips brightKey=${Settings.KEY_WIDGET_BRIGHT_COLOR} brightColor=${Integer.toHexString(bright)} darkKey=${Settings.KEY_WIDGET_DARK_COLOR} darkColor=${Integer.toHexString(dark)} targets=${targets.size} hits=$hits lastColor=$lastColor last=$last sampling=${LockWidgetForegroundTone.last} renderVerified=false"
}
