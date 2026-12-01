package com.example.liquidglass

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Shared rim for glass surfaces that already draw their own material. */
class DirectionalRimOverlay {

    fun draw(canvas: Canvas, width: Float, height: Float, radius: Float, light: Boolean, strength: Float): Boolean =
        draw(canvas, 0f, 0f, width, height, radius, radius, radius, radius, light, strength, 1f)

    fun drawNativeShadow(canvas: Canvas, left: Float, top: Float, width: Float, height: Float, radius: Float): Boolean =
        drawNativeShadow(canvas, left, top, width, height, radius, radius, radius, radius)

    fun drawNativeShadow(canvas: Canvas, left: Float, top: Float, width: Float, height: Float,
        tl: Float, tr: Float, br: Float, bl: Float, alpha: Int = 255,
    ): Boolean =
        draw(canvas, left, top, width, height, tl, tr, br, bl,
            light = true, strength = 0.94f, widthScale = 1f, shadowOnly = true, alpha = alpha)

    fun drawExteriorShadow(canvas: Canvas, frame: android.graphics.Rect, radius: Float, alpha: Int): Boolean =
        draw(canvas, frame.left.toFloat(), frame.top.toFloat(), frame.width().toFloat(), frame.height().toFloat(),
            radius, radius, radius, radius, light = true, strength = 0.94f, widthScale = 1f,
            alpha = alpha, exteriorOnly = true)

    fun drawInsetNativeShadow(canvas: Canvas, frame: android.graphics.Rect,
        tl: Float, tr: Float, br: Float, bl: Float,
    ): Boolean = draw(canvas, frame.left.toFloat(), frame.top.toFloat(), frame.width().toFloat(),
        frame.height().toFloat(), tl, tr, br, bl, light = true, strength = .94f, widthScale = 1f,
        shadowOnly = true, inset = true)

    private enum class Mode { FULL, NATIVE, EXTERIOR, INSET_NATIVE }

