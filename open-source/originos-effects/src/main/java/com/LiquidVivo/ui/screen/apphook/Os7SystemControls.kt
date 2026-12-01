package com.LiquidVivo.ui.screen.apphook

import android.widget.Toast
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import com.LiquidVivo.ui.screen.home.rememberXposedState
import com.LiquidVivo.xposed.CoreScopePolicy
import com.LiquidVivo.xposed.OriginOsCompatibility
import com.LiquidVivo.xposed.XposedFrameworkState
import com.LiquidVivo.xposed.XposedState
import com.LiquidVivo.xposed.hooks.launcher.Os7HomeGlass
import com.LiquidVivo.xposed.hooks.launcher.Os7RecentsClear
import com.LiquidVivo.xposed.hooks.systemui.Os7PanelGlass
import com.LiquidVivo.xposed.hooks.systemui.Os7LockWidgetPosition
import com.LiquidVivo.xposed.hooks.systemui.Os7LockShortcutSettings
import com.LiquidVivo.xposed.hooks.systemui.Os7VolumeGlass
import com.LiquidVivo.ui.search.SearchSettingAnchor
import com.LiquidVivo.ui.search.LocalSearchLocation
import com.LiquidVivo.ui.navigation3.LocalNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
internal fun Os7SystemControls() {
    val context = LocalContext.current
    val framework = rememberXposedState() as? XposedFrameworkState.Active
    val granted = framework?.scope.orEmpty().toSet()
    val missing = OriginOsCompatibility.os7Scope - CoreScopePolicy.SCOPE - granted
    var pending by remember { mutableStateOf(false) }
    if (framework != null && missing.isNotEmpty()) {
        Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            TextButton(text = stringResource(R.string.os7_scope_request), enabled = !pending, onClick = {
                pending = true
                XposedState.requestScope(missing.toList(), onApproved = {
                    pending = false
                    XposedState.refresh()
                }, onError = {
                    pending = false
                    Toast.makeText(context, R.string.scope_request_failed, Toast.LENGTH_SHORT).show()
                })
            }, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
        }
    }
    val prefs = if (framework != null) XposedState.hookPreferences() else null
    if (prefs != null) {
        Os7VolumeAndRecentsControls(prefs)
        val limit = Os7LockWidgetPosition.MAX_OFFSET_DP
        var offset by remember(prefs) {
            mutableIntStateOf(runCatching { prefs.getInt(Os7LockWidgetPosition.KEY_OFFSET, 0) }.getOrDefault(0).coerceIn(-limit, limit))
        }
        Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            SearchSettingAnchor("system/os7_lock_widget_offset/0") { SliderPreference(title = stringResource(R.string.os7_lock_widget_offset),
                summary = stringResource(R.string.os7_lock_widget_offset_summary, offset),
                value = offset.toFloat(), valueRange = -limit.toFloat()..limit.toFloat(),
                onValueChange = { offset = it.toInt().coerceIn(-limit, limit) },
                onValueChangeFinished = {
                    val saved = runCatching { prefs.edit().putInt(Os7LockWidgetPosition.KEY_OFFSET, offset).commit() }.getOrDefault(false)
                    if (!saved) Toast.makeText(context, R.string.navigation_save_failed, Toast.LENGTH_SHORT).show()
                }) }
        }
        Os7LockShortcutControls(prefs)
    }
}

