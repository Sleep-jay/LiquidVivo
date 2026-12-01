package com.LiquidVivo.xposed.hooks.systemui

import android.content.SharedPreferences
import android.graphics.*
import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.ClockGlyphGlass
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/** Move the real shortcut View; its icon, annulus and normal View hit coordinates share the transform. */
object LockShortcutGlassController {
    const val ENABLED = "lock_shortcut_rings_enabled"
    const val MIRROR = "lock_shortcut_rings_mirror"
    const val LX = "lock_shortcut_ring_left_x"
    const val LY = "lock_shortcut_ring_left_y"
    const val RX = "lock_shortcut_ring_right_x"
    const val RY = "lock_shortcut_ring_right_y"
    const val DIAMETER = "lock_shortcut_glass_diameter_dp"
    const val BLUR = "lock_shortcut_glass_blur_px"
    const val DEFAULT_BLUR = 0
    const val MAX_BLUR = 80
    const val DEFAULT_DIAMETER = 56
    const val MIN_DIAMETER = 32
    const val MAX_DIAMETER = 96
    val keys = setOf(ENABLED, MIRROR, LX, LY, RX, RY, DIAMETER, BLUR)
    private val hosts = WeakHashMap<View, Boolean>()
    private data class Position(var nativeX: Float, var nativeY: Float)
    private val rings = WeakHashMap<View, android.graphics.drawable.Drawable>()
    private val overlayParents = WeakHashMap<View, java.lang.ref.WeakReference<View>>()
    private val observers = WeakHashMap<View, android.view.ViewTreeObserver.OnPreDrawListener>()
    private val positions = WeakHashMap<View, Position>()
    private var positioning = false
    private var moves = 0L
    private val pendingRetries = WeakHashMap<View, Int>()
    private fun updatePosition(view: View, left: Boolean) {
        val state = positions.getOrPut(view) {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    positions.remove(v)?.let { saved ->
                        positioning = true
                        try { v.translationX = saved.nativeX; v.translationY = saved.nativeY }
                        finally { positioning = false }
                    }
                    rings.remove(v)?.let { ring -> overlayParents.remove(v)?.get()?.overlay?.remove(ring) }
                    observers.remove(v)?.let { if (v.viewTreeObserver.isAlive) v.viewTreeObserver.removeOnPreDrawListener(it) }
                    pendingRetries.remove(v)
                    hostStates.remove(v)
                    hosts.remove(v)
                    ClockGlyphGlass.release(v)
                    (v as? android.widget.ImageView)?.let { com.example.liquidglass.ShortcutDiscIcon.release(it) }
                    v.removeOnAttachStateChangeListener(this)
                }
            })
            Position(view.translationX, view.translationY)
        }
        val active = flag(ENABLED, false)
        val mirror = flag(MIRROR, true)
        val x = if (active) offset(if (left || mirror) LX else RX) * (if (!left && mirror) -1 else 1) else 0
        val y = if (active) offset(if (left || mirror) LY else RY) else 0
        positioning = true
        try {
            val targetX = state.nativeX + x
            val targetY = state.nativeY + y
            if (view.translationX != targetX || view.translationY != targetY) {
                view.translationX = targetX; view.translationY = targetY; moves++
            }
        } finally { positioning = false }
    }
    private fun refreshHosts() {
        hosts.entries.toList().forEach { (view, left) ->
            updatePosition(view, left)
            mountRing(view)
            rings[view]?.invalidateSelf()
            pendingRetries.remove(view)
            ClockGlyphGlass.release(view)
            view.invalidate()
        }
    }
    private var prefs: SharedPreferences? = null
    private var installed = false
    private var hits = 0L
    private var submitted = 0L
    private var last = "not-initialized"
    private val hostStates = WeakHashMap<View, String>()
    private fun report(view: View) {
        var node = view.parent as? View
        val ancestors = ArrayList<String>(6)
        repeat(6) { node?.let { current -> ancestors.add("${current.javaClass.simpleName}:${current.alpha}/${current.visibility}"); node = current.parent as? View } }
        if (hostStates.size < 4 || view in hostStates) hostStates[view] = "id=${LockScreenResourceNames.entry(view)},size=${view.width}x${view.height},alpha=${view.alpha},visible=${view.visibility},ancestors=${ancestors.joinToString(">")},state=$last"
        // Sleep draws must not consume the small quota needed for the first successful wake draw.
        val phase = when { last.contains("submitted") -> "submitted"; last.contains("pending") -> "pending"; last.contains("hidden") -> "hidden"; last.contains("inactive") -> "inactive"; else -> "failed" }
        DiagnosticRecorder.record("shortcut-ring-${LockScreenResourceNames.entry(view)}-$phase", "[shortcutGlass] " + diagnosticState() + " renderer={" + ClockGlyphGlass.diagnosticState() + "}")
    }
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private fun side(view: View): Boolean? {
        val id = LockScreenResourceNames.entry(view)
        val left = when (id) { "left_button", "left_shortcut" -> true; "right_button", "right_shortcut" -> false;
            "start_button" -> view.layoutDirection != View.LAYOUT_DIRECTION_RTL
            "end_button" -> view.layoutDirection == View.LAYOUT_DIRECTION_RTL; else -> return null }
        var parent = view.parent as? View
        repeat(10) {
            val node = parent ?: return null
            if (node.javaClass.simpleName.contains("Keyguard", true) || LockScreenResourceNames.entry(node) in setOf("keyguard_bottom_area", "keyguard_os5", "vivo_keyguard_view_container")) return left
            parent = node.parent as? View
        }
        return null
    }
    private val live = HashMap<String, Int>()
    fun applyLivePreference(key: String, value: Int) {
        if (key !in keys) return
        live[key] = value
        refreshHosts()
    }
    private fun flag(key: String, default: Boolean) = live[key]?.let { it != 0 } ?: prefs?.getBoolean(key, default) ?: default
    private fun diameter() = (live[DIAMETER] ?: prefs?.getInt(DIAMETER, DEFAULT_DIAMETER) ?: DEFAULT_DIAMETER).coerceIn(MIN_DIAMETER, MAX_DIAMETER)
    private fun blur() = (live[BLUR] ?: prefs?.getInt(BLUR, DEFAULT_BLUR) ?: DEFAULT_BLUR).coerceIn(0, MAX_BLUR)
    private fun offset(key: String) = (live[key] ?: prefs?.getInt(key, 0) ?: 0).coerceIn(-320, 320)
    fun install(module: HookEntry) {
        if (installed) return
        prefs = module.hookedPrefs
        LockscreenGlassLifecycle.listenShortcut {
            hosts.keys.toList().forEach { host ->
                pendingRetries.remove(host)
                rings[host]?.invalidateSelf()
                host.postInvalidateOnAnimation()
            }
        }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in keys) android.os.Handler(Looper.getMainLooper()).post {
                live.remove(key)
                refreshHosts()
            }
        }.also { module.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
        // Journal the ROM animation translation and add our offset exactly once.
        for (name in listOf("setTranslationX", "setTranslationY")) {
            module.hook(View::class.java.getDeclaredMethod(name, Float::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View ?: return chain.proceed()
                    if (positioning || Looper.myLooper() != Looper.getMainLooper()) return chain.proceed()
                    val state = positions[view] ?: return chain.proceed()
                    val left = hosts[view] ?: return chain.proceed()
                    val value = chain.args[0] as Float
                    if (name == "setTranslationX") state.nativeX = value else state.nativeY = value
                    val mirror = flag(MIRROR, true)
                    val delta = if (!flag(ENABLED, false)) 0 else if (name == "setTranslationX")
                        offset(if (left || mirror) LX else RX) * (if (!left && mirror) -1 else 1)
                        else offset(if (left || mirror) LY else RY)
                    return chain.proceed(arrayOf<Any?>(value + delta))
                }
            })
        }
        // Layout/attachment discovers idle buttons too, before any shortcut gesture occurs.
        for (method in listOf(
            View::class.java.getDeclaredMethod("layout", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType),
            View::class.java.getDeclaredMethod("onAttachedToWindow"),
            View::class.java.getDeclaredMethod("draw", Canvas::class.java)
        )) module.hook(method).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return result
                if (Looper.myLooper() != Looper.getMainLooper()) return result
                runCatching {
                    if (method.name != "draw" && LockShortcutScene.notePanel(view)) {
                        // Lazy QS content can attach during this very gesture; do not wait for
                        // periodic structural discovery before clearing the shortcut display list.
                        rings.values.toList().forEach { it.invalidateSelf() }
                    }
                    val left = side(view) ?: return@runCatching
                    if (view !in hosts && hosts.size >= 4) return@runCatching
                    hosts[view] = left
                    hits++
                    updatePosition(view, left)
                    mountRing(view)
                }.onFailure { last = "mount-failed:${it.javaClass.simpleName}" }
                return result
            }
        })
        installed = true
        last = "initialized:no-match"
    }
    private fun mountRing(view: View) {
        if (!flag(ENABLED, false)) {
            rings.remove(view)?.let { ring -> overlayParents.remove(view)?.get()?.overlay?.remove(ring) }
            observers.remove(view)?.let { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(it) }
            return
        }
        if (view.width <= 0 || view.height <= 0) return
        // Stay above the shortcut's private fade, but below native charging/modal siblings
        // added to the window root. A window-root overlay would incorrectly cover them.
        val parent = LockShortcutScene.contentOwner(view) ?: return
        if (overlayParents[view]?.get()?.let { it !== parent } == true) {
            rings.remove(view)?.let { old -> overlayParents.remove(view)?.get()?.overlay?.remove(old) }
            observers.remove(view)?.let { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(it) }
        }
        val reference = java.lang.ref.WeakReference(view)
        val parentReference = java.lang.ref.WeakReference(parent)
        val drawable = rings.getOrPut(view) {
            object : android.graphics.drawable.Drawable() {
                override fun draw(canvas: Canvas) {
                    val host = reference.get() ?: return
                    val owner = parentReference.get() ?: return
                    if (!host.isAttachedToWindow || !flag(ENABLED, false)) return
                    if (!host.isShown) { last = "idle-ring:hidden-native"; report(host); return }
                    val parentGlobal = Matrix(); owner.transformMatrixToGlobal(parentGlobal)
                    val inverse = Matrix()
                    if (!parentGlobal.invert(inverse)) return
                    // Track the button centre, but never stretch a circular annulus with its animation.
                    val screen = com.example.liquidglass.ShortcutRingGeometry.screenFrame(host)
                    val local = Matrix().apply { setConcat(inverse, screen) }
                    val count = canvas.save()
                    try { canvas.concat(local); drawRing(host, canvas, screen) } finally { canvas.restoreToCount(count) }
                }
                override fun setAlpha(alpha: Int) = Unit
                override fun setColorFilter(filter: ColorFilter?) = Unit
                @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
            }.also { parent.overlay.add(it); overlayParents[view] = parentReference }
        }
        drawable.setBounds(0, 0, parent.width, parent.height)
        if (view !in observers) {
            val previous = FloatArray(9) { Float.NaN }
            var wasActive = false
            var wasShown = false
            val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                reference.get()?.let { host ->
                    if (host.isAttachedToWindow && flag(ENABLED, false)) {
                        val values = FloatArray(9)
                        val matrix = Matrix(); host.transformMatrixToGlobal(matrix); matrix.getValues(values)
                        val active = LockscreenGlassLifecycle.allowsShortcut(host) && LockShortcutScene.allows(host)
                        val shown = host.isShown
                        val ring = rings[host]
                        parentReference.get()?.let { owner -> ring?.setBounds(0, 0, owner.width, owner.height) }
                        if (!values.contentEquals(previous) || active != wasActive || shown != wasShown) {
                            values.copyInto(previous); wasActive = active; wasShown = shown; ring?.invalidateSelf()
                        }
                    }
                }
                true
            }
            observers[view] = listener
            view.viewTreeObserver.addOnPreDrawListener(listener)
        }
    }
    private fun drawRing(view: View, canvas: Canvas, localToScreen: Matrix) {
        if (!LockShortcutScene.allows(view)) {
            last = "idle-disc:hidden-scene"; report(view); return
        }
        val awake = LockscreenGlassLifecycle.allowsShortcut(view)
        if (!flag(ENABLED, false) || !canvas.isHardwareAccelerated || !awake) {
            last = "idle-ring:inactive-or-software:hw=${canvas.isHardwareAccelerated},shortcutActive=$awake"
            report(view); return
        }
        val save = canvas.save()
        try {
            val density = view.resources.displayMetrics.density
            val radius = diameter() * density / 2f
            // A larger plate needs its own viewport; the native button remains its original size.
            val planeWidth = maxOf(view.width, kotlin.math.ceil(radius * 2f + 4f).toInt())
            val planeHeight = maxOf(view.height, kotlin.math.ceil(radius * 2f + 4f).toInt())
            val shiftX = (view.width - planeWidth) / 2f
            val shiftY = (view.height - planeHeight) / 2f
            if (radius < 4f * density) { last = "idle-ring:small-host"; return }
            val cx = planeWidth / 2f; val cy = planeHeight / 2f
            val bounds = RectF(cx-radius, cy-radius, cx+radius, cy+radius)
            // The complete disc samples wallpaper. Redraw only the existing ImageView icon over it;
            // never replay the themed background or mutate native Drawable/animation state.
            val iconHost = view as? android.widget.ImageView
            if (iconHost?.drawable == null) { last = "idle-disc:unsupported-icon-host:${view.javaClass.simpleName}"; return }
            val submittedPlate = canvas.save()
            val session = try {
                canvas.translate(shiftX, shiftY)
                val mapping = Matrix(localToScreen).apply { preTranslate(shiftX, shiftY) }
                ClockGlyphGlass.prepareMapped(view, canvas, 80, null,
                    floatArrayOf(5f,bounds.left,bounds.top,bounds.right,bounds.bottom,0f), mapping,
                    planeWidth, planeHeight, shortcutBlurRadius = blur().toFloat())?.also { it.finish() }
                    ?.let { prepared -> prepared to prepared.draw(canvas, false) }
            } finally { canvas.restoreToCount(submittedPlate) }
            if (session == null) {
                last = "idle-ring:pending-source"
                val attempts = pendingRetries[view] ?: 0
                if (attempts < 6) {
                    pendingRetries[view] = attempts + 1
                    val reference = java.lang.ref.WeakReference(view)
                    view.postDelayed({ reference.get()?.let { host ->
                        if (host.isAttachedToWindow && flag(ENABLED, false)) rings[host]?.invalidateSelf()
                    } }, 150L)
                }
                return
            }
            pendingRetries.remove(view)
            if (session.second) {
                val delta = com.example.liquidglass.ShortcutDiscIcon.draw(iconHost, canvas)
                submitted++; last = "idle-disc:submitted diameterDp=${diameter()} radiusPx=$radius viewport=${planeWidth}x$planeHeight icon=native-drawable iconCenter=geometric-visible-bounds dx=${delta[0]} dy=${delta[1]} measure=${com.example.liquidglass.ShortcutDiscIcon.last}"
            } else last = "idle-disc:submit-failed"
        } catch (error: Exception) { last = "idle-ring:failed:${error.javaClass.simpleName}" }
        finally { canvas.restoreToCount(save); report(view) }
    }
    fun diagnosticState() = "installed=$installed process=${android.app.Application.getProcessName()} version=${com.LiquidVivo.BuildConfig.VERSION_CODE} enabled=${flag(ENABLED,false)} mirror=${flag(MIRROR,true)} leftX=${offset(LX)} leftY=${offset(LY)} rightX=${offset(RX)} rightY=${offset(RY)} ringOptics=full-disc-broad-inward-shoulder-v8 ringWake=interactive-display-on ringMount=keyguard-content-overlay-screen-disc-v8 blurKey=$BLUR blurPx=${blur()} blurRangePx=0..$MAX_BLUR diameterKey=$DIAMETER diameterDp=${diameter()} diameterRangeDp=$MIN_DIAMETER..$MAX_DIAMETER offsetRangePx=320 overlays=${rings.size} targetPolicy=observed-shortcut-start-end-v2 mirrorPolicy=bidirectional-settings-v2 hits=$hits submitted=$submitted hosts=${hosts.size} last=$last offsets=real-shortcut-view nativeHitTargets=view-transform moves=$moves positionJournal=${positions.size} displayVerified=false ${LockShortcutScene.diagnosticState()} hostStates=${hostStates.values.joinToString("|")}"
}
