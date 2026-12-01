package com.LiquidVivo.xposed.hooks.systemui

import android.view.View
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Scales the full-screen background tint shared by the control and notification centers. */
internal class Os7ControlBackdropTint(private val factor: () -> Float) {
    private companion object {
        const val NOTIFICATION_CENTER_PAGE = 1
        const val CONTROL_CENTER_PAGE = 2
    }

    private data class Scope(val owner: Any, val view: View)
    private data class Request(val method: Method, val args: List<Any?>, val opacitySlots: IntArray) {
        fun withOpacity(view: View, factor: Float): Array<Any?> = arrayOfNulls<Any>(args.size + 1).apply {
            this[0] = view
            for (index in args.indices) this[index + 1] = args[index]
            for (slot in opacitySlots) this[slot + 1] = (args[slot] as Float) * factor
        }

        fun opacity() = opacitySlots.joinToString(",") { args[it].toString() }
    }

    private data class Backdrop(val container: Field, val active: Field, val requests: Map<Method, Request>)
    private data class SharedRequest(val method: Method, val args: List<Any?>, val slots: IntArray) {
        fun scaled(factor: Float) = args.toTypedArray().apply {
            for (index in slots) this[index] = (args[index] as Float) * factor
        }
    }
    private data class SharedBackdrop(
        val container: Field,
        val active: Field,
        val currentBackground: Field,
        val requests: MutableMap<Method, SharedRequest> = linkedMapOf(),
    )
    private val scope = ThreadLocal<Scope>()
    private val sharedScope = ThreadLocal<Scope>()
    private val backdrops = WeakHashMap<Any, Backdrop>()
    private val sharedBackdrops = WeakHashMap<Any, SharedBackdrop>()
    private val installed = HashSet<Class<*>>()
    @Volatile private var hooks = "not-installed"
    @Volatile private var lastMask = "not-hit"
    @Volatile private var lastDarken = "not-hit"
    @Volatile private var replay = "not-requested"
    @Volatile private var sharedHooks = "not-installed"
    @Volatile private var sharedPage: Int? = null
    @Volatile private var sharedMask = "not-hit"
    @Volatile private var sharedDarken = "not-hit"
    @Volatile private var sharedReplay = "not-requested"

    fun installShared(
        loader: ClassLoader,
        owner: Class<*>,
        container: Field,
        hook: (Method, (XposedInterface.Chain) -> Any?) -> Unit,
    ) {
        if (!installed.add(owner)) return
        runCatching {
            val holder = loader.loadClass("com.vivo.systemui.statusbar.phone.VivoPanelViewHolder")
            check(View::class.java.isAssignableFrom(holder))
            val currentBackground = holder.getDeclaredField("mHolderBg").apply { isAccessible = true }
            check(currentBackground.type.isAssignableFrom(owner) && !Modifier.isStatic(currentBackground.modifiers))
            val active = owner.getDeclaredField("mAppliedMaterial").apply { isAccessible = true }
            check(active.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(active.modifiers))
            val state = loader.loadClass("com.vivo.systemui.statusbar.phone.VivoPanelHolderState")
            val getInstance = state.getDeclaredMethod("getInstance").apply { isAccessible = true }
            check(getInstance.returnType == state && Modifier.isStatic(getInstance.modifiers))
            val page = state.getDeclaredField("mCurHolderPage").apply { isAccessible = true }
            val int = Int::class.javaPrimitiveType!!
            val float = Float::class.javaPrimitiveType!!
            check(page.type == int && !Modifier.isStatic(page.modifiers))
            val setPage = state.getDeclaredMethod("setCurHolderPage", int)
            val update = owner.getDeclaredMethod("updateBgViewAlpha", float)
            val mask = View::class.java.getDeclaredMethod("setMaterialMaskFusion",
                float, int, float, int, int, float, int, int, float, int, float, int)
            val darken = View::class.java.getDeclaredMethod("setMaterialDarkenPercent", float)
            for (method in listOf(setPage, update, mask, darken)) {
                check(method.returnType == Void.TYPE && !Modifier.isStatic(method.modifiers))
            }
            sharedPage = runCatching { page.getInt(getInstance.invoke(null)) }.getOrNull()
            for ((method, slots) in listOf(mask to intArrayOf(2, 5, 8), darken to intArrayOf(0))) {
                hook(method) setter@{ chain ->
                    val context = sharedScope.get() ?: return@setter chain.proceed()
                    if (chain.thisObject !== context.view ||
                        slots.any { (chain.args[it] as? Float)?.isFinite() != true }) return@setter chain.proceed()
                    val request = SharedRequest(method, chain.args.toList(), slots)
                    val configured = sharedFactor()
                    val result = if (configured == 1f) chain.proceed() else chain.proceed(request.scaled(configured))
                    synchronized(sharedBackdrops) {
                        sharedBackdrops.getOrPut(context.owner) { SharedBackdrop(container, active, currentBackground) }
                            .requests[method] = request
                    }
                    noteShared(request, configured)
                    result
                }
            }
            hook(update) updateHook@{ chain ->
                if (sharedHooks != "panel-holder-ready") return@updateHook chain.proceed()
                val receiver = chain.thisObject ?: return@updateHook chain.proceed()
                val view = runCatching {
                    val candidate = container.get(receiver) as? View ?: return@runCatching null
                    candidate.takeIf { holder.isInstance(it) && currentBackground.get(it) === receiver }
                }.getOrNull() ?: return@updateHook chain.proceed()
                val previous = sharedScope.get()
                sharedScope.set(Scope(receiver, view))
                try {
                    chain.proceed()
                } finally {
                    if (previous == null) sharedScope.remove() else sharedScope.set(previous)
                    if (runCatching { !active.getBoolean(receiver) }.getOrDefault(true)) {
                        synchronized(sharedBackdrops) { sharedBackdrops.remove(receiver) }
                    }
                }
            }
            hook(setPage) { chain ->
                val previous = sharedFactor()
                val result = chain.proceed()
                sharedPage = runCatching { page.getInt(chain.thisObject) }.getOrNull()
                if (previous != sharedFactor()) refreshShared()
                result
            }
            sharedHooks = "panel-holder-ready"
        }.onFailure { sharedHooks = "panel-holder:${it.javaClass.simpleName}" }
    }

