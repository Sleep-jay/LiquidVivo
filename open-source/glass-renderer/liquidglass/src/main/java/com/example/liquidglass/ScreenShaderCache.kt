package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Shader

/** Shares only immutable bitmap sampling metadata, never a card's mutable RenderNode/effect.
 * Callers must not mutate the returned shader. Eviction drops references without recycling:
 * recorded display lists can still be using an older capture on RenderThread.
 */
internal object ScreenShaderCache {
    private class Entry(val bitmap: Bitmap, val scale: Float, val x: Int, val y: Int,
                        val shader: BitmapShader)
    private val entries = java.util.ArrayDeque<Entry>(2)
    private var hits = 0L
    private var builds = 0L
    private var evictions = 0L

    @Synchronized
    fun get(bitmap: Bitmap, scale: Float, originX: Int, originY: Int): BitmapShader {
        for (entry in entries) {
            if (entry.bitmap === bitmap && entry.scale.toBits() == scale.toBits() &&
                entry.x == originX && entry.y == originY) {
                hits++
                return entry.shader
            }
        }
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(originX.toFloat(), originY.toFloat())
        }
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)
        builds++
        if (entries.size == 2) { entries.removeFirst(); evictions++ }
        entries.addLast(Entry(bitmap, scale, originX, originY, shader))
        return shader
    }

    @Synchronized
    fun clear() { entries.clear() }

    @Synchronized
    fun diagnosticState(): String = "policy=immutable-capture-shader-v1 entries=${entries.size} maxEntries=2 builds=$builds hits=$hits evictions=$evictions recycledByCache=false renderVerified=false"
}
