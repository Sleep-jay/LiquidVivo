package com.example.liquidglass

import android.graphics.Bitmap
import android.os.SystemClock

/** Cache-only wallpaper ImageView mapping for lock glass; no display capture. */
internal object LockscreenWallpaperMapping {
    private var glyphWallpaperImage = java.lang.ref.WeakReference<android.widget.ImageView>(null)
    private var glyphWallpaperSearchAt = -1000L

    /** Use only a real ImageView containing this exact bitmap. No inferred private fields or capture. */
    private fun find(host: android.view.View, bitmap: Bitmap?): android.widget.ImageView? {
        fun matches(image: android.widget.ImageView) = image.isAttachedToWindow &&
            (image.rootView === host.rootView) && (image.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { !it.isRecycled && (bitmap == null || it === bitmap) } == true
        var image = glyphWallpaperImage.get()?.takeIf { matches(it) }
        val now = SystemClock.uptimeMillis()
        if (image == null && now - glyphWallpaperSearchAt >= 1000L) {
            glyphWallpaperSearchAt = now
            val queue = java.util.ArrayDeque<android.view.View>()
            queue.add(host.rootView)
            var visited = 0
            while (queue.isNotEmpty() && visited++ < 4096) {
                val node = queue.removeFirst()
                val entry = runCatching { node.resources.getResourceEntryName(node.id) }.getOrDefault("")
                if (entry == "vivo_keyguard_view_wallpaper") {
                    val children = java.util.ArrayDeque<android.view.View>()
                    children.add(node)
                    var checked = 0
                    while (children.isNotEmpty() && checked++ < 256) {
                        val candidate = children.removeFirst()
                        if (candidate is android.widget.ImageView && matches(candidate)) { image = candidate; break }
                        if (candidate is android.view.ViewGroup) for (i in 0 until candidate.childCount) children.add(candidate.getChildAt(i))
                    }
                    break
                }
                if (node is android.view.ViewGroup) for (i in 0 until node.childCount) queue.add(node.getChildAt(i))
            }
            glyphWallpaperImage = java.lang.ref.WeakReference(image)
        }
        return image
    }
    fun bitmap(host: android.view.View): Bitmap? = (find(host, null)?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
    fun alignScreenOrigin(values: FloatArray, location: IntArray) {
        // Keep fractional animation translation; only reconcile the integral window origin.
        values[2] += location[0] - Math.round(values[2])
        values[5] += location[1] - Math.round(values[5])
    }
    fun map(host: android.view.View, bitmap: Bitmap, output: android.graphics.Matrix): Boolean {
        val target = find(host, bitmap) ?: return false
        val drawable = target.drawable as? android.graphics.drawable.BitmapDrawable ?: return false
        if (drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) return false
        val global = android.graphics.Matrix()
        target.transformMatrixToGlobal(global)
        val values = FloatArray(9)
        val location = IntArray(2)
        global.getValues(values); target.getLocationOnScreen(location)
        alignScreenOrigin(values, location)
        if (!values.all { it.isFinite() } || values[6] != 0f || values[7] != 0f || values[8] != 1f) return false
        global.setValues(values)
        output.setScale(drawable.intrinsicWidth.toFloat() / bitmap.width, drawable.intrinsicHeight.toFloat() / bitmap.height)
        output.postConcat(target.imageMatrix)
        output.postTranslate(target.paddingLeft.toFloat(), target.paddingTop.toFloat())
        output.postConcat(global)
        return true
    }
}
