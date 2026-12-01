package com.example.liquidglass

/** One retry boundary per sleep/wake transition, never one retry per frame. */
class LockscreenWakeEpoch {
    var epoch = 0L
        private set
    var active = false
        private set
    fun update(interactive: Boolean, displayOn: Boolean, aod: Boolean): Boolean {
        val next = interactive && displayOn && !aod
        if (next == active) return false
        active = next
        epoch++
        return true
    }
}
