package com.LiquidVivo.ui.screen.apphook

import android.widget.Toast
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.LiquidVivo.R
import com.LiquidVivo.ui.screen.home.rememberXposedState
import com.LiquidVivo.xposed.XposedFrameworkState
import com.LiquidVivo.xposed.XposedState
import com.LiquidVivo.xposed.GalleryRestarter
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.gallery.GalleryGlassSettings
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.SliderPreference

/** Scope approval is explicit and reflects the framework result, never a local optimistic flag. */
@Composable
fun GalleryControlCard() {
    val context = LocalContext.current
    val state = rememberXposedState()
    val ready = state is XposedFrameworkState.Active
    val enabled = (state as? XposedFrameworkState.Active)?.scope?.contains("com.vivo.gallery") == true
    var pending by remember { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }
    val jobs = rememberCoroutineScope()
    Card {
        com.LiquidVivo.ui.search.SearchSettingAnchor("apps/gallery_liquid_bar_title/0") { SwitchPreference(
            title = stringResource(R.string.gallery_liquid_bar_title),
            summary = stringResource(if (enabled) R.string.gallery_scope_ready else R.string.gallery_scope_needed),
            checked = enabled,
            enabled = ready && !pending,
            onCheckedChange = { checked ->
                if (checked) {
                    pending = true
                    XposedState.requestScope(listOf("com.vivo.gallery"),
                        onError = {
                            pending = false
                            XposedState.refresh()
                            Toast.makeText(context, context.getString(R.string.scope_request_failed), Toast.LENGTH_LONG).show()
                        },
                        onApproved = {
                            pending = false
                            XposedState.refresh()
                            Toast.makeText(context, context.getString(R.string.gallery_scope_ready), Toast.LENGTH_LONG).show()
                        })
                } else {
                    XposedState.removeScope("com.vivo.gallery")
                    XposedState.refresh()
                }
            },
        ) }
        com.LiquidVivo.ui.search.SearchSettingAnchor("apps/gallery_transparency/0") { GalleryMaterialSlider(GalleryGlassSettings.TRANSPARENCY, R.string.gallery_transparency,
            R.string.gallery_transparency_summary, GalleryGlassSettings.DEFAULT_TRANSPARENCY, 100, true, ready) }
        com.LiquidVivo.ui.search.SearchSettingAnchor("apps/gallery_blur/0") { GalleryMaterialSlider(GalleryGlassSettings.BLUR, R.string.gallery_blur,
            R.string.gallery_blur_summary, GalleryGlassSettings.DEFAULT_BLUR, 12, false, ready) }
        com.LiquidVivo.ui.search.SearchSettingAnchor("apps/gallery_vertical_offset/0") { GalleryMaterialSlider(GalleryGlassSettings.VERTICAL_OFFSET, R.string.gallery_vertical_offset,
            R.string.gallery_vertical_offset_summary, GalleryGlassSettings.DEFAULT_VERTICAL_OFFSET,
            GalleryGlassSettings.MAX_VERTICAL_OFFSET, false, ready) }
        TextButton(text = stringResource(R.string.gallery_open), enabled = enabled, onClick = {
            context.packageManager.getLaunchIntentForPackage("com.vivo.gallery")?.let { context.startActivity(it) }
        })
        TextButton(text = stringResource(if (restarting) R.string.gallery_restarting else R.string.gallery_restart),
            enabled = !restarting && !pending, onClick = {
                restarting = true
                jobs.launch {
                    try {
                        val result = GalleryRestarter.restart(context)
                        val message = when (result) {
                            GalleryRestarter.Result.OPENED -> R.string.gallery_restart_opened
                            GalleryRestarter.Result.NO_PERMISSION -> R.string.gallery_restart_no_permission
                            GalleryRestarter.Result.STOP_UNCONFIRMED -> R.string.gallery_restart_unconfirmed
                            GalleryRestarter.Result.OPEN_FAILED -> R.string.gallery_restart_open_failed
                        }
                        Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
                    } finally { restarting = false }
                }
            })
    }
}

@Composable
internal fun GalleryMaterialSlider(key: String, title: Int, summary: Int, default: Int,
                                  maximum: Int, percent: Boolean, ready: Boolean) {
    val context = LocalContext.current
    val jobs = rememberCoroutineScope()
    val prefs = remember(ready) { XposedState.remotePreferences(HookEntry.PREFS_NAME)
        ?: context.getSharedPreferences(HookEntry.PREFS_NAME, Context.MODE_PRIVATE) }
    var value by remember(key, ready) { mutableStateOf(prefs.getInt(key, default).coerceIn(0, maximum).toFloat()) }
    var saving by remember { mutableStateOf(false) }
    SliderPreference(
        title = stringResource(if (percent) R.string.gallery_percent_value else R.string.gallery_dp_value,
            stringResource(title), value.toInt()),
        summary = stringResource(summary),
        value = value,
        valueRange = 0f..maximum.toFloat(),
        enabled = ready && !saving,
        onValueChange = { value = it.toInt().coerceIn(0, maximum).toFloat() },
        onValueChangeFinished = {
            val next = value.toInt()
            saving = true
            jobs.launch(NonCancellable) {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            val remote = XposedState.remotePreferences(HookEntry.PREFS_NAME) ?: return@runCatching false
                            if (!remote.edit().putInt(key, next).commit()) return@runCatching false
                            context.getSharedPreferences(HookEntry.PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putInt(key, next).apply()
                            true
                        }.getOrDefault(false)
                    }
                    if (!saved) {
                        value = prefs.getInt(key, default).coerceIn(0, maximum).toFloat()
                        Toast.makeText(context, context.getString(R.string.gallery_material_save_failed), Toast.LENGTH_LONG).show()
                    }
                } finally { saving = false }
            }
        },
    )
}
