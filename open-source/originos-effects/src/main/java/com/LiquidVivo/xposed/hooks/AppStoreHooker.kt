package com.LiquidVivo.xposed.hooks

import com.LiquidVivo.R
import com.LiquidVivo.xposed.AppHooker
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.SystemAppRestarter
import com.LiquidVivo.xposed.hooks.gallery.GalleryBottomBarController
import io.github.libxposed.api.XposedModuleInterface

object AppStoreHooker : AppHooker {
    override val packageName = "com.bbk.appstore"
    override val appNameRes = R.string.appstore_app_name
    override val featureSummaryRes = R.string.system_app_glass_feature
    override val managementExtra: (@androidx.compose.runtime.Composable () -> Unit) = {
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(this, "appstore")
    }
    override fun onPackageLoaded(module: HookEntry, param: XposedModuleInterface.PackageLoadedParam) {
        if (android.app.Application.getProcessName() != packageName) return
        SystemAppRestarter.install(module, packageName)
        com.LiquidVivo.xposed.hooks.gallery.AppStoreHoverController.install(module, param.defaultClassLoader)
        GalleryBottomBarController.installAppStore(module)
    }
}