@Composable
private fun Os7VolumeAndRecentsControls(prefs: SharedPreferences) {
    val context = LocalContext.current
    val lightKey = Os7VolumeGlass.KEY_FILL_LIGHT
    val darkKey = Os7VolumeGlass.KEY_FILL_DARK
    val hiddenKey = Os7RecentsClear.KEY_HIDDEN
    val systemFill = Os7VolumeGlass.SYSTEM_FILL
    var light by remember(prefs) { mutableIntStateOf(Os7VolumeGlass.readFillColor(prefs, lightKey)) }
    var dark by remember(prefs) { mutableIntStateOf(Os7VolumeGlass.readFillColor(prefs, darkKey)) }
    var hidden by remember(prefs) { mutableStateOf(runCatching { prefs.getBoolean(hiddenKey, false) }.getOrDefault(false)) }
    var editDark by remember(prefs) { mutableStateOf<Boolean?>(null) }
    var draft by remember { mutableIntStateOf(systemFill) }

    fun save(change: SharedPreferences.Editor.() -> Unit): Boolean {
        val success = runCatching { prefs.edit().apply(change).commit() }.getOrDefault(false)
        if (success) {
            context.getSharedPreferences(com.LiquidVivo.xposed.HookEntry.HOOK_PREFS_NAME, android.content.Context.MODE_PRIVATE)
                .edit().apply(change).apply()
        } else Toast.makeText(context, R.string.navigation_save_failed, Toast.LENGTH_SHORT).show()
        return success
    }

    val lightTitle = stringResource(R.string.os7_volume_fill_light_title)
    val darkTitle = stringResource(R.string.os7_volume_fill_dark_title)
    Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        SearchSettingAnchor("system/os7_volume_fill_light/0") {
            ArrowPreference(title = lightTitle, summary = volumeFillSummary(light), onClick = { draft = light; editDark = false })
        }
        SearchSettingAnchor("system/os7_volume_fill_dark/0") {
            ArrowPreference(title = darkTitle, summary = volumeFillSummary(dark), onClick = { draft = dark; editDark = true })
        }
        SearchSettingAnchor("system/os7_recents_clear_hidden/0") {
            SwitchPreference(title = stringResource(R.string.os7_recents_clear_hidden),
                summary = stringResource(R.string.os7_recents_clear_hidden_summary), checked = hidden,
                onCheckedChange = { next -> if (save { putBoolean(hiddenKey, next) }) hidden = next })
        }
    }
    editDark?.let { isDark ->
        val colors = MiuixTheme.colorScheme
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editDark = null },
            containerColor = colors.surfaceContainer,
            titleContentColor = colors.onSurface,
            textContentColor = colors.onSurface,
            title = { Text(if (isDark) darkTitle else lightTitle, color = colors.onSurface) },
            text = {
                Column {
                    if (draft != systemFill) {
                        Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp))
                            .background(Color(draft or android.graphics.Color.BLACK)))
                    } else {
                        Text(stringResource(R.string.os7_volume_fill_native), color = colors.onSurface)
                    }
                    VolumeColorPalette(draft.takeIf { it != systemFill } ?: android.graphics.Color.WHITE) {
                        draft = it and 0xffffff
                    }
                    TextButton(text = stringResource(R.string.os7_volume_fill_native), enabled = draft != systemFill,
                        onClick = { draft = systemFill })
                }
            },
            confirmButton = {
                TextButton(text = stringResource(android.R.string.ok), onClick = {
                    if (save { putInt(if (isDark) darkKey else lightKey, draft) }) {
                        if (isDark) dark = draft else light = draft
                        editDark = null
                    }
                })
            },
            dismissButton = {
                TextButton(text = stringResource(android.R.string.cancel), onClick = { editDark = null })
            },
        )
    }
}

@Composable
private fun volumeFillSummary(value: Int): String = if (value == Os7VolumeGlass.SYSTEM_FILL)
    stringResource(R.string.os7_volume_fill_native)
else "#${value.toString(16).padStart(6, '0').uppercase(java.util.Locale.ROOT)}"

private enum class ShortcutAxis(val label: Int) {
    LEFT_X(R.string.shortcut_ring_left_x), LEFT_Y(R.string.shortcut_ring_left_y),
    RIGHT_X(R.string.shortcut_ring_right_x), RIGHT_Y(R.string.shortcut_ring_right_y);

    fun value(settings: Os7LockShortcutSettings) = when (this) {
        LEFT_X -> settings.lx
        LEFT_Y -> settings.ly
        RIGHT_X -> settings.rx
        RIGHT_Y -> settings.ry
    }

