package com.LiquidVivo.xposed.hooks.launcher

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Notification-center foreground policy applied to widget content, not its coloured data. */
internal object WidgetForegroundController {
    private val hiboardProcess = android.app.Application.getProcessName().substringBefore(':') == HiboardGlassController.PACKAGE
    private fun activePlateFor(view: View): View? = WidgetGlassController.activePlateFor(view)
        ?: GlobalSearchGlassController.activePlateFor(view)
        ?: if (hiboardProcess) HiboardGlassController.activePlateFor(view) else null
    private data class TextOriginal(var colors: ColorStateList, var applied: Int? = null)
    private data class IconOriginal(val tint: ColorStateList?, val filter: ColorFilter?)
    private data class NightOriginal(val forceDark: Boolean, val night: Int?)
    private data class RingOriginal(val setter: Method, var vibrancy: Boolean)
    private val texts = WeakHashMap<TextView, TextOriginal>()
    private val icons = WeakHashMap<ImageView, IconOriginal>()
    private val nights = WeakHashMap<View, NightOriginal>()
    private val rings = WeakHashMap<View, RingOriginal>()
    private val colors = WeakHashMap<View, Pair<Long, Int>>()
    private val hiboardPalettes = WeakHashMap<View, Int>()
    private val samplers = WeakHashMap<View, Boolean>()
    private var hiddenSamplerStops = 0L
    private var hiddenPrepareSkips = 0L
    private val content = WeakHashMap<View, List<WeakReference<View>>>()
    private val hookedRings = HashSet<Class<*>>()
    private val hookedCustomText = HashSet<Class<*>>()
    private val normalTextDrawDepth = ThreadLocal.withInitial { 0 }
    private val normalTextForeground = ThreadLocal<Int?>()
    private val writingPaint = ThreadLocal.withInitial { false }
    private val paintSnapshots = ThreadLocal.withInitial { ArrayDeque<Paint>() }
    private val paintVibrancySetter = runCatching { Paint::class.java.getDeclaredMethod("setVibrancyEffect", Boolean::class.javaPrimitiveType) }.getOrNull()
    private val main = Handler(Looper.getMainLooper())
    private var module: HookEntry? = null
    private var changing = false
    private var writingText = false
    private var autoInvert = true
    private var foregroundThreshold = 50
    private val paletteKeys = setOf(WidgetGlassController.KEY_AUTO_INVERT, WidgetGlassController.KEY_FOREGROUND_THRESHOLD,
        WidgetGlassController.KEY_BRIGHT_TEXT, WidgetGlassController.KEY_DARK_TEXT)
    private var brightText = Color.BLACK
    private var darkText = Color.WHITE
    private var paletteState = "not-initialized"
    private var paletteListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var paletteHits = 0L
    private var paletteLast = "not-hit"
    private var launcherVersion = "unknown"
    private val launcherProcess = android.app.Application.getProcessName().substringBefore(':') == "com.bbk.launcher2"
    fun diagnosticState() = "adaptiveText=${texts.size} adaptiveIcons=${icons.size} normalRings=${rings.size} samplers=${samplers.size} " +
        "hiddenSamplerStops=$hiddenSamplerStops hiddenPrepareSkips=$hiddenPrepareSkips samplerPolicy=hiboard-visible-v1 " +
        "paletteState=$paletteState palettePrefsBound=${paletteListener != null} paletteScope=desktop-widgets " +
        "autoInvert=$autoInvert foregroundThreshold=$foregroundThreshold " +
        "brightKey=${WidgetGlassController.KEY_BRIGHT_TEXT} brightColor=${Integer.toHexString(brightText)} " +
        "darkKey=${WidgetGlassController.KEY_DARK_TEXT} darkColor=${Integer.toHexString(darkText)} " +
        "paletteHits=$paletteHits paletteLast=$paletteLast launcherVersion=$launcherVersion renderVerified=false"

    private fun desktopWidget(plate: View) = launcherProcess && WidgetGlassController.activePlateFor(plate) === plate

