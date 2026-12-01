package com.example.liquidglass

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Rebuild only moving glass display lists. Parent RenderNode animation does not call child onDraw. */
internal object LockscreenGlassFrames {
    private class Host {
        val matrix = Matrix()
        val values = FloatArray(18)
        val previous = FloatArray(18) { Float.NaN }
        val part = FloatArray(9)
        val location = IntArray(2)
        var bitmap = WeakReference<Bitmap>(null)
        var generation = -1
        var live = false
        var lastLiveDraw = 0L
        var observer: ViewTreeObserver? = null
        var listener: ViewTreeObserver.OnPreDrawListener? = null
    }
    private val hosts = WeakHashMap<View, Host>()
    private var scheduled = false
    private var lockCheckedAt = -1000L
    private var locked = false
    private var checks = 0L
    private var invalidations = 0L
    private var failures = 0L
    private var last = "not-started"

    private fun sample(view: View, state: Host) {
        state.matrix.reset()
        view.transformMatrixToGlobal(state.matrix)
        state.matrix.getValues(state.part)
        view.getLocationOnScreen(state.location)
        LockscreenWallpaperMapping.alignScreenOrigin(state.part, state.location)
        state.part.copyInto(state.values)
        val bitmap = state.bitmap.get()
        val mapped = bitmap != null && !bitmap.isRecycled &&
            LockscreenWallpaperMapping.map(view, bitmap, state.matrix)
        if (mapped) state.matrix.getValues(state.part) else state.part.fill(0f)
        state.part.copyInto(state.values, 9)
        val generation = bitmap?.takeUnless { it.isRecycled }?.generationId ?: -1
        val now = SystemClock.uptimeMillis()
        checks++
        if (!state.values.contentEquals(state.previous) || generation != state.generation ||
            state.live && now - state.lastLiveDraw >= 50L) {
            state.values.copyInto(state.previous); state.generation = generation
            state.lastLiveDraw = now
            view.invalidate()
            invalidations++
            last = if (mapped) "moving:host-and-wallpaper" else "moving:host-wallpaper-fit-fallback"
        }
    }

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(time: Long) {
            scheduled = false
            val now = SystemClock.uptimeMillis()
            val first = hosts.keys.firstOrNull()
            if (first != null && now - lockCheckedAt >= 250L) {
                locked = runCatching { first.context.getSystemService(KeyguardManager::class.java).isKeyguardLocked }.getOrDefault(false)
                lockCheckedAt = now
            }
            hosts.entries.toList().forEach { (view, state) ->
                if (!locked || !view.isAttachedToWindow || !view.isShown || view.display?.state != Display.STATE_ON) {
                    view.invalidate() // Let native clock/material fallback run on unlock.
                    release(view)
                } else try { sample(view, state) }
                catch (error: Exception) { failures++; last = "stopped:${error.javaClass.simpleName}"; release(view) }
            }
            schedule()
        }
    }
    private fun schedule() {
        if (!scheduled && hosts.isNotEmpty()) {
            scheduled = true
            Choreographer.getInstance().postFrameCallback(callback)
        }
    }
    fun track(view: View, bitmap: Bitmap?, live: Boolean = false) {
        if (view !in hosts && hosts.size >= 8) return
        val state = hosts.getOrPut(view) { Host() }
        state.bitmap = WeakReference(bitmap)
        state.live = live
        val observer = view.viewTreeObserver
        if (state.observer !== observer && observer.isAlive) {
            unbind(state)
            val reference = WeakReference(view)
            state.listener = ViewTreeObserver.OnPreDrawListener {
                val current = reference.get()
                if (current != null && hosts[current] === state) {
                    try { sample(current, state) }
                    catch (error: Exception) { failures++; last = "predraw:${error.javaClass.simpleName}"; release(current) }
                }
                true
            }
            state.observer = observer
            observer.addOnPreDrawListener(state.listener)
        }
        schedule()
    }
    private fun unbind(state: Host) {
        state.listener?.let { listener -> state.observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener) }
        state.listener = null; state.observer = null
    }
    fun release(view: View) {
        hosts.remove(view)?.let { unbind(it) }
        if (hosts.isEmpty() && scheduled) {
            Choreographer.getInstance().removeFrameCallback(callback)
            scheduled = false
        }
    }
    fun release() { hosts.keys.toList().forEach { release(it) } }
    fun diagnosticState() = "lockMotionHosts=${hosts.size} lockMotionScheduled=$scheduled lockMotionChecks=$checks lockMotionInvalidations=$invalidations lockMotionFailures=$failures lockMotionLast=$last"
}
