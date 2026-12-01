package com.LiquidVivo.xposed.hooks.systemui

import android.graphics.Paint
import android.view.View
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** The window stays hardware accelerated; an offscreen layer cannot clear the shade beneath it. */
internal class ControlGlassDrawingLayers {
    private class Lease(var requested: Int, var users: Int = 1) {
        var writing = false
    }

    private val leases = WeakHashMap<View, Lease>()
    @Volatile private var acquired = 0L
    @Volatile private var suppressed = 0L
    @Volatile private var restored = 0L

    fun acquire(background: View, owner: View, owned: MutableList<WeakReference<View>>) {
        val chain = generateSequence(background) { it.parent as? View }
            .take(12).takeWhile { it !== owner }.toList()
        check(background === owner || chain.lastOrNull()?.parent === owner)
        for (view in chain + owner) {
            val current = leases[view]
            if (current != null) {
                current.users++
                owned.add(WeakReference(view))
                continue
            }
            val type = view.layerType
            check(type == View.LAYER_TYPE_NONE || type == View.LAYER_TYPE_HARDWARE)
            val lease = Lease(type)
            leases[view] = lease
            owned.add(WeakReference(view))
            if (type == View.LAYER_TYPE_HARDWARE) {
                write(view, lease, View.LAYER_TYPE_NONE)
                acquired++
            }
        }
    }

    fun intercept(view: View, type: Int, paint: Paint?): Boolean {
        val lease = leases[view] ?: return false
        if (lease.writing) return false
        lease.requested = type
        if (type != View.LAYER_TYPE_HARDWARE || paint != null) return false
        suppressed++
        return true
    }

    fun release(owned: List<WeakReference<View>>): List<WeakReference<View>> {
        val pending = ArrayList<WeakReference<View>>()
        for (reference in owned.asReversed()) {
            val view = reference.get() ?: continue
            val lease = leases[view] ?: continue
            if (lease.users > 1) {
                lease.users--
                continue
            }
            try {
                if (view.layerType == View.LAYER_TYPE_NONE && lease.requested != View.LAYER_TYPE_NONE) {
                    write(view, lease, lease.requested)
                    restored++
                }
                leases.remove(view)
            } catch (_: Exception) {
                pending.add(reference)
            }
        }
        return pending.asReversed()
    }

    private fun write(view: View, lease: Lease, type: Int) {
        lease.writing = true
        try {
            view.setLayerType(type, null)
        } finally {
            lease.writing = false
        }
    }

    fun diagnosticState() = "releasedCaches=$acquired suppressedRestores=$suppressed restoredCaches=$restored"
}
