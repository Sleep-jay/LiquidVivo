package com.LiquidVivo.ui.screen.apphook

import android.content.Context
import com.LiquidVivo.xposed.hooks.launcher.OpeningTiltController
import android.content.SharedPreferences
import android.widget.Toast
import com.LiquidVivo.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.XposedState
import com.LiquidVivo.xposed.hooks.launcher.FolderGlassController
import com.LiquidVivo.xposed.hooks.launcher.WidgetGlassController
import com.LiquidVivo.xposed.hooks.launcher.UninstallDialogGlassController
import com.LiquidVivo.xposed.hooks.launcher.HiboardGlassController
import com.LiquidVivo.xposed.hooks.launcher.RecentsGlassController
import com.LiquidVivo.xposed.hooks.launcher.GlobalSearchGlassController
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop

private val launcherSettingsWriter = Dispatchers.IO.limitedParallelism(1)

internal suspend fun saveLauncherValue(context: Context, key: String, value: Int, boolean: Boolean = false): Boolean =
    withContext(launcherSettingsWriter + NonCancellable) {
        val ring = com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController
        val source = XposedState.hookPreferences()
        val updates = linkedMapOf(key to value)
        val mirror = if (key == ring.MIRROR) value != 0 else source?.getBoolean(ring.MIRROR, true) == true
        if (mirror && key in ring.keys) {
            when (key) {
                ring.LX -> updates[ring.RX] = -value
                ring.RX -> updates[ring.LX] = -value
                ring.LY -> updates[ring.RY] = value
                ring.RY -> updates[ring.LY] = value
                ring.MIRROR -> {
                    updates[ring.RX] = -(source?.getInt(ring.LX, 0) ?: 0)
                    updates[ring.RY] = source?.getInt(ring.LY, 0) ?: 0
                }
            }
        }
        val saved = runCatching {
            val editor = source?.edit() ?: return@runCatching false
            updates.forEach { (k, v) -> if (k == key && boolean) editor.putBoolean(k, v != 0) else editor.putInt(k, v) }
            editor.commit()
        }.getOrDefault(false)
        if (saved) {
            val editor = context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE).edit()
            updates.forEach { (k, v) -> if (k == key && boolean) editor.putBoolean(k, v != 0) else editor.putInt(k, v) }
            editor.apply()
            val proof = android.app.PendingIntent.getBroadcast(context, 0,
                android.content.Intent("com.LiquidVivo.LAUNCHER_UPDATE_PROOF").setPackage(context.packageName),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val targets = if (key in com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings.keys || key in com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController.keys)
                listOf("com.android.systemui", "com.vivo.systemuiplugin")
            else listOf("com.bbk.launcher2", "com.vivo.hiboard", GlobalSearchGlassController.PACKAGE)
            for (target in targets) {
                updates.forEach { (k, v) ->
                    context.sendBroadcast(android.content.Intent(com.LiquidVivo.diagnostics.DiagnosticBridge.LAUNCHER_UPDATE)
                        .setPackage(target).putExtra("reply", proof).putExtra("key", k).putExtra("value", v))
                }
            }
        }
        saved
    }

