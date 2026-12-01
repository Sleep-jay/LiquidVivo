package com.LiquidVivo.xposed.hooks.systemui

import android.os.Looper
import android.content.Context
import android.view.View
import android.view.ViewGroup
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.function.Consumer

/** Tracks the player plate and the personalization page's own native material. */
internal object Os7MusicGlass {
    private const val SCENE = "control-music-expanded"
    private const val LANDSCAPE_SCENE = "control-music-expanded-landscape"
    private const val SETTINGS_SCENE = "control-music-settings"
    fun owns(scene: String) = scene == SCENE || scene == LANDSCAPE_SCENE || scene == SETTINGS_SCENE
    private data class Source(
        val owner: WeakReference<View>, val scene: String, val plate: Field,
        val fromControlCenter: (View) -> Boolean, val applied: Field,
        val applyMaterial: Method, val clearMaterial: Method,
    ) {
        fun matches(owner: View, view: View) = runCatching {
            plate.get(owner) === view && fromControlCenter(owner)
        }.getOrDefault(false)
    }
    private val plates = WeakHashMap<View, Source>()
    private data class SettingsSource(val owner: WeakReference<View>, val plate: Field, val apply: Method)
    private val settingsPlates = WeakHashMap<View, SettingsSource>()
    @Volatile private var settingsSetup = "not-installed"
    @Volatile private var settingsRequests = 0L
    @Volatile private var settingsReplays = 0L
    @Volatile private var settingsLast = "not-hit"
    @Volatile private var state = "not-installed"
    @Volatile private var recognized = 0L
    @Volatile private var replays = 0L
    @Volatile private var last = "not-hit"

