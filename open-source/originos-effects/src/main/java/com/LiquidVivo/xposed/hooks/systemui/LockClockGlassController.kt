package com.LiquidVivo.xposed.hooks.systemui

import android.app.KeyguardManager
import android.content.SharedPreferences
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings as Settings
import com.example.liquidglass.ClockGlyphGlass
import com.example.liquidglass.LockClockGlyphMask
import com.example.liquidglass.LockscreenGlassSnapshots
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** Exact ID + ancestor pairs observed in SystemUI and Plugin 15.0.5.210 / 16.0.7.251-253. Unknown themes stay native. */
object LockClockGlassController {
    private var installed = false
    private var config = Settings.Config(true, true, Settings.DEFAULT_CLOCK_TRANSPARENCY, Settings.DEFAULT_WIDGET_TRANSPARENCY)
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val hosts = WeakHashMap<TextView, Boolean>()
    private var faulted = false
    private var hits = 0L
    private var applied = 0L
    private var last = "native-system-clock:registration-removed"
    private val main = Handler(Looper.getMainLooper())
    private val styleTimeIds = setOf("hour", "minute", "colon", "hour_first", "hour_second", "minute_first", "minute_second")
    private val timeIds = setOf("time_tv", "time_minute_tv", "full_shade_time", "full_shade_time_tv")
    private val aodFields = HashMap<Class<*>, java.lang.reflect.Field?>()
    private fun clockOwner(view: TextView): View? {
        val name = LockScreenResourceNames.entry(view)
        if (name != "tv_time" && name != "clock" && name !in timeIds && name !in styleTimeIds) return null
        var node: View? = view.parent as? View
        repeat(8) {
            val current = node ?: return null
            if ((name == "tv_time" && current.javaClass.name == "com.vivo.keyguard.views.widgets.vertical.VerticalCalendarWidget") ||
                (name == "clock" && current.javaClass.name == "com.vivo.keyguard.plugin.KeyguardSafeView") ||
                (name in timeIds && current.javaClass.name == "com.vivo.systemuiplugin.keyguard.time.TimeView") ||
                (name in styleTimeIds && current.javaClass.name == "com.vivo.systemuiplugin.keyguard.time.container.TimeContainer")) return current
            node = current.parent as? View
        }
        return null
    }
    private fun nativeAod(owner: View): Boolean {
        if (owner.javaClass.name != "com.vivo.systemuiplugin.keyguard.time.TimeView") {
            var parent = owner.parent as? View
            repeat(12) {
                val current = parent ?: return false
                if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.time.TimeView") return nativeAod(current)
                parent = current.parent as? View
            }
            return false
        }
        // Both inspected ROM versions declare this boolean; no pointer/offset inference.
        val field = aodFields.getOrPut(owner.javaClass) {
            runCatching { owner.javaClass.getDeclaredField("inAod").takeIf { it.type == Boolean::class.javaPrimitiveType }
                ?.apply { isAccessible = true } }.getOrNull()
        } ?: return true
        return runCatching { field.getBoolean(owner) }.getOrDefault(true)
    }
    fun applyLivePreference(key: String, value: Int) {
        last = "native-system-clock:live-control-removed"
    }
    @Suppress("unused")
    private fun applyArchivedPreference(key: String, value: Int) {
        if (!Settings.AVAILABLE || !Settings.CLOCK_AVAILABLE) return
        if (key == Settings.KEY_CLOCK || key == Settings.KEY_MASTER) faulted = false
        config = when (key) {
            Settings.KEY_MASTER -> config.copy(master = value != 0)
            Settings.KEY_CLOCK -> config.copy(clock = value != 0)
            Settings.KEY_CLOCK_TRANSPARENCY -> config.copy(clockTransparency = value.coerceIn(0, 90))
            else -> return
        }
        if (!config.master || !config.clock) hosts.keys.toList().forEach { LockClockNativeMaterial.restore(it); ClockGlyphGlass.release(it) }
        hosts.keys.toList().forEach { it.invalidate() }
    }
    fun install(module: HookEntry) {
        last = "native-system-clock:registration-removed"
    }
    @Suppress("unused")
    private fun installArchived(module: HookEntry) {
        if (installed) return
        config = Settings.read(module.hookedPrefs)
        if (!Settings.AVAILABLE || !Settings.CLOCK_AVAILABLE) { last = "paused-by-user:lock-clock-only:no-hooks-installed"; return }
        LockscreenGlassLifecycle.listen("clock") { active ->
            faulted = false
            hosts.keys.toList().forEach { view ->
                if (!active && !LockscreenGlassSnapshots.ready(view, config.clockTransparency)) LockClockNativeMaterial.restore(view)
                ClockGlyphGlass.resetRenderer(view)
                if (active) view.postInvalidateOnAnimation()
            }
        }
        LockClockNativeMaterial.install(module, { clockOwner(it) != null }, {
            config.master && config.clock && !faulted && it.isShown &&
                (LockscreenGlassSnapshots.ready(it, config.clockTransparency) || LockscreenGlassLifecycle.active && clockOwner(it)?.let { owner -> !nativeAod(owner) } == true)
        })
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in Settings.keys) main.post {
                if (key == Settings.KEY_CLOCK || key == Settings.KEY_MASTER) faulted = false
                config = Settings.read(module.hookedPrefs)
                if (!config.master || !config.clock) hosts.keys.toList().forEach { LockClockNativeMaterial.restore(it); ClockGlyphGlass.release(it) }
                hosts.keys.toList().forEach { it.invalidate() }
            }
        }.also { module.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
        module.hook(TextView::class.java.getDeclaredMethod("onDraw", Canvas::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? TextView ?: return chain.proceed()
                    if (Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                    val owner = clockOwner(view) ?: return chain.proceed()
                    LockscreenGlassLifecycle.observe(view)
                    hits++
                    DiagnosticRecorder.record("lock-clock-match", "[lockClockGlass] matched class=${view.javaClass.name} owner=${owner.javaClass.name} config=$config")
                    if (view !in hosts && hosts.size < 8) {
                        hosts[view] = true
                        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) = Unit
                            override fun onViewDetachedFromWindow(v: View) {
                                runCatching { LockClockNativeMaterial.restore(v); ClockGlyphGlass.release(v) }
                                hosts.remove(v)
                                v.removeOnAttachStateChangeListener(this)
                            }
                        })
                    }
                    if (!config.master || !config.clock || faulted) { runCatching { LockClockNativeMaterial.restore(view) }; last = "native:switch-off"; return chain.proceed() }
                    val locked = runCatching { view.context.getSystemService(KeyguardManager::class.java).isKeyguardLocked }.getOrDefault(false)
                    val canvas = chain.args[0] as Canvas
                    if (!locked) { LockClockNativeMaterial.restore(view); last = "native:unlocked"; return chain.proceed() }
                    if (!canvas.isHardwareAccelerated || !LockscreenGlassLifecycle.allows(view) || nativeAod(owner)) {
                        if (LockscreenGlassSnapshots.ready(view, config.clockTransparency) && LockClockNativeMaterial.suppress(view) &&
                            LockscreenGlassSnapshots.draw(view, canvas, config.clockTransparency)) {
                            last = "submitted:software-or-aod-snapshot"; return null
                        }
                        runCatching { LockClockNativeMaterial.restore(view) }; last = "native:snapshot-not-ready"; return chain.proceed()
                    }
                    LockClockNativeMaterial.bindVoidDelegator(module, view)
                    last = "native:renderer-not-ready"
                    val session = runCatching {
                        val glyph = LockClockGlyphMask.get(view) ?: return@runCatching null
                        ClockGlyphGlass.prepare(view, canvas, config.clockTransparency, glyph)
                    }
                        .getOrElse { faulted = true; last = "native:prepare-${it.javaClass.simpleName}"; null }
                        ?: run {
                            DiagnosticRecorder.record("lock-clock-renderer", "[lockClockGlass] " + diagnosticState())
                            if (LockscreenGlassSnapshots.ready(view, config.clockTransparency) && LockClockNativeMaterial.suppress(view) &&
                                LockscreenGlassSnapshots.draw(view, canvas, config.clockTransparency)) {
                                last = "submitted:pending-source-snapshot"; return null
                            }
                            if (LockClockNativeMaterial.isSuppressed(view) && !faulted) {
                                val paint = runCatching { LockClockNativeMaterial.normalPaint(view) }.getOrNull()
                                last = "transient:mask-or-source-pending-plain-glyph"
                                return try { chain.proceed() } finally { if (paint != null) view.paint.set(paint) }
                            }
                            runCatching { LockClockNativeMaterial.restore(view) }
                            return chain.proceed()
                        }
                    val suppressed = runCatching { LockClockNativeMaterial.suppress(view) }.getOrDefault(false)
                    if (!suppressed) {
                        session.finish()
                        last = "native:material-journal-not-ready"
                        return chain.proceed()
                    }
                    val paintSnapshot = runCatching { LockClockNativeMaterial.normalPaint(view) }.getOrNull()
                    // Preserve native exceptions and execute the original draw exactly once.
                    val result = try { chain.proceed(arrayOf<Any?>(session.canvas)) } finally {
                        if (paintSnapshot != null) view.paint.set(paintSnapshot)
                        session.finish()
                    }
                    runCatching { session.draw(canvas) }.onSuccess { glassSubmitted ->
                        if (glassSubmitted) {
                            applied++
                            last = "submitted:transparency=${config.clockTransparency}"
                        } else {
                            faulted = true
                            LockClockNativeMaterial.restore(view)
                            last = "native:renderer-fallback"
                            view.invalidate()
                        }
                    }.onFailure {
                        faulted = true
                        runCatching { LockClockNativeMaterial.restore(view) }
                        last = "native:draw-${it.javaClass.simpleName}"
                        runCatching { ClockGlyphGlass.release(view) }
                        view.invalidate()
                    }
                    return result
                }
            })
        installed = true
        last = "initialized:no-match-yet"
        DiagnosticRecorder.record("lock-clock-installed", "[lockClockGlass] " + diagnosticState())
    }
    fun reportInstallFailure(error: Throwable) { last = "initialization-failed:${error.javaClass.simpleName}" }
    fun diagnosticState() = "installed=false process=${android.app.Application.getProcessName()} version=${com.LiquidVivo.BuildConfig.VERSION_CODE} clockAvailable=false hookPolicy=removed-native-only sourceArchive=retained liveControl=false adapterMaterialWrites=0 clockDrawReplacement=false last=$last"
}
