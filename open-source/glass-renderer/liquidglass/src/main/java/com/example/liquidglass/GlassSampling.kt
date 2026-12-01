package com.example.liquidglass

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.WeakHashMap

/** Independent spatial resolution budgets. Geometry and refresh timing stay native. */
object GlassSampling {
    fun diagnosticState(): String = "policy=positive-row-popup-v5 installed=${preferences != null} sharedScale=$sharedScale remoteScale=$remoteScale remoteUntil=$remoteUntil budgetVisibilityChecks=$budgetVisibilityChecks budgetVisibilitySkips=$budgetVisibilitySkips visiblePromotionSkips=$visiblePromotionSkips popupQueries=$popupQueries popupSelections=$popupSelections popupProbes=$popupProbes nonPopupCacheHits=$nonPopupCacheHits controlLockProbeSkips=$controlLockProbeSkips popupRoute=$popupRoute scenes=" +
        Scene.entries.joinToString(";") { "${it.id}:${values[it.ordinal]}%/material=${materials[it.ordinal]}/effective=${enabled(it)}/parent=${if (it == Scene.MUSIC || it == Scene.CONNECTION) "control" else "none"}" }
    @Volatile private var popupQueries = 0L
    @Volatile private var popupSelections = 0L
    @Volatile private var popupProbes = 0L
    @Volatile private var nonPopupCacheHits = 0L
    @Volatile private var controlLockProbeSkips = 0L
    @Volatile private var budgetVisibilityChecks = 0L
    @Volatile private var budgetVisibilitySkips = 0L
    @Volatile private var visiblePromotionSkips = 0L
    @Volatile private var popupRoute = "not-queried"
    const val PREFIX = "glass_sampling_"
    const val DEFAULT = 25
    const val MIN = 10
    const val MAX = 100
    enum class Scene(val id: String) {
        CONTROL("control"), NOTIFICATIONS("notifications"), SIDEBAR("sidebar"),
        LOCKSCREEN("lockscreen"), ISLAND("island"), VOLUME("volume"),
        CONNECTION("connection"), MUSIC("music"), DRAG_DROP("drag_drop"),
        FOLDERS("folders"), DOCK("dock"), SEARCH("search"), MENU("menu"), PASSWORD_KEYS("password_keys"), POPUP_NOTIFICATIONS("popup_notifications");
        val key: String get() = PREFIX + id
        val enabledKey: String get() = "glass_material_enabled_" + id
    }
    @Volatile private var values = IntArray(Scene.entries.size) { DEFAULT }
    @Volatile private var materials = BooleanArray(Scene.entries.size) { true }
    var onMaterialChanged: ((Scene, Boolean) -> Unit)? = null
    @Volatile var systemDefaultMaterial = false
        private set
    @Volatile private var independentIslandMaterial = false
    fun enabled(scene: Scene): Boolean = (!systemDefaultMaterial || (independentIslandMaterial && scene == Scene.ISLAND)) && materials[scene.ordinal] &&
        (scene != Scene.MUSIC && scene != Scene.CONNECTION || materials[Scene.CONTROL.ordinal])

