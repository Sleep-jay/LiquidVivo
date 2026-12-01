package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Uses the volume plugin's existing backdrop owners throughout its native resize animation. */
internal object Os7VolumeGlass {
    private const val VOLUME = "com.vivo.systemuiplugin.systemui.volume"
    private const val RAIL = "$VOLUME.VivoVolumeSeekbarBackground"
    private const val EXPANDED = "$VOLUME.VivoVolumeDialogImpl\$ExpandableDialog"
    private const val PROGRESS = "$VOLUME.VivoVolumeSeekbarProgress"
    const val KEY_FILL_LIGHT = "os7_volume_fill_light"
    const val KEY_FILL_DARK = "os7_volume_fill_dark"
    const val SYSTEM_FILL = -1

    private data class FillColors(val light: Int = SYSTEM_FILL, val dark: Int = SYSTEM_FILL)
    @Volatile private var fillColors = FillColors()
    @Volatile private var fillHook = "waiting-plugin"
    @Volatile private var fillDraws = 0L
    @Volatile private var lastFill = "not-drawn"
    @Volatile private var lastFillColor = 0
    @Volatile private var lastFillDark = false
    @Volatile private var fillComponent = "not-read"
    private val progressViews = WeakHashMap<View, Unit>()

    fun readFillColor(prefs: SharedPreferences, key: String) =
        runCatching { prefs.getInt(key, SYSTEM_FILL) }.getOrDefault(SYSTEM_FILL)
            .takeIf { it in 0..0xffffff } ?: SYSTEM_FILL

    fun refreshFill(prefs: SharedPreferences) {
        val next = FillColors(readFillColor(prefs, KEY_FILL_LIGHT), readFillColor(prefs, KEY_FILL_DARK))
        if (next == fillColors) return
        fillColors = next
        lastFill = "preferences-updated"
        synchronized(progressViews) { progressViews.keys.toList() }.forEach { view ->
            if (view.isAttachedToWindow) view.invalidate()
        }
    }

    private fun installFill(module: HookEntry, progress: Class<*>) = runCatching {
        check(View::class.java.isAssignableFrom(progress))
        val progressPaint = progress.getDeclaredField("mProgressPaint").apply {
            check(type == Paint::class.java && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
        val draw = progress.getDeclaredMethod("onDraw", Canvas::class.java).apply {
            check(returnType == Void.TYPE && !Modifier.isStatic(modifiers))
        }
        module.hook(draw).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
            val view = chain.thisObject as? View ?: return@intercept chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper()) return@intercept chain.proceed()
            synchronized(progressViews) { progressViews[view] = Unit }
            if (fillComponent == "not-read") fillComponent = runCatching {
                view.context.packageManager.getPackageInfo("com.vivo.systemuiplugin", 0).versionName ?: "unknown"
            }.getOrDefault("unavailable")
            val colors = fillColors
            val dark = view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
            val rgb = if (dark) colors.dark else colors.light
            if (rgb == SYSTEM_FILL) return@intercept chain.proceed().also { lastFill = "native" }
            val paint = runCatching { progressPaint.get(view) as? Paint }.getOrNull()
                ?: return@intercept chain.proceed().also { lastFill = "paint-unavailable" }
            val nativeColor = paint.color
            val submitted = (nativeColor and 0xff000000.toInt()) or rgb
            paint.color = submitted
            try {
                chain.proceed().also {
                    fillDraws++
                    if (lastFillColor != submitted || lastFillDark != dark || lastFill != "custom") {
                        lastFillColor = submitted
                        lastFillDark = dark
                        lastFill = "custom"
                    }
                }
            } finally {
                paint.color = nativeColor
            }
        }
        "ready"
    }.getOrElse { "unavailable:${it.javaClass.simpleName}" }

    fun fillDiagnosticState() = "process=${android.app.Application.getProcessName()} component=$fillComponent " +
        "hook=$fillHook lightKey=$KEY_FILL_LIGHT darkKey=$KEY_FILL_DARK colors=$fillColors " +
        "drawReturns=$fillDraws last=$lastFill lastDark=$lastFillDark " +
        "lastArgb=${if (fillDraws == 0L) "none" else lastFillColor.toUInt().toString(16)} renderVerified=false"

    private data class Request(val host: View, val scene: String, var customBlur: Boolean = false,
        var refraction: Boolean = false)
    private data class Owner(val receiver: WeakReference<Any>, val update: Method, val scene: String)
    private val scope = ThreadLocal<Request>()
    private val owners = WeakHashMap<View, Owner>()
    private val installed = HashSet<Class<*>>()
    @Volatile private var railState = "waiting-plugin"
    @Volatile private var expandedState = "waiting-plugin"
    @Volatile private var loaderState = "not-installed"
    @Volatile private var railReturns = 0L
    @Volatile private var expandedReturns = 0L
    @Volatile private var legacyGlassReturns = 0L
    @Volatile private var lastRefraction = "not-hit"
    @Volatile private var last = "not-hit"

    fun scene(view: View): String? {
        scope.get()?.takeIf { it.host === view }?.let { return it.scene }
        val owner = synchronized(owners) { owners[view] } ?: return null
        return owner.scene.takeIf { view.isAttachedToWindow && owner.receiver.get() != null }
    }
    fun owns(scene: String) = scene == "volume-rail" || scene == "volume-expanded"

    fun noteCustomBlur(view: View) {
        scope.get()?.takeIf { it.host === view }?.customBlur = true
    }

