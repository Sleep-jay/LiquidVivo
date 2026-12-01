package com.LiquidVivo.ui.screen.apphook

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.LiquidVivo.R
import com.LiquidVivo.diagnostics.DiagnosticBridge
import com.LiquidVivo.ui.navigation3.LocalNavigator
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.XposedState
import com.example.liquidglass.GlassSampling
import com.example.liquidglass.GlassRimSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import kotlin.math.roundToInt

private val samplingWriter = Dispatchers.IO.limitedParallelism(1)

@Composable
internal fun DirectionalGlassRimSwitch(anchor: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val local = remember(context) { context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE) }
    val remote = XposedState.hookPreferences()
    val prefs = remote ?: local
    var checked by remember(prefs) { mutableStateOf(prefs.getBoolean(GlassRimSettings.KEY, GlassRimSettings.DEFAULT)) }
    var saving by remember { mutableStateOf(false) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
            if (key == GlassRimSettings.KEY || key == null) checked = source.getBoolean(GlassRimSettings.KEY, GlassRimSettings.DEFAULT)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    com.LiquidVivo.ui.search.SearchSettingAnchor(anchor) {
        SwitchPreference(
            title = stringResource(R.string.liquidglass_directional_rim),
            summary = stringResource(R.string.liquidglass_directional_rim_summary),
            checked = checked,
            enabled = remote != null && !saving,
            onCheckedChange = { next ->
                if (remote != null && !saving) {
                    saving = true
                    scope.launch {
                        try {
                            val saved = withContext(samplingWriter + NonCancellable) {
                                val committed = runCatching {
                                    remote.edit().putBoolean(GlassRimSettings.KEY, next).commit()
                                }.getOrDefault(false)
                                if (committed) {
                                    runCatching { check(local.edit().putBoolean(GlassRimSettings.KEY, next).commit()) }
                                        .onFailure { android.util.Log.w("GlassRim", "Saved preference; local mirror failed", it) }
                                    runCatching { DiagnosticBridge.notifyGlassRimSaved(context, next) }
                                        .onFailure { android.util.Log.w("GlassRim", "Saved preference; notification setup failed", it) }
                                }
                                committed
                            }
                            if (saved) checked = next
                            else Toast.makeText(context, R.string.launcher_save_failed, Toast.LENGTH_SHORT).show()
                        } finally { saving = false }
                    }
                }
            },
        )
    }
}

