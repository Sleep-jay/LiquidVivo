package com.LiquidVivo.xposed.hooks

import com.LiquidVivo.R
import com.LiquidVivo.xposed.AppHooker
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.gallery.GalleryBottomBarController
import io.github.libxposed.api.XposedModuleInterface

object GalleryHooker : AppHooker {
    override val packageName = "com.vivo.gallery"
    override val appNameRes = R.string.gallery_app_name
    override val featureSummaryRes = R.string.gallery_app_feature
    override val adaptedVersion = "10.2.6.3"
    override val managementExtra: (@androidx.compose.runtime.Composable () -> Unit) = {
        com.LiquidVivo.ui.screen.apphook.GalleryControlCard()
        com.LiquidVivo.ui.screen.apphook.ClockControlCard(showAppInfo = true)
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(FileManagerHooker, "filemanager", showAppInfo = true)
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(ContactsHooker, "contacts", showAppInfo = true)
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(AppStoreHooker, "appstore", showAppInfo = true)
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(MusicHooker, "music", showAppInfo = true)
        com.LiquidVivo.ui.screen.apphook.SystemAppGlassCard(NotesHooker, "notes", showAppInfo = true)
    }

    override fun onPackageLoaded(module: HookEntry, param: XposedModuleInterface.PackageLoadedParam) {
        if (android.app.Application.getProcessName() == packageName) {
            com.LiquidVivo.xposed.GalleryRestarter.install(module)
            GalleryBottomBarController.install(module, param.defaultClassLoader)
        }
    }
}
