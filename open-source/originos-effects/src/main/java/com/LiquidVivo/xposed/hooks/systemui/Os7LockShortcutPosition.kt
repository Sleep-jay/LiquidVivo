package com.LiquidVivo.xposed.hooks.systemui

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewPropertyAnimator
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController as Keys
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

internal data class Os7LockShortcutSettings(
    val enabled: Boolean, val mirror: Boolean, val lx: Int, val ly: Int, val rx: Int, val ry: Int,
    val sizePercent: Int = DEFAULT_SIZE_PERCENT,
) {
    companion object {
        const val MAX_OFFSET = 320
        const val KEY_SIZE_PERCENT = "os7_lock_shortcut_size_percent"
        const val MIN_SIZE_PERCENT = 75
        const val DEFAULT_SIZE_PERCENT = 100
        const val MAX_SIZE_PERCENT = 200

        fun read(prefs: SharedPreferences): Os7LockShortcutSettings {
            fun offset(key: String) = prefs.getInt(key, 0).coerceIn(-MAX_OFFSET, MAX_OFFSET)
            return Os7LockShortcutSettings(prefs.getBoolean(Keys.ENABLED, false), prefs.getBoolean(Keys.MIRROR, true),
                offset(Keys.LX), offset(Keys.LY), offset(Keys.RX), offset(Keys.RY),
                prefs.getInt(KEY_SIZE_PERCENT, DEFAULT_SIZE_PERCENT).coerceIn(MIN_SIZE_PERCENT, MAX_SIZE_PERCENT))
        }
        fun decode(values: IntArray?, sizePercent: Int = DEFAULT_SIZE_PERCENT): Os7LockShortcutSettings? {
            if (values?.size != 6 || values[0] !in 0..1 || values[1] !in 0..1 ||
                (2..5).any { values[it] !in -MAX_OFFSET..MAX_OFFSET } ||
                sizePercent !in MIN_SIZE_PERCENT..MAX_SIZE_PERCENT) return null
            return Os7LockShortcutSettings(values[0] == 1, values[1] == 1, values[2], values[3], values[4], values[5], sizePercent)
        }
    }

    fun encodePositions() = intArrayOf(if (enabled) 1 else 0, if (mirror) 1 else 0, lx, ly, rx, ry)

    fun write(editor: SharedPreferences.Editor) = editor.putBoolean(Keys.ENABLED, enabled).putBoolean(Keys.MIRROR, mirror)
        .putInt(Keys.LX, lx).putInt(Keys.LY, ly).putInt(Keys.RX, rx).putInt(Keys.RY, ry)
        .putInt(KEY_SIZE_PERCENT, sizePercent)
}

internal data class Os7ShortcutScale(
    val nativeX: Float, val nativeY: Float, val appliedX: Float, val appliedY: Float, val factor: Float,
) {
    fun matches(x: Float, y: Float, factor: Float) = appliedX == x && appliedY == y && this.factor == factor

    fun recordNativeWrite(value: Float, horizontal: Boolean): Os7ShortcutScale =
        if (horizontal) {
            if (nativeX == value) this else copy(nativeX = value, appliedX = displayScale(value, factor))
        } else {
            if (nativeY == value) this else copy(nativeY = value, appliedY = displayScale(value, factor))
        }

    companion object {
        fun resolve(previous: Os7ShortcutScale?, x: Float, y: Float, factor: Float): Os7ShortcutScale {
            // A native update can replace either axis independently.
            val nativeX = if (previous != null && previous.appliedX == x) previous.nativeX else x
            val nativeY = if (previous != null && previous.appliedY == y) previous.nativeY else y
            return Os7ShortcutScale(nativeX, nativeY, displayScale(nativeX, factor), displayScale(nativeY, factor), factor)
        }

        private fun displayScale(native: Float, factor: Float): Float = when {
            factor == 1f || !native.isFinite() || native == 0f -> native
            native < 0f -> -factor
            else -> factor
        }
    }
}

