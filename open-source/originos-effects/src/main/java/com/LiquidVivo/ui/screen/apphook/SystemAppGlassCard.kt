package com.LiquidVivo.ui.screen.apphook

import android.widget.Toast
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.LiquidVivo.R
import com.LiquidVivo.xposed.*
import com.LiquidVivo.xposed.hooks.gallery.GalleryGlassSettings
import com.LiquidVivo.ui.screen.home.rememberXposedState
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.SwitchPreference

/** One independently scoped section per installed system UI application. */
@Composable
fun SystemAppGlassCard(hooker: AppHooker, prefix: String, showAppInfo: Boolean = false) {
    val context = LocalContext.current
    val state = rememberXposedState()
    val ready = state is XposedFrameworkState.Active
    val enabled = (state as? XposedFrameworkState.Active)?.scope?.contains(hooker.packageName) == true
    val name = stringResource(hooker.appNameRes)
    val jobs = rememberCoroutineScope()
    var pending by remember(hooker.packageName) { mutableStateOf(false) }
    var restarting by remember(hooker.packageName) { mutableStateOf(false) }
    if (showAppInfo) {
        Spacer(Modifier.height(12.dp))
        AppInformationCard(hooker)
    }
    Card {
        com.LiquidVivo.ui.search.SearchResourceAnchor("apps/$prefix", hooker.appNameRes) { SwitchPreference(
            title = stringResource(R.string.system_app_glass_title, name),
            summary = stringResource(if (enabled) R.string.system_app_glass_scope_ready else R.string.system_app_glass_scope_needed, name),
            checked = enabled, enabled = ready && !pending,
            onCheckedChange = { checked ->
                if (checked) {
                    pending = true
                    XposedState.requestScope(listOf(hooker.packageName),
                        onError = {
                            pending = false; XposedState.refresh()
                            Toast.makeText(context, context.getString(R.string.scope_request_failed), Toast.LENGTH_LONG).show()
                        }, onApproved = {
                            pending = false; XposedState.refresh()
                            Toast.makeText(context, context.getString(R.string.system_app_glass_scope_ready,
                                context.getString(hooker.appNameRes)), Toast.LENGTH_LONG).show()
                        })
                } else {
                    XposedState.removeScope(hooker.packageName)
                    XposedState.refresh()
                }
            }) }
        com.LiquidVivo.ui.search.SearchResourceAnchor("apps/$prefix", R.string.gallery_transparency) { GalleryMaterialSlider(prefix + "_glass_transparency_percent", R.string.gallery_transparency,
            R.string.gallery_transparency_summary, GalleryGlassSettings.DEFAULT_TRANSPARENCY, 100, true, ready) }
        com.LiquidVivo.ui.search.SearchResourceAnchor("apps/$prefix", R.string.gallery_blur) { GalleryMaterialSlider(prefix + "_glass_blur_dp", R.string.gallery_blur,
            R.string.gallery_blur_summary, GalleryGlassSettings.DEFAULT_BLUR, 12, false, ready) }
        com.LiquidVivo.ui.search.SearchResourceAnchor("apps/$prefix", R.string.gallery_vertical_offset) { GalleryMaterialSlider(prefix + "_glass_vertical_offset_dp", R.string.gallery_vertical_offset,
            R.string.gallery_vertical_offset_summary, GalleryGlassSettings.DEFAULT_VERTICAL_OFFSET,
            GalleryGlassSettings.MAX_VERTICAL_OFFSET, false, ready) }
        TextButton(text = stringResource(R.string.system_app_glass_open, name), enabled = enabled, onClick = {
            context.packageManager.getLaunchIntentForPackage(hooker.packageName)?.let { context.startActivity(it) }
        })
        TextButton(text = stringResource(if (restarting) R.string.system_app_glass_restarting else R.string.system_app_glass_restart, name),
            enabled = !pending && !restarting, onClick = {
                restarting = true
                jobs.launch {
                    try {
                        val message = when (SystemAppRestarter.restart(context, hooker.packageName)) {
                            SystemAppRestarter.Result.OPENED -> R.string.system_app_glass_restart_opened
                            SystemAppRestarter.Result.NO_PERMISSION -> R.string.system_app_glass_restart_denied
                            SystemAppRestarter.Result.STOP_UNCONFIRMED -> R.string.system_app_glass_restart_unconfirmed
                            SystemAppRestarter.Result.OPEN_FAILED -> R.string.system_app_glass_restart_failed
                        }
                        Toast.makeText(context, context.getString(message, context.getString(hooker.appNameRes)), Toast.LENGTH_LONG).show()
                    } finally { restarting = false }
                }
            })
    }
}
