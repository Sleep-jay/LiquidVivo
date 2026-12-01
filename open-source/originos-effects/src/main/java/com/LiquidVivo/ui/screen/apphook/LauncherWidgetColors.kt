package com.LiquidVivo.ui.screen.apphook

import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.LiquidVivo.R
import com.LiquidVivo.xposed.hooks.launcher.WidgetGlassController
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.preference.ArrowPreference

/** Keep the two adaptive branches beside the desktop widget switch and blur. */
@Composable
internal fun LauncherWidgetColors(prefs: SharedPreferences) = AdaptiveWidgetColors(prefs,
    WidgetGlassController.KEY_BRIGHT_TEXT, WidgetGlassController.KEY_DARK_TEXT,
    R.string.launcher_widget_bright_color, R.string.launcher_widget_dark_color, "launcher")

@Composable
internal fun LockWidgetColors(prefs: SharedPreferences) = AdaptiveWidgetColors(prefs,
    com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings.KEY_WIDGET_BRIGHT_COLOR,
    com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings.KEY_WIDGET_DARK_COLOR,
    R.string.lock_widget_bright_color, R.string.lock_widget_dark_color, "lock_widget")

@Composable
private fun AdaptiveWidgetColors(prefs: SharedPreferences, brightKey: String, darkKey: String,
    brightTitle: Int, darkTitle: Int, searchScope: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bright by remember(prefs) { mutableStateOf(prefs.getInt(brightKey, android.graphics.Color.BLACK)) }
    var dark by remember(prefs) { mutableStateOf(prefs.getInt(darkKey, android.graphics.Color.WHITE)) }
    var editing by remember { mutableStateOf<Boolean?>(null) }
    var draft by remember { mutableStateOf(android.graphics.Color.BLACK) }
    var saving by remember { mutableStateOf(false) }
    for (onBright in listOf(true, false)) {
        val row: @Composable () -> Unit = {
            ArrowPreference(
                title = stringResource(if (onBright) brightTitle else darkTitle),
                summary = stringResource(R.string.launcher_widget_color_value, (if (onBright) bright else dark) and 0xFFFFFF),
                onClick = { if (!saving) { draft = if (onBright) bright else dark; editing = onBright } },
            )
        }
        when {
            searchScope == "launcher" && onBright -> com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_bright_color/0") { row() }
            searchScope == "launcher" -> com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_dark_color/0") { row() }
            onBright -> com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_widget_bright_color/0") { row() }
            else -> com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_widget_dark_color/0") { row() }
        }
    }

    editing?.let { onBright ->
        val theme = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { if (!saving) editing = null },
            containerColor = theme.surfaceContainer,
            titleContentColor = theme.onSurface,
            textContentColor = theme.onSurface,
            title = { Text(stringResource(if (onBright) brightTitle else darkTitle)) },
            text = {
                Column {
                    Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp))
                        .background(Color(draft or android.graphics.Color.BLACK)))
                    VolumeColorPalette(draft) { if (!saving) draft = it or android.graphics.Color.BLACK }
                    TextButton(enabled = !saving, onClick = {
                        draft = if (onBright) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    }) { Text(stringResource(R.string.launcher_widget_color_reset)) }
                }
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    saving = true
                    val selected = draft or android.graphics.Color.BLACK
                    scope.launch {
                        val key = if (onBright) brightKey else darkKey
                        if (saveLauncherValue(context, key, selected)) {
                            if (onBright) bright = selected else dark = selected
                            editing = null
                        } else Toast.makeText(context, context.getString(R.string.launcher_save_failed), Toast.LENGTH_SHORT).show()
                        saving = false
                    }
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { editing = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}