    private data class Shape(
        val width: Float, val height: Float,
        val tl: Float, val tr: Float, val br: Float, val bl: Float,
        val scale: Float, val mode: Mode,
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val darkFeather = Path()
    private val darkCore = Path()
    private val lightShoulder = Path()
    private val lightCrest = Path()
    private var cachedShape: Shape? = null
    private val nativeFeather = Path()
    private val nativeCore = Path()

    /** Builds an exterior band from a single convex native outline in local pixels. */
    fun setNativeContour(contour: Path?, bounds: RectF) {
        nativeFeather.rewind()
        nativeCore.rewind()
        if (contour == null || bounds.isEmpty) return
        val measure = PathMeasure(contour, true)
        val length = measure.length
        if (length <= 0f || !length.isFinite() || measure.nextContour()) return
        measure.setPath(contour, true)
        val count = (length / 2f).toInt().coerceIn(48, 1024)
        val point = FloatArray(2)
        val tangent = FloatArray(2)
        val samples = FloatArray(count * 5)
        for (i in 0 until count) {
            if (!measure.getPosTan(length * i / count, point, tangent)) return
            val normalX = tangent[1]
            val normalY = -tangent[0]
            val direction = if (normalX * (point[0] - bounds.centerX()) +
                normalY * (point[1] - bounds.centerY()) >= 0f) 1f else -1f
            val offset = i * 5
            samples[offset] = point[0]
            samples[offset + 1] = point[1]
            samples[offset + 2] = normalX * direction
            samples[offset + 3] = normalY * direction
            samples[offset + 4] = normalX * normalX
        }
        fun band(path: Path, start: Float, end: Float) {
            path.fillType = Path.FillType.EVEN_ODD
            for (edge in floatArrayOf(start, end)) {
                for (i in 0 until count) {
                    val index = i * 5
                    val width = edge * samples[index + 4]
                    val x = samples[index] + width * samples[index + 2]
                    val y = samples[index + 1] + width * samples[index + 3]
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
            }
        }
        band(nativeFeather, 0f, 1.82f)
        band(nativeCore, .13f, 1.18f)
    }

    fun drawNativeContour(canvas: Canvas, alpha: Int): Boolean {
        if (!GlassRimSettings.enabled || alpha <= 0 || nativeCore.isEmpty) return false
        paint.color = Color.BLACK
        paint.alpha = (alpha.coerceAtMost(255) * .22f).roundToInt()
        canvas.drawPath(nativeFeather, paint)
        paint.alpha = (alpha.coerceAtMost(255) * .83f).roundToInt()
        canvas.drawPath(nativeCore, paint)
        GlassRimSettings.overlayDraws++
        return true
    }

    internal fun draw(
        canvas: Canvas, left: Float, top: Float, width: Float, height: Float,
        tl: Float, tr: Float, br: Float, bl: Float, light: Boolean, strength: Float, widthScale: Float,
        shadowOnly: Boolean = false, alpha: Int = 255, exteriorOnly: Boolean = false, inset: Boolean = false,
    ): Boolean {
        if (!GlassRimSettings.enabled || !left.isFinite() || !top.isFinite() ||
            !width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f ||
            !strength.isFinite() || strength <= 0f || !widthScale.isFinite() || widthScale <= 0f || alpha <= 0 ||
            !tl.isFinite() || !tr.isFinite() || !br.isFinite() || !bl.isFinite()
        ) return false

        val halfSide = minOf(width, height) / 2f
        val scale = minOf(widthScale, halfSide / 5.5f)
        val mode = when {
            inset -> Mode.INSET_NATIVE
            exteriorOnly -> Mode.EXTERIOR
            shadowOnly -> Mode.NATIVE
            else -> Mode.FULL
        }
        return try {
            val shape = cachedShape
            if (shape == null || shape.width != width || shape.height != height ||
                shape.tl != tl || shape.tr != tr || shape.br != br || shape.bl != bl ||
                shape.scale != scale || shape.mode != mode) {
                val next = Shape(width, height, tl, tr, br, bl, scale, mode)
                prepare(next)
                cachedShape = next
            }
            val saved = canvas.save()
            try {
                canvas.translate(left, top)
                val opacity = strength.coerceAtMost(1f)
                val dark = alpha.coerceAtMost(255) * opacity * (2f - opacity) * if (light) 1f else .89f
                paint.color = Color.BLACK
                paint.alpha = (dark * .22f).roundToInt()
                canvas.drawPath(darkFeather, paint)
                paint.alpha = (dark * .83f).roundToInt()
                canvas.drawPath(darkCore, paint)

                if (mode != Mode.EXTERIOR) {
                    val highlight = alpha.coerceAtMost(255) * opacity * if (mode == Mode.FULL) 1f else .42f
                    paint.color = Color.WHITE
                    paint.alpha = (highlight * .12f).roundToInt()
                    canvas.drawPath(lightShoulder, paint)
                    paint.alpha = (highlight * .38f).roundToInt()
                    canvas.drawPath(lightCrest, paint)
                }
            } finally {
                canvas.restoreToCount(saved)
            }
            GlassRimSettings.overlayDraws++
            true
        } catch (error: RuntimeException) {
            cachedShape = null
            GlassRimSettings.overlayFailures++
            if (GlassRimSettings.overlayFailures == 1L)
                android.util.Log.w("GlassRim", "Directional rim path unavailable", error)
            false
        }
    }

    private fun prepare(shape: Shape) {
        val exterior = shape.mode == Mode.EXTERIOR
        if (shape.mode == Mode.INSET_NATIVE) {
            makeBand(darkFeather, shape, lateral = true, inner = -1.94f, outer = 0f)
            makeBand(darkCore, shape, lateral = true, inner = -1.24f, outer = -.12f)
        } else {
            makeBand(darkFeather, shape, lateral = true, inner = if (exterior) 0f else -.16f, outer = 1.82f)
            makeBand(darkCore, shape, lateral = true, inner = if (exterior) .20f else .04f, outer = 1.24f)
        }
        if (!exterior) {
            val start = if (shape.mode == Mode.FULL) 0f else -.85f
            makeBand(lightShoulder, shape, lateral = false, inner = -4.0f, outer = start)
            makeBand(lightCrest, shape, lateral = false, inner = -1.8f, outer = start)
        }
    }

    private fun makeBand(path: Path, shape: Shape, lateral: Boolean, inner: Float, outer: Float) {
        // Both contours converge at the poles and bound only the rim. A draw
        // can never paint the interior of the underlying card or button.
        path.rewind()
        path.fillType = Path.FillType.EVEN_ODD
        addContour(path, shape, lateral, outer)
        addContour(path, shape, lateral, inner)
    }

    private fun addContour(path: Path, shape: Shape, lateral: Boolean, edge: Float) {
        val maxRadius = minOf(shape.width, shape.height) / 2f
        for (corner in cornerNormals.indices) {
            val rawRadius = when (corner) {
                0 -> shape.tr
                1 -> shape.br
                2 -> shape.bl
                else -> shape.tl
            }
            val radius = rawRadius.coerceIn(0f, maxRadius)
            val centerX = if (corner < 2) shape.width - radius else radius
            val centerY = if (corner == 1 || corner == 2) shape.height - radius else radius
            val normals = cornerNormals[corner]
            for (index in 0 until normals.size step 2) {
                val nx = normals[index]
                val ny = normals[index + 1]
                val axis = abs(if (lateral) nx else ny)
                val taper = axis * axis * (3f - 2f * axis)
                val delta = edge * shape.scale * taper
                // A tight corner can collapse to a point on the inner contour.
                // Shift its center along both inset sides instead of inverting it.
                val inset = minOf(0f, radius + delta)
                val arc = maxOf(0f, radius + delta)
                val x = centerX + arc * nx + if (corner < 2) inset else -inset
                val y = centerY + arc * ny + if (corner == 1 || corner == 2) inset else -inset
                if (corner == 0 && index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
        }
        path.close()
    }

    companion object {
        internal const val RENDERER = "canvas-contour-bands-v1"
        private const val STEPS = 32
        private val cornerNormals = Array(4) { corner ->
            FloatArray((STEPS + 1) * 2).also { normals ->
                for (step in 0..STEPS) {
                    val angle = (-1.0 + corner + step.toDouble() / STEPS) * Math.PI / 2.0
                    normals[step * 2] = cos(angle).toFloat().takeUnless { abs(it) < 1e-6f } ?: 0f
                    normals[step * 2 + 1] = sin(angle).toFloat().takeUnless { abs(it) < 1e-6f } ?: 0f
                }
            }
        }
    }
}

