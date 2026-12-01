package com.LiquidVivo.xposed.hooks.systemui

import android.content.res.Resources
import android.view.View
import java.util.WeakHashMap

/** Bounded lookup on draw hot paths. Most SystemUI views are not clock/template candidates. */
internal object LockScreenResourceNames {
    private val names = WeakHashMap<Resources, MutableMap<Int, String>>()
    fun entry(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id ushr 24 == 0) return ""
        val resources = view.resources
        synchronized(names) {
            val cache = names.getOrPut(resources) { HashMap() }
            return cache.getOrPut(id) {
                if (cache.size >= 2048) cache.clear()
                runCatching { resources.getResourceEntryName(id) }.getOrDefault("")
            }
        }
    }
}
