package com.example.liquidglass

import android.graphics.Path
import android.graphics.Rect
import android.view.View
import java.util.WeakHashMap

/** Immutable clip geometry shared by successive recordings of one host.
 * Never mutate a returned path: an older display list can still reference it.
 */
internal object LensClipPaths {
    private class Entry(val left: Float, val top: Float, val width: Float, val height: Float,
                        val radius: Float, val circle: Boolean, val path: Path)
    private val entries = WeakHashMap<View, Entry>()
    private var builds = 0L
    private var hits = 0L

    @Synchronized
    fun get(view: View, radius: Float, circle: Boolean, effective: Rect?): Path? {
        val left = (effective?.left ?: 0).toFloat()
        val top = (effective?.top ?: 0).toFloat()
        val width = (effective?.width() ?: view.width).toFloat()
        val height = (effective?.height() ?: view.height).toFloat()
        if (width <= 0f || height <= 0f) return null
        val r = if (circle) 0f else minOf(radius, minOf(width, height) * 0.5f)
        val old = entries[view]
        if (old != null && old.left == left && old.top == top && old.width == width &&
            old.height == height && old.radius == r && old.circle == circle) {
            hits++
            return old.path
        }
        val path = Path()
        if (circle) path.addOval(left, top, left + width, top + height, Path.Direction.CW)
        else path.addRoundRect(left, top, left + width, top + height, r, r, Path.Direction.CW)
        entries[view] = Entry(left, top, width, height, r, circle, path)
        builds++
        return path
    }

    @Synchronized
    fun diagnosticState() = "policy=immutable-live-geometry-v1 hosts=${entries.size} builds=$builds hits=$hits returnedPathsMutated=false"
}