    fun noteRefraction(view: View, input: Float, submitted: Float) {
        scope.get()?.takeIf { it.host === view }?.refraction = true
        lastRefraction = "$input->$submitted"
    }

    fun installSystemUiConnection(module: HookEntry, loader: ClassLoader) {
        fun bind(dialog: Any?) {
            if (dialog?.javaClass?.name != "$VOLUME.VivoVolumeDialogImpl") return
            dialog.javaClass.classLoader?.let { install(module, it) }
        }
        val normal = runCatching {
            val component = loader.loadClass("com.android.systemui.volume.VolumeDialogComponent")
            val volumeDialog = loader.loadClass("com.android.systemui.plugins.VolumeDialog")
            val field = component.getDeclaredField("mDialog").apply {
                check(type == volumeDialog && !Modifier.isStatic(modifiers))
                isAccessible = true
            }
            val constructor = component.declaredConstructors.single {
                it.parameterTypes.firstOrNull() == Context::class.java &&
                    it.parameterTypes.lastOrNull()?.name == "dagger.Lazy"
            }
            module.hook(constructor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { bind(field.get(it)) }
                result
            }
            "ready"
        }.getOrElse { it.javaClass.simpleName }
        val plugin = runCatching {
            val owner = loader.loadClass("com.android.systemui.statusbar.policy.ExtensionControllerImpl\$ExtensionImpl\$PluginItem")
            val kind = loader.loadClass("com.android.systemui.plugins.Plugin")
            val connected = owner.getDeclaredMethod("onPluginConnected", kind, Context::class.java)
            check(!Modifier.isStatic(connected.modifiers) && connected.returnType == Void.TYPE)
            module.hook(connected).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                bind(chain.args.firstOrNull())
                chain.proceed()
            }
            "ready"
        }.getOrElse { it.javaClass.simpleName }
        loaderState = "component=$normal plugin=$plugin"
    }

    @Synchronized
    fun install(module: HookEntry, loader: ClassLoader) {
        val progress = runCatching { loader.loadClass(PROGRESS) }.getOrNull()
        if (progress != null && installed.add(progress)) fillHook = installFill(module, progress)
        val rail = runCatching { loader.loadClass(RAIL) }.getOrNull()
        if (rail != null && installed.add(rail)) {
            railState = installOwner(module, rail, "resetView", "volume-rail") { it as? View }
        }
        val expanded = runCatching { loader.loadClass(EXPANDED) }.getOrNull()
        if (expanded != null && installed.add(expanded)) {
            expandedState = runCatching {
                val getBlurView = expanded.getDeclaredMethod("getBlurView").apply {
                    check(!Modifier.isStatic(modifiers) && ViewGroup::class.java.isAssignableFrom(returnType))
                    isAccessible = true
                }
                installOwner(module, expanded, "changeVolumeBackground", "volume-expanded") {
                    getBlurView.invoke(it) as? View
                }
            }.getOrElse { "host:${it.javaClass.simpleName}" }
        }
    }

    private fun installOwner(module: HookEntry, owner: Class<*>, methodName: String, scene: String,
        resolve: (Any) -> View?): String = runCatching {
        val method = owner.getDeclaredMethod(methodName).apply {
            check(!Modifier.isStatic(modifiers) && returnType == Void.TYPE)
            isAccessible = true
        }
        val recipe = runCatching {
            owner.classLoader?.loadClass("com.vivo.blur.VivoMaterialBlurDelegator")
                ?.getDeclaredMethod("setGlassEffectCustomizedForSeekbarBg", View::class.java, Int::class.javaPrimitiveType)
                ?.apply {
                    check(returnType == Void.TYPE && Modifier.isStatic(modifiers))
                    isAccessible = true
                }
        }.getOrNull()
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
            val receiver = chain.thisObject ?: return@intercept chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper()) return@intercept chain.proceed()
            val view = resolve(receiver) ?: return@intercept chain.proceed()
            synchronized(owners) { owners[view] = Owner(WeakReference(receiver), method, scene) }
            val request = Request(view, scene)
            val previous = scope.get()
            scope.set(request)
            try {
                val result = chain.proceed()
                if (request.customBlur && !request.refraction && view.isAttachedToWindow) {
                    // Reuse the OEM helper's nonzero-level volume lens recipe.
                    recipe?.let { setter ->
                        setter.invoke(null, view, 1)
                        legacyGlassReturns++
                    }
                }
                if (scene == "volume-rail") railReturns++ else expandedReturns++
                last = "$scene host=${view.javaClass.simpleName.take(50)} size=${view.width}x${view.height} custom=${request.customBlur} refraction=${request.refraction}"
                result
            } finally {
                if (previous == null) scope.remove() else scope.set(previous)
            }
        }
        "ready:legacyRecipe=${recipe != null}"
    }.getOrElse { "unavailable:${it.javaClass.simpleName}" }

    fun refreshVisible() {
        val snapshot = synchronized(owners) { owners.entries.map { it.key to it.value } }
        for ((view, owner) in snapshot) {
            if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE) continue
            val receiver = owner.receiver.get() ?: continue
            runCatching { owner.update.invoke(receiver) }
                .onFailure { last = "refresh:${it.javaClass.simpleName}" }
        }
    }

    fun diagnosticState() = "loader={$loaderState} rail=$railState expanded=$expandedState railReturns=$railReturns " +
        "expandedReturns=$expandedReturns legacyGlassReturns=$legacyGlassReturns refraction=$lastRefraction last={$last} renderVerified=false"
}
