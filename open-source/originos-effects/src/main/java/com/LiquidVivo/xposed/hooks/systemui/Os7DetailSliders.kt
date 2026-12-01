package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** Keeps the glass on the rail and uses the OEM solid-color path for the filled portion. */
internal object Os7DetailSliders {
    private const val QS = "com.vivo.systemuiplugin.systemui.qs"
    private const val BRIGHTNESS = "$QS.ui.VivoQsBrightnessDetailSeekBar"
    private const val VOLUME = "$QS.volume.seekbar.VivoQsVolumeDetailSeekBar"
    private class FillRequest(val target: View, val flashlight: Boolean) {
        var routed = false
    }
    private class TrackRequest(val context: Context, val color: Int) {
        var routed = false
    }
    private val installed = HashSet<Class<*>>()
    private val refreshers = WeakHashMap<View, Method>()
    private val plainFill = ThreadLocal<FillRequest>()
    private val volumeTrack = ThreadLocal<TrackRequest>()
    @Volatile private var setup = "waiting-plugin"
    @Volatile private var brightnessFills = 0L
    @Volatile private var volumeFills = 0L
    @Volatile private var volumeTrackCalls = 0L
    @Volatile private var flashlightFills = 0L
    @Volatile private var lastProgress = "not-hit"
    @Volatile private var lastFlashlight = "not-hit"
    @Volatile private var refreshFailure = "none"

    fun isVolumeDetailRail(view: View) = view.javaClass.name == VOLUME

    @Synchronized
    fun install(module: HookEntry, loader: ClassLoader) {
        val bar = runCatching { loader.loadClass("$QS.ui.VivoQsSeekBar") }.getOrNull() ?: return
        if (!installed.add(bar)) return
        val fill = runCatching { loader.loadClass("$QS.ui.VivoEffectSimpleView") }.getOrElse {
            setup = "fill-type:${it.javaClass.simpleName}"
            return
        }
        val sliders = runCatching { installSeekBars(module, loader, bar, fill) }
            .fold({ "ready" }, { it.javaClass.simpleName })
        val flashlight = runCatching { installFlashlight(module, loader, fill) }
            .fold({ "ready" }, { it.javaClass.simpleName })
        setup = "sliders=$sliders flashlight=$flashlight"
    }

    private fun installSeekBars(module: HookEntry, loader: ClassLoader, bar: Class<*>, fill: Class<*>) {
        val update = bar.instanceMethod("updateProgressColor", Void.TYPE)
        val getProgressView = bar.instanceMethod("getProgressView", fill)
        val useBlur = fill.instanceMethod("supportBlurIgnoreFlag", Boolean::class.javaPrimitiveType!!)
        val updateTrack = bar.instanceMethod("updateBackgroundColor", Void.TYPE)
        val refreshBar = bar.instanceMethod("updateBg", Void.TYPE)
        val backgroundColor = bar.getDeclaredField("mBackgroundColor").apply {
            check(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
            isAccessible = true
        }
        val colorSupport = loader.loadClass("$QS.utils.QsUtils")
            .getDeclaredMethod("colorSupportBlur", Int::class.javaPrimitiveType, Context::class.java)
        check(Modifier.isStatic(colorSupport.modifiers) && colorSupport.returnType == Boolean::class.javaPrimitiveType)
        for (caller in listOf(update, updateTrack, refreshBar)) runCatching { module.deoptimize(caller) }

        hook(module, useBlur) { chain ->
            if (usePlainFill(chain.thisObject, flashlight = false)) false else chain.proceed()
        }
        hook(module, update) { chain ->
            val view = chain.thisObject as? View ?: return@hook chain.proceed()
            val name = view.javaClass.name
            if (name != BRIGHTNESS && name != VOLUME || Looper.myLooper() != Looper.getMainLooper()) {
                return@hook chain.proceed()
            }
            refreshers[view] = refreshBar
            val target = getProgressView.invoke(view) as? View ?: return@hook chain.proceed()
            if (!isOwnedBy(target, view)) return@hook chain.proceed()
            val request = FillRequest(target, flashlight = false)
            val result = withScope(plainFill, request) { chain.proceed() }
            if (request.routed) {
                keepProgressVisible(target)
                if (name == BRIGHTNESS) brightnessFills++ else volumeFills++
                lastProgress = "${view.javaClass.simpleName} color=${(target.background as? ColorDrawable)?.color}"
            } else lastProgress = "${view.javaClass.simpleName} native-fill-branch-not-hit"
            result
        }
        hook(module, colorSupport) { chain ->
            val owner = volumeTrack.get()
            if (owner != null && !owner.routed && chain.args.getOrNull(0) == owner.color &&
                chain.args.getOrNull(1) === owner.context) {
                owner.routed = true
                volumeTrackCalls++
                true
            } else chain.proceed()
        }
        hook(module, updateTrack) { chain ->
            val view = chain.thisObject as? View ?: return@hook chain.proceed()
            if (isVolumeDetailRail(view) && Looper.myLooper() == Looper.getMainLooper()) {
                // Use the same native inactive-glass recipe as the brightness detail rail.
                val request = TrackRequest(view.context, backgroundColor.getInt(view))
                withScope(volumeTrack, request) { chain.proceed() }
            } else chain.proceed()
        }
    }

    private fun installFlashlight(module: HookEntry, loader: ClassLoader, fill: Class<*>) {
        val gears = loader.loadClass("$QS.flashlight.FlashlightGearsContainer")
        val bool = Boolean::class.javaPrimitiveType!!
        val update = gears.instanceMethod("updateGearBg", Void.TYPE, fill, bool, bool)
        val refreshGears = gears.instanceMethod("updateBlurBg", Void.TYPE)
        val useBlur = fill.instanceMethod("supportBlur", bool)
        for (caller in listOf(update, refreshGears)) runCatching { module.deoptimize(caller) }
        hook(module, useBlur) { chain ->
            if (usePlainFill(chain.thisObject, flashlight = true)) false else chain.proceed()
        }
        hook(module, update) { chain ->
            val owner = chain.thisObject as? View ?: return@hook chain.proceed()
            val target = chain.args.firstOrNull() as? View ?: return@hook chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper() || !isOwnedBy(target, owner)) return@hook chain.proceed()
            refreshers[owner] = refreshGears
            if (chain.args.getOrNull(2) != true) return@hook chain.proceed()
            // The third argument is the ROM's selected state, including thermal/gear limits.
            val request = FillRequest(target, flashlight = true)
            val result = withScope(plainFill, request) { chain.proceed() }
            if (request.routed) {
                flashlightFills++
                lastFlashlight = "selected=true color=${(target.background as? ColorDrawable)?.color}"
            } else lastFlashlight = "selected=true native-fill-branch-not-hit"
            result
        }
    }