@Composable
fun LauncherGlassControlCard() {
    val context = LocalContext.current
    val framework = com.LiquidVivo.ui.screen.home.rememberXposedState()
    val local = remember { context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE) }
    val prefs = remember { XposedState.hookPreferences() ?: local }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LauncherGlassSection(R.string.launcher_opening_tilt) {
            LauncherGlassToggle(prefs, OpeningTiltController.ENABLED, R.string.launcher_opening_tilt,
                R.string.launcher_opening_tilt_summary, default = false)
            LauncherGlassSlider(prefs, OpeningTiltController.STRENGTH, R.string.launcher_tilt_strength,
                R.string.launcher_tilt_strength_summary, 100, percent = true, maxValue = 200)
            LauncherGlassSlider(prefs, OpeningTiltController.CENTER, R.string.launcher_tilt_center,
                R.string.launcher_tilt_center_summary, 40, percent = true, maxValue = 100)
            LauncherGlassSlider(prefs, OpeningTiltController.PERSPECTIVE, R.string.launcher_tilt_perspective,
                R.string.launcher_tilt_perspective_summary, 100, percent = true, maxValue = 150)
        }
        CustomIconsCard()
        LauncherGlassSection(R.string.launcher_group_home) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_icons/0") { LauncherGlassToggle(prefs, FolderGlassController.KEY_ICONS, R.string.launcher_glass_icons) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_panel/0") { LauncherGlassToggle(prefs, FolderGlassController.KEY_PANEL, R.string.launcher_glass_panel) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_dock/0") { LauncherGlassToggle(prefs, FolderGlassController.KEY_DOCK, R.string.launcher_glass_dock) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_dock/0") {
                LauncherGlassSlider(prefs, FolderGlassController.KEY_DOCK_BLUR,
                    R.string.launcher_blur_dock, R.string.launcher_blur_dock_summary,
                    fallbackKey = FolderGlassController.KEY_CARD_BLUR)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_search/0") { LauncherGlassToggle(prefs, FolderGlassController.KEY_SEARCH, R.string.launcher_glass_search) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_search_button/0") {
                LauncherGlassSlider(prefs, FolderGlassController.KEY_SEARCH_BUTTON_BLUR,
                    R.string.launcher_blur_search_button, R.string.launcher_blur_search_button_summary,
                    fallbackKey = FolderGlassController.KEY_CARD_BLUR)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_card/0") { LauncherGlassSlider(prefs, FolderGlassController.KEY_CARD_BLUR,
                R.string.launcher_blur_card, R.string.launcher_blur_card_summary) }
        }
        LauncherGlassSection(R.string.launcher_group_long_press) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_menu/0") { LauncherGlassToggle(prefs, FolderGlassController.KEY_MENU, R.string.launcher_glass_menu) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_scene/0") { LauncherGlassSlider(prefs, FolderGlassController.KEY_MENU_SCENE_BLUR,
                R.string.launcher_blur_scene, R.string.launcher_blur_scene_summary, default = 100) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_menu_card/0") { LauncherGlassSlider(prefs, FolderGlassController.KEY_MENU_CARD_BLUR,
                R.string.launcher_blur_menu_card, R.string.launcher_blur_menu_card_summary) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_menu_tint/0") {
                LauncherGlassSlider(prefs, FolderGlassController.KEY_MENU_TINT, R.string.launcher_menu_tint,
                    R.string.launcher_glass_body_tint_summary, default = 100, percent = true, maxValue = 100)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_menu_transparency/0") {
                LauncherGlassSlider(prefs, FolderGlassController.KEY_MENU_TRANSPARENCY, R.string.launcher_menu_transparency,
                    R.string.launcher_glass_body_transparency_summary, percent = true, maxValue = 100)
            }
        }
        LauncherGlassSection(R.string.launcher_group_widgets) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_widgets/0") { LauncherGlassToggle(prefs, WidgetGlassController.KEY_ENABLED,
                R.string.launcher_glass_widgets, R.string.launcher_glass_widgets_summary) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_widget/0") { LauncherGlassSlider(prefs, WidgetGlassController.KEY_BLUR,
                R.string.launcher_blur_widget, R.string.launcher_blur_widget_summary) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_tint/0") {
                LauncherGlassSlider(prefs, WidgetGlassController.KEY_TINT, R.string.launcher_widget_tint,
                    R.string.launcher_glass_body_tint_summary, default = 100, percent = true, maxValue = 100)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_transparency/0") {
                LauncherGlassSlider(prefs, WidgetGlassController.KEY_TRANSPARENCY, R.string.launcher_widget_transparency,
                    R.string.launcher_glass_body_transparency_summary, percent = true, maxValue = 100)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_auto_invert/0") {
                LauncherGlassToggle(prefs, WidgetGlassController.KEY_AUTO_INVERT,
                    R.string.launcher_widget_auto_invert, R.string.launcher_widget_auto_invert_summary)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_widget_foreground_threshold/0") {
                LauncherGlassSlider(prefs, WidgetGlassController.KEY_FOREGROUND_THRESHOLD,
                    R.string.launcher_widget_foreground_threshold, R.string.launcher_widget_foreground_threshold_summary,
                    default = 50, percent = true)
            }
            LauncherWidgetColors(prefs)
        }
        LauncherGlassSection(R.string.launcher_group_uninstall) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_glass_uninstall/0") { LauncherGlassToggle(prefs, UninstallDialogGlassController.KEY_ENABLED, R.string.launcher_glass_uninstall) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/launcher_blur_uninstall/0") { LauncherGlassSlider(prefs, UninstallDialogGlassController.KEY_BLUR,
                R.string.launcher_blur_uninstall, R.string.launcher_blur_uninstall_summary) }
        }
        LauncherGlassSection(R.string.launcher_group_hiboard_search) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_scene_blur/0") { LauncherGlassSlider(prefs, HiboardGlassController.KEY_SCENE_BLUR,
                R.string.hiboard_scene_blur, R.string.hiboard_scene_blur_summary, default = 100) }
            if (framework is com.LiquidVivo.xposed.XposedFrameworkState.Active &&
                HiboardGlassController.PACKAGE !in framework.scope) {
                com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_scope_enable/0") { top.yukonga.miuix.kmp.preference.ArrowPreference(
                    title = stringResource(R.string.hiboard_scope_enable),
                    summary = stringResource(R.string.hiboard_scope_required),
                    onClick = {
                        XposedState.requestScope(listOf(HiboardGlassController.PACKAGE),
                            onError = { Toast.makeText(context, context.getString(R.string.scope_request_failed), Toast.LENGTH_LONG).show() },
                            onApproved = {
                                XposedState.refresh()
                                Toast.makeText(context, context.getString(R.string.hiboard_scope_added), Toast.LENGTH_LONG).show()
                            })
                    },
                ) }
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_glass_search/0") { LauncherGlassToggle(prefs, HiboardGlassController.KEY_SEARCH,
                R.string.hiboard_glass_search, R.string.launcher_hiboard_search_summary) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_search_blur/0") { LauncherGlassSlider(prefs, HiboardGlassController.KEY_SEARCH_BLUR,
                R.string.hiboard_search_blur, R.string.hiboard_blur_summary) }
        }
        LauncherGlassSection(R.string.launcher_group_hiboard_cards) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_foreground_threshold/0") {
                LauncherGlassSlider(prefs, HiboardGlassController.KEY_FOREGROUND_THRESHOLD,
                    R.string.hiboard_foreground_threshold, R.string.hiboard_foreground_threshold_summary, default = 50, percent = true)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_glass_cards/0") { LauncherGlassToggle(prefs, HiboardGlassController.KEY_CARDS,
                R.string.hiboard_glass_cards, R.string.hiboard_glass_cards_summary) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/hiboard_cards_blur/0") { LauncherGlassSlider(prefs, HiboardGlassController.KEY_CARDS_BLUR,
                R.string.hiboard_cards_blur, R.string.hiboard_blur_summary) }
        }
        LauncherGlassSection(R.string.launcher_group_recents) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/recents_glass_menu/0") { LauncherGlassToggle(prefs, RecentsGlassController.KEY_MENU, R.string.recents_glass_menu) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/recents_glass_clear/0") { LauncherGlassToggle(prefs, RecentsGlassController.KEY_CLEAR, R.string.recents_glass_clear) }
        }
        LauncherGlassSection(R.string.global_search_group) {
            if (framework is com.LiquidVivo.xposed.XposedFrameworkState.Active && GlobalSearchGlassController.PACKAGE !in framework.scope) {
                com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/global_search_scope/0") { top.yukonga.miuix.kmp.preference.ArrowPreference(
                    title = stringResource(R.string.global_search_scope),
                    summary = stringResource(R.string.global_search_scope_summary),
                    onClick = { XposedState.requestScope(listOf(GlobalSearchGlassController.PACKAGE),
                        onError = { Toast.makeText(context, context.getString(R.string.scope_request_failed), Toast.LENGTH_LONG).show() },
                        onApproved = { XposedState.refresh() }) }) }
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/global_search_enabled/0") { LauncherGlassToggle(prefs, GlobalSearchGlassController.KEY_ENABLED, R.string.global_search_enabled) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/global_search_scene_blur/0") { LauncherGlassSlider(prefs, GlobalSearchGlassController.KEY_SCENE,
                R.string.global_search_scene_blur, R.string.global_search_scene_summary, default = 100) }
            com.LiquidVivo.ui.search.SearchSettingAnchor("launcher/global_search_card_blur/0") { LauncherGlassSlider(prefs, GlobalSearchGlassController.KEY_BLUR,
                R.string.global_search_card_blur, R.string.global_search_card_summary) }
        }
    }
}

