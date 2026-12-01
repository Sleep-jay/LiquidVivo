package com.LiquidVivo.xposed.hooks

import com.LiquidVivo.R
import com.LiquidVivo.xposed.AppHooker
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.SystemAppRestarter
import com.LiquidVivo.xposed.hooks.gallery.GalleryBottomBarController
import io.github.libxposed.api.XposedModuleInterface

object MusicHooker : AppHooker {
    override val packageName = "com.android.bbkmusic"
    override val appNameRes = R.string.music_app_name
    override val featureSummaryRes = R.string.system_app_glass_feature
    override val managementExtra: (@androidx.compose.runtime.Composable () -> Unit) = {
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(this, "music")
    }
    override fun onPackageLoaded(module: HookEntry, param: XposedModuleInterface.PackageLoadedParam) {
        if (android.app.Application.getProcessName() != packageName) return
        SystemAppRestarter.install(module, packageName)
        GalleryBottomBarController.installMusic(module)
    }
}
