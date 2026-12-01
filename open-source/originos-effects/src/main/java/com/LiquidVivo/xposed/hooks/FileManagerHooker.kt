package com.LiquidVivo.xposed.hooks

import com.LiquidVivo.R
import com.LiquidVivo.xposed.AppHooker
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.SystemAppRestarter
import com.LiquidVivo.xposed.hooks.gallery.GalleryBottomBarController
import io.github.libxposed.api.XposedModuleInterface

object FileManagerHooker : AppHooker {
    override val packageName = "com.android.filemanager"
    override val appNameRes = R.string.filemanager_app_name
    override val featureSummaryRes = R.string.system_app_glass_feature
    override val adaptedVersion = "10.0.14.0"
    override val managementExtra: (@androidx.compose.runtime.Composable () -> Unit) = {
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(this, "filemanager")
    }
    override fun onPackageLoaded(module: HookEntry, param: XposedModuleInterface.PackageLoadedParam) {
        if (android.app.Application.getProcessName() == packageName) {
            SystemAppRestarter.install(module, packageName)
            GalleryBottomBarController.installFileManager(module)
        }
    }
}