@Composable
internal fun LauncherGlassSection(titleRes: Int, content: @Composable () -> Unit) {
    Card {
        top.yukonga.miuix.kmp.basic.Text(
            text = stringResource(titleRes),
            modifier = Modifier.padding(16.dp),
        )
        content()
    }
}

@Composable
internal fun LauncherGlassToggle(prefs: SharedPreferences, key: String, titleRes: Int, summaryRes: Int? = null, default: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checked by remember(key) { mutableStateOf(prefs.getBoolean(key, default)) }
    SwitchPreference(
        title = stringResource(titleRes),
        summary = summaryRes?.let { stringResource(it) },
        checked = checked,
        onCheckedChange = { enabled ->
            scope.launch {
                if (saveLauncherValue(context, key, if (enabled) 1 else 0, boolean = true)) checked = enabled
                else Toast.makeText(context, context.getString(R.string.launcher_save_failed), Toast.LENGTH_SHORT).show()
            }
        },
    )
}

@Composable
internal fun LauncherGlassSlider(prefs: SharedPreferences, key: String, titleRes: Int, summaryRes: Int, default: Int = 0, percent: Boolean = false, minimum: Int = 0, fallbackKey: String? = null, maxValue: Int? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scene = key == FolderGlassController.KEY_MENU_SCENE_BLUR || key == HiboardGlassController.KEY_SCENE_BLUR ||
        key == GlobalSearchGlassController.KEY_SCENE
    val fullPercentRange = key == HiboardGlassController.KEY_FOREGROUND_THRESHOLD ||
        key == WidgetGlassController.KEY_FOREGROUND_THRESHOLD
    val maximum = maxValue ?: if (fullPercentRange) 100 else if (key == com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController.DIAMETER) com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController.MAX_DIAMETER else if (key in com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController.keys && minimum < 0) 320 else if (percent) 90 else if (scene) 100 else 80
    fun readValue(): Int = prefs.getInt(key, fallbackKey?.let { prefs.getInt(it, default) } ?: default)
        .coerceIn(minimum, maximum)
    var value by remember(prefs, key) { mutableStateOf(readValue().toFloat()) }
    var savedValue by remember(key) { mutableStateOf(value.toInt()) }
    androidx.compose.runtime.DisposableEffect(prefs, key) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key || (fallbackKey != null && changed == fallbackKey && !prefs.contains(key))) {
                val next = readValue()
                // Set the persisted marker first: external mirror writes must not echo back.
                savedValue = next
                value = next.toFloat()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(key) {
        snapshotFlow { value.toInt() }.drop(1).conflate().collect { next ->
            if (next != savedValue) {
                if (saveLauncherValue(context, key, next)) savedValue = next
                else Toast.makeText(context, context.getString(R.string.launcher_save_failed), Toast.LENGTH_SHORT).show()
            }
            delay(80)
        }
    }
    SliderPreference(
        title = stringResource(R.string.launcher_value_format, stringResource(titleRes), value.toInt(), if (scene || percent) "%" else if (key == com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController.DIAMETER) "dp" else "px"),
        summary = stringResource(summaryRes),
        value = value,
        valueRange = minimum.toFloat()..maximum.toFloat(),
        onValueChange = { value = it.toInt().coerceIn(minimum, maximum).toFloat() },
        onValueChangeFinished = {
            val finalValue = value.toInt()
            // Flush even if the user leaves the page immediately after release.
            scope.launch(NonCancellable) {
                if (!saveLauncherValue(context, key, finalValue)) {
                    Toast.makeText(context, context.getString(R.string.launcher_save_failed), Toast.LENGTH_SHORT).show()
                }
            }
        },
    )
}
