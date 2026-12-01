package com.LiquidVivo.xposed.hooks.systemui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.widget.ImageView
import com.LiquidVivo.xposed.HookEntry
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Keeps the OEM material path for the active tile plate and the in-panel volume rail. */
internal object Os7ControlGlassStates {
    private const val QS = "com.vivo.systemuiplugin.systemui.qs"
    private const val TILE = "$QS.tileimpl.os7"
    private const val VOLUME_SLIDER = "$QS.volume.VivoQsVolumeSlider"
    private const val VOLUME_RAIL = "$QS.volume.VivoQsVolumeSeekBar"

    private class Scope(val host: View, val tile: Boolean) {
        var materialSubmitted = false
        var colorGateHit = false
    }

    private data class IconTint(val view: WeakReference<ImageView>, val original: ColorStateList?, val applied: Int)

    private val loaded = WeakHashMap<Class<*>, Boolean>()
    private val callbacks = WeakHashMap<View, Method>()
    private val railFills = WeakHashMap<View, Int>()
    private val iconTints = WeakHashMap<View, IconTint>()
    private val activeAccents = WeakHashMap<View, Int>()
    private val scope = ThreadLocal<Scope>()
    @Volatile private var setup = "waiting-plugin"
    @Volatile private var tileCalls = 0L
    @Volatile private var volumeCalls = 0L
    @Volatile private var iconCalls = 0L
    @Volatile private var last = "not-hit"

    fun isVolumeRail(view: View): Boolean {
        var node: View? = view
        repeat(8) {
            val child = node ?: return false
            if (child.javaClass.name == VOLUME_RAIL) {
                return generateSequence(child.parent as? View) { it.parent as? View }.take(6)
                    .any { it.javaClass.name == VOLUME_SLIDER }
            }
            node = child.parent as? View
        }
        return false
    }

    @Synchronized
    fun install(module: HookEntry, loader: ClassLoader) {
        val owner = runCatching { loader.loadClass("$TILE.VivoBaseQSTileViewImpl") }.getOrNull() ?: return
        if (loaded.put(owner, true) != null) return
        setup = runCatching { installResolved(module, owner, owner.classLoader ?: loader) }
            .fold({ it }, { "unavailable:${it.javaClass.simpleName}" })
    }

    private fun installResolved(module: HookEntry, owner: Class<*>, loader: ClassLoader): String {
        val helper = loader.loadClass("$QS.utils.VivoEffectHelper")
        val effect = loader.loadClass("$QS.utils.VivoEffectView")
        val frame = loader.loadClass("$QS.ui.VivoEffectFrameLayout")
        val factory = loader.loadClass("$QS.ui.VivoThreeLayerMaterialParamsKt")
        val params = loader.loadClass("$QS.ui.VivoThreeLayerMaterialParams")
        val seekBar = loader.loadClass("$QS.ui.VivoQsSeekBar")
        val int = Int::class.javaPrimitiveType
        val bool = Boolean::class.javaPrimitiveType
        val getView = helper.getDeclaredMethod("getView")
        val background = owner.getDeclaredMethod("getEffectBackground")
        val isActive = owner.getMethod("isActive")
        val isEditMode = owner.getMethod("isEditMode")
        val circleColor = owner.getMethod("getCircleColorFromParams")
        val supportsBlur = effect.getMethod("supportBlur")
        val railSupportsBlur = frame.getMethod("supportBlurIgnoreFlag")
        val getIcon = owner.getMethod("getIcon")
        val getGlyph = getIcon.returnType.getMethod("getIconView")
        val handleState = owner.declaredMethods.single {
            it.name == "handleStateChanged" && it.parameterTypes.singleOrNull()?.name ==
                "com.android.systemui.plugins.qs.QSTile\$State"
        }
        val canBlurColor = loader.loadClass("$QS.utils.QsUtils").getDeclaredMethod("colorSupportBlur", int, Context::class.java)
        val setActive = helper.getDeclaredMethod("setTileActive", bool)
        val recipe = helper.getDeclaredMethod("setLightAndDarkMaterialParam", params, params, bool)
        val light = factory.getDeclaredMethod("getQsInActiveMaterialParam")
        val dark = factory.getDeclaredMethod("getQsInActiveMaterialParamDark")
        val fill = View::class.java.getMethod("setBackgroundColor", int)
        val railUpdate = seekBar.getDeclaredMethod("updateBackgroundColor")
        val tileUpdates = listOf(owner, *listOf("VivoSuperQSPanelTileViewImpl", "VivoSuperQSTileViewImpl",
            "VivoSuperQSGroupTileViewImpl", "VivoSuperQSFocusModeViewImpl", "VivoSuperQSConnectGroupTileViewImpl")
            .mapNotNull { runCatching { loader.loadClass("$TILE.$it") }.getOrNull() }.toTypedArray())
            .mapNotNull { runCatching { it.getDeclaredMethod("updateBgColor") }.getOrNull() }
        check(tileUpdates.isNotEmpty() && getView.returnType == View::class.java)

        fun applyAccent(tile: View, accent: Int) {
            val icon = getIcon.invoke(tile) ?: return
            val glyph = getGlyph.invoke(icon) as? ImageView ?: return
            applyGlyph(tile, glyph, accent)
        }

        fun currentHost(chain: XposedInterface.Chain): Scope? {
            val current = scope.get() ?: return null
            return if (getView.invoke(chain.thisObject) === current.host) current else null
        }

        hook(module, canBlurColor) { chain ->
            val current = scope.get() ?: return@hook chain.proceed()
            current.colorGateHit = true
            true
        }
        hook(module, setActive) { chain ->
            if (scope.get()?.tile == true && currentHost(chain) != null && chain.args.firstOrNull() == true)
                chain.proceed(arrayOf<Any?>(false)) else chain.proceed()
        }
        hook(module, recipe) { chain ->
            val current = currentHost(chain) ?: return@hook chain.proceed()
            val result = if (current.tile) {
                val lightParams = light.invoke(null) ?: return@hook chain.proceed()
                val darkParams = dark.invoke(null) ?: return@hook chain.proceed()
                chain.proceed(arrayOf(lightParams, darkParams, chain.args[2]))
            } else chain.proceed()
            current.materialSubmitted = true
            result
        }
        hook(module, fill) { chain ->
            val current = scope.get()
            if (current?.tile == true && current.colorGateHit && current.host === chain.thisObject) chain.proceed(arrayOf<Any?>(Color.TRANSPARENT))
            else chain.proceed()
        }

        hook(module, handleState) { chain ->
            val result = chain.proceed()
            val tile = chain.thisObject as? View ?: return@hook result
            if (Looper.myLooper() == Looper.getMainLooper()) {
                activeAccents[tile]?.let { applyAccent(tile, it) }
            }
            result
        }

        for (update in tileUpdates) hook(module, update) { chain ->
            val tile = chain.thisObject as? View ?: return@hook chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper() || isEditMode.invoke(tile) == true) return@hook chain.proceed()
            val host = background.invoke(tile) as? View ?: return@hook chain.proceed()
            callbacks[tile] = update
            activeAccents.remove(tile)
            if (isActive.invoke(tile) != true ||
                !effect.isInstance(host) || supportsBlur.invoke(host) != true) {
                restoreGlyph(tile)
                return@hook chain.proceed()
            }
            val accent = circleColor.invoke(tile) as? Int
            val current = Scope(host, tile = true)
            val result = withScope(current) { chain.proceed() }
            if (current.materialSubmitted) {
                tileCalls++
                if (accent != null) {
                    activeAccents[tile] = accent
                    applyAccent(tile, accent)
                }
                last = "active-tile:${tile.javaClass.simpleName}"
            }
            result
        }