    fun refreshVisible(): Boolean {
        var deferred = false
        for ((view, method) in refreshers.entries.map { it.key to it.value }) {
            if (!view.isAttachedToWindow) continue
            if (view.isShown && view.windowVisibility == View.VISIBLE) {
                runCatching { method.invoke(view) }.onFailure { refreshFailure = it.javaClass.simpleName }
            } else deferred = true
        }
        return deferred
    }

    private fun isOwnedBy(child: View, owner: View): Boolean =
        generateSequence(child.parent as? View) { it.parent as? View }.take(8).any { it === owner }

    private fun usePlainFill(receiver: Any?, flashlight: Boolean): Boolean {
        val request = plainFill.get() ?: return false
        if (request.target !== receiver || request.flashlight != flashlight || request.routed) return false
        request.routed = true
        return true
    }

    private fun keepProgressVisible(target: View) {
        val fill = target.background as? ColorDrawable ?: return
        val color = fill.color
        if (Color.alpha(color) >= 192 && Color.luminance(color) >= 0.55f) return
        val colorId = target.resources.getIdentifier("vivo_qs_color_white", "color", "com.vivo.systemuiplugin")
        if (colorId != 0) target.setBackgroundColor(target.context.getColor(colorId))
    }

    private inline fun <T> withScope(scope: ThreadLocal<T>, target: T, action: () -> Any?): Any? {
        val previous = scope.get()
        scope.set(target)
        return try { action() } finally {
            if (previous == null) scope.remove() else scope.set(previous)
        }
    }

    private fun Class<*>.instanceMethod(name: String, returns: Class<*>, vararg args: Class<*>): Method =
        getDeclaredMethod(name, *args).also { check(it.returnType == returns && !Modifier.isStatic(it.modifiers)) }

    private fun hook(module: HookEntry, method: Method, intercept: (XposedInterface.Chain) -> Any?) {
        method.isAccessible = true
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { intercept(it) }
    }

    fun diagnosticState() = "setup={$setup} brightnessFills=$brightnessFills " +
        "volumeFills=$volumeFills volumeTrackCalls=$volumeTrackCalls flashlightFills=$flashlightFills " +
        "progress={$lastProgress} flashlight={$lastFlashlight} refreshFailure=$refreshFailure renderVerified=false"
}