    private fun sharedFactor() = when (sharedPage) {
        NOTIFICATION_CENTER_PAGE, CONTROL_CENTER_PAGE -> factor()
        else -> 1f
    }

    private fun refreshShared() {
        val current = synchronized(sharedBackdrops) {
            sharedBackdrops.entries.map { (owner, binding) -> Triple(owner, binding, binding.requests.values.toList()) }
        }
        val configured = sharedFactor()
        var applied = 0
        var failure: String? = null
        val previous = sharedScope.get()
        sharedScope.remove()
        try {
            for ((owner, binding, requests) in current) runCatching {
                val view = binding.container.get(owner) as? View ?: return@runCatching
                if (!view.isAttachedToWindow || binding.currentBackground.get(view) !== owner ||
                    !binding.active.getBoolean(owner)) return@runCatching
                for (request in requests) {
                    request.method.invoke(view, *request.scaled(configured))
                    noteShared(request, configured)
                    applied++
                }
                view.postInvalidateOnAnimation()
            }.onFailure { failure = it.javaClass.simpleName }
        } finally {
            if (previous != null) sharedScope.set(previous)
        }
        sharedReplay = "applied=$applied failure=${failure ?: "none"}"
    }

    private fun noteShared(request: SharedRequest, configured: Float) {
        val last = request.slots.joinToString(",") {
            val raw = request.args[it] as Float
            "$raw->${raw * configured}"
        }
        if (request.slots.size == 1) sharedDarken = last else sharedMask = last
    }

