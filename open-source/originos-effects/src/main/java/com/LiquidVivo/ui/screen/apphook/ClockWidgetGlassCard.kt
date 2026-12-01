package com.LiquidVivo.ui.screen.apphook

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.LiquidVivo.R
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.XposedState
import com.LiquidVivo.xposed.hooks.ClockWidgetGlassSettings as Settings

@Composable
fun ClockWidgetGlassCard() {
    if (!Settings.AVAILABLE) return
    val context = LocalContext.current
    val prefs = remember { XposedState.hookPreferences()
        ?: context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE) }
    val shortcuts = com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController
    com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_glass/0") {
        LauncherGlassSection(R.string.shortcut_ring_title) {
            com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_enabled/0") {
                LauncherGlassToggle(prefs, shortcuts.ENABLED, R.string.shortcut_ring_enabled, default = false)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_diameter/0") {
                LauncherGlassSlider(prefs, shortcuts.DIAMETER, R.string.shortcut_glass_diameter,
                    R.string.shortcut_glass_diameter_summary, default = shortcuts.DEFAULT_DIAMETER, minimum = shortcuts.MIN_DIAMETER)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_mirror/0") {
                LauncherGlassToggle(prefs, shortcuts.MIRROR, R.string.shortcut_ring_mirror, R.string.shortcut_ring_mirror_summary, default = true)
            }
            com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_blur/0") {
                LauncherGlassSlider(prefs, shortcuts.BLUR, R.string.shortcut_glass_blur,
                    R.string.shortcut_glass_blur_summary, default = shortcuts.DEFAULT_BLUR)
            }
            LockShortcutOffsets(prefs, R.string.shortcut_ring_offset_summary)
        }
    }
    LauncherGlassSection(R.string.clock_widget_glass_title) {
        com.LiquidVivo.ui.search.SearchSettingAnchor("system/clock_widget_master/0") { LauncherGlassToggle(prefs, Settings.KEY_MASTER, R.string.clock_widget_master, R.string.clock_widget_master_summary, default = false) }
        if (Settings.CLOCK_AVAILABLE) {
        LauncherGlassToggle(prefs, Settings.KEY_CLOCK, R.string.clock_widget_clock, R.string.clock_widget_clock_summary, default = false)
        LauncherGlassSlider(prefs, Settings.KEY_CLOCK_TRANSPARENCY, R.string.clock_widget_clock_transparency,
            R.string.clock_widget_transparency_summary, Settings.DEFAULT_CLOCK_TRANSPARENCY, percent = true)
        }
        com.LiquidVivo.ui.search.SearchSettingAnchor("system/clock_widget_widgets/0") { LauncherGlassToggle(prefs, Settings.KEY_WIDGET, R.string.clock_widget_widgets, default = false) }
        com.LiquidVivo.ui.search.SearchSettingAnchor("system/clock_widget_widget_transparency/0") { LauncherGlassSlider(prefs, Settings.KEY_WIDGET_TRANSPARENCY, R.string.clock_widget_widget_transparency,
            R.string.clock_widget_widget_transparency_summary, Settings.DEFAULT_WIDGET_TRANSPARENCY, percent = true) }
        LockWidgetColors(prefs)
    }
}

@Composable
internal fun LockShortcutOffsets(prefs: android.content.SharedPreferences, summaryRes: Int) {
    val shortcuts = com.LiquidVivo.xposed.hooks.systemui.LockShortcutGlassController
    com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_left_x/0") {
        LauncherGlassSlider(prefs, shortcuts.LX, R.string.shortcut_ring_left_x, summaryRes, minimum = -320)
    }
    com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_left_y/0") {
        LauncherGlassSlider(prefs, shortcuts.LY, R.string.shortcut_ring_left_y, summaryRes, minimum = -320)
    }
    com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_right_x/0") {
        LauncherGlassSlider(prefs, shortcuts.RX, R.string.shortcut_ring_right_x, summaryRes, minimum = -320)
    }
    com.LiquidVivo.ui.search.SearchSettingAnchor("system/lock_shortcut_right_y/0") {
        LauncherGlassSlider(prefs, shortcuts.RY, R.string.shortcut_ring_right_y, summaryRes, minimum = -320)
    }
}