    private val creatingNotificationCard = ThreadLocal<Boolean>()
    private val notificationRoots = WeakHashMap<View, Unit>()
    @Volatile private var notificationBinds = 0L
    @Volatile private var notificationAttaches = 0L
    @Volatile private var notificationSetup = "not-installed"
    @Volatile private var notificationWrapper = "not-connected"
    private val notificationInflaters = HashSet<Method>()
    private const val NOTIFICATION_HOLDER = "com.android.systemui.statusbar.notification.stack.MediaContainerView"
    const val NOTIFICATION_SCENE = "notification-music"
    private val notificationAttach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            notificationAttaches++
            Os7PanelGlass.onNotificationMusicBound()
        }
        override fun onViewDetachedFromWindow(view: View) = Unit
    }

    fun isNotificationCard(view: View): Boolean =
        creatingNotificationCard.get() == true ||
            generateSequence(view) { it.parent as? View }.take(16).any { candidate ->
                candidate.javaClass.name == NOTIFICATION_HOLDER ||
                    synchronized(notificationRoots) { candidate in notificationRoots }
            }

    private fun bindNotificationRoot(view: View) {
        val isNew = synchronized(notificationRoots) { notificationRoots.put(view, Unit) == null }
        if (isNew) view.addOnAttachStateChangeListener(notificationAttach)
        notificationBinds++
        Os7PanelGlass.onNotificationMusicBound()
    }

    fun installNotification(module: HookEntry, loader: ClassLoader) {
        if (notificationSetup != "not-installed") return
        installNotificationWrapper(module, loader)
        notificationSetup = runCatching {
            val owner = loader.loadClass("com.vivo.systemui.plugin.VivoMixMusicPluginManager")
            val source = loader.loadClass("com.android.systemui.plugins.VivoMixWidgetPlugin\$Module")
            val size = loader.loadClass("com.android.systemui.plugins.VivoMixWidgetPlugin\$Size")
            check(source.isEnum && source.enumConstants.any { (it as Enum<*>).name == "NOTIFICATION" })
            val hooks = listOf("createMixWidget", "getMixWidget", "setMixWidgetReady", "releaseMixMusicView")
            hooks.joinToString(",") { name ->
                val status = runCatching {
                    val returnsView = name == "createMixWidget" || name == "getMixWidget"
                    val method = if (returnsView) owner.getDeclaredMethod(name, source, size)
                        else owner.getDeclaredMethod(name, source, size, View::class.java)
                    check(!Modifier.isStatic(method.modifiers) && if (returnsView)
                        View::class.java.isAssignableFrom(method.returnType) else method.returnType == Void.TYPE)
                    module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                        val view = chain.args.getOrNull(2) as? View
                        if ((chain.args[0] as? Enum<*>)?.name != "NOTIFICATION") {
                            if (name == "setMixWidgetReady" && view != null) unbindNotificationRoot(view)
                            return@intercept chain.proceed()
                        }
                        if (name == "releaseMixMusicView") {
                            if (view != null) unbindNotificationRoot(view)
                            return@intercept chain.proceed()
                        }
                        if (view != null) bindNotificationRoot(view)
                        val previous = creatingNotificationCard.get()
                        creatingNotificationCard.set(true)
                        try {
                            chain.proceed().also { if (returnsView && it is View) bindNotificationRoot(it) }
                        } finally {
                            if (previous == null) creatingNotificationCard.remove() else creatingNotificationCard.set(previous)
                        }
                    }
                    "ready"
                }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
                "$name=$status"
            }
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
    }

    private fun installNotificationWrapper(module: HookEntry, loader: ClassLoader) {
        val controllerName = "com.vivo.systemui.plugin.notification.VivoNotiMixMusicController"
        notificationWrapper = runCatching {
            val controller = loader.loadClass(controllerName)
            val space = loader.loadClass("com.android.systemui.plugins.vivo.IPluginSpace")
            val connect = controller.materialMethod("onPluginSpaceReady", space)
            module.hook(connect).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val plugin = chain.args[0] ?: return@intercept chain.proceed()
                notificationWrapper = runCatching {
                    val inflate = plugin.javaClass.getMethod("inflate4x2MixWidgetContainer", Context::class.java,
                        ViewGroup::class.java, Consumer::class.java)
                    check(View::class.java.isAssignableFrom(inflate.returnType) && !Modifier.isAbstract(inflate.modifiers))
                    synchronized(notificationInflaters) {
                        if (inflate !in notificationInflaters) {
                            inflate.isAccessible = true
                            module.hook(inflate).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept inflateHook@{ call ->
                                val callback = call.args.getOrNull(2)
                                if (callback?.javaClass?.name != "$controllerName\$mixMusicContainerCallBack\$1") {
                                    return@inflateHook call.proceed()
                                }
                                val previous = creatingNotificationCard.get()
                                creatingNotificationCard.set(true)
                                try {
                                    call.proceed().also { if (it is View) bindNotificationRoot(it) }
                                } finally {
                                    if (previous == null) creatingNotificationCard.remove() else creatingNotificationCard.set(previous)
                                }
                            }
                            notificationInflaters.add(inflate)
                        }
                    }
                    "inflater-ready"
                }.getOrElse { "inflate:${it.javaClass.simpleName}" }
                chain.proceed()
            }
            "waiting-plugin"
        }.getOrElse { "connect:${it.javaClass.simpleName}" }
    }

    private fun unbindNotificationRoot(view: View) {
        if (synchronized(notificationRoots) { notificationRoots.remove(view) } != null) {
            view.removeOnAttachStateChangeListener(notificationAttach)
        }
    }

    fun scene(view: View): String? {
        val settings = synchronized(settingsPlates) { settingsPlates[view] }
        val settingsOwner = settings?.owner?.get()
        if (settingsOwner != null && settings.plate.get(settingsOwner) === view) return SETTINGS_SCENE
        val source = synchronized(plates) { plates[view] } ?: return null
        val owner = source.owner.get() ?: return null
        return source.scene.takeIf { source.matches(owner, view) }
    }

    fun install(module: HookEntry, loader: ClassLoader) {
        if (state != "not-installed") return
        installSettings(module, loader)
        state = listOf(SCENE to "MusicPlayPanelContainer", LANDSCAPE_SCENE to "MusicPlayPanelContainerLand")
            .joinToString(",") { (scene, name) ->
                "$name=${installPlayer(module, loader, name, scene)}"
            }
    }

    private fun installPlayer(module: HookEntry, loader: ClassLoader, name: String, scene: String): String =
        runCatching {
            val type = loader.loadClass("com.vivo.musicwidgetmix.view.steep.cardview.$name")
            check(View::class.java.isAssignableFrom(type))
            val fromControlCenter = if (scene == LANDSCAPE_SCENE) landscapeSource(loader) else {
                val from = type.getDeclaredField("isFromControlCenter").apply {
                    check(this.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
                    isAccessible = true
                }
                val predicate: (View) -> Boolean = { owner -> from.getBoolean(owner) }
                predicate
            }
            val applied = type.getDeclaredField("mGlassApplied").apply {
                check(this.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
                isAccessible = true
            }
            val plate = type.getDeclaredField("musicContainer").apply {
                check(View::class.java.isAssignableFrom(this.type) && !Modifier.isStatic(modifiers))
                isAccessible = true
            }
            val apply = type.materialMethod("applyGlassMaterialIfNeeded")
            val clear = type.materialMethod("clearGlassMaterial")
            module.hook(apply).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val owner = chain.thisObject as? View ?: return@intercept chain.proceed()
                val view = plate.get(owner) as? View ?: return@intercept chain.proceed()
                if (!generateSequence(view.parent as? View) { it.parent as? View }.take(8).any { it === owner }) {
                    return@intercept chain.proceed()
                }
                val source = Source(WeakReference(owner), scene, plate, fromControlCenter, applied, apply, clear)
                if (!source.matches(owner, view)) {
                    synchronized(plates) { plates.remove(view) }
                    return@intercept chain.proceed()
                }
                synchronized(plates) { plates[view] = source }
                val result = chain.proceed()
                if (source.matches(owner, view) && applied.getBoolean(owner)) {
                    recognized++
                    last = "scene=$scene host=${view.javaClass.simpleName} size=${view.width}x${view.height} nativeApplied=true"
                } else synchronized(plates) { plates.remove(view) }
                result
            }
            "ready"
        }.getOrElse { "unavailable:${it.javaClass.simpleName}" }

    private fun landscapeSource(loader: ClassLoader): (View) -> Boolean {
        // The landscape container reads the current launch source from MainApplication
        // before it builds the material for the control center.
        val application = loader.loadClass("com.vivo.musicwidgetmix.MainApplication")
        val instance = application.getDeclaredMethod("g0").apply {
            check(returnType == application && Modifier.isStatic(modifiers))
            isAccessible = true
        }
        val source = application.getDeclaredMethod("i0").apply {
            check(returnType == String::class.java && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
        return { source.invoke(instance.invoke(null)) == "control_center_plugin" }
    }

    private fun installSettings(module: HookEntry, loader: ClassLoader) {
        val settingsPackage = "com.vivo.musicwidgetmix.view.steep.cardview.setting"
        settingsSetup = listOf("SettingsMainView", "SettingsMainViewLand").joinToString(",") { name ->
            val result = runCatching {
                val type = loader.loadClass("$settingsPackage.$name")
                check(View::class.java.isAssignableFrom(type))
                val apply = type.materialMethod("setCommonDarkMode")
                val plate = type.getDeclaredField("mView").apply {
                    check(View::class.java.isAssignableFrom(this.type) && !Modifier.isStatic(modifiers))
                    isAccessible = true
                }
                module.hook(apply).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val owner = chain.thisObject as? View ?: return@intercept chain.proceed()
                    val view = plate.get(owner) as? View ?: return@intercept chain.proceed()
                    synchronized(settingsPlates) {
                        settingsPlates[view] = SettingsSource(WeakReference(owner), plate, apply)
                    }
                    val submitted = chain.proceed()
                    settingsRequests++
                    settingsLast = "owner=$name host=${view.javaClass.simpleName} size=${view.width}x${view.height}"
                    submitted
                }
                "ready"
            }.getOrElse { "unavailable:${it.javaClass.simpleName}" }
            "$name=$result"
        }
    }

    fun refreshVisible() {
        if (Looper.myLooper() != Looper.getMainLooper()) return
        val settings = synchronized(settingsPlates) { settingsPlates.entries.map { it.key to it.value } }
        for ((view, source) in settings) {
            if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) continue
            val owner = source.owner.get() ?: continue
            runCatching {
                if (source.plate.get(owner) !== view) return@runCatching
                source.apply.invoke(owner)
                settingsReplays++
            }.onFailure { settingsLast = "refresh:${it.javaClass.simpleName}" }
        }
        val snapshot = synchronized(plates) { plates.entries.map { it.key to it.value } }
        for ((view, source) in snapshot) {
            if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) continue
            val owner = source.owner.get() ?: continue
            runCatching {
                if (!source.matches(owner, view) || !source.applied.getBoolean(owner)) return@runCatching
                source.clearMaterial.invoke(owner)
                source.applyMaterial.invoke(owner)
                replays++
            }.onFailure { last = "refresh:${it.javaClass.simpleName}" }
        }
    }

    private fun Class<*>.materialMethod(name: String, vararg parameterTypes: Class<*>): Method =
        getDeclaredMethod(name, *parameterTypes).apply {
        check(returnType == Void.TYPE && !Modifier.isStatic(modifiers))
        isAccessible = true
    }

    fun diagnosticState() = "state=$state notificationSetup=$notificationSetup notificationBinds=$notificationBinds " +
        "notificationAttaches=$notificationAttaches notificationWrapper=$notificationWrapper nativeApplied=$recognized " +
        "replays=$replays last={$last} settings={setup=$settingsSetup requests=$settingsRequests " +
        "replays=$settingsReplays last={$settingsLast}} renderVerified=false"
}
