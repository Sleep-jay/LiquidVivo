package com.LiquidVivo.xposed.hooks.launcher

import android.appwidget.AppWidgetHostView
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewGroup
import com.example.liquidglass.HookGlassController

/** XML-only RemoteViews plates do not necessarily submit Vivo material methods. */
internal object WidgetPlateMatcher {
    private fun neutral(color: Int): Boolean = Color.alpha(color) == 0 ||
        maxOf(Color.red(color), Color.green(color), Color.blue(color)) -
            minOf(Color.red(color), Color.green(color), Color.blue(color)) <= 24

    private fun plain(drawable: Drawable?, depth: Int = 0): Boolean {
        if (drawable == null || depth > 6) return false
        return when (drawable) {
            is ColorDrawable -> neutral(drawable.color)
            is GradientDrawable -> drawable.colors?.all(::neutral)
                ?: drawable.color?.defaultColor?.let(::neutral) ?: false
            is InsetDrawable -> plain(drawable.drawable, depth + 1)
            is LayerDrawable -> drawable.numberOfLayers > 0 &&
                (0 until drawable.numberOfLayers).all { plain(drawable.getDrawable(it), depth + 1) }
            else -> drawable.current.takeIf { it !== drawable }?.let { plain(it, depth + 1) } ?: false
        }
    }

    private fun visibleFill(drawable: Drawable?, depth: Int = 0): Boolean {
        if (drawable == null || depth > 6) return false
        return when (drawable) {
            is ColorDrawable -> Color.alpha(drawable.color) > 0
            is GradientDrawable -> drawable.colors?.any { Color.alpha(it) > 0 }
                ?: (drawable.color?.defaultColor?.let { Color.alpha(it) > 0 } ?: false)
            is InsetDrawable -> visibleFill(drawable.drawable, depth + 1)
            is LayerDrawable -> (0 until drawable.numberOfLayers).any { visibleFill(drawable.getDrawable(it), depth + 1) }
            else -> drawable.current.takeIf { it !== drawable }?.let { visibleFill(it, depth + 1) } ?: false
        }
    }

    fun matches(view: View, host: AppWidgetHostView): Boolean {
        if (view === host || view !is ViewGroup || view.width <= 0 || view.height <= 0 ||
            host.width <= 0 || host.height <= 0 || view.width < host.width * .8f ||
            view.height < host.height * .8f || !plain(view.background) || !visibleFill(view.background)) return false
        val provider = host.appWidgetInfo?.provider?.packageName
        val entry = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
        // These roots are clipped by the widget host on some ROM/provider
        // versions, so their own Outline can have radius=0 or be a path.
        val knownRoot = provider == "com.vivo.widget.timemanager" && entry == "widget_root_view" ||
            provider == "com.vivo.widget.calendar" && entry in setOf("month_widget_layout", "new_month_layout")
        return knownRoot || (HookGlassController.romRadiusOf(view) ?: 0f) > 0f
    }
}
