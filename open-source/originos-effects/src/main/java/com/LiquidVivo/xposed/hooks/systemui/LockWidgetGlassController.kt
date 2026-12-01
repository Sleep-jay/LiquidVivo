package com.LiquidVivo.xposed.hooks.systemui

import android.app.KeyguardManager
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings as Settings
import com.example.liquidglass.ClockGlyphGlass
import com.example.liquidglass.LockClockGlyphMask
import com.example.liquidglass.LockscreenGlassSnapshots
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Only the verified template_background inside a real lock-screen WidgetContainer, never AppWidgetHostView on Home. */
object LockWidgetGlassController {
    private var config = Settings.Config(true, false, 50, 65)
    private var installed = false
    private var changing = false
    private val queued = WeakHashMap<View, Boolean>()
    private var candidates = 0L
    private var drawChecks = 0L
    private var hits = 0L
    private var submissions = 0L
    private var last = "not-initialized"
    private val backgrounds = WeakHashMap<View, Drawable?>()
    private val hostReports = WeakHashMap<View, String>()
    private fun containerEvidence(view: View): String {
        val nodes = ArrayList<String>(6)
        var node: View? = view
        repeat(6) {
            val current = node ?: return@repeat
            nodes.add("${current.javaClass.name}#${LockScreenResourceNames.entry(current)}:${current.width}x${current.height}:bg=${current.background?.javaClass?.name}:alpha=${current.alpha}")
            node = current.parent as? View
        }
        val path = nodes.joinToString(">")
        return if (path.length <= 480) path else path.take(460) + "...[truncated]"
    }
    private fun hostReport(view: View, branch: String, original: Drawable) {
        if (hostReports.size >= 8 && view !in hostReports) return
        hostReports[view] = "host=${System.identityHashCode(view)} cls=${view.javaClass.name} size=${view.width}x${view.height} branch=$branch bg=${original.javaClass.name} self=${view.background is GlassBackground} fg=${view.foreground?.javaClass?.name} parent=${view.parent?.javaClass?.name} hw=${view.isHardwareAccelerated} ancestors=${containerEvidence(view)}"
    }
    private val main = Handler(Looper.getMainLooper())
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val ringClasses = HashSet<Class<*>>()
    private var ringSubmissions = 0L
    private var ringDrawHits = 0L
    private var ringCallerDeoptimized = false
    private val ringFaults = WeakHashMap<View, Boolean>()
    private val ringHosts = WeakHashMap<View, Boolean>()
    private var rimLockCheckedAt = -1000L
    private var rimLocked = false
    private fun drawWakeGlass(view: View, canvas: Canvas, draw: () -> Boolean): Boolean =
        ClockGlyphGlass.withWidgetBackdropColors(canvas) {
            val fade = LockscreenGlassLifecycle.widgetGlassAlpha(view)
            val layer = if (fade < 255)
                canvas.saveLayerAlpha(0f, 0f, view.width.toFloat(), view.height.toFloat(), fade)
            else canvas.save()
            try { draw() } finally { canvas.restoreToCount(layer) }
        }
    private fun drawRingForeground(chain: XposedInterface.Chain, ring: View, field: java.lang.reflect.Field): Any? {
        val paint = field.get(ring) as android.graphics.Paint
        val color = paint.color
        paint.color = android.graphics.Color.TRANSPARENT
        return try { LockWidgetForegroundController.draw(ring, chain.args[0] as Canvas) { chain.proceed() } } finally { paint.color = color }
    }
    private fun lockWidgetOwner(view: View): Boolean {
        var current: View? = view.parent as? View
        var host = false
        repeat(16) {
            val node = current ?: return false
            if (node.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.KeyguardAppWidgetHostView") host = true
            if (node.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer") return host
            current = node.parent as? View
        }
        return false
    }
    private fun installRing(module: HookEntry, view: View) {
        if (view.javaClass.name != "com.vivo.systemuiplugin.keyguard.appwidget.template.ring.ProgressRing" ||
            !lockWidgetOwner(view) || !ringClasses.add(view.javaClass)) return
        runCatching {
            // Hook the actual virtual draw entry; a successful hook of its final helper did not yield live hits.
            val method = view.javaClass.getDeclaredMethod("onDraw", Canvas::class.java)
            val radiusField = view.javaClass.getDeclaredField("circleRadius").apply { check(type == Float::class.javaPrimitiveType); isAccessible = true }
            val strokeField = view.javaClass.getDeclaredField("arcStrokeWidth").apply { check(type == Float::class.javaPrimitiveType); isAccessible = true }
            val paintField = view.javaClass.getDeclaredField("arcCenterBgPaint").apply { check(type == android.graphics.Paint::class.java); isAccessible = true }
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val ring = chain.thisObject as? View ?: return chain.proceed()
                    ringDrawHits++
                    if (Looper.myLooper() != Looper.getMainLooper() || !config.master || !config.widget || !lockWidgetOwner(ring)) return chain.proceed()
                    val locked = runCatching { ring.context.getSystemService(KeyguardManager::class.java).isKeyguardLocked }.getOrDefault(false)
                    if (!locked) return chain.proceed()
                    ringHosts[ring] = true
                    LockWidgetNativeRim.observe(ring)
                    val canvas = chain.args[0] as Canvas
                    if (!LockscreenGlassLifecycle.allows(ring)) {
                        last = "ring-aod:transparent-center-native-foreground"
                        return drawRingForeground(chain, ring, paintField)
                    }
                    if (!canvas.isHardwareAccelerated || !LockscreenGlassLifecycle.allows(ring) || ringFaults[ring] == true) {
                        drawWakeGlass(ring, canvas) { LockscreenGlassSnapshots.draw(ring, canvas, config.widgetTransparency) }
                        return drawRingForeground(chain, ring, paintField)
                    }
                    val shape = runCatching {
                        val paint = paintField.get(ring) as android.graphics.Paint
                        val radius = radiusField.getFloat(ring) + strokeField.getFloat(ring) / 2f
                        if (paint.color == 0 || !radius.isFinite() || radius <= 0f) {
                            last = "ring-native:empty-color-or-radius"; return@runCatching null
                        }
                        val x = ring.measuredWidth / 2f; val y = ring.measuredHeight / 2f
                        floatArrayOf(2f, x-radius, y-radius, x+radius, y+radius, 0f)
                    }.getOrNull() ?: return drawRingForeground(chain, ring, paintField)
                    val session = runCatching { ClockGlyphGlass.prepare(ring, canvas, config.widgetTransparency, shape = shape, liveWidget = true) }.getOrNull()
                        ?: return drawRingForeground(chain, ring, paintField)
                    try {
                        session.canvas.drawOval(shape[1], shape[2], shape[3], shape[4], android.graphics.Paint(3).apply { color = android.graphics.Color.WHITE })
                    } finally { session.finish() }
                    val submitted = runCatching { drawWakeGlass(ring, canvas) { session.draw(canvas, nativeFallback = false) } }.getOrElse {
                        last = "ring-submit-failed:${it.javaClass.simpleName}"; false
                    }
                    if (submitted) {
                        ringHosts[ring] = true
                        ringSubmissions++
                        DiagnosticRecorder.record("lock-widget-ring", "[lockWidgetGlass] ringSubmitted=$ringSubmissions ${ClockGlyphGlass.diagnosticState()}")
                        return drawRingForeground(chain, ring, paintField)
                    }
                    ringFaults[ring] = true
                    return drawRingForeground(chain, ring, paintField)
                }
            })
            ringCallerDeoptimized = false
            DiagnosticRecorder.record("lock-widget-ring-bind", "[lockWidgetGlass] ringBound=true entry=onDraw centerPaint=temporary-transparent drawHits=$ringDrawHits")
            view.invalidate()
        }.onFailure { last = "ring-install-failed:${it.javaClass.simpleName}" }
    }
    private fun matches(view: View): Boolean {
        if (view.id == View.NO_ID || view.id == 0) return false
        if (LockScreenResourceNames.entry(view) != "template_background") return false
        candidates++
        var host = false
        var parent = view.parent as? View
        repeat(16) {
            val current = parent ?: return false
            if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.KeyguardAppWidgetHostView") host = true
            if (current.javaClass.name == "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer") return host
            parent = current.parent as? View
        }
        return false
    }
    private fun update(view: View) {
        if (changing || !matches(view)) return
        hits++
        DiagnosticRecorder.record("lock-widget-match", "[lockWidgetGlass] matched class=${view.javaClass.name} id=template_background config=$config")
        val current = view.background
        if (current !is GlassBackground) backgrounds[view] = current
        val original = backgrounds[view]
        changing = true
        try {
            if (config.master && config.widget && original != null && view.isAttachedToWindow) {
                if (current !is GlassBackground) view.background = GlassBackground(view, original)
                view.invalidate()
                last = "background-wrapped"
            } else {
                LockWidgetNativeMaterial.restore(view)
                if (current is GlassBackground) view.background = original
                ClockGlyphGlass.release(view)
                last = "native:master=${config.master},widget=${config.widget},hasBackground=${original != null},attached=${view.isAttachedToWindow}"
                if (original != null) hostReport(view, last, original)
            }
        } finally { changing = false }
    }
    fun applyLivePreference(key: String, value: Int) {
        if (!Settings.AVAILABLE) return
        if (LockWidgetForegroundController.applyLivePreference(key, value)) return
        if (key == Settings.KEY_MASTER || key == Settings.KEY_WIDGET) ringFaults.clear()
        config = when (key) {
            Settings.KEY_MASTER -> config.copy(master = value != 0)
            Settings.KEY_WIDGET -> config.copy(widget = value != 0)
            Settings.KEY_WIDGET_TRANSPARENCY -> config.copy(widgetTransparency = value.coerceIn(0, 90))
            else -> return
        }
        if (key == Settings.KEY_WIDGET_TRANSPARENCY) invalidateOpacityCaches()
        backgrounds.keys.toList().forEach { view ->
            runCatching { update(view) }.onFailure { last = "update-failed:${it.javaClass.simpleName}" }
        }
        if (!config.master || !config.widget) ringHosts.keys.toList().forEach { ClockGlyphGlass.release(it) }
        ringHosts.keys.toList().forEach { it.invalidate() }
    }
    private fun invalidateOpacityCaches() {
        (backgrounds.keys.toList() + ringHosts.keys.toList()).distinct().forEach { view ->
            // Cancel in-flight old-opacity captures as well as the completed raster.
            LockscreenGlassSnapshots.release(view)
            (view.background as? GlassBackground)?.resetForWake()
            ringFaults.remove(view)
            view.postInvalidateOnAnimation()
        }
        last = "opacity-updated:transparency=${config.widgetTransparency},snapshots-invalidated"
    }
    private class GlassBackground(view: View, val original: Drawable) : Drawable(), Drawable.Callback {
        private val host = WeakReference(view)
        private var faulted = false
        init { original.callback = this }
        override fun draw(canvas: Canvas) {
            val view = host.get()
            val locked = view?.let { runCatching { it.context.getSystemService(KeyguardManager::class.java).isKeyguardLocked }.getOrDefault(false) } == true
            if (view == null || !locked || !config.master || !config.widget) {
                view?.let { LockWidgetNativeMaterial.restore(it); hostReport(it, "inactive", original) }
                original.draw(canvas); return
            }
            LockWidgetNativeRim.observe(view)
            if (!canvas.isHardwareAccelerated || !LockscreenGlassLifecycle.allows(view) || faulted) {
                if (!LockscreenGlassLifecycle.allows(view)) {
                    // AOD uses a clear plate like the weather widget, never a daytime raster or white ROM fill.
                    LockWidgetNativeMaterial.suppress(view)
                    hostReport(view, "aod:transparent-background-native-content", original)
                    last = "aod:transparent-background-native-content"
                    return
                }
                hostReport(view, "fallback:hw=${canvas.isHardwareAccelerated},active=${LockscreenGlassLifecycle.allows(view)},fault=$faulted", original)
                if (LockscreenGlassSnapshots.ready(view, config.widgetTransparency)) {
                    LockWidgetNativeMaterial.suppress(view)
                    if (drawWakeGlass(view, canvas) { LockscreenGlassSnapshots.draw(view, canvas, config.widgetTransparency) }) return
                }
                LockWidgetNativeMaterial.suppress(view)
                return
            }
            // Drawable's default Outline is its rectangular bounds, not G2 geometry.
            // A known native shape must never fall through to that rectangle.
            val g2 = original.javaClass.name == "com.originui.core.utils.VRoundedCornerDrawable"
            val nativePath = if (g2) LockWidgetNativeOutline.read(original) else null
            val shape = if (g2) null else runCatching { ClockGlyphGlass.backgroundShape(original) }.getOrNull()
            val field = nativePath?.let { LockClockGlyphMask.path(view, it.path, it.key) }
            if (shape == null && field == null) {
                last = "clear:unverified-background-outline"
                LockWidgetNativeMaterial.suppress(view)
                hostReport(view, last, original)
                return
            }
            val session = runCatching { ClockGlyphGlass.prepare(view, canvas, config.widgetTransparency, glyph = field, shape = shape, liveWidget = true) }
                .getOrElse { faulted = true; last = "native:prepare-${it.javaClass.simpleName}"; null }
            if (session == null) {
                hostReport(view, "fallback:prepare-null", original)
                DiagnosticRecorder.record("lock-widget-renderer", "[lockWidgetGlass] native-background ${ClockGlyphGlass.diagnosticState()}")
                if (LockscreenGlassSnapshots.ready(view, config.widgetTransparency)) {
                    LockWidgetNativeMaterial.suppress(view)
                    if (drawWakeGlass(view, canvas) { LockscreenGlassSnapshots.draw(view, canvas, config.widgetTransparency) }) return
                }
                // Verified shape, but the new GPU input is pending: retain the clear plate instead of flashing ROM white.
                LockWidgetNativeMaterial.suppress(view)
                hostReport(view, "pending:clear-plate-no-stale-white", original)
                return
            }
            // Mask is the original background drawable: circles, drop shapes and pills keep their native silhouette.
            try {
                try {
                    if (nativePath != null) session.canvas.drawPath(nativePath.path, android.graphics.Paint(3).apply { color = android.graphics.Color.WHITE })
                    else ClockGlyphGlass.drawBackgroundMask(original, session.canvas)
                } finally { session.finish() }
                // Only suppress an observed native material after a valid glass session exists.
                LockWidgetNativeMaterial.suppress(view)
                val rendered = drawWakeGlass(view, canvas) { session.draw(canvas, nativeFallback = false) }
                if (rendered) {
                    hostReport(view, "submitted:canvasHw=${canvas.isHardwareAccelerated},transparency=${config.widgetTransparency}", original)
                    submissions++; last = "submitted:transparency=${config.widgetTransparency}"
                    DiagnosticRecorder.record("lock-widget-submit", "[lockWidgetGlass] submitted=$submissions ${ClockGlyphGlass.diagnosticState()}")
                }
                else {
                    faulted = true; last = "clear:renderer-fallback"
                    LockWidgetNativeMaterial.suppress(view)
                    hostReport(view, last, original)
                }
            } catch (error: Exception) {
                faulted = true
                last = "clear:draw-${error.javaClass.simpleName}"
                LockWidgetNativeMaterial.suppress(view)
                hostReport(view, last, original)
            }
        }
        fun resetForWake() { faulted = false }
        override fun onBoundsChange(bounds: Rect) { original.bounds = bounds }
        override fun onStateChange(state: IntArray): Boolean = original.setState(state)
        override fun isStateful() = original.isStateful
        override fun onLevelChange(level: Int) = original.setLevel(level)
        override fun setAlpha(alpha: Int) { original.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(filter: ColorFilter?) { original.colorFilter = filter; invalidateSelf() }
        override fun setTintList(tint: ColorStateList?) { original.setTintList(tint); invalidateSelf() }
        override fun setTintMode(mode: PorterDuff.Mode?) { original.setTintMode(mode); invalidateSelf() }
        override fun getPadding(padding: Rect) = original.getPadding(padding)
        override fun getIntrinsicWidth() = original.intrinsicWidth
        override fun getIntrinsicHeight() = original.intrinsicHeight
        override fun getMinimumWidth() = original.minimumWidth
        override fun getMinimumHeight() = original.minimumHeight
        override fun getOutline(outline: android.graphics.Outline) = original.getOutline(outline)
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
        override fun invalidateDrawable(who: Drawable) = invalidateSelf()
        override fun scheduleDrawable(who: Drawable, what: Runnable, whenMs: Long) = scheduleSelf(what, whenMs)
        override fun unscheduleDrawable(who: Drawable, what: Runnable) = unscheduleSelf(what)
    }
    fun install(module: HookEntry) {
        if (installed) return
        config = Settings.read(module.hookedPrefs)
        if (!Settings.AVAILABLE) { last = "paused-by-user:no-hooks-installed"; return }
        runCatching { LockWidgetForegroundController.install(module) }
            .onFailure { LockWidgetForegroundController.reportInstallFailure(it) }
        LockWidgetNativeMaterial.install(module) { view -> matches(view) }
        LockWidgetNativeRim.install(module) { view ->
            if (!config.master || !config.widget || !view.isAttachedToWindow ||
                (view.background !is GlassBackground && ringHosts[view] != true)) false
            else {
                val now = SystemClock.uptimeMillis()
                if (now - rimLockCheckedAt >= 120L) {
                    rimLockCheckedAt = now
                    rimLocked = runCatching {
                        view.context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    }.getOrDefault(false)
                }
                rimLocked
            }
        }
        LockscreenGlassLifecycle.listen("widget") { active ->
            ringFaults.clear()
            (backgrounds.keys.toList() + ringHosts.keys.toList()).distinct().forEach { view ->
                (view.background as? GlassBackground)?.resetForWake()
                ClockGlyphGlass.resetRenderer(view)
                if (!active) LockWidgetNativeMaterial.restore(view)
                if (active) {
                    update(view)
                    view.postInvalidateOnAnimation()
                }
            }
        }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in Settings.keys) main.post {
                if (key == Settings.KEY_MASTER || key == Settings.KEY_WIDGET) ringFaults.clear()
                config = Settings.read(module.hookedPrefs)
                if (key == Settings.KEY_WIDGET_TRANSPARENCY) invalidateOpacityCaches()
                backgrounds.keys.toList().forEach { runCatching { update(it) } }
                if (!config.master || !config.widget) ringHosts.keys.toList().forEach { ClockGlyphGlass.release(it) }
                ringHosts.keys.toList().forEach { it.invalidate() }
            }
        }.also { module.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
        // RemoteViews/theme content can be created before installation and later
        // drawn without setting its background again. Discover that existing host.
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View
                    if (view != null && Looper.myLooper() == Looper.getMainLooper()) installRing(module, view)
                    if (view != null && !changing && config.master && config.widget &&
                        Looper.myLooper() == Looper.getMainLooper() && (view !in backgrounds || view.background !is GlassBackground) && matches(view)) {
                        drawChecks++
                        if (queued.put(view, true) != true) {
                            val reference = WeakReference(view)
                            main.post {
                                reference.get()?.let { host ->
                                    queued.remove(host)
                                    runCatching { update(host) }.onFailure { last = "discovery-failed:${it.javaClass.simpleName}" }
                                }
                            }
                        }
                    }
                    return chain.proceed()
                }
            })
        for (name in listOf("onAttachedToWindow", "onDetachedFromWindow", "setBackgroundDrawable")) {
            val method = if (name == "setBackgroundDrawable") View::class.java.getDeclaredMethod(name, Drawable::class.java)
                else View::class.java.getDeclaredMethod(name)
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    if (changing || Looper.myLooper() != Looper.getMainLooper()) return result
                    val view = chain.thisObject as? View ?: return result
                    runCatching {
                        if (name == "onDetachedFromWindow") {
                            LockWidgetNativeMaterial.release(view)
                            hostReports.remove(view)
                            val original = backgrounds.remove(view)
                            if (view.background is GlassBackground) {
                                changing = true
                                try { view.background = original } finally { changing = false }
                            }
                            ClockGlyphGlass.release(view)
                        } else update(view)
                    }.onFailure { last = "hook-failed:${it.javaClass.simpleName}" }
                    return result
                }
            })
        }
        installed = true
        last = "initialized:no-match-yet"
        DiagnosticRecorder.record("lock-widget-installed", "[lockWidgetGlass] " + diagnosticState())
    }
    fun hostDiagnosticState() = hostReports.values.joinToString(" | ").let {
        if (it.length <= 2200) it else it.take(2100) + " [widget hosts truncated]"
    }
    fun reportInstallFailure(error: Throwable) { last = "install-failed:${error.javaClass.simpleName}" }
    fun diagnosticState() = "installed=$installed process=${android.app.Application.getProcessName()} version=${com.LiquidVivo.BuildConfig.VERSION_CODE} config=$config ringEntry=onDraw ringSites=${ringClasses.size} ringDrawHits=$ringDrawHits ringCallerDeoptimized=$ringCallerDeoptimized ringSubmissions=$ringSubmissions ringFaults=${ringFaults.size} candidates=$candidates drawDiscoveries=$drawChecks backgrounds=${backgrounds.size} hits=$hits submitted=$submissions last=$last displayAcceptance=unverified ${LockscreenGlassLifecycle.diagnosticState()} ${LockWidgetNativeOutline.diagnosticState()} ${LockWidgetNativeMaterial.diagnosticState()} ${LockWidgetNativeRim.diagnosticState()}"
}