    fun adjust(settings: Os7LockShortcutSettings, value: Int) = with(settings) {
        when (this@ShortcutAxis) {
            LEFT_X -> copy(lx = value, rx = if (mirror) -value else rx)
            LEFT_Y -> copy(ly = value, ry = if (mirror) value else ry)
            RIGHT_X -> copy(rx = value, lx = if (mirror) -value else lx)
            RIGHT_Y -> copy(ry = value, ly = if (mirror) value else ly)
        }
    }
}

@Composable
private fun Os7LockShortcutControls(prefs: android.content.SharedPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var settings by remember(prefs) { mutableStateOf(Os7LockShortcutSettings.read(prefs)) }
    var saving by remember(prefs) { mutableStateOf(false) }

    fun save(next: Os7LockShortcutSettings) {
        if (saving) return
        saving = true
        scope.launch {
            val saved = withContext(Dispatchers.IO + NonCancellable) {
                runCatching {
                    next.write(prefs.edit()).commit().also { success ->
                        if (success) {
                            runCatching {
                                val backup = context.getSharedPreferences(com.LiquidVivo.xposed.HookEntry.HOOK_PREFS_NAME,
                                    android.content.Context.MODE_PRIVATE)
                                next.write(backup.edit()).apply()
                            }
                            runCatching { com.LiquidVivo.diagnostics.DiagnosticBridge.notifyOs7LockShortcutSaved(context, next) }
                        }
                    }
                }.getOrDefault(false)
            }
            settings = if (saved) next else Os7LockShortcutSettings.read(prefs)
            saving = false
            if (!saved) Toast.makeText(context, R.string.navigation_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    SearchSettingAnchor("system/os7_lock_shortcut_position/0") {
        LauncherGlassSection(R.string.os7_lock_shortcut_position) {
            SearchSettingAnchor("system/os7_lock_shortcut_size_percent/0") {
                SliderPreference(
                    title = stringResource(R.string.os7_lock_shortcut_size),
                    summary = stringResource(R.string.os7_lock_shortcut_size_summary, settings.sizePercent),
                    value = settings.sizePercent.toFloat(),
                    valueRange = Os7LockShortcutSettings.MIN_SIZE_PERCENT.toFloat()..Os7LockShortcutSettings.MAX_SIZE_PERCENT.toFloat(),
                    enabled = !saving,
                    onValueChange = { settings = settings.copy(sizePercent = it.roundToInt()) },
                    onValueChangeFinished = { save(settings) },
                )
            }
            SearchSettingAnchor("system/os7_lock_shortcut_position_enabled/0") {
                SwitchPreference(title = stringResource(R.string.os7_lock_shortcut_position_enabled),
                    checked = settings.enabled, enabled = !saving, onCheckedChange = { save(settings.copy(enabled = it)) })
            }
            SearchSettingAnchor("system/os7_lock_shortcut_mirror/0") {
                SwitchPreference(title = stringResource(R.string.shortcut_ring_mirror),
                    summary = stringResource(R.string.shortcut_ring_mirror_summary),
                    checked = settings.mirror, enabled = !saving, onCheckedChange = { value ->
                        save(if (value) settings.copy(mirror = true, rx = -settings.lx, ry = settings.ly)
                            else settings.copy(mirror = false))
                    })
            }
            val limit = Os7LockShortcutSettings.MAX_OFFSET.toFloat()
            ShortcutAxis.entries.forEach { axis ->
                val value = axis.value(settings)
                com.LiquidVivo.ui.search.SearchResourceAnchor("system/os7-shortcut-offset", axis.label) {
                    SliderPreference(
                        title = stringResource(R.string.launcher_value_format, stringResource(axis.label), value, "px"),
                        summary = stringResource(R.string.os7_lock_shortcut_position_summary),
                        value = value.toFloat(), valueRange = -limit..limit, enabled = !saving,
                        onValueChange = { settings = axis.adjust(settings, it.toInt()) },
                        onValueChangeFinished = { save(settings) },
                    )
                }
            }
            SearchSettingAnchor("system/os7_lock_shortcut_reset/0") {
                TextButton(text = stringResource(R.string.os7_lock_shortcut_reset), enabled = !saving,
                    onClick = { save(settings.copy(lx = 0, ly = 0, rx = 0, ry = 0)) },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            }
        }
    }
}

private data class GlassSlider(val key: String, val label: Int, val maximum: Int = 300) {
    val anchor get() = "liquid/$key/0"
}

private data class GlassSection(val id: String, val title: Int, val summary: Int, val sliders: List<GlassSlider>) {
    val anchor get() = "liquid/$id/0"
}

private fun homeGlassSection(
    id: String, title: Int, summary: Int, surface: Os7HomeGlass.Surface,
    blurTitle: Int = R.string.os7_home_glass_blur, backdrop: Os7HomeGlass.Surface? = null,
) =
    GlassSection(id, title, summary, listOfNotNull(
        backdrop?.let { GlassSlider(checkNotNull(it.blurKey), R.string.os7_glass_background, it.blurMaximum) },
        surface.blurKey?.let { GlassSlider(it, blurTitle, surface.blurMaximum) },
        surface.tintKey?.let { GlassSlider(it, R.string.os7_glass_popup_tint, 100) },
        surface.opacityKey?.let { GlassSlider(it, R.string.os7_recents_glass_opacity, 100) },
        surface.refractionKey?.let { GlassSlider(it, R.string.os7_home_glass_refraction) },
    ))

private val hiboardGlassSection = homeGlassSection("os7_hiboard_widget", R.string.os7_hiboard_widget_glass_title,
    R.string.os7_glass_hiboard_scope, Os7HomeGlass.Surface.HIBOARD_WIDGET).let { section ->
    val backdrop = Os7HomeGlass.Surface.HIBOARD_BACKDROP
    section.copy(sliders = listOf(GlassSlider(checkNotNull(backdrop.blurKey), R.string.os7_glass_background,
        backdrop.blurMaximum)) + section.sliders)
}

private val glassSections = listOf(
    GlassSection("os7_panel_native_glass", R.string.os7_panel_glass_title, R.string.os7_glass_panel_scope, listOf(
        GlassSlider(Os7PanelGlass.KEY_BACKGROUND, R.string.os7_glass_background, 500),
        GlassSlider(Os7PanelGlass.KEY_CONTROL_BACKGROUND_TINT, R.string.os7_glass_control_background_tint, 100),
        GlassSlider(Os7PanelGlass.KEY_BLUR, R.string.os7_glass_blur),
        GlassSlider(Os7PanelGlass.KEY_REFRACTION, R.string.os7_glass_refraction),
        GlassSlider(Os7PanelGlass.KEY_REFRACTION_RANGE, R.string.os7_glass_refraction_range),
        GlassSlider(Os7PanelGlass.KEY_LIGHT, R.string.os7_glass_light),
        GlassSlider(Os7PanelGlass.KEY_LIGHT_WIDTH, R.string.os7_glass_light_width),
    )),
    GlassSection("os7_volume", R.string.os7_volume_glass_title, R.string.os7_glass_volume_scope, listOf(
        GlassSlider(Os7PanelGlass.KEY_VOLUME_BLUR, R.string.os7_home_glass_blur),
        GlassSlider(Os7PanelGlass.KEY_VOLUME_REFRACTION, R.string.os7_home_glass_refraction),
    )),
    homeGlassSection("os7_desktop_widget", R.string.os7_desktop_widget_glass_title, R.string.os7_glass_desktop_scope,
        Os7HomeGlass.Surface.DESKTOP_WIDGET, R.string.os7_glass_card_background),
    hiboardGlassSection,
    homeGlassSection("os7_search", R.string.os7_home_search_glass_title, R.string.os7_glass_search_scope,
        Os7HomeGlass.Surface.SEARCH_CARD, R.string.os7_glass_card_background, Os7HomeGlass.Surface.SEARCH_BACKDROP),
    homeGlassSection("os7_desktop_search", R.string.os7_desktop_search_glass_title, R.string.os7_glass_desktop_search_scope,
        Os7HomeGlass.Surface.DESKTOP_SEARCH_BUTTON),
    homeGlassSection("os7_launcher_popup", R.string.os7_glass_launcher_popup_title, R.string.os7_glass_launcher_popup_scope,
        Os7HomeGlass.Surface.LAUNCHER_POPUP, R.string.os7_glass_card_background, Os7HomeGlass.Surface.LAUNCHER_POPUP_BACKDROP),
    homeGlassSection("os7_sidebar", R.string.os7_glass_sidebar_title, R.string.os7_glass_sidebar_scope,
        Os7HomeGlass.Surface.SIDEBAR),
    homeGlassSection("os7_lock_widget", R.string.os7_lock_widget_glass_title, R.string.os7_lock_widget_glass_summary,
        Os7HomeGlass.Surface.LOCK_WIDGET),
    homeGlassSection("os7_lock_shortcut", R.string.os7_lock_shortcut_glass_title, R.string.os7_lock_shortcut_glass_summary,
        Os7HomeGlass.Surface.LOCK_SHORTCUT),
    homeGlassSection("os7_lock_keypad", R.string.os7_lock_keypad_glass_title, R.string.os7_lock_keypad_glass_summary,
        Os7HomeGlass.Surface.LOCK_KEYPAD, R.string.os7_glass_key_background, Os7HomeGlass.Surface.LOCK_KEYPAD_BACKDROP),
    homeGlassSection("os7_recents_menu", R.string.os7_recents_menu_glass_title, R.string.os7_recents_menu_glass_summary,
        Os7HomeGlass.Surface.RECENTS_MENU),
    homeGlassSection("os7_launcher_folder", R.string.os7_glass_folder_title, R.string.os7_glass_folder_scope,
        Os7HomeGlass.Surface.FOLDER, R.string.os7_glass_folder_icon_blur, Os7HomeGlass.Surface.FOLDER_BACKDROP),
    homeGlassSection("os7_launcher_dock", R.string.os7_glass_dock_title, R.string.os7_glass_dock_scope,
        Os7HomeGlass.Surface.DOCK, R.string.os7_home_glass_blur),
)

@Composable
internal fun Os7LiquidGlassScreen() {
    val navigator = LocalNavigator.current
    val framework = rememberXposedState()
    val prefs = if (framework is XposedFrameworkState.Active) XposedState.hookPreferences() else null
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val search = LocalSearchLocation.current?.spec?.id
    var open by remember(search) {
        mutableStateOf(glassSections.firstOrNull { section ->
            section.anchor == search || section.sliders.any { it.anchor == search }
        }?.id)
    }
    val values = remember(prefs) {
        mutableStateMapOf<String, Int>().apply {
            for (slider in glassSections.flatMap { it.sliders }) {
                put(slider.key, runCatching { prefs?.getInt(slider.key, 100) ?: 100 }
                    .getOrDefault(100).coerceIn(0, slider.maximum))
            }
        }
    }
    var saving by remember(prefs) { mutableStateOf(false) }
    var customizationEnabled by remember(prefs) {
        mutableStateOf(runCatching {
            prefs?.getBoolean(Os7PanelGlass.KEY_CUSTOMIZATION_ENABLED, Os7PanelGlass.CUSTOMIZATION_DEFAULT)
        }.getOrNull() ?: Os7PanelGlass.CUSTOMIZATION_DEFAULT)
    }
    fun saveCustomization(enabled: Boolean) {
        if (prefs == null || saving) return
        saving = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO + NonCancellable) {
                    runCatching {
                        prefs.edit().putBoolean(Os7PanelGlass.KEY_CUSTOMIZATION_ENABLED, enabled).commit()
                    }.getOrDefault(false)
                }
                if (saved) customizationEnabled = enabled
                else Toast.makeText(context, R.string.navigation_save_failed, Toast.LENGTH_SHORT).show()
            } finally {
                saving = false
            }
        }
    }
    fun save(changes: Map<String, Int>, onFailure: () -> Unit = {}) {
        if (prefs == null || saving || !customizationEnabled) return
        saving = true
        scope.launch {
            val saved = withContext(Dispatchers.IO + NonCancellable) {
                val committed = runCatching {
                    val editor = prefs.edit()
                    changes.forEach { (key, value) -> editor.putInt(key, value) }
                    editor.commit()
                }.getOrDefault(false)
                if (committed) changes.forEach { (key, value) -> runCatching {
                    com.LiquidVivo.diagnostics.DiagnosticBridge.notifyOs7PanelGlassSaved(context, key, value)
                } }
                committed
            }
            if (saved) values.putAll(changes) else {
                onFailure()
                Toast.makeText(context, R.string.navigation_save_failed, Toast.LENGTH_SHORT).show()
            }
            saving = false
        }
    }

    Scaffold(topBar = {
        TopAppBar(title = stringResource(R.string.os7_liquid_glass_title), navigationIcon = {
            TextButton(text = stringResource(R.string.launcher_back), onClick = { navigator.pop() })
        })
    }, popupHost = {}) { padding ->
        LazyColumn(state = com.LiquidVivo.ui.search.rememberSearchListState(), contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = 12.dp)) {
            if (prefs == null) {
                item { Text(stringResource(R.string.config_disconnected), modifier = Modifier.padding(16.dp)) }
            } else {
                item {
                    Card {
                        SearchSettingAnchor("liquid/os7_liquidglass_customization_enabled/0") {
                            SwitchPreference(
                                title = stringResource(R.string.os7_glass_customization_title),
                                summary = stringResource(R.string.os7_glass_customization_summary),
                                checked = customizationEnabled,
                                enabled = !saving,
                                onCheckedChange = ::saveCustomization,
                            )
                        }
                    }
                }
            }
            if (prefs != null && customizationEnabled) {
                item { Card { DirectionalGlassRimSwitch("liquid/liquidglass_directional_rim/0") } }
                item { Text(stringResource(R.string.os7_glass_native_tip), modifier = Modifier.padding(12.dp)) }
                items(glassSections.size, key = { glassSections[it].id }) { index ->
                    val section = glassSections[index]
                    Card {
                        SearchSettingAnchor(section.anchor) {
                            ArrowPreference(title = stringResource(section.title), summary = stringResource(section.summary),
                                onClick = { open = if (open == section.id) null else section.id })
                        }
                        ExpandableSettingsContent(visible = open == section.id) {
                            Column {
                                for (slider in section.sliders) {
                                    val committed = values.getValue(slider.key)
                                    var draft by remember(slider.key, committed) { mutableIntStateOf(committed) }
                                    SearchSettingAnchor(slider.anchor) {
                                        SliderPreference(
                                            title = stringResource(slider.label),
                                            summary = stringResource(R.string.os7_panel_glass_percent, draft),
                                            value = draft.toFloat(), valueRange = 0f..slider.maximum.toFloat(),
                                            enabled = !saving,
                                            onValueChange = { draft = it.toInt().coerceIn(0, slider.maximum) },
                                            onValueChangeFinished = { save(mapOf(slider.key to draft)) { draft = committed } },
                                        )
                                    }
                                }
                                ArrowPreference(title = stringResource(R.string.os7_glass_restore), enabled = !saving,
                                    onClick = { save(section.sliders.associate { it.key to 100 }) })
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
internal fun Os7IslandMaterialFpsControl(prefs: android.content.SharedPreferences) {
    val key = com.LiquidVivo.xposed.hooks.systemui.BlurStyleController.KEY_OS7_ISLAND_MATERIAL_FPS
    var fps by remember(prefs) {
        mutableIntStateOf(runCatching { prefs.getInt(key, 0) }.getOrDefault(0).coerceIn(0, 144))
    }
    SearchSettingAnchor("system/os7_island_material_fps/0") {
        SliderPreference(
            title = stringResource(R.string.os7_island_native_fps),
            summary = if (fps < 30) stringResource(R.string.os7_island_native_auto_fps)
                else stringResource(R.string.os7_island_material_fps_value, fps),
            value = fps.toFloat(),
            valueRange = 0f..144f,
            onValueChange = { fps = it.toInt().coerceIn(0, 144) },
            onValueChangeFinished = {
                if (fps < 30) fps = 0
                prefs.edit().putInt(key, fps).apply()
            },
        )
    }
}