internal suspend fun saveSampling(context: Context, scene: GlassSampling.Scene, value: Int, material: Boolean = false): Boolean =
    withContext(samplingWriter + NonCancellable) {
        val key = if (material) scene.enabledKey else scene.key
        val saved = runCatching {
            val editor = XposedState.hookPreferences()?.edit()
            if (material) editor?.putBoolean(key, value != 0) else editor?.putInt(key, value)
            editor?.commit() == true
        }.getOrDefault(false)
        if (saved) {
            runCatching {
            val editor = context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (material) editor.putBoolean(key, value != 0) else editor.putInt(key, value)
            // Commit the local mirror before notifying any host. A failed
            // delivery must never make a committed value look unsaved in UI.
            check(editor.commit()) { "Local sampling mirror commit failed" }
            }.onFailure { android.util.Log.w("GlassSampling", "Remote preference saved; local mirror failed", it) }
            runCatching {
            val proof = PendingIntent.getBroadcast(context, 0,
                Intent("com.LiquidVivo.SAMPLING_UPDATE_PROOF").setPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val packages = when (scene) {
                GlassSampling.Scene.CONTROL -> listOf("com.android.systemui", "com.vivo.systemuiplugin",
                    "com.vivo.musicwidgetmix", "com.vivo.connbase.connectcenter", "com.android.settings")
                GlassSampling.Scene.FOLDERS, GlassSampling.Scene.DOCK, GlassSampling.Scene.SEARCH,
                GlassSampling.Scene.MENU -> listOf("com.bbk.launcher2", "com.vivo.hiboard")
                GlassSampling.Scene.SIDEBAR -> listOf("com.vivo.upslide", "com.vivo.card")
                GlassSampling.Scene.CONNECTION -> listOf("com.vivo.connbase.connectcenter", "com.android.systemui")
                GlassSampling.Scene.DRAG_DROP -> listOf("com.vivo.globaldragdrop")
                else -> listOf("com.android.systemui", "com.vivo.systemuiplugin", "com.vivo.musicwidgetmix", "com.android.settings")
            }
            packages.forEach { pkg ->
                runCatching { context.sendBroadcast(Intent(DiagnosticBridge.LAUNCHER_UPDATE)
                    .setPackage(pkg).putExtra("reply", proof).putExtra("key", key).putExtra("value", value)) }
                    .onFailure { android.util.Log.w("GlassSampling", "Saved preference; host notification failed: $pkg", it) }
            }
            }.onFailure { android.util.Log.w("GlassSampling", "Saved preference; notification setup failed", it) }
        }
        saved
    }

@Composable
fun GlassSamplingScreen() {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val local = remember { context.getSharedPreferences(HookEntry.HOOK_PREFS_NAME, Context.MODE_PRIVATE) }
    val prefs = remember { XposedState.hookPreferences() ?: local }
    val labels = listOf(R.string.sampling_control, R.string.sampling_notifications, R.string.sampling_sidebar,
        R.string.sampling_lockscreen, R.string.sampling_island, R.string.sampling_volume,
        R.string.sampling_connection, R.string.sampling_music, R.string.sampling_drag_drop,
        R.string.sampling_folders, R.string.sampling_dock, R.string.sampling_search, R.string.sampling_menu, R.string.sampling_password_keys, R.string.glass_popup_toggle)
    Scaffold(topBar = {
        TopAppBar(title = stringResource(R.string.sampling_title), navigationIcon = {
            TextButton(text = stringResource(R.string.launcher_back), onClick = { navigator.pop() })
        })
    }, popupHost = {}) { padding ->
        LazyColumn(state = com.LiquidVivo.ui.search.rememberSearchListState(),contentPadding = padding, modifier = Modifier.padding(horizontal = 12.dp)) {
            item { Text(stringResource(R.string.sampling_summary), modifier = Modifier.padding(16.dp)) }
            item { Text(stringResource(R.string.sampling_safety_summary), modifier = Modifier.padding(16.dp)) }
            items(GlassSampling.Scene.entries, key = { it.key }) { scene ->
                var value by remember(scene) { mutableFloatStateOf(prefs.getInt(scene.key, if (scene == GlassSampling.Scene.POPUP_NOTIFICATIONS)
                    prefs.getInt(GlassSampling.Scene.NOTIFICATIONS.key, GlassSampling.DEFAULT) else GlassSampling.DEFAULT)
                    .coerceIn(GlassSampling.MIN, GlassSampling.MAX).toFloat()) }
                var savedValue by remember(scene) { mutableIntStateOf(value.toInt()) }
                var materialEnabled by remember(scene) { mutableStateOf(prefs.getBoolean(scene.enabledKey, true)) }
                fun save(next: Int) {
                    scope.launch {
                        if (saveSampling(context, scene, next)) savedValue = next
                        else {
                            value = savedValue.toFloat()
                            Toast.makeText(context, context.getString(R.string.launcher_save_failed), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    com.LiquidVivo.ui.search.SearchResourceAnchor("sampling/material", labels[scene.ordinal]) { SwitchPreference(
                        title = stringResource(labels[scene.ordinal]),
                        summary = stringResource(R.string.sampling_material_switch),
                        checked = materialEnabled,
                        onCheckedChange = { next ->
                            scope.launch {
                                if (saveSampling(context, scene, if (next) 1 else 0, material = true)) {
                                    materialEnabled = next
                                    Toast.makeText(context, R.string.sampling_material_reload_hint, Toast.LENGTH_LONG).show()
                                } else Toast.makeText(context, R.string.launcher_save_failed, Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) }
                    com.LiquidVivo.ui.search.SearchResourceAnchor("sampling/precision", labels[scene.ordinal]) { SliderPreference(
                        title = stringResource(R.string.sampling_precision_value, value.toInt()),
                        summary = stringResource(R.string.sampling_area, value * value / 100f),
                        value = value, valueRange = GlassSampling.MIN.toFloat()..GlassSampling.MAX.toFloat(),
                        onValueChange = { value = ((it / 5f).roundToInt() * 5).coerceIn(GlassSampling.MIN, GlassSampling.MAX).toFloat() },
                        onValueChangeFinished = { save(value.toInt()) },
                    ) }
                    if (scene == GlassSampling.Scene.LOCKSCREEN) Text(
                        stringResource(R.string.sampling_lockscreen_cards_summary),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    TextButton(text = stringResource(R.string.sampling_reset),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        onClick = { value = GlassSampling.DEFAULT.toFloat(); save(GlassSampling.DEFAULT) })
                }
            }
        }
    }
}
