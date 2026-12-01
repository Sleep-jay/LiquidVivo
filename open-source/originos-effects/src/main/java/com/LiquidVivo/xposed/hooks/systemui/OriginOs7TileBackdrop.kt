package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** Temporary ownership of the material on the existing tile background view. */
internal class OriginOs7TileBackdrop(
    private val active: () -> Boolean,
    private val eligible: (View) -> Boolean,
    private val nativeShape: (View) -> NativeShape?,
) : View.OnLayoutChangeListener, View.OnAttachStateChangeListener {
    internal data class NativeShape(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        val radiusX: Float, val radiusY: Float,
    )

    internal class NativeCalls(
        val optics: Os7CompositorOptics,
        val clearMaterial: (View) -> Unit,
        val restoreMaterial: (View) -> Unit,
        val layers: ControlGlassDrawingLayers = ControlGlassDrawingLayers(),
    )

    private class Binding(owner: View) {
        val owner = WeakReference(owner)
        var original: Drawable? = null
        var replayColor: ColorDrawable? = null
        var glass: Os7CompositorOptics.Surface? = null
        var shape: NativeShape? = null
        var materialTouched = false
        var owns = false
        var failed = false
        var writing = false
        var drawingLayers: List<WeakReference<View>> = emptyList()
    }

    private val bindings = WeakHashMap<View, Binding>()
    private val main = Handler(Looper.getMainLooper())
    private var native: NativeCalls? = null
    @Volatile private var setup = "not-initialized"
    @Volatile private var mounts = 0L
    @Volatile private var restores = 0L
    @Volatile private var backgroundWrites = 0L
    @Volatile private var materialWrites = 0L
    @Volatile private var last = "none"

    fun bind(calls: NativeCalls) { native = calls }
    fun interceptLayer(view: View, type: Int, paint: Paint?): Boolean =
        native?.layers?.intercept(view, type, paint) == true

    fun reportSetup(value: String) { setup = value }
    fun reportEventFailure(failure: Throwable) { last = "event-failed-${failure.javaClass.simpleName}" }

    fun observe(view: View, owner: View) {
        val state = bindings[view] ?: Binding(owner).also {
            bindings[view] = it
            view.addOnLayoutChangeListener(this)
            view.addOnAttachStateChangeListener(this)
        }
        if (state.owner.get() !== owner) {
            release(view)
            if (bindings[view] == null) observe(view, owner)
            return
        }
        update(view, state)
    }

    fun release(view: View) {
        val state = bindings[view] ?: return
        restore(view, state)
        if (state.owns || state.materialTouched) return
        bindings.remove(view)
        view.removeOnAttachStateChangeListener(this)
        view.removeOnLayoutChangeListener(this)
    }

    fun refresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::refresh)
            return
        }
        bindings.keys.toList().forEach { view -> bindings[view]?.let { update(view, it) } }
    }

    /** Remember the latest native fill and preserve the glass while this tile owns the view. */
    fun interceptBackground(view: View, drawable: Drawable?): Boolean {
        val state = bindings[view] ?: return false
        if (!ownsWrite(view, state)) return false
        if (drawable != null && drawable !is ColorDrawable && drawable !== state.glass?.background) {
            restore(view, state)
            return false
        }
        if (drawable !== state.glass?.background) state.original = drawable
        backgroundWrites++
        return true
    }

    fun interceptColor(view: View, color: Int): Boolean {
        val state = bindings[view] ?: return false
        if (!ownsWrite(view, state)) return false
        val drawable = state.replayColor ?: ColorDrawable().also { state.replayColor = it }
        drawable.color = color
        state.original = drawable
        backgroundWrites++
        return true
    }

    fun interceptMaterial(view: View): Boolean {
        val state = bindings[view] ?: return false
        if (!ownsWrite(view, state)) return false
        materialWrites++
        return true
    }

    private fun ownsWrite(view: View, state: Binding): Boolean =
        state.owns && !state.failed && !state.writing && active() &&
            view.isAttachedToWindow && view.background === state.glass?.background

    private fun update(view: View, state: Binding) {
        val calls = native ?: return
        if (!active() || state.failed || !view.isAttachedToWindow || !view.isHardwareAccelerated || !eligible(view)) {
            restore(view, state)
            return
        }
        if (view.context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled != true) {
            restore(view, state)
            last = "cross-window-blur-disabled"
            return
        }
        val shape = runCatching { nativeShape(view) }.getOrNull()?.takeIf { it.isUsable(view) }
        if (shape == null) {
            last = "native-shape-unavailable"
            restore(view, state)
            return
        }
        if (state.owns && view.background !== state.glass?.background) {
            // An unobserved vendor write won. Restore bookkeeping before acquiring the new fill.
            restore(view, state)
            if (state.owns || state.materialTouched) return
        }
        if (state.owns && shape == state.shape) return
        if (!state.owns && view.background != null && view.background !is ColorDrawable) {
            last = "native-background-not-flat"
            return
        }
        state.writing = true
        try {
            val glass = state.glass ?: calls.optics.create(view).also { state.glass = it }
            calls.optics.update(view, glass, shape)
            if (!state.owns) {
                val owner = checkNotNull(state.owner.get())
                val drawingLayers = ArrayList<WeakReference<View>>()
                state.drawingLayers = drawingLayers
                calls.layers.acquire(view, owner, drawingLayers)
                state.original = view.background
                state.materialTouched = true
                calls.clearMaterial(view)
                setBackground(view, glass.background)
                check(view.background === glass.background)
            }
            if (!state.owns) {
                state.owns = true
                mounts++
            }
            state.shape = shape
            last = "mounted:${(shape.right - shape.left).toInt()}x${(shape.bottom - shape.top).toInt()}:r=${shape.radiusX},${shape.radiusY}:blur=0"
        } catch (failure: Exception) {
            state.failed = true
            restore(view, state)
            last = "mount-failed-${failure.javaClass.simpleName}"
        } finally {
            state.writing = false
        }
    }

    private fun restore(view: View, state: Binding) {
        if (!state.owns && !state.materialTouched && state.glass == null && state.drawingLayers.isEmpty()) return
        val calls = native ?: return
        state.writing = true
        try {
            var restored = true
            val glass = state.glass
            if (glass != null) {
                runCatching { glass.background.setVisible(false, false) }
                    .onFailure { restored = false; last = "region-hide-${it.javaClass.simpleName}" }
                if (view.background === glass.background || (state.materialTouched && view.background == null)) {
                    runCatching { setBackground(view, state.original) }
                        .onFailure { restored = false; last = "background-restore-${it.javaClass.simpleName}" }
                }
            }
            if (state.materialTouched) {
                runCatching { if (view.isAttachedToWindow) calls.restoreMaterial(view) }
                    .onSuccess { state.materialTouched = false }
                    .onFailure { restored = false; last = "material-restore-${it.javaClass.simpleName}" }
            }
            if (state.drawingLayers.isNotEmpty()) {
                state.drawingLayers = calls.layers.release(state.drawingLayers)
                if (state.drawingLayers.isNotEmpty()) {
                    restored = false
                    last = "drawing-layer-restore-failed"
                }
            }
            if (restored) {
                state.owns = false
                state.original = null
                state.replayColor = null
                state.glass = null
                state.shape = null
                restores++
                last = "native-restored"
            }
        } finally {
            state.writing = false
        }
    }

    private fun setBackground(view: View, drawable: Drawable?) {
        val left = view.paddingStart
        val top = view.paddingTop
        val right = view.paddingEnd
        val bottom = view.paddingBottom
        val relative = view.isPaddingRelative
        val absoluteLeft = view.paddingLeft
        val absoluteRight = view.paddingRight
        view.background = drawable
        if (relative) view.setPaddingRelative(left, top, right, bottom)
        else view.setPadding(absoluteLeft, top, absoluteRight, bottom)
    }

    private fun NativeShape.isUsable(view: View): Boolean =
        left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            left >= 0f && top >= 0f && right <= view.width && bottom <= view.height &&
            right - left >= 3f && bottom - top >= 3f &&
            radiusX.isFinite() && radiusY.isFinite() && radiusX in 0f..((right - left) / 2f) &&
            radiusY in 0f..((bottom - top) / 2f)

    override fun onViewAttachedToWindow(view: View) { bindings[view]?.let { update(view, it) } }
    override fun onViewDetachedFromWindow(view: View) { release(view) }
    override fun onLayoutChange(view: View, l: Int, t: Int, r: Int, b: Int,
        oldL: Int, oldT: Int, oldR: Int, oldB: Int,
    ) {
        if (r != oldR || b != oldB || l != oldL || t != oldT) bindings[view]?.let { update(view, it) }
    }

    fun diagnosticState() =
        "policy=compositor-refraction-v1 blur=0 tintAlpha=18 setup=$setup enabled=${active()} mounts=$mounts restores=$restores " +
            "backgroundWrites=$backgroundWrites materialWrites=$materialWrites last=$last " +
            "drawingLayers={${native?.layers?.diagnosticState() ?: "not-initialized"}} renderVerified=false"

}