/** Adjust the ROM's actual shortcut containers and keep their native touch handling. */
internal object Os7LockShortcutPosition {
    private class Placement(val leading: Boolean, val relative: Boolean) {
        var x = 0
        var y = 0
        var scale: Os7ShortcutScale? = null
        var animator: WeakReference<ViewPropertyAnimator>? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val keys = setOf(Keys.ENABLED, Keys.MIRROR, Keys.LX, Keys.LY, Keys.RX, Keys.RY, Os7LockShortcutSettings.KEY_SIZE_PERCENT)
    private val hosts = WeakHashMap<View, Placement>()
    private val installed = HashSet<Class<*>>()
    private val scaleSetters = HashSet<Method>()
    private val activeAnimators = WeakHashMap<ViewPropertyAnimator, Placement>()
    private var writingScale = false
    private var animatorHook = "waiting"
    private var scaleSetterFailure = "none"
    private var directScaleOverrides = 0L
    private var animatedScaleOverrides = 0L
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var preferences: SharedPreferences? = null
    private var refreshQueued = false
    @Volatile private var config = Os7LockShortcutSettings(false, true, 0, 0, 0, 0)
    private var pendingConfirmation: Os7LockShortcutSettings? = null
    private var lastConfirmationNanos = 0L
    private var confirmations = 0L
    private var preferenceSource = "initial"
    private var systemUi = "waiting"
    private var plugin = "waiting"
    private var systemUiVersion = "unseen"
    private var pluginVersion = "unseen"
    private var hits = 0L
    private var moves = 0L
    private var attachHits = 0L
    private var nativeLayoutHits = 0L
    private var preferenceReads = 0L
    private var last = "no-host"
    private var scaleWrites = 0L
    private var lastScale = "no-host"

