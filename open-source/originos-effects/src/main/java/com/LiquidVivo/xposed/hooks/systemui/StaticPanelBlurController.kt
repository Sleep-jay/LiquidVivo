package com.LiquidVivo.xposed.hooks.systemui

import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Bind only the renderer actually owned by a native static panel background.
 * No renderer replacement, bitmap access, timer, or global blur override. */
internal object StaticPanelBlurController {
    private data class Binding(val method: Method, val container: java.lang.ref.WeakReference<View>, var original: Int? = null)
    private val renderers = WeakHashMap<View, Binding>()
    private val hooked = HashSet<Method>()
    private val replaying = ThreadLocal.withInitial { false }
    private var state = "not-installed"
    private var hits = 0L
    private var submissions = 0L
    private var failures = 0L
    private var last = "not-hit"
    private var bindingRoute = "not-hit"
    private var scale: (View) -> Float? = { null }
    private lateinit var hook: (java.lang.reflect.Executable) -> XposedInterface.HookBuilder

    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            val current = type
            val member = try { current.getDeclaredField(name) }
                catch (_: NoSuchFieldException) { type = current.superclass; continue }
            member.isAccessible = true
            return member.get(owner)
        }
        return null
    }

    fun install(module: HookEntry, loader: ClassLoader,
        hookFactory: (java.lang.reflect.Executable) -> XposedInterface.HookBuilder,
        selectedScale: (View) -> Float?) {
        if (state != "not-installed") return
        scale = selectedScale
        hook = hookFactory
        runCatching {
            val ownerClass = loader.loadClass("com.vivo.systemui.statusbar.panel.background.VivoStaticBlurBg")
            val update = ownerClass.getDeclaredMethod("updateBgViewAlpha", java.lang.Float.TYPE)
            check(!Modifier.isStatic(update.modifiers) && update.returnType == java.lang.Void.TYPE)
            hook(update).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    // Capture before native update: asynchronous render-ready may submit next.
                    runCatching { chain.thisObject?.let { bind(module, it) } }
                        .onFailure { failed(it) }
                    val result = chain.proceed()
                    runCatching { chain.thisObject?.let { bind(module, it) } }
                        .onFailure { failed(it) }
                    return result
                }
            })
            val constructor = ownerClass.getDeclaredConstructor(android.content.Context::class.java, android.view.ViewGroup::class.java)
            hook(constructor).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    runCatching { chain.thisObject?.let { bind(module, it) } }.onFailure { failed(it) }
                    return result
                }
            })
            state = "installed-awaiting-static-background"
        }.onFailure { state = "unavailable:${it.javaClass.simpleName}" }
    }

    private fun bind(module: HookEntry, owner: Any) {
        val container = (field(owner, "mContainer") as? View) ?: run {
            val parent = field(owner, "mParent") as? View
            val background = field(owner, "mStaticBlurView") as? View
            if (parent == null || background?.parent !== parent) {
                bindingRoute = "owner-container-unresolved"
                return
            }
            parent
        }
        val manager = field(owner, "mRenderViewManager") ?: return
        val unit = field(manager, "mRenderUnit") ?: run { bindingRoute = "awaiting-native-render-unit"; return }
        val renderer = field(unit, "mVivoBlurView") as? View ?: run { bindingRoute = "renderer-unavailable"; return }
        if (synchronized(renderers) { renderers.containsKey(renderer) }) return
        val method = renderer.javaClass.getMethod("setBlurRadius", Integer.TYPE)
        check(!Modifier.isStatic(method.modifiers) && method.returnType == java.lang.Void.TYPE)
        if (hooked.add(method)) {
            try {
                hook(method).intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val view = chain.thisObject as? View ?: return chain.proceed()
                        val binding = synchronized(renderers) { renderers[view] } ?: return chain.proceed()
                        val original = chain.args.firstOrNull() as? Int ?: return chain.proceed()
                        if (!replaying.get()) binding.original = original
                        val container = binding.container.get() ?: return chain.proceed()
                        val factor = runCatching { scale(container) }.getOrElse {
                            failed(it)
                            null
                        } ?: return chain.proceed()
                        if (!factor.isFinite() || original < 0) return chain.proceed()
                        // Native onRenderReady submits 25. Keep the verified 0..25
                        // range; do not exceed a RenderScript-compatible radius.
                        val applied = (original.coerceIn(0, 25) * factor.coerceIn(0f, 1f)).toInt()
                        val args = chain.args.toTypedArray()
                        args[0] = applied
                        hits++
                        val result = chain.proceed(args)
                        submissions++
                        last = "input=$original applied=$applied factor=$factor returned=true"
                        return result
                    }
                })
            } catch (error: Throwable) { hooked.remove(method); throw error }
        }
        synchronized(renderers) { renderers[renderer] = Binding(method, java.lang.ref.WeakReference(container)) }
        bindingRoute = "bound:${renderer.javaClass.simpleName}"
        state = "renderer-bound-awaiting-native-radius"
    }

    /** Config updates replay the last native input, never the already scaled value.
     * When disabled, the hook passes the original through to restore native blur. */
    fun refresh() {
        val entries = synchronized(renderers) { renderers.entries.map { it.key to it.value } }
        entries.forEach { (view, binding) ->
            val original = binding.original ?: return@forEach
            if (!view.isAttachedToWindow) return@forEach
            runCatching {
                replaying.set(true)
                try { binding.method.invoke(view, original) } finally { replaying.set(false) }
            }.onFailure { failed(it) }
        }
    }

    private fun failed(error: Throwable) {
        failures++
        last = "failure:${error.javaClass.simpleName}"
    }

    fun diagnosticState(): String =
        "route=$bindingRoute state=$state bindings=${synchronized(renderers) { renderers.size }} hits=$hits submissions=$submissions " +
            "failures=$failures range=0..25 above100=native-cap last={$last} renderVerified=false"
}
