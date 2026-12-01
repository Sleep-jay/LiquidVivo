package com.LiquidVivo.xposed.hooks.systemui

import android.view.View
import com.LiquidVivo.xposed.hooks.launcher.Os7HomeGlass.Surface
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** Only material hosts from the lockscreen widget, shortcut and numeric-key layouts. */
internal object Os7LockGlass {
    val shortcutScene get() = Surface.LOCK_SHORTCUT.scene
    fun usesLocalRim(scene: String) = scene == shortcutScene || scene == Surface.LOCK_KEYPAD.scene
    fun usesKeypadRadius(scene: String) = scene == Surface.LOCK_KEYPAD.scene || scene == Surface.LOCK_KEYPAD_BACKDROP.scene

    private const val WIDGET_CONTAINER = "com.vivo.systemuiplugin.keyguard.appwidget.WidgetContainer"
    private const val WIDGET_HOST = "com.vivo.systemuiplugin.keyguard.appwidget.KeyguardAppWidgetHostView"
    private const val SHORTCUT_PLATE = "com.vivo.systemuiplugin.keyguard.tools.QuickToolBlurView"
    private const val SHORTCUT_BUTTON = "com.android.systemui.animation.view.LaunchableImageView"
    private val shortcutClipFields = HashMap<Class<*>, Field?>()
    private val keypadHosts = setOf(
        "com.android.keyguard.vivo.bouncer.VivoNumKeyBg",
        "com.android.keyguard.vivo.bouncer.VivoPinView",
        "com.android.keyguard.vivo.bouncer.VivoPinViewComplex",
        "com.android.keyguard.KeyguardPINView",
    )

    fun scene(view: View): String? {
        if (view.javaClass.name == "com.vivo.keyguard.bouncer.BouncerBlurView") {
            return Surface.LOCK_KEYPAD_BACKDROP.scene
        }
        if (view.id != View.NO_ID && runCatching {
                view.resources.getResourcePackageName(view.id) == "com.vivo.systemuiplugin" &&
                    view.resources.getResourceEntryName(view.id) == "vivo_keyguard_widget_overlay_view"
            }.getOrDefault(false)) return Surface.LOCK_WIDGET.scene
        for (node in generateSequence(view) { it.parent as? View }.take(12)) {
            val name = node.javaClass.name
            when {
                name in keypadHosts -> return Surface.LOCK_KEYPAD.scene
                name == SHORTCUT_PLATE -> return Surface.LOCK_SHORTCUT.scene
                name == WIDGET_HOST || name == WIDGET_CONTAINER -> return Surface.LOCK_WIDGET.scene
                node === view && name == SHORTCUT_BUTTON && isBottomShortcut(node) -> return Surface.LOCK_SHORTCUT.scene
            }
        }
        return null
    }

    private fun isBottomShortcut(view: View): Boolean = view.id != View.NO_ID && runCatching {
        val resources = view.resources
        resources.getResourcePackageName(view.id) == "com.android.systemui" &&
            resources.getResourceEntryName(view.id) in setOf("start_button", "end_button") &&
            view.context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
    }.getOrDefault(false)

    fun shortcutClipRadius(view: View): Float? {
        val type = view.javaClass
        if (type.name != SHORTCUT_PLATE || view.width <= 0 || view.width != view.height) return null
        if (type !in shortcutClipFields) {
            shortcutClipFields[type] = runCatching {
                type.getDeclaredField("mCornerRadius").takeIf {
                    it.type == Float::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers)
                }?.apply { isAccessible = true }
            }.getOrNull()
        }
        val clip = shortcutClipFields[type] ?: return null
        // QuickToolBlurView clips the full view to an oval when its corner radius is positive.
        val enabled = runCatching { clip.getFloat(view) > 0f }.getOrDefault(false)
        return if (enabled) view.width / 2f else null
    }
}
