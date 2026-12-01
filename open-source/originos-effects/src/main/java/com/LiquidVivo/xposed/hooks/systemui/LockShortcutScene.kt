package com.LiquidVivo.xposed.hooks.systemui

import android.app.KeyguardManager
import android.view.View
import com.example.liquidglass.ShortcutVisibilityPolicy
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Read verified boolean contracts on actual shortcut ancestors. Never write native lock state. */
internal object LockShortcutScene {
    private data class Access(val bouncer: Field?, val bouncerGetter: Method?, val going: Method, val fading: Method, val fullShade: Method?)
    private val access = WeakHashMap<Class<*>, Access?>()
    private var source = "not-resolved"
    private var last = "not-observed"
    private var checks = 0L
    private var skips = 0L
    private var panelSource = "not-observed"
    private var panelOpen = false
    private val panelMarkerIds = setOf("qs_tile_outer_container", "vivo_qs_detail_container", "header_label")
    private data class PanelProbe(var at: Long, val markers: List<java.lang.ref.WeakReference<View>>)
    private val panelProbes = WeakHashMap<View, PanelProbe>()
    fun notePanel(view: View): Boolean {
        if (!view.isAttachedToWindow || LockScreenResourceNames.entry(view) !in panelMarkerIds) return false
        val root = view.rootView
        val old = panelProbes[root]
        if (old?.markers?.any { it.get() === view } == true) return false
        val markers = old?.markers.orEmpty().filter { it.get()?.isAttachedToWindow == true }
        if (markers.size >= 16) return false
        if (panelProbes.size >= 4 && root !in panelProbes) panelProbes.clear()
        panelProbes[root] = PanelProbe(old?.at ?: android.os.SystemClock.uptimeMillis(), markers + java.lang.ref.WeakReference(view))
        return true
    }
    private fun visiblePanel(view: View): Boolean {
        val root = view.rootView
        val now = android.os.SystemClock.uptimeMillis()
        var probe = panelProbes[root]
        if (probe == null || now - probe.at >= 1000L || probe.markers.any { it.get()?.isAttachedToWindow == false }) {
            val queue = java.util.ArrayDeque<View>()
            val markers = ArrayList<java.lang.ref.WeakReference<View>>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited++ < 4096) {
                val node = queue.removeFirst()
                if (LockScreenResourceNames.entry(node) in panelMarkerIds) {
                    if (markers.size < 16) markers.add(java.lang.ref.WeakReference(node))
                }
                if (node is android.view.ViewGroup) for (i in 0 until node.childCount) queue.add(node.getChildAt(i))
            }
            probe = PanelProbe(now, markers)
            if (panelProbes.size >= 4) panelProbes.clear()
            panelProbes[root] = probe
        }
        val bounds = android.graphics.Rect()
        return probe.markers.any { reference ->
            val marker = reference.get() ?: return@any false
            if (!marker.isShown || marker.width <= 0 || marker.height <= 0 ||
                !marker.getGlobalVisibleRect(bounds) || bounds.isEmpty) return@any false
            var node: View? = marker
            var visible = true
            repeat(32) {
                val current = node ?: return@repeat
                if (current.alpha <= .01f || current.visibility != View.VISIBLE) visible = false
                node = current.parent as? View
            }
            visible
        }
    }
    private fun resolve(type: Class<*>): Access? {
        if (access.containsKey(type)) return access[type]
        fun boolMethod(name: String): Method? = runCatching {
            type.getMethod(name).takeIf { it.returnType == Boolean::class.javaPrimitiveType && it.parameterCount == 0 }
        }.getOrNull()
        val result = runCatching {
            val going = boolMethod("isKeyguardGoingAway") ?: return@runCatching null
            val fading = boolMethod("isKeyguardFadingAway") ?: return@runCatching null
            val getter = boolMethod("isBouncerShowing")
            var bouncer: Field? = null
            var current: Class<*>? = type
            repeat(6) {
                val owner = current ?: return@repeat
                if (bouncer == null) bouncer = runCatching { owner.getDeclaredField("mIsBouncerShowing")
                    .takeIf { it.type == Boolean::class.javaPrimitiveType }?.apply { isAccessible = true } }.getOrNull()
                current = owner.superclass
            }
            if (getter == null && bouncer == null) null else Access(bouncer, getter, going, fading, boolMethod("fullShadeExpand"))
        }.getOrNull()
        if (access.size < 64) access[type] = result
        return result
    }
    /** Content-layer owner stays below views added to the window root (for example charging UI). */
    fun contentOwner(view: View): View? {
        var current = view.parent as? View
        repeat(16) {
            val owner = current ?: return null
            if (resolve(owner.javaClass) != null ||
                LockScreenResourceNames.entry(owner) in setOf("keyguard_os5", "vivo_keyguard_view_container"))
                return owner.takeIf { it.isAttachedToWindow }
            current = owner.parent as? View
        }
        return null
    }
    fun allows(view: View): Boolean {
        checks++
        var current = view.parent as? View
        repeat(16) {
            val owner = current ?: return@repeat
            val adapter = resolve(owner.javaClass)
            if (adapter != null) {
                source = "${owner.javaClass.name}:bouncer-going-fading-bool"
                last = runCatching {
                    val bouncer = adapter.bouncerGetter?.invoke(owner) as? Boolean ?: adapter.bouncer!!.getBoolean(owner)
                    val locked = view.context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
                    // A generic shade fraction may already be 1 on the normal keyguard.
                    // Require actual QS/notification content visibility instead of treating that as open.
                    panelOpen = adapter.fullShade?.invoke(owner) == true || visiblePanel(view)
                    panelSource = "native-full-shade=${adapter.fullShade != null},visible-qs-notification-content"
                    ShortcutVisibilityPolicy.hiddenReason(view.isAttachedToWindow, view.isShown, locked, bouncer,
                        adapter.going.invoke(owner) == true, adapter.fading.invoke(owner) == true, panelOpen)
                }.getOrElse { "native-scene-read-failed:${it.javaClass.simpleName}" }
                if (last != "normal-lockscreen") skips++
                return last == "normal-lockscreen"
            }
            current = owner.parent as? View
        }
        val native = LockscreenHandleController.nativeShortcutScene()
        if (native != null) {
            source = "systemui-keyguard-manager"
            panelOpen = visiblePanel(view)
            panelSource = "visible-qs-notification-content"
            last = if (native && !panelOpen && view.isAttachedToWindow && view.isShown) "normal-lockscreen" else "hidden:native-manager-or-panel"
            if (last != "normal-lockscreen") skips++
            return last == "normal-lockscreen"
        }
        source = "no-compatible-native-scene-owner"
        last = "hidden:scene-unresolved"; skips++
        return false
    }
    fun diagnosticState() = "sceneSource=$source sceneLast=$last sceneChecks=$checks sceneSkips=$skips sceneClasses=${access.size} panelSource=$panelSource panelOpen=$panelOpen exitPolicy=native-state-before-draw-no-delay"
}