/** Resolves the Vivo drawable ABI once. Each tile keeps its region across size and shape changes. */
internal class Os7CompositorOptics {
    private val viewRoot = View::class.java.getDeclaredMethod("getViewRootImpl")
    private val createRegion = viewRoot.returnType.getDeclaredMethod("createBackgroundBlurDrawable")
    private val regionClass = createRegion.returnType
    private val setStyle = regionClass.getMethod("setStyle", Int::class.javaPrimitiveType)
    private val setBlur = regionClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
    private val setGlass = regionClass.getMethod("setGlassEffect", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
    private val setCorners = regionClass.getMethod(
        "setCornerRadius", *Array<Class<*>>(8) { Float::class.javaPrimitiveType!! },
    )

    init {
        check(Drawable::class.java.isAssignableFrom(regionClass))
        check(listOf(viewRoot, createRegion, setStyle, setBlur, setGlass, setCorners).none { Modifier.isStatic(it.modifiers) })
        check(listOf(setStyle, setBlur, setGlass, setCorners).all { it.returnType == Void.TYPE })
    }

    class Surface(val region: Drawable, val tint: GradientDrawable) {
        val background = TileLayers(region, tint)
    }

    class TileLayers(region: Drawable, tint: GradientDrawable) :
        LayerDrawable(arrayOf(region, tint)) {
        init { paddingMode = PADDING_MODE_STACK }

        fun applyInsets(left: Int, top: Int, right: Int, bottom: Int) {
            setLayerInset(0, left, top, right, bottom)
            setLayerInset(1, left, top, right, bottom)
            onBoundsChange(bounds)
        }
    }

    fun create(view: View): Surface {
        val root = checkNotNull(viewRoot.invoke(view))
        val region = createRegion.invoke(root) as Drawable
        // The ViewRoot factory can return an already registered default blur drawable.
        region.setVisible(false, false)
        return Surface(region, GradientDrawable().apply { setColor(0x120e1b2c) })
    }

    fun update(view: View, surface: Surface, shape: OriginOs7TileBackdrop.NativeShape) {
        val left = shape.left.roundToInt()
        val top = shape.top.roundToInt()
        val right = view.width - shape.right.roundToInt()
        val bottom = view.height - shape.bottom.roundToInt()
        val shortSide = minOf(view.width - left - right, view.height - top - bottom)
        val x = shape.radiusX
        val y = shape.radiusY
        val region = surface.region
        region.setVisible(false, false)
        // Style zero is Vivo's custom material. Zero blur still registers its refraction region.
        setStyle.invoke(region, 0)
        setGlass.invoke(region, shortSide * 0.215f, shortSide * 0.256f)
        setCorners.invoke(region, x, y, x, y, x, y, x, y)
        setBlur.invoke(region, 0)
        surface.background.setBounds(0, 0, view.width, view.height)
        surface.background.applyInsets(left, top, right, bottom)
        surface.tint.cornerRadii = floatArrayOf(x, y, x, y, x, y, x, y)
        region.setVisible(surface.background.isVisible, false)
    }
}