    private fun refreshPalette() {
        colors.clear()
        content.keys.toList().filter(::desktopWidget).forEach { plate ->
            sampleContent(plate)
            plate.invalidate()
        }
    }

    fun applyLivePreference(key: String, value: Int): Boolean {
        if (!launcherProcess) return false
        when (key) {
            WidgetGlassController.KEY_AUTO_INVERT -> autoInvert = value != 0
            WidgetGlassController.KEY_FOREGROUND_THRESHOLD -> foregroundThreshold = value.coerceIn(0, 100)
            WidgetGlassController.KEY_BRIGHT_TEXT -> brightText = value or Color.BLACK
            WidgetGlassController.KEY_DARK_TEXT -> darkText = value or Color.BLACK
            else -> return false
        }
        paletteState = "live-values-applied"
        refreshPalette()
        return true
    }

    private fun loadPalette(prefs: android.content.SharedPreferences) {
        if (!launcherProcess) { paletteState = "outside-desktop-process"; return }
        runCatching {
            autoInvert = prefs.getBoolean(WidgetGlassController.KEY_AUTO_INVERT, true)
            foregroundThreshold = prefs.getInt(WidgetGlassController.KEY_FOREGROUND_THRESHOLD, 50).coerceIn(0, 100)
            brightText = prefs.getInt(WidgetGlassController.KEY_BRIGHT_TEXT, Color.BLACK) or Color.BLACK
            darkText = prefs.getInt(WidgetGlassController.KEY_DARK_TEXT, Color.WHITE) or Color.BLACK
            paletteState = "preferences-parsed"
            refreshPalette()
        }.onFailure { paletteState = "preferences-failed-${it.javaClass.simpleName}" }
    }
    private val viewNightSetter = runCatching { View::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()
    private val viewNightGetter = runCatching { View::class.java.getMethod("getNightMode") }.getOrNull()
    private val canvasNightSetter = runCatching { Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()

    private fun monochrome(color: Int): Boolean =
        maxOf(Color.red(color), Color.green(color), Color.blue(color)) - minOf(Color.red(color), Color.green(color), Color.blue(color)) <= 24

    private fun color(plate: View): Int? {
        // HiBoard has ONE foreground palette, even when RemoteViews retain a
        // provider package context. Bypass the per-plate 120ms cache entirely.
        if (hiboardProcess) {
            val foreground = HookGlassController.adaptiveHiboardForeground(plate) ?: return null
            val root = plate.rootView
            if (hiboardPalettes.put(root, foreground) != foreground) {
                val reference = WeakReference(root)
                // Reconcile all registered foregrounds in one main-thread pass,
                // rather than waiting for each card's independent timer.
                main.post {
                    reference.get()?.let { page ->
                        content.keys.toList().filter { it.rootView === page && it.isAttachedToWindow && it.isShown }
                            .forEach { host -> sampleContent(host); host.invalidate() }
                    }
                }
            }
            return foreground
        }
        val now = SystemClock.uptimeMillis()
        colors[plate]?.takeIf { now - it.first < 120L }?.let { return it.second }
        // Reuse the notification center's AdaptiveForegroundDecision thresholds/hysteresis,
        // but sample the actual Home wallpaper + underlying launcher icons for this card.
        val desktop = desktopWidget(plate)
        val decision = (if (!desktop && plate.context.packageName == GlobalSearchGlassController.PACKAGE)
            HookGlassController.adaptiveScreenCardTextColor(plate)
            else HookGlassController.adaptiveLauncherCardColor(plate, toneOnly = desktop,
                widgetBias = foregroundThreshold.takeIf { desktop })) ?: return null
        val value = if (desktop) {
            if (launcherVersion == "unknown") launcherVersion = runCatching {
                plate.context.packageManager.getPackageInfo("com.bbk.launcher2", 0).versionName ?: "unknown"
            }.getOrDefault("unavailable")
            paletteHits++
            val selected = when {
                autoInvert -> decision
                decision == Color.BLACK -> brightText
                else -> darkText
            }
            paletteLast = "${if (decision == Color.BLACK) "bright" else "dark"}:${Integer.toHexString(selected)}"
            selected
        } else decision
        colors[plate] = now to value
        return value
    }

    private fun night(view: View, canvas: Canvas? = null) {
        val fresh = !nights.containsKey(view)
        nights.getOrPut(view) { NightOriginal(view.isForceDarkAllowed, runCatching { viewNightGetter?.invoke(view) as? Int }.getOrNull()) }
        if (view.isForceDarkAllowed) view.isForceDarkAllowed = false
        if (fresh) runCatching { viewNightSetter?.invoke(view, 0) }
        if (canvas != null) runCatching { canvasNightSetter?.invoke(canvas, 0) }
    }

    private fun applyText(view: TextView, plate: View, canvas: Canvas? = null) {
        prepareCustomText(view)
        val original = texts.getOrPut(view) { TextOriginal(view.textColors) }
        if (original.applied != null && view.currentTextColor != original.applied) {
            original.colors = view.textColors // RemoteViews/theme supplied a new original colour.
            original.applied = null
        }
        if (!monochrome(original.colors.defaultColor)) return // Dates, warning colours, and user accents stay native.
        val foreground = color(plate) ?: return
        val alpha = Color.alpha(original.colors.getColorForState(view.drawableState, original.colors.defaultColor))
        val target = (foreground and 0x00ffffff) or (alpha shl 24)
        original.applied = target
        GlobalSearchGlassController.tintTextExtras(view, target)
        if (view.currentTextColor != target) {
            writingText = true
            try { view.setTextColor(target) } finally { writingText = false }
        }
        night(view, canvas)
    }

    private fun prepareCustomText(view: TextView) {
        if (view.javaClass.name != "com.vivo.card.engine.sdk.tempcard.normal.widget.base.WidgetCustomTextView" ||
            !hookedCustomText.add(view.javaClass)) return
        // This provider turns Paint vibrancy back on AFTER TextView.onDraw and can
        // return without clearing it. Scope the whole subclass draw, including its spans.
        module?.hook(view.javaClass.getDeclaredMethod("onDraw", Canvas::class.java))?.intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val text = chain.thisObject as? TextView ?: return chain.proceed()
                val owner = activePlateFor(text) ?: return chain.proceed()
                val previous = normalTextDrawDepth.get()
                val previousForeground = normalTextForeground.get()
                normalTextDrawDepth.set(previous + 1)
                normalTextForeground.set(color(owner))
                try {
                    runCatching { paintVibrancySetter?.invoke(text.paint, false) }
                    WidgetGlassController.beforeForegroundDraw(text)
                    if (hiboardProcess) HiboardGlassController.beforeForegroundDraw(text)
                    night(text, chain.args[0] as Canvas)
                    return chain.proceed()
                } finally {
                    // WidgetCustomTextView can return before clearing its own Paint.
                    writingPaint.set(true)
                    try { runCatching { paintVibrancySetter?.invoke(text.paint, false) } }
                    finally {
                        writingPaint.set(false)
                        normalTextDrawDepth.set(previous)
                        normalTextForeground.set(previousForeground)
                    }
                }
            }
        })
        // The first onDraw can already be in progress when this adapter is found.
        // Re-record on the next turn after installing the complete subclass scope.
        view.post { if (activePlateFor(view) != null) view.invalidate() }
    }

    private fun applyIcon(view: ImageView, plate: View, canvas: Canvas? = null) {
        val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrDefault("")
        // Verified monochrome DevicePower glyph. Never tint application logos/artwork/rings.
        val provider = runCatching { view.resources.getResourcePackageName(view.id) }.getOrDefault("")
        val deviceIcon = name == "device_widget_icon" && provider == "com.vivo.devicepower"
        val searchIcon = hiboardProcess && provider == HiboardGlassController.PACKAGE &&
            name in setOf("news_title_search_icon", "news_title_scan_image")
        if (!deviceIcon && !searchIcon && !GlobalSearchGlassController.isGlyph(view)) return
        val decision = color(plate) ?: return
        val original = icons.getOrPut(view) { IconOriginal(view.imageTintList, view.colorFilter) }
        val alpha = original.tint?.let { Color.alpha(it.getColorForState(view.drawableState, it.defaultColor)) } ?: 255
        val foreground = (decision and 0x00ffffff) or (alpha shl 24)
        if (view.colorFilter != null) view.clearColorFilter()
        if (view.imageTintList?.defaultColor != foreground) view.imageTintList = ColorStateList.valueOf(foreground)
        night(view, canvas)
    }

    private fun prepareRing(view: View) {
        if (hiboardProcess && view.javaClass.name == "com.vivo.hiboard.card.cardimpl.recommandcard.iotCard.view.BatteryStateView") {
            if (!hookedCustomText.add(view.javaClass)) return
            module?.hook(view.javaClass.getDeclaredMethod("onDraw", Canvas::class.java))?.intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val number = chain.thisObject as? View ?: return chain.proceed()
                    val owner = activePlateFor(number) ?: return chain.proceed()
                    val previous = normalTextDrawDepth.get()
                    val previousForeground = normalTextForeground.get()
                    normalTextDrawDepth.set(previous + 1)
                    normalTextForeground.set(color(owner))
                    try {
                        HiboardGlassController.beforeForegroundDraw(number)
                        night(number, chain.args[0] as Canvas)
                        return chain.proceed()
                    } finally {
                        normalTextDrawDepth.set(previous)
                        normalTextForeground.set(previousForeground)
                    }
                }
            })
            view.post { if (activePlateFor(view) != null) view.invalidate() }
            return
        }
        if (view.javaClass.name != "com.vivo.devicepower.ui.CircularBatteryView") return
        val state = rings.getOrPut(view) {
            // A is the boolean assigned by setVibrancyEffect in the inspected DevicePower APK.
            // Validate the symbol/type; a different provider build must not mutate an arbitrary field.
            val field = view.javaClass.getDeclaredField("A").apply { isAccessible = true }
            check(field.type == Boolean::class.javaPrimitiveType)
            RingOriginal(view.javaClass.getMethod("setVibrancyEffect", Boolean::class.javaPrimitiveType), field.getBoolean(view))
        }
        if (hookedRings.add(view.javaClass)) {
            module?.hook(state.setter)?.intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val ring = chain.thisObject as? View ?: return chain.proceed()
                    if (changing || activePlateFor(ring) == null) return chain.proceed()
                    rings[ring]?.vibrancy = chain.args[0] as Boolean
                    val args = chain.args.toTypedArray(); args[0] = false
                    return chain.proceed(args)
                }
            })
            val draw = view.javaClass.getDeclaredMethod("onDraw", Canvas::class.java)
            module?.hook(draw)?.intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val ring = chain.thisObject as? View ?: return chain.proceed()
                    if (activePlateFor(ring) != null) night(ring, chain.args[0] as Canvas)
                    return chain.proceed()
                }
            })
        }
        val field = view.javaClass.getDeclaredField("A").apply { isAccessible = true }
        if (field.getBoolean(view)) {
            changing = true
            try { state.setter.invoke(view, false) } finally { changing = false }
            view.invalidate()
        }
        night(view)
    }

    fun prepare(plate: View, contentRoot: View? = null) {
        if (HookGlassController.isBackdropRecording()) return
        if (hiboardProcess && !HiboardGlassController.maintenanceVisible(plate)) { hiddenPrepareSkips++; return }
        val queue = ArrayDeque<View>(); queue.add(contentRoot ?: if (hiboardProcess) HiboardGlassController.contentRootFor(plate) else WidgetGlassController.contentRootFor(plate))
        val entries = ArrayList<WeakReference<View>>()
        var count = 0
        while (queue.isNotEmpty() && count++ < 256) {
            val view = queue.removeFirst()
            val belongs = view !== plate && activePlateFor(view) === plate
            if (belongs && (view is TextView || view is ImageView || view.javaClass.name == "com.vivo.devicepower.ui.CircularBatteryView" ||
                    view.javaClass.name == "com.vivo.hiboard.card.cardimpl.recommandcard.iotCard.view.BatteryStateView"))
                entries.add(WeakReference(view))
            if (belongs && view.visibility == View.VISIBLE) runCatching {
                if (!hiboardProcess && (view is TextView || view.javaClass.name ==
                        "com.vivo.card.engine.sdk.tempcard.normal.widget.base.MixTextView"))
                    WidgetGlassController.beforeForegroundDraw(view)
                when (view) {
                    is TextView -> applyText(view, plate)
                    is ImageView -> applyIcon(view, plate)
                    else -> prepareRing(view)
                }
            }.onFailure { android.util.Log.w("LiquidVivoWidgets", "foreground adapter: ${it.javaClass.simpleName}") }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    if (queue.size < 256) queue.add(view.getChildAt(i))
                }
            }
        }
        content[plate] = entries
        resumeSampling(plate)
    }

    /** Re-entering a visible Hiboard resumes its sampler without rediscovering content. */
    internal fun resumeSampling(plate: View) {
        if (!content.containsKey(plate)) return
        if (hiboardProcess && !HiboardGlassController.maintenanceVisible(plate)) return
        if (samplers.put(plate, true) == null) {
            val reference = WeakReference(plate)
            main.postDelayed(object : Runnable {
                override fun run() {
                    val host = reference.get() ?: return
                    // Do not poll a hidden Hiboard forever. Visible draw/layout updates
                    // restart this loop; ownership remains intact for native restoration.
                    if (hiboardProcess && !HiboardGlassController.maintenanceVisible(host)) {
                        samplers.remove(host); hiddenSamplerStops++; return
                    }
                    if (activePlateFor(host) !== host || !host.isAttachedToWindow) {
                        samplers.remove(host); restoreInactive(); return
                    }
                    val visible = host.isShown && host.getGlobalVisibleRect(android.graphics.Rect())
                    if (visible) sampleContent(host)
                    main.postDelayed(this, if (visible) 120L else 250L)
                }
            }, 120L)
        }
    }

    /** Discovery is lifecycle-driven. The sampler never walks or rebinds a widget tree. */
    private fun sampleContent(plate: View) {
        for (entry in content[plate].orEmpty()) {
            val view = entry.get() ?: continue
            if (!view.isShown) continue
            runCatching {
                when (view) {
                    is TextView -> applyText(view, plate)
                    is ImageView -> applyIcon(view, plate)
                }
            }
        }
    }

    fun restoreInactive() {
        content.keys.toList().filter { activePlateFor(it) == null }.forEach { content.remove(it) }
        texts.keys.toList().filter { activePlateFor(it) == null }.forEach { view ->
            GlobalSearchGlassController.restoreTextExtras(view)
            texts.remove(view)?.let { if (it.applied == view.currentTextColor) view.setTextColor(it.colors) }
        }
        icons.keys.toList().filter { activePlateFor(it) == null }.forEach { view ->
            icons.remove(view)?.let { view.imageTintList = it.tint; view.colorFilter = it.filter }
        }
        rings.keys.toList().filter { activePlateFor(it) == null }.forEach { view ->
            rings.remove(view)?.let {
                changing = true
                try { runCatching { it.setter.invoke(view, it.vibrancy) } } finally { changing = false }
            }
        }
        nights.keys.toList().filter { activePlateFor(it) == null }.forEach { view ->
            nights.remove(view)?.let { original ->
                view.isForceDarkAllowed = original.forceDark
                original.night?.let { runCatching { viewNightSetter?.invoke(view, it) } }
            }
        }
    }

    fun install(hook: HookEntry) {
        if (module != null) return
        module = hook
        loadPalette(hook.hookedPrefs)
        if (launcherProcess) paletteListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in paletteKeys)
                main.post { loadPalette(hook.hookedPrefs) }
        }.also { hook.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
        paintVibrancySetter?.let { setter ->
            hook.hook(setter).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (writingPaint.get()) return chain.proceed()
                    if (normalTextDrawDepth.get() <= 0 || chain.args[0] != true) return chain.proceed()
                    return chain.proceed(chain.args.toTypedArray().also { it[0] = false })
                }
            })
        }
        // Number/motion spans can draw with a copied Paint, not TextView.paint.
        // Guard the actual text command only inside an owned custom widget draw.
        val canvasClasses = listOf(Canvas::class.java) + listOf(
            "android.graphics.BaseRecordingCanvas", "android.graphics.RecordingCanvas",
        ).mapNotNull { runCatching { Class.forName(it) }.getOrNull() }
        canvasClasses.flatMap { type -> type.declaredMethods.filter { method ->
            method.name in setOf("drawText", "drawTextRun", "drawTextOnPath") &&
                method.parameterTypes.lastOrNull() == Paint::class.java
        } }.distinct().forEach { draw ->
            runCatching { hook.hook(draw).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (normalTextDrawDepth.get() <= 0) return chain.proceed()
                    val paint = chain.args.lastOrNull() as? Paint ?: return chain.proceed()
                    val pool = paintSnapshots.get()
                    val snapshot = if (pool.isEmpty()) Paint() else pool.removeFirst()
                    // Snapshot through Paint's copy API, then restore after the command.
                    // Reuse snapshots instead of allocating one Paint per digit/frame.
                    writingPaint.set(true)
                    try {
                        snapshot.set(paint)
                        runCatching { paintVibrancySetter?.invoke(paint, false) }
                        normalTextForeground.get()?.takeIf { monochrome(snapshot.color) }?.let { foreground ->
                            paint.color = (foreground and 0x00ffffff) or (Color.alpha(snapshot.color) shl 24)
                        }
                    } finally { writingPaint.set(false) }
                    try { return chain.proceed() }
                    finally {
                        writingPaint.set(true)
                        try {
                            paint.set(snapshot)
                            if (pool.size < 8) pool.addLast(snapshot)
                        } finally { writingPaint.set(false) }
                    }
                }
            }) }.onFailure { hook.logE("LiquidVivoWidgets", "optional span draw ${draw.name}: ${it.javaClass.simpleName}") }
        }
        // Record actual RemoteViews/theme writes even when the new native colour happens
        // to equal our last adaptive colour; comparing currentTextColor cannot detect that.
        TextView::class.java.declaredMethods.filter { it.name == "setTextColor" && it.parameterCount == 1 &&
            (it.parameterTypes[0] == Int::class.javaPrimitiveType || it.parameterTypes[0] == ColorStateList::class.java) }
            .forEach { setter ->
                hook.hook(setter).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed()
                        val view = chain.thisObject as? TextView ?: return result
                        if (!writingText && activePlateFor(view) != null) {
                            val original = texts.getOrPut(view) { TextOriginal(view.textColors) }
                            original.colors = view.textColors
                            original.applied = null
                        }
                        return result
                    }
                })
            }
        for (type in listOf(TextView::class.java, ImageView::class.java)) {
            hook.hook(type.getDeclaredMethod("onDraw", Canvas::class.java)).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    val plate = activePlateFor(view)
                    if (plate != null && !HookGlassController.isBackdropRecording()) runCatching {
                        WidgetGlassController.beforeForegroundDraw(view)
                        if (hiboardProcess) HiboardGlassController.beforeForegroundDraw(view)
                        if (view is TextView) applyText(view, plate, chain.args[0] as Canvas)
                        else if (view is ImageView) applyIcon(view, plate, chain.args[0] as Canvas)
                    }
                    return chain.proceed()
                }
            })
        }
    }
}
