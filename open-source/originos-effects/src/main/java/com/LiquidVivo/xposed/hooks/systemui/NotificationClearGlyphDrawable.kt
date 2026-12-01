package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** Only the X; the glass renderer owns the circular plate and its clipping. */
internal class NotificationClearGlyphDrawable(private val foreground: () -> Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private var glyphAlpha = 255

    override fun draw(canvas: Canvas) {
        val size = minOf(bounds.width(), bounds.height()).toFloat()
        if (size <= 0f) return
        val cx = bounds.left + bounds.width() * 0.5f
        val cy = bounds.top + bounds.height() * 0.5f
        val half = size * 0.15f
        paint.color = foreground()
        paint.alpha = glyphAlpha
        paint.strokeWidth = (size * 0.035f).coerceAtLeast(1f)
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint)
        canvas.drawLine(cx + half, cy - half, cx - half, cy + half, paint)
    }

    override fun setAlpha(alpha: Int) { glyphAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Drawable opacity is no longer used by the renderer")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
