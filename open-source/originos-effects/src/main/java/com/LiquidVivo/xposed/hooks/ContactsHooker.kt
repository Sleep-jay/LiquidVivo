package com.LiquidVivo.xposed.hooks

import com.LiquidVivo.R
import com.LiquidVivo.xposed.AppHooker
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.SystemAppRestarter
import com.LiquidVivo.xposed.hooks.gallery.GalleryBottomBarController
import io.github.libxposed.api.XposedModuleInterface

object ContactsHooker : AppHooker {
    override val packageName = "com.android.contacts"
    override val appNameRes = R.string.contacts_app_name
    override val featureSummaryRes = R.string.system_app_glass_feature
    override val adaptedVersion = "16.2.5.7"
    override val managementExtra: (@androidx.compose.runtime.Composable () -> Unit) = {
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(this, "contacts")
    }
    override fun onPackageLoaded(module: HookEntry, param: XposedModuleInterface.PackageLoadedParam) {
        if (android.app.Application.getProcessName() == packageName) {
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            SystemAppRestarter.install(module, packageName)
            com.LiquidVivo.xposed.hooks.gallery.ContactsDialpadController.install(module, param.defaultClassLoader)
            GalleryBottomBarController.installContacts(module)
            com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("contactsHookEntry",
                "contacts installers returned elapsedUs=" +
                    ((android.os.SystemClock.elapsedRealtimeNanos() - started) / 1000L) +
                    " renderVerified=false")
        }
    }
}