    private val layout = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        hosts[view]?.let { placement ->
            placement.x = 0
            placement.y = 0
            // View marks itself as laid out after dispatching the first layout callback.
            applySafely(view, placement, fromLayout = true)
        }
    }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.addOnLayoutChangeListener(layout)
            hosts[view]?.let { applySafely(view, it) }
        }

        override fun onViewDetachedFromWindow(view: View) {
            view.removeOnLayoutChangeListener(layout)
            hosts[view]?.let {
                runCatching {
                    resize(view, it, Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT, "detached")
                    move(view, it, 0, 0)
                }.onFailure { lastScale = "detach-${it.javaClass.simpleName}" }
            }
        }
    }

    private fun move(view: View, placement: Placement, x: Int, y: Int) {
        if (placement.x == x && placement.y == y) return
        view.offsetLeftAndRight(x - placement.x)
        view.offsetTopAndBottom(y - placement.y)
        placement.x = x
        placement.y = y
        moves++
    }

    private fun resize(view: View, placement: Placement, percent: Int, source: String) {
        val previous = placement.scale
        val isDefault = percent == Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT
        if (isDefault && previous == null) {
            lastScale = "$source:system-default"
            return
        }

        val currentX = view.scaleX
        val currentY = view.scaleY
        val factor = percent / Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT.toFloat()
        if (previous?.matches(currentX, currentY, factor) == true) return
        val scale = Os7ShortcutScale.resolve(previous, currentX, currentY, factor)
        writingScale = true
        try {
            if (scale.appliedX != currentX) view.scaleX = scale.appliedX
            if (scale.appliedY != currentY) view.scaleY = scale.appliedY
        } finally {
            writingScale = false
        }
        val wrote = scale.appliedX != currentX || scale.appliedY != currentY
        if (wrote) scaleWrites++
        placement.scale = scale.takeUnless { isDefault }
        if (isDefault) {
            placement.animator?.get()?.let(activeAnimators::remove)
            placement.animator = null
        } else if (animatorHook == "ready" && placement.animator?.get() == null) {
            val animator = view.animate()
            activeAnimators[animator] = placement
            placement.animator = WeakReference(animator)
        }
        lastScale = "$source:$percent%,native=${scale.nativeX},${scale.nativeY},submitted=${scale.appliedX},${scale.appliedY}"
    }

    private fun replacementScale(placement: Placement?, horizontal: Boolean, raw: Float): Float {
        val scale = placement?.scale ?: return raw
        val updated = scale.recordNativeWrite(raw, horizontal)
        placement.scale = updated
        return if (horizontal) updated.appliedX else updated.appliedY
    }

    private fun installScaleWrites(module: HookEntry, target: Class<*>) {
        for ((name, horizontal) in listOf("setScaleX" to true, "setScaleY" to false)) {
            runCatching {
                val method = target.getMethod(name, Float::class.javaPrimitiveType!!)
                if (method in scaleSetters) return@runCatching
                check(method.returnType == Void.TYPE && !Modifier.isStatic(method.modifiers))
                module.hook(method).intercept { chain ->
                    if (config.sizePercent == Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT ||
                        Looper.myLooper() != Looper.getMainLooper() || writingScale) return@intercept chain.proceed()
                    val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                    val placement = hosts[view] ?: return@intercept chain.proceed()
                    val raw = chain.args[0] as Float
                    val submitted = replacementScale(placement, horizontal, raw)
                    writingScale = true
                    try {
                        if (submitted.toRawBits() == raw.toRawBits()) chain.proceed()
                        else {
                            directScaleOverrides++
                            chain.proceed(arrayOf<Any>(submitted))
                        }
                    } finally {
                        writingScale = false
                    }
                }
                scaleSetters += method
            }.onFailure { scaleSetterFailure = "$name:${it.javaClass.simpleName}" }
        }
        if (animatorHook != "waiting") return
        animatorHook = runCatching {
            val owner = ViewPropertyAnimator::class.java
            fun property(name: String): Int = owner.getDeclaredField(name).let {
                check(it.type == Int::class.javaPrimitiveType && Modifier.isStatic(it.modifiers))
                it.isAccessible = true
                it.getInt(null)
            }
            val x = property("SCALE_X")
            val y = property("SCALE_Y")
            check(x > 0 && y > 0 && Integer.bitCount(x) == 1 && Integer.bitCount(y) == 1 && x != y)
            val setter = owner.getDeclaredMethod("setValue", Int::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!)
            check(setter.returnType == Void.TYPE && !Modifier.isStatic(setter.modifiers))
            module.hook(setter).intercept { chain ->
                if (config.sizePercent == Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT) return@intercept chain.proceed()
                val property = chain.args[0] as Int
                if ((property != x && property != y) || Looper.myLooper() != Looper.getMainLooper())
                    return@intercept chain.proceed()
                val animator = chain.thisObject as? ViewPropertyAnimator ?: return@intercept chain.proceed()
                val placement = activeAnimators[animator] ?: return@intercept chain.proceed()
                val raw = chain.args[1] as Float
                val submitted = replacementScale(placement, property == x, raw)
                if (submitted.toRawBits() == raw.toRawBits()) chain.proceed()
                else {
                    animatedScaleOverrides++
                    chain.proceed(arrayOf<Any>(property, submitted))
                }
            }
            "ready"
        }.getOrElse { "unavailable-${it.javaClass.simpleName}" }
    }

    private fun applySafely(view: View, placement: Placement, fromLayout: Boolean = false) {
        runCatching { apply(view, placement, fromLayout) }.onFailure {
            last = "placement-${it.javaClass.simpleName}"
            lastScale = last
        }
    }

    private fun apply(view: View, placement: Placement, fromLayout: Boolean) {
        if (!view.isAttachedToWindow || (!fromLayout && !view.isLaidOut) || view.display?.displayId != 0) {
            lastScale = "waiting-attached-main-display-layout"
            return
        }
        val c = config
        val left = placement.leading xor (placement.relative && view.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        val x = if (!c.enabled) 0 else if (left) c.lx else if (c.mirror) -c.lx else c.rx
        val y = if (!c.enabled) 0 else if (left || c.mirror) c.ly else c.ry
        move(view, placement, x, y)
        val side = if (left) "left" else "right"
        last = "$side:$x,$y"
        val route = if (placement.relative) "systemui" else "plugin"
        resize(view, placement, c.sizePercent, "$route-$side")
    }

    private fun bindPreferences(module: HookEntry) {
        if (listener != null) return
        val prefs = module.hookedPrefs
        preferences = prefs
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in keys) requestPreferenceRefresh()
        }.also(prefs::registerOnSharedPreferenceChangeListener)
        requestPreferenceRefresh()
    }

    fun acceptSavedSettings(settings: Os7LockShortcutSettings, writtenAtNanos: Long) {
        // Called by the SystemUI receiver on main after app identity and the snapshot are verified.
        if (writtenAtNanos <= lastConfirmationNanos || writtenAtNanos > android.os.SystemClock.elapsedRealtimeNanos()) return
        lastConfirmationNanos = writtenAtNanos
        confirmations++
        pendingConfirmation = settings
        config = settings
        preferenceSource = "manager-confirmed"
        applyToHosts()
        record("manager-confirmed")
        requestPreferenceRefresh()
    }

    private fun requestPreferenceRefresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::requestPreferenceRefresh)
            return
        }
        if (refreshQueued) return
        refreshQueued = true
        main.post {
            refreshQueued = false
            val prefs = preferences ?: return@post
            runCatching {
                val remote = Os7LockShortcutSettings.read(prefs)
                if (remote == pendingConfirmation) pendingConfirmation = null
                config = pendingConfirmation ?: remote
                preferenceSource = if (pendingConfirmation == null) "remote-prefs" else "manager-confirmed-awaiting-prefs"
                preferenceReads++
                applyToHosts()
                record("preferences")
            }.onFailure { last = "prefs-${it.javaClass.simpleName}" }
        }
    }

    private fun applyToHosts() {
        hosts.entries.toList().forEach { (view, placement) -> applySafely(view, placement) }
    }

    private fun observePair(first: View?, second: View?, relative: Boolean) {
        if (first == null || second == null || first === second || first.parent == null || second.parent == null ||
            (relative && first.parent !== second.parent)) {
            last = "waiting-native-pair"
            return
        }
        if (Looper.myLooper() != Looper.getMainLooper()) return
        for ((view, leading) in listOf(first to true, second to false)) {
            val existing = hosts[view]
            if (existing != null) {
                if (existing.scale != null || config.sizePercent != Os7LockShortcutSettings.DEFAULT_SIZE_PERCENT) {
                    applySafely(view, existing)
                }
                continue
            }
            if (hosts.size >= 8) continue
            hosts[view] = Placement(leading, relative)
            hits++
            view.addOnAttachStateChangeListener(attachment)
            if (view.isAttachedToWindow) attachment.onViewAttachedToWindow(view)
        }
        if ((if (relative) systemUiVersion else pluginVersion) != "unseen") return
        val version = runCatching {
            val pkg = if (relative) "com.android.systemui" else "com.vivo.systemuiplugin"
            first.context.packageManager.getPackageInfo(pkg, 0).versionName ?: "unknown"
        }.getOrDefault("unknown")
        if (relative) systemUiVersion = version else pluginVersion = version
    }

    @Synchronized
    fun installSystemUi(module: HookEntry, loader: ClassLoader) {
        runCatching {
            val section = loader.loadClass("com.android.systemui.keyguard.ui.view.layout.sections.DefaultShortcutsSection")
            if (section in installed) return
            val root = loader.loadClass("androidx.constraintlayout.widget.ConstraintLayout")
            val button = loader.loadClass("com.android.systemui.animation.view.LaunchableImageView")
            val bind = section.getDeclaredMethod("bindData", root)
            check(bind.returnType == Void.TYPE && ViewGroup::class.java.isAssignableFrom(root) &&
                View::class.java.isAssignableFrom(button))
            installScaleWrites(module, button)
            bindPreferences(module)
            module.hook(bind).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val parent = chain.args[0] as ViewGroup
                    fun find(entry: String): View? {
                        val id = parent.resources.getIdentifier(entry, "id", "com.android.systemui")
                        return if (id == 0) null else parent.findViewById<View>(id)?.takeIf(button::isInstance)
                    }
                    observePair(find("start_button"), find("end_button"), relative = true)
                }.onFailure { last = "systemui-bind-${it.javaClass.simpleName}" }
                result
            }
            installed += section
            systemUi = "ready"
        }.onFailure { systemUi = "unavailable-${it.javaClass.simpleName}" }
    }

    @Synchronized
    fun installPlugin(module: HookEntry, loader: ClassLoader) {
        runCatching {
            val tools = loader.loadClass("com.vivo.systemuiplugin.keyguard.tools.QuickToolView")
            if (tools in installed) return
            val blur = loader.loadClass("com.vivo.systemuiplugin.keyguard.tools.QuickToolBlurView")
            val update = tools.getDeclaredMethod("updateBlurViewLayoutParams")
            val attach = blur.getDeclaredMethod("onAttachedToWindow")
            val left = tools.getMethod("getLeftBlurView")
            val right = tools.getMethod("getRightBlurView")
            check(left.returnType == blur && right.returnType == blur && ViewGroup::class.java.isAssignableFrom(tools) &&
                update.returnType == Void.TYPE && attach.returnType == Void.TYPE && ViewGroup::class.java.isAssignableFrom(blur))
            installScaleWrites(module, blur)
            bindPreferences(module)
            fun observe(tool: View) {
                val before = hits
                observePair(left.invoke(tool) as? View, right.invoke(tool) as? View, relative = false)
                if (hits != before) record("plugin-hosts")
            }
            val layoutHook = module.hook(update).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    nativeLayoutHits++
                    (chain.thisObject as? View)?.let(::observe)
                }.onFailure { last = "plugin-layout-${it.javaClass.simpleName}" }
                result
            }
            try {
                module.hook(attach).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        attachHits++
                        val button = chain.thisObject as? View ?: return@runCatching
                        generateSequence(button.parent as? View) { it.parent as? View }.take(8)
                            .firstOrNull(tools::isInstance)?.let(::observe)
                    }.onFailure { last = "plugin-attach-${it.javaClass.simpleName}" }
                    result
                }
            } catch (failure: Throwable) {
                runCatching { layoutHook.unhook() }
                throw failure
            }
            installed += tools
            plugin = "ready-layout-and-attach"
            record("plugin-install")
        }.onFailure {
            if (installed.isEmpty() || !plugin.startsWith("ready")) plugin = "unavailable-${it.javaClass.simpleName}"
            record("plugin-install")
        }
    }

    private fun record(event: String) {
        runCatching { DiagnosticRecorder.record("os7-lock-shortcut-$event", "[os7-lock-shortcut] event=$event ${diagnosticState()}") }
    }

    fun diagnosticState() = "process=${android.app.Application.getProcessName()} module=${com.LiquidVivo.BuildConfig.VERSION_CODE} " +
        "systemUiVersion=$systemUiVersion pluginVersion=$pluginVersion " +
        "systemUi=$systemUi plugin=$plugin enabled=${config.enabled} mirror=${config.mirror} " +
        "leftX=${config.lx} leftY=${config.ly} rightX=${config.rx} rightY=${config.ry} hosts=${hosts.size} " +
        "hits=$hits moves=$moves attachHits=$attachHits nativeLayoutHits=$nativeLayoutHits preferenceReads=$preferenceReads " +
        "${Os7LockShortcutSettings.KEY_SIZE_PERCENT}=${config.sizePercent} scaleWrites=$scaleWrites lastScale=$lastScale " +
        "sizePolicy=shortcut-scale-writes scalePreDraw=false scaleSetters=${scaleSetters.size} scaleSetterFailure=$scaleSetterFailure " +
        "animatorHook=$animatorHook directScaleOverrides=$directScaleOverrides animatedScaleOverrides=$animatedScaleOverrides " +
        "confirmations=$confirmations preferenceSource=$preferenceSource last=$last inputRoute=native renderVerified=false"
}
