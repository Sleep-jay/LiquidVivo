package com.LiquidVivo.xposed.hooks.systemui

import android.content.res.Resources
import com.LiquidVivo.BuildConfig

/** The running DEX can outlive its APK during replacement. Never use compiled IDs against a new APK. */
internal object HookModuleStrings {
    private var failures = 0L
    private var last = "unseen"
    fun read(resources: Resources, name: String, vararg args: Any): String? = try {
        val id = resources.getIdentifier(name, "string", BuildConfig.APPLICATION_ID)
        if (id == 0 || resources.getResourceEntryName(id) != name || resources.getResourceTypeName(id) != "string") {
            failures++; last = "missing:$name"; null
        } else resources.getString(id, *args)
    } catch (error: Exception) {
        failures++; last = "unavailable:$name:${error.javaClass.simpleName}"; null
    }
    fun diagnosticState() = "idPolicy=name-resolved failures=$failures last=$last"
}