    fun install(
        loader: ClassLoader,
        owner: Class<*>,
        container: Field,
        hook: (Method, (XposedInterface.Chain) -> Any?) -> Unit,
    ) {
        if (!installed.add(owner)) return
        runCatching {
            val window = loader.loadClass("com.vivo.systemuiplugin.systemui.vivoqscenter.QSCenterWindowView")
            check(View::class.java.isAssignableFrom(window))
            val windowContainer = window.getDeclaredField("mBgContainer").apply { isAccessible = true }
            check(View::class.java.isAssignableFrom(windowContainer.type))
            val active = owner.getDeclaredField("mAppliedMaterial").apply { isAccessible = true }
            check(active.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(active.modifiers))
            val float = Float::class.javaPrimitiveType!!
            val int = Int::class.javaPrimitiveType!!
            val api = loader.loadClass("com.vivo.blur.VivoMaterialBlurDelegator")
            val applyMask = owner.getDeclaredMethod("applyMaterial")
            val applyDarken = owner.getDeclaredMethod("applyFrameRateAndDarken", float)
            for (entry in listOf(applyMask, applyDarken)) {
                check(entry.returnType == Void.TYPE && !Modifier.isStatic(entry.modifiers))
            }
            val ready = mutableListOf<String>()
            fun installSetter(name: String, slots: IntArray, vararg signature: Class<*>) {
                runCatching {
                    val method = api.getDeclaredMethod(name, View::class.java, *signature)
                    check(method.returnType == Void.TYPE && Modifier.isStatic(method.modifiers))
                    val opacitySlots = IntArray(slots.size) { slots[it] - 1 }
                    hook(method) setter@{ chain ->
                        val current = scope.get() ?: return@setter chain.proceed()
                        if (chain.args.firstOrNull() !== current.view ||
                            slots.any { (chain.args[it] as? Float)?.isFinite() != true }) return@setter chain.proceed()
                        val request = Request(method, chain.args.drop(1), opacitySlots)
                        val configured = factor()
                        val result = if (configured == 1f) chain.proceed()
                            else chain.proceed(request.withOpacity(current.view, configured))
                        synchronized(backdrops) {
                            val previous = backdrops[current.owner]?.requests.orEmpty()
                            backdrops[current.owner] = Backdrop(container, active, previous + (method to request))
                        }
                        note(request, configured)
                        result
                    }
                    ready += "$name:ready"
                }.onFailure { ready += "$name:${it.javaClass.simpleName}" }
            }
            installSetter("setMaterialMaskFusion", intArrayOf(3, 6, 9),
                float, int, float, int, int, float, int, int, float, int, float, int)
            installSetter("setMaterialDarkenPercent", intArrayOf(1), float)
            for (entry in listOf(applyMask, applyDarken)) {
                hook(entry) materialHook@{ chain ->
                    val receiver = chain.thisObject ?: return@materialHook chain.proceed()
                    val view = runCatching {
                        val candidate = container.get(receiver) as? View ?: return@runCatching null
                        var parent = candidate.parent
                        while (parent is View && !window.isInstance(parent)) parent = parent.parent
                        candidate.takeIf { window.isInstance(parent) && windowContainer.get(parent) === candidate }
                    }.getOrNull() ?: return@materialHook chain.proceed()
                    if (entry == applyMask) synchronized(backdrops) { backdrops.remove(receiver) }
                    val previous = scope.get()
                    scope.set(Scope(receiver, view))
                    try {
                        chain.proceed()
                    } finally {
                        if (previous == null) scope.remove() else scope.set(previous)
                    }
                }
            }
            hooks = ready.joinToString(",")
        }.onFailure { hooks = "scope:${it.javaClass.simpleName}" }
    }

    fun refreshVisible(): Boolean {
        refreshShared()
        var deferred = false
        var applied = 0
        var failure: String? = null
        for ((owner, backdrop) in synchronized(backdrops) { backdrops.entries.map { it.key to it.value } }) {
            runCatching {
                val view = backdrop.container.get(owner) as? View ?: return@runCatching
                if (!view.isAttachedToWindow || !backdrop.active.getBoolean(owner)) return@runCatching
                if (!view.isShown || view.windowVisibility != View.VISIBLE) {
                    deferred = true
                    return@runCatching
                }
                val configured = factor()
                for (request in backdrop.requests.values) {
                    request.method.invoke(null, *request.withOpacity(view, configured))
                    note(request, configured)
                    applied++
                }
                view.postInvalidateOnAnimation()
            }.onFailure { failure = it.javaClass.simpleName }
        }
        replay = "applied=$applied deferred=$deferred failure=${failure ?: "none"}"
        return deferred
    }

    private fun note(request: Request, configured: Float) {
        val last = "${request.opacity()}->${request.opacitySlots.joinToString(",") { ((request.args[it] as Float) * configured).toString() }}"
        if (request.opacitySlots.size == 1) lastDarken = last else lastMask = last
    }

    fun diagnosticState() = "factor=${factor()} hooks={$hooks} mask=$lastMask darken=$lastDarken replay={$replay} " +
        "shared={hooks=$sharedHooks page=$sharedPage mask=$sharedMask darken=$sharedDarken replay={$sharedReplay}}"
}
