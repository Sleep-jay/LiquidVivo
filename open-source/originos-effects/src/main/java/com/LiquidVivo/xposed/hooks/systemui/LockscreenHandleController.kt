package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.content.SharedPreferences
import android.app.WallpaperManager
import android.app.WallpaperColors
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Draws a gesture affordance without participating in lockscreen input dispatch. */
object LockscreenHandleController {
    const val KEY_ENABLED = "lockscreen_gesture_handle_enabled"
    private val main = Handler(Looper.getMainLooper())
    private val roots = WeakHashMap<ViewGroup, Boolean>()
    private val hosts = WeakHashMap<ViewGroup, WeakReference<View>>()
    private val dragStartY = WeakHashMap<ViewGroup, Float>()
    private val handles = mutableListOf<XposedInterface.HookHandle>()
    private var manager = WeakReference<Any>(null)
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var enabled = false
    private var faulted = false
    private var stage = "not-initialized"
    private var last = "not-hit"
    private var version = "unknown"
    private var updates = 0L
    private var layouts = 0L
    private val lifecycleRefreshPending = AtomicBoolean(false)
    @Volatile private var lifecycleSource = "none"
    private var lifecycleRefreshes = 0L
    private var hides = 0L
    private var lastHide = "none"
    private var overlayReattachments = 0L
    private var visualDragStarts = 0L
    private var visualDragMoves = 0L
    private var bouncerDragHolds = 0L
    private var settledDrags = 0L
    private var failures = 0L
    private var colorSource = "not-read"
    private var colorUpdatedAt = -1000L
    private var colorIntensity = 0f
    private var api: Native? = null
    private val layoutListener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        (view as? ViewGroup)?.let { root -> runCatching { layouts++; sync(root) }.onFailure(::fail) }
    }
    private class Native(loader: ClassLoader) {
        val os7 = com.LiquidVivo.xposed.OriginOsCompatibility.isOs7
        val managerClass = Class.forName("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager", false, loader)
        val rootClass = Class.forName("com.android.systemui.shade.NotificationShadeWindowView", false, loader)
        val stateClass = Class.forName("com.android.systemui.statusbar.policy.KeyguardStateControllerImpl", false, loader)
        val handleClass = Class.forName("com.android.systemui.navigationbar.gestural.NavigationHandle", false, loader)
        val context = managerClass.getDeclaredField("mContext").apply { isAccessible = true }
        val state = managerClass.getDeclaredField("mKeyguardStateController").apply { isAccessible = true }
        val dozing = managerClass.getDeclaredField("mDozing").apply { isAccessible = true; require(type == Boolean::class.javaPrimitiveType) }
        val screenOff = managerClass.getDeclaredField("mScreenOffAnimationPlaying").apply { isAccessible = true; require(type == Boolean::class.javaPrimitiveType) }
        val showing = stateClass.getDeclaredField("mShowing").apply { isAccessible = true; require(type == Boolean::class.javaPrimitiveType) }
        val occluded = stateClass.getDeclaredField("mOccluded").apply { isAccessible = true; require(type == Boolean::class.javaPrimitiveType) }
        val gestural = managerClass.getDeclaredField("mGesturalNav").apply { isAccessible = true; require(type == Boolean::class.javaPrimitiveType) }
        val aod = runCatching { exact(managerClass, "isInVivoAod", Boolean::class.javaPrimitiveType!!) }.getOrNull()
        val bouncer = exact(managerClass, if (os7) "isBouncerShowing\$1" else "isBouncerShowing", Boolean::class.javaPrimitiveType!!)
        val bouncerTransit = if (os7) exact(managerClass, "isPrimaryBouncerInTransit", Boolean::class.javaPrimitiveType!!) else null
        val alternate = if (os7) managerClass.getDeclaredField("mAlternateBouncerInteractor").apply { isAccessible = true } else null
        val alternateVisible = alternate?.let { exact(it.type, "isVisibleState", Boolean::class.javaPrimitiveType!!) }
        val update = exact(managerClass, "updateStates", Void.TYPE)
        val screenObserver = if (os7) runCatching {
            Class.forName("com.android.systemui.statusbar.phone.CentralSurfacesImpl\$11", false, loader)
        }.getOrNull() else null
        val screenOn = screenObserver?.let { runCatching { exact(it, "onScreenTurnedOn", Void.TYPE) }.getOrNull() }
        val screenOffComplete = screenObserver?.let { runCatching { exact(it, "onScreenTurnedOff", Void.TYPE) }.getOrNull() }
        val stateChanged = if (os7) runCatching {
            exact(stateClass, "notifyKeyguardState", Void.TYPE,
                Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
        }.getOrNull() else null
        val foldAodChanged = if (os7) runCatching {
            exact(managerClass, "onFoldToAodAnimationChanged", Void.TYPE)
        }.getOrNull() else null
        val layout = if (os7) exact(rootClass, "onAttachedToWindow", Void.TYPE) else
            exact(rootClass, "onLayout", Void.TYPE, Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        val relayout = if (os7) exact(rootClass, "onMeasure", Void.TYPE, Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!) else null
        val dispatch = exact(rootClass, "dispatchTouchEvent", Boolean::class.javaPrimitiveType!!, MotionEvent::class.java)
        val detach = exact(rootClass, "onDetachedFromWindow", Void.TYPE)
        val constructor = handleClass.getDeclaredConstructor(Context::class.java, AttributeSet::class.java).apply { isAccessible = true }
        val intensity = exact(handleClass, "setDarkIntensity", Void.TYPE, Float::class.javaPrimitiveType!!)
        init {
            require(ViewGroup::class.java.isAssignableFrom(rootClass)); require(View::class.java.isAssignableFrom(handleClass))
            aod?.let { require(java.lang.reflect.Modifier.isStatic(it.modifiers)) }
        }
    }
    private fun exact(type: Class<*>, name: String, result: Class<*>, vararg args: Class<*>): Method =
        type.getDeclaredMethod(name, *args).apply { require(returnType == result); isAccessible = true }

    fun install(module: HookEntry, loader: ClassLoader) {
        if (handles.isNotEmpty()) return
        stage = "resolving"
        try {
            val n = Native(loader); api = n
            fun read() { enabled = module.hookedPrefs.getBoolean(KEY_ENABLED, false) }
            read()
            handles += module.hook(n.update).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    manager = WeakReference<Any>(chain.thisObject)
                    val ctx = n.context.get(chain.thisObject) as Context
                    if (version == "unknown") version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
                    updates++; refresh()
                }.onFailure(::fail)
                result
            }
            for ((method, source) in listOf(n.screenOn to "screen-turned-on", n.screenOffComplete to "screen-turned-off")) {
                if (method == null) continue
                handles += module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    requestLifecycleRefresh(source)
                    result
                }
            }
            n.stateChanged?.let { method ->
                handles += module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val owner = manager.get() ?: return@runCatching
                        if (n.state.get(owner) === chain.thisObject) requestLifecycleRefresh("keyguard-state")
                    }.onFailure(::fail)
                    result
                }
            }
            n.foldAodChanged?.let { method ->
                handles += module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    if (manager.get() === chain.thisObject) requestLifecycleRefresh("fold-aod-animation")
                    result
                }
            }
            handles += module.hook(n.layout).intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val root = chain.thisObject as ViewGroup
                    if (roots.size < 4 || roots.containsKey(root)) {
                        if (n.os7 && !roots.containsKey(root)) root.addOnLayoutChangeListener(layoutListener)
                        roots[root] = true
                        layouts++
                        sync(root)
                    }
                }.onFailure(::fail)
                result
            }
            n.relayout?.let { method ->
                handles += module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val root = chain.thisObject as? ViewGroup
                    if (root != null && root.isAttachedToWindow && !roots.containsKey(root) && roots.size < 4) {
                        runCatching {
                            root.addOnLayoutChangeListener(layoutListener)
                            roots[root] = true
                        }.onFailure(::fail)
                    }
                    result
                }
            }
            handles += module.hook(n.dispatch).intercept { chain ->
                val root = chain.thisObject as? ViewGroup ?: return@intercept chain.proceed()
                val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
                val action = event.actionMasked
                val endsDrag = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                    action == MotionEvent.ACTION_POINTER_DOWN
                runCatching {
                    observeDrag(root, event)
                    if (endsDrag && !n.os7) finishDrag(root)
                }.onFailure(::fail)
                // Preserve the original event and its native dispatch result.
                try {
                    chain.proceed()
                } finally {
                    if (endsDrag && n.os7) runCatching {
                        if (finishDrag(root)) {
                            settledDrags++
                            requestLifecycleRefresh("drag-settled")
                        }
                    }.onFailure(::fail)
                }
            }
            handles += module.hook(n.detach).intercept { chain ->
                runCatching {
                    val root = chain.thisObject as ViewGroup
                    if (n.os7) root.removeOnLayoutChangeListener(layoutListener)
                    remove(root)
                    roots.remove(root)
                }.onFailure(::fail)
                chain.proceed()
            }
            listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == KEY_ENABLED) main.post {
                    runCatching { read(); refresh() }.onFailure(::fail)
                }
            }.also { module.hookedPrefs.registerOnSharedPreferenceChangeListener(it) }
            stage = "installed"
            DiagnosticRecorder.record("lockscreen-handle-install", "[lockscreenHandle] ${diagnosticState()}")
        } catch (error: Throwable) {
            handles.forEach { runCatching { it.unhook() } }; handles.clear()
            listener?.let { runCatching { module.hookedPrefs.unregisterOnSharedPreferenceChangeListener(it) } }; listener = null
            fail(error); stage = "unavailable-native"
        }
    }
    private fun blockedBy(requireHandleEnabled: Boolean = true): String? {
        if (faulted) return "faulted-native"
        if (requireHandleEnabled && !enabled) return "disabled"
        val n = api ?: return "waiting-native"
        val owner = manager.get() ?: return "waiting-manager"
        val ctx = n.context.get(owner) as Context
        val state = n.state.get(owner)
        return when {
            ctx.getSystemService(PowerManager::class.java)?.isInteractive != true -> "screen-not-interactive"
            !n.stateClass.isInstance(state) -> "keyguard-state-unavailable"
            !n.showing.getBoolean(state) -> "keyguard-not-showing"
            n.occluded.getBoolean(state) -> "keyguard-occluded"
            n.dozing.getBoolean(owner) -> "dozing"
            n.screenOff.getBoolean(owner) -> "screen-off-animation"
            n.aod?.invoke(null) == true -> "aod"
            !n.gestural.getBoolean(owner) -> "not-gestural-navigation"
            n.alternateVisible?.invoke(n.alternate?.get(owner)) == true -> "bouncer-visible"
            // OS7's isFullyShowing also checks showingSoon. Test the native
            // transition flag first so it does not masquerade as a password page.
            n.bouncerTransit?.invoke(owner) == true -> "bouncer-transition"
            n.bouncer.invoke(owner) != false -> "bouncer-visible"
            else -> null
        }
    }
    fun nativeShortcutScene(): Boolean? = if (api == null || manager.get() == null || faulted) null else runCatching { blockedBy(false) == null }.getOrNull()
    private fun requestLifecycleRefresh(source: String) {
        lifecycleSource = source
        if (!lifecycleRefreshPending.compareAndSet(false, true)) return
        if (!main.post {
            lifecycleRefreshPending.set(false)
            lifecycleRefreshes++
            runCatching { refresh() }.onFailure(::fail)
            DiagnosticRecorder.record("lockscreen-handle-lifecycle", "[lockscreenHandle] ${diagnosticState()}")
        }) lifecycleRefreshPending.set(false)
    }
    private fun refresh() { roots.keys.toList().forEach(::sync) }
    private fun sync(root: ViewGroup) {
        val blocked = when {
            !root.isAttachedToWindow -> "root-detached"
            root.display?.displayId != 0 -> "not-default-display"
            else -> blockedBy()
        }
        val holdForDrag = blocked == "bouncer-transition" && dragStartY.containsKey(root) && hosts[root]?.get() != null
        if (blocked != null && !holdForDrag) {
            last = blocked
            if (hosts.containsKey(root)) {
                remove(root)
                hides++
                lastHide = blocked
                DiagnosticRecorder.record("lockscreen-handle-hide", "[lockscreenHandle] ${diagnosticState()}")
            }
            return
        }
        val n = api ?: return
        var handle = hosts[root]?.get()
        if (n.os7 && handle != null && handle.parent == null) {
            root.overlay.add(handle)
            overlayReattachments++
        }
        if (handle == null) {
            if (hosts.size >= 4) { last = "host-budget"; return }
            handle = n.constructor.newInstance(root.context, null) as View
            handle.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // ViewOverlay draws above the lockscreen but is outside its input hierarchy.
            root.overlay.add(handle)
            hosts[root] = WeakReference(handle)
        }
        val density = root.resources.displayMetrics.density
        val width = (140 * density).toInt().coerceAtMost(root.width)
        val height = (48 * density).toInt().coerceAtMost(root.height)
        if (width <= 0 || height <= 0) { remove(root); last = "waiting-layout"; return }
        val left = (root.width - width) / 2
        if (!n.os7 || handle.left != left || handle.bottom != root.height || handle.width != width || handle.height != height) {
            handle.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            handle.layout(left, root.height - height, left + width, root.height)
            handle.invalidate()
        }
        n.intensity.invoke(handle, wallpaperIntensity(root.context))
        if (holdForDrag) bouncerDragHolds++
        last = if (holdForDrag) "kept-during-bouncer-drag" else "native-handle-visual-overlay-laid-out"
        DiagnosticRecorder.record("lockscreen-handle-layout", "[lockscreenHandle] ${diagnosticState()}")
    }
    private fun wallpaperIntensity(context: Context): Float {
        val now = SystemClock.uptimeMillis()
        if (now - colorUpdatedAt < 1000) return colorIntensity
        colorUpdatedAt = now
        // Wallpaper hints are independent of the app theme. No bitmap read/capture.
        val colors = runCatching { context.getSystemService(WallpaperManager::class.java)
            ?.getWallpaperColors(WallpaperManager.FLAG_LOCK) }.getOrNull()
        colorIntensity = if (colors != null && colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT != 0) 1f else 0f
        colorSource = if (colors == null) "native-light-fallback" else "lock-wallpaper-hints"
        return colorIntensity
    }
    private fun observeDrag(root: ViewGroup, event: MotionEvent) {
        val handle = hosts[root]?.get() ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY.remove(root)
                handle.translationY = 0f
                if (event.pointerCount == 1 && event.x >= handle.left && event.x < handle.right &&
                    event.y >= handle.top && event.y < handle.bottom) {
                    dragStartY[root] = event.rawY
                    visualDragStarts++
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val startY = dragStartY[root] ?: return
                val maxLift = 96f * root.resources.displayMetrics.density
                handle.translationY = (event.rawY - startY).coerceIn(-maxLift, 0f)
                visualDragMoves++
            }
        }
    }

    private fun finishDrag(root: ViewGroup): Boolean {
        if (dragStartY.remove(root) == null) return false
        hosts[root]?.get()?.translationY = 0f
        return true
    }

    private fun remove(root: ViewGroup) {
        dragStartY.remove(root)
        hosts.remove(root)?.get()?.let { root.overlay.remove(it) }
    }
    private fun fail(error: Throwable) {
        faulted = true; stage = "faulted-native"; failures++; last = "native-fallback:${error.javaClass.simpleName}:${error.message?.take(160)}"
        DiagnosticRecorder.record("lockscreen-handle-failed", "[lockscreenHandle] ${diagnosticState()}")
        hosts.keys.toList().forEach { runCatching { remove(it) } }
    }
    fun diagnosticState() = "key=$KEY_ENABLED configured=$enabled target=com.android.systemui version=$version stage=$stage faulted=$faulted updates=$updates layouts=$layouts hosts=${hosts.size} inputRoute=native-lockscreen screenOnSite=${api?.screenOn != null} screenOffSite=${api?.screenOffComplete != null} keyguardStateSite=${api?.stateChanged != null} foldAodSite=${api?.foldAodChanged != null} lifecycleSource=$lifecycleSource lifecycleRefreshes=$lifecycleRefreshes hides=$hides lastHide=$lastHide overlayReattachments=$overlayReattachments visualDragStarts=$visualDragStarts visualDragMoves=$visualDragMoves bouncerDragHolds=$bouncerDragHolds settledDrags=$settledDrags colorSource=$colorSource darkIntensity=$colorIntensity failures=$failures last=$last renderVerified=false"
}
