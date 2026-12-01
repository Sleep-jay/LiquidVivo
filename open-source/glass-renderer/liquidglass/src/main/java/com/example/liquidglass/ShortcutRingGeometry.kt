package com.example.liquidglass

import android.graphics.Matrix
import android.view.View

/** Preserve the animated button centre while keeping the optical annulus round in screen pixels. */
object ShortcutRingGeometry {
    fun screenFrame(host: View): Matrix {
        val global = Matrix()
        host.transformMatrixToGlobal(global)
        val centre = floatArrayOf(host.width / 2f, host.height / 2f)
        global.mapPoints(centre)
        return Matrix().apply { setTranslate(centre[0] - host.width / 2f, centre[1] - host.height / 2f) }
    }
}