        hook(module, railUpdate) { chain ->
            val rail = chain.thisObject as? View ?: return@hook chain.proceed()
            if (Looper.myLooper() != Looper.getMainLooper() || !isVolumeRail(rail)) return@hook chain.proceed()
            callbacks[rail] = railUpdate
            if (railSupportsBlur.invoke(rail) != true) {
                restoreRail(rail)
                return@hook chain.proceed()
            }
            val current = Scope(rail, tile = false)
            val result = withScope(current) { chain.proceed() }
            if (current.materialSubmitted) {
                val color = (rail.background as? ColorDrawable)?.color
                if (color != null && Color.alpha(color) > 0) {
                    railFills[rail] = color
                    rail.setBackgroundColor(Color.TRANSPARENT)
                }
                volumeCalls++
                last = "control-volume:${rail.javaClass.simpleName}"
            }
            result
        }
        return "ready tiles=${tileUpdates.size} rail=${railUpdate.name}"
    }

    private fun withScope(current: Scope, action: () -> Any?): Any? {
        val previous = scope.get()
        scope.set(current)
        return try { action() } finally {
            if (previous == null) scope.remove() else scope.set(previous)
        }
    }

    private fun applyGlyph(tile: View, glyph: ImageView, accent: Int) {
        if (Color.alpha(accent) < 128 || colorSpread(accent) < 20) {
            restoreGlyph(tile)
            return
        }
        val prior = iconTints[tile]
        val native = if (prior != null && prior.view.get() === glyph && glyph.imageTintList?.defaultColor == prior.applied)
            prior.original else glyph.imageTintList
        val nativeColor = native?.defaultColor
        if (nativeColor != null && colorSpread(nativeColor) >= 20) return
        val color = accent or Color.BLACK
        if (glyph.imageTintList?.defaultColor == color) return
        restoreGlyph(tile)
        glyph.imageTintList = ColorStateList.valueOf(color)
        iconTints[tile] = IconTint(WeakReference(glyph), native, color)
        iconCalls++
    }

    private fun colorSpread(color: Int) =
        maxOf(Color.red(color), Color.green(color), Color.blue(color)) -
            minOf(Color.red(color), Color.green(color), Color.blue(color))

    private fun restoreGlyph(tile: View) {
        val tint = iconTints.remove(tile) ?: return
        tint.view.get()?.let { if (it.imageTintList?.defaultColor == tint.applied) it.imageTintList = tint.original }
    }

    private fun restoreRail(rail: View) {
        val color = railFills.remove(rail) ?: return
        if ((rail.background as? ColorDrawable)?.color == Color.TRANSPARENT) rail.setBackgroundColor(color)
    }

    fun refreshVisible(): Boolean {
        var deferred = false
        for ((view, method) in callbacks.entries.map { it.key to it.value }) {
            if (!view.isAttachedToWindow) continue
            if (view.isShown && view.windowVisibility == View.VISIBLE) {
                runCatching { method.invoke(view) }.onFailure { last = "refresh-failed:${it.javaClass.simpleName}" }
            } else deferred = true
        }
        return deferred
    }

    private fun hook(module: HookEntry, method: Method, block: (XposedInterface.Chain) -> Any?) {
        method.isAccessible = true
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
            })
    }

    fun diagnosticState() = "setup=$setup activeTiles=$tileCalls controlVolume=$volumeCalls glyphTints=$iconCalls last=$last renderVerified=false"
}
