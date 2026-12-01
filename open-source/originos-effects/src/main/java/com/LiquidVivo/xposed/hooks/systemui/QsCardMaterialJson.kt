package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.os.Bundle
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Reuse Gson's adapters only inside the native control-card material query. */
internal object QsCardMaterialJson {
    private val installed = HashSet<Method>()
    @Volatile private var state = "not-installed"
    @Volatile private var connectionState = "not-registered"
    @Volatile private var connections = 0L
    @Volatile private var queries = 0L
    @Volatile private var firstSerializations = 0L
    @Volatile private var reuses = 0L

    fun install(
        loader: ClassLoader,
        lifecycleHook: (Executable) -> XposedInterface.HookBuilder,
        cardHook: (Executable) -> XposedInterface.HookBuilder,
    ) {
        bind(loader, cardHook)
        runCatching {
            val listener = loader.loadClass("com.vivo.systemui.plugin.VivoQSCenterInjector\$1")
            val plugin = loader.loadClass("com.android.systemui.plugins.Plugin")
            val qsPlugin = loader.loadClass("com.android.systemui.plugins.vivo.VivoQSCenterPlugin")
            val connected = listener.getDeclaredMethod("onPluginConnected", plugin, Context::class.java)
            check(connected.returnType == Void.TYPE && !Modifier.isStatic(connected.modifiers))
            lifecycleHook(connected).intercept { chain ->
                val instance = chain.args.firstOrNull()
                if (qsPlugin.isInstance(instance)) {
                    instance?.javaClass?.classLoader?.let { actualLoader ->
                        connections++
                        bind(actualLoader, cardHook)
                    }
                }
                chain.proceed()
            }
            connectionState = "registered"
        }.onFailure { connectionState = "unavailable:${it.javaClass.simpleName}" }
    }

    @Synchronized
    internal fun bind(loader: ClassLoader, hook: (Executable) -> XposedInterface.HookBuilder) {
        runCatching {
            val utils = loader.loadClass("com.vivo.systemuiplugin.systemui.qs.utils.QsUtils")
            val params = loader.loadClass("com.vivo.systemuiplugin.systemui.qs.ui.VivoThreeLayerMaterialParams")
            val gson = loader.loadClass("com.google.gson.Gson")
            val query = utils.getDeclaredMethod("getCardMaterialBgParams", Bundle::class.java)
            if (query in installed) return
            val constructor = gson.getDeclaredConstructor()
            val serialize = gson.getDeclaredMethod("toJson", Any::class.java)
            check(Modifier.isStatic(query.modifiers) && query.returnType == Bundle::class.java)
            check(!Modifier.isStatic(serialize.modifiers) && serialize.returnType == String::class.java)

            val activeQuery = ThreadLocal<Query>()
            var cachedSerializer: Any? = null
            hook(constructor).intercept { chain ->
                val result = chain.proceed()
                activeQuery.get()?.defaultSerializer = chain.thisObject
                result
            }
            hook(serialize).intercept { chain ->
                val scope = activeQuery.get() ?: return@intercept chain.proceed()
                val receiver = chain.thisObject ?: return@intercept chain.proceed()
                if (receiver !== scope.defaultSerializer || chain.args.firstOrNull()?.javaClass !== params) {
                    return@intercept chain.proceed()
                }
                // Disarm before calling the serializer, including nested adapters.
                scope.defaultSerializer = null
                val reusable = cachedSerializer
                if (reusable != null) {
                    val result = chain.proceedWith(reusable)
                    reuses++
                    result
                } else {
                    val result = chain.proceed()
                    cachedSerializer = receiver
                    firstSerializations++
                    result
                }
            }
            hook(query).intercept { chain ->
                if (Looper.myLooper() !== Looper.getMainLooper()) return@intercept chain.proceed()
                queries++
                val previous = activeQuery.get()
                activeQuery.set(Query())
                try { chain.proceed() } finally {
                    if (previous == null) activeQuery.remove() else activeQuery.set(previous)
                }
            }
            installed.add(query)
            state = "registered"
        }.onFailure { state = "unavailable:${it.javaClass.simpleName}" }
    }

    private class Query(var defaultSerializer: Any? = null)

    fun diagnosticState(): String =
        "policy=default-gson-adapters-v2 state=$state connection=$connectionState connections=$connections " +
            "queries=$queries first=$firstSerializations reused=$reuses " +
            "target=com.vivo.systemuiplugin class=VivoThreeLayerMaterialParams renderVerified=false"
}