    fun isEnabled(host: View, blurGroup: Int = HookGlassController.BLUR_GROUP_PANEL): Boolean =
        enabled(scene(host, blurGroup, registerForSampling = false))
    fun areaOf(host: View, blurGroup: Int = HookGlassController.BLUR_GROUP_PANEL): Scene =
        scene(host, blurGroup, registerForSampling = false)
    @Volatile private var sharedScale = DEFAULT / 100f
    @Volatile private var remoteScale = 0f
    @Volatile private var remoteUntil = 0L
    private val hosts = WeakSnapshotRegistry<View, Scene>()
    private val overrides = java.util.Collections.synchronizedMap(WeakHashMap<View, Scene>())
    private data class Resolved(val group: Int, val locked: Boolean, val lockEpoch: Long, val popup: Boolean, val tag: String,
        val parent: java.lang.ref.WeakReference<android.view.ViewParent>, val scene: Scene)
    private val resolved = java.util.Collections.synchronizedMap(WeakHashMap<View, Resolved>())
    @Volatile private var lastScaleCheck = -1000L
    private var checkingScale = false
    private val scaleUpdatePosted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val visibleBounds = android.graphics.Rect()
    private val main = Handler(Looper.getMainLooper())
    private var preferences: SharedPreferences? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    fun install(prefs: SharedPreferences, independentIsland: Boolean = false) {
        if (independentIsland) independentIslandMaterial = true
        if (preferences === prefs) return
        listener?.let { old -> preferences?.unregisterOnSharedPreferenceChangeListener(old) }
        preferences = prefs
        systemDefaultMaterial = prefs.getInt("liquidglass_material", 0) == 2
        values = IntArray(Scene.entries.size) {
            val scene = Scene.entries[it]
            val fallback = if (scene == Scene.POPUP_NOTIFICATIONS) prefs.getInt(Scene.NOTIFICATIONS.key, DEFAULT) else DEFAULT
            prefs.getInt(scene.key, fallback).coerceIn(MIN, MAX)
        }
        materials = BooleanArray(Scene.entries.size) { prefs.getBoolean(Scene.entries[it].enabledKey, true) }
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "liquidglass_material") {
                val native = prefs.getInt(key, 0) == 2
                main.post {
                    if (systemDefaultMaterial != native) {
                        systemDefaultMaterial = native
                        lastScaleCheck = -1000L
                        Scene.entries.forEach { scene ->
                            runCatching { onMaterialChanged?.invoke(scene, enabled(scene)) }
                        }
                        if (native) {
                            if (independentIslandMaterial) Scene.entries.filter { it != Scene.ISLAND }.forEach(HookGlassController::detachScene)
                            else HookGlassController.detachAll()
                        }
                        HookGlassController.refresh()
                    }
                }
            }
            Scene.entries.firstOrNull { it.key == key }?.let { scene ->
                applyValue(scene.key, prefs.getInt(scene.key, DEFAULT))
            }
            Scene.entries.firstOrNull { it.enabledKey == key }?.let { scene ->
                applyValue(scene.enabledKey, if (prefs.getBoolean(scene.enabledKey, true)) 1 else 0)
            }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
    }

    /** Bounded startup recovery after RemotePreferences becomes available.
     * Reuse the normal per-scene transitions; do not detach unrelated live hosts.
     */
    fun reconcileMaterialPreferences(prefs: SharedPreferences) {
        if (preferences !== prefs) return
        val action = Runnable {
            val native = prefs.getInt("liquidglass_material", 0) == 2
            val next = BooleanArray(Scene.entries.size) { prefs.getBoolean(Scene.entries[it].enabledKey, true) }
            if (native == systemDefaultMaterial && next.contentEquals(materials)) return@Runnable
            val before = Scene.entries.map { enabled(it) }
            systemDefaultMaterial = native
            materials = next
            lastScaleCheck = -1000L
            Scene.entries.forEach { scene ->
                val active = enabled(scene)
                if (before[scene.ordinal] != active) runCatching {
                    if (!active) HookGlassController.detachScene(scene)
                    onMaterialChanged?.invoke(scene, active)
                }.onFailure { android.util.Log.w("GlassSampling", "material recovery failed: ${scene.id}", it) }
            }
            HookGlassController.refresh()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
    }

    fun applyValue(key: String, value: Int): Boolean {
        Scene.entries.firstOrNull { it.enabledKey == key }?.let { materialScene ->
            val action = Runnable {
                val next = value != 0
                if (materials[materialScene.ordinal] != next) {
                    // Child preferences remain intact. A parent change must also
                    // detach/replay already-mounted music and connection windows.
                    val affected = if (materialScene == Scene.CONTROL)
                        listOf(Scene.CONTROL, Scene.MUSIC, Scene.CONNECTION) else listOf(materialScene)
                    val before = affected.associateWith { enabled(it) }
                    materials = materials.copyOf().also { it[materialScene.ordinal] = next }
                    lastScaleCheck = -1000L
                    affected.forEach { scene ->
                        val active = enabled(scene)
                        if (before[scene] != active) runCatching {
                            if (onMaterialChanged != null) onMaterialChanged?.invoke(scene, active)
                            else if (!active) HookGlassController.detachScene(scene)
                        }.onFailure { android.util.Log.w("GlassSampling", "material transition failed: ${scene.id}", it) }
                    }
                    HookGlassController.refresh()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
            return true
        }
        val scene = Scene.entries.firstOrNull { it.key == key } ?: return false
        val action = Runnable {
            val next = value.coerceIn(MIN, MAX)
            if (values[scene.ordinal] != next) {
                values = values.copyOf().also { it[scene.ordinal] = next }
                lastScaleCheck = -1000L
                updateSharedScale()
                ScreenBackdropSource.invalidateSampling()
                HookGlassController.refresh()
                hosts.snapshot().forEach { it.key.invalidate() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else main.post(action)
        return true
    }

    fun setScene(host: View, scene: Scene) { overrides[host] = scene; rememberScene(host, scene) }
    private fun rememberScene(host: View, scene: Scene): Scene {
        // Attaching every QS tile used to invalidate the global scan, making
        // the first panel reveal perform a growing full-host visibility walk
        // once per tile. Register without repeatedly restarting that sweep.
        // Material and sampling queries repeat within the same draw. Actual
        // visibility/budget refresh belongs to noteVisible, not registration.
        if (hosts[host] == scene) return scene
        hosts.put(host, scene)
        if (enabled(scene) && host.isAttachedToWindow && host.isShown)
            sharedScale = maxOf(sharedScale, scale(scene))
        return scene
    }
    fun scale(scene: Scene): Float = values[scene.ordinal] / 100f
    internal fun captureScale(): Float = maxOf(sharedScale,
        if (android.os.SystemClock.uptimeMillis() < remoteUntil) remoteScale else 0f)
    internal fun noteRemote(percent: Int) {
        remoteScale = percent.coerceIn(MIN, MAX) / 100f
        remoteUntil = android.os.SystemClock.uptimeMillis() + 1000L
    }
    internal fun scene(host: View, blurGroup: Int = HookGlassController.BLUR_GROUP_PANEL,
                       registerForSampling: Boolean = true): Scene {
        // A material/foreground policy query is not a sampling host. Registering
        // every queried label/icon both inflated the scan and mutated it inside
        // native visibility callbacks. Only actual lens/capture paths register.
        fun result(scene: Scene): Scene = if (registerForSampling) rememberScene(host, scene) else scene
        val explicit = overrides[host]
        val lockEpoch = ScreenBackdropSource.lockCardEpoch
        val hostTag = host.tag?.toString().orEmpty()
        val cached = resolved[host]?.takeIf {
            it.group == blurGroup && it.tag == hostTag && it.parent.get() === host.parent
        }
        // CONTROL is independent of the lock state. A heads-up probe can still
        // take priority, and inferred music-widget content can become a lock card.
        if (blurGroup != HookGlassController.BLUR_GROUP_HEADS_UP &&
            (explicit == Scene.CONTROL || explicit == null && cached?.scene == Scene.CONTROL && cached.lockEpoch == lockEpoch &&
                host.context.packageName != "com.vivo.musicwidgetmix")) {
            controlLockProbeSkips++
            return result(Scene.CONTROL)
        }
        val locked = ScreenBackdropSource.requiresLockWallpaper()
        val entryPopup = if (blurGroup == HookGlassController.BLUR_GROUP_HEADS_UP) probeLivePopup(host, locked) else null
        if (blurGroup == HookGlassController.BLUR_GROUP_HEADS_UP) {
            val livePopup = entryPopup == true
            popupQueries++
            popupRoute = when { locked -> "lockscreen"; livePopup -> "live-popup"; else -> "notification-center-or-no-native-hit" }
            if (!locked && livePopup) {
                popupSelections++
                return result(Scene.POPUP_NOTIFICATIONS)
            }
        }
        explicit?.let {
            // Explicit notification/music classification describes the card type, not its
            // current lock-screen ownership. Do not bypass the lock-card controls here.
            return result(if (SamplingScenePolicy.lockCardOverride(locked, it.id)) Scene.LOCKSCREEN
                else if (it == Scene.NOTIFICATIONS && (entryPopup ?: probeLivePopup(host, locked))) Scene.POPUP_NOTIFICATIONS else it)
        }
        cached?.takeIf { it.locked == locked }?.let {
            // Only notification routes depend on live heads-up state. Control,
            // music, volume, etc. must not reflect into the panel on every query.
            if (it.scene != Scene.NOTIFICATIONS && it.scene != Scene.POPUP_NOTIFICATIONS) {
                nonPopupCacheHits++
                return result(it.scene)
            }
            if (it.popup == (entryPopup ?: probeLivePopup(host, locked))) return result(it.scene)
        }
        val pkg = host.context.packageName
        var node: View? = host
        var inferred: Scene? = null
        var depth = 0
        while (node != null && depth++ < 20) {
            val current = node
            val name = current.javaClass.name.lowercase()
            val tag = current.tag?.toString().orEmpty()
            inferred = when {
                name.contains("vivomixkey") || tag == "liquid-password-key" -> Scene.PASSWORD_KEYS
                tag.startsWith("island-") || name.startsWith("com.vivo.island.") -> Scene.ISLAND
                // QS volume cards and their inner seek bars belong to CONTROL.
                // Match before the generic volume-dialog rule, including children
                // whose first named volume ancestor is the native QS seek bar.
                CenterCardBlurScope.isQsVolume(name) -> Scene.CONTROL
                name.contains("volume") -> Scene.VOLUME
                name.contains("notificationrow") || name.contains("notificationbackground") || name.contains("notificationcontent") -> Scene.NOTIFICATIONS
                name.contains("musiccontainer") || name.contains("mediacontainer") || name.contains("keyguardmusic") -> Scene.MUSIC
                pkg == "com.bbk.launcher2" && (name.contains("popup") || name.contains("shortcut.customdeep")) -> Scene.MENU
                pkg == "com.bbk.launcher2" && name.contains("hotseat") -> Scene.DOCK
                pkg == "com.bbk.launcher2" && name.contains("indicator") -> Scene.SEARCH
                else -> inferred
            }
            if (inferred != null) break
            node = current.parent as? View
        }
        val windowTitle = (host.rootView.layoutParams as? android.view.WindowManager.LayoutParams)?.title?.toString().orEmpty()
        val lockCard = blurGroup == HookGlassController.BLUR_GROUP_KEYGUARD || locked &&
            (inferred == Scene.NOTIFICATIONS || inferred == Scene.MUSIC ||
                blurGroup == HookGlassController.BLUR_GROUP_HEADS_UP || pkg == "com.vivo.musicwidgetmix")
        val livePopup = entryPopup ?: if (inferred == Scene.NOTIFICATIONS) probeLivePopup(host, locked) else false
        val selected = if (lockCard && inferred != Scene.ISLAND && inferred != Scene.VOLUME && inferred != Scene.PASSWORD_KEYS) Scene.LOCKSCREEN
        else if (livePopup && inferred == Scene.NOTIFICATIONS) Scene.POPUP_NOTIFICATIONS
        else inferred ?: when {
            windowTitle.contains("BriefDialog") || windowTitle.contains("VolumeDialog") -> Scene.VOLUME
            pkg == "com.bbk.launcher2" -> Scene.FOLDERS
            pkg == "com.vivo.connbase.connectcenter" -> Scene.CONNECTION
            pkg == "com.vivo.musicwidgetmix" -> Scene.MUSIC
            pkg == "com.vivo.globaldragdrop" -> Scene.DRAG_DROP
            pkg == "com.vivo.upslide" || pkg == "com.vivo.card" -> Scene.SIDEBAR
            blurGroup == HookGlassController.BLUR_GROUP_SIDEBAR -> Scene.SIDEBAR
            blurGroup == HookGlassController.BLUR_GROUP_KEYGUARD -> Scene.LOCKSCREEN
            blurGroup == HookGlassController.BLUR_GROUP_HEADS_UP -> Scene.NOTIFICATIONS
            else -> Scene.CONTROL
        }
        resolved[host] = Resolved(blurGroup, locked, lockEpoch, livePopup, hostTag, java.lang.ref.WeakReference(host.parent), selected)
        return result(selected)
    }

    private fun probeLivePopup(host: View, locked: Boolean): Boolean {
        if (locked) return false
        popupProbes++
        return runCatching {
            // No global-state fallback: zero/missing panel expansion does not
            // establish that this particular notification is a floating popup.
            HookGlassController.headsUpHostShowingCheck?.invoke(host) == true
        }.getOrDefault(false)
    }

    internal fun noteVisible(host: View, drawScene: Scene? = null) {
        val current = if (drawScene != null) rememberScene(host, drawScene) else hosts[host] ?: scene(host)
        // Raise quality immediately for a newly visible high-quality surface;
        // only reclaim the shared budget on the slower global visibility pass.
        if (enabled(current)) {
            val requestedScale = scale(current)
            if (requestedScale <= sharedScale) {
                visiblePromotionSkips++
            } else if (host.isAttachedToWindow && host.isShown) {
                sharedScale = maxOf(sharedScale, requestedScale)
            }
        }
        updateSharedScale()
    }
    private fun updateSharedScale() {
        // Visibility queries can call hooked View code and register another
        // host. They must run on main, outside any live registry iterator.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            if (scaleUpdatePosted.compareAndSet(false, true)) main.post {
                scaleUpdatePosted.set(false)
                updateSharedScale()
            }
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (checkingScale || now - lastScaleCheck < 100L) return
        lastScaleCheck = now
        // One source frame is reused across simultaneous lenses. Never lower
        // a visible high-quality lens to another lens's lower sampling budget.
        checkingScale = true
        try {
            var maximum = 0f
            for ((view, scene) in hosts.snapshot()) {
                if (!enabled(scene)) continue
                val requestedScale = scale(scene)
                // Visibility cannot affect the maximum once an equal or greater
                // enabled budget has already been confirmed visible.
                if (requestedScale <= maximum) {
                    budgetVisibilitySkips++
                    continue
                }
                budgetVisibilityChecks++
                val visible = runCatching {
                    view.isAttachedToWindow && view.isShown && view.alpha > 0f &&
                        view.getGlobalVisibleRect(visibleBounds)
                }.getOrDefault(true)
                if (visible) maximum = requestedScale
            }
            sharedScale = if (maximum > 0f) maximum else DEFAULT / 100f
        } catch (error: Throwable) {
            // A refresh failure must retain the previous budget, never escape
            // into Choreographer and take down the SystemUI process.
            android.util.Log.w("GlassSampling", "keeping previous sampling budget", error)
        } finally {
            checkingScale = false
        }
    }
}
