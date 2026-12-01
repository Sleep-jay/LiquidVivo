package com.LiquidVivo.xposed.hooks.launcher

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.GlassSampling
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Only the launcher's uninstall card. ROM listeners, buttons and app data stay owned by ROM. */
object UninstallDialogGlassController {
    const val KEY_ENABLED = "enable_launcher_uninstall_glass"
    const val KEY_BLUR = "launcher_uninstall_blur_px"
    private class Card(val source: WeakReference<View>) {
        val text = WeakHashMap<TextView, ColorStateList>()
        var radius = 0f
        var sampledAt = 0L
        var ready = false
    }
    private val cards = WeakHashMap<View, Card>()
    private var home = WeakReference<View>(null)
    private var enabled = true
    private var blur = 0f
    private var listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var changing = false
    private val clearMaterial = runCatching { View::class.java.getMethod("clearMaterial") }.getOrNull()

    fun install(module: HookEntry) {
        if (!HookGlassController.isSupported()) return
        val prefs = module.hookedPrefs
        fun readPrefs() {
            enabled = prefs.getBoolean(KEY_ENABLED, true)
            blur = prefs.getInt(KEY_BLUR, 0).coerceIn(0, 80).toFloat()
            refresh()
        }
        readPrefs()
        listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_ENABLED || key == KEY_BLUR) android.os.Handler(android.os.Looper.getMainLooper()).post { readPrefs() }
        }.also { prefs.registerOnSharedPreferenceChangeListener(it) }
        module.hook(Activity::class.java.getDeclaredMethod("onResume"))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    (chain.thisObject as? Activity)?.takeIf {
                        it.javaClass.name.startsWith("com.bbk.launcher2.")
                    }?.let { home = WeakReference(it.window.decorView) }
                    return result
                }
            })
        module.hook(Dialog::class.java.getDeclaredMethod("show"))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val dialog = chain.thisObject as? Dialog ?: return result
                    runCatching { watch(dialog) }.onFailure { module.logE("LiquidVivoUninstall", "$it") }
                    return result
                }
            })
        module.hook(View::class.java.getDeclaredMethod("draw", Canvas::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val view = chain.thisObject as? View
                    if (!changing && view != null && cards.containsKey(view)) {
                        runCatching { update(view); tint(view) }
                    }
                    return chain.proceed()
                }
            })
    }

    private fun activity(context: Context): Activity? {
        var current = context
        repeat(12) {
            if (current is Activity) return current as Activity
            val next = (current as? ContextWrapper)?.baseContext ?: return null
            if (next === current) return null
            current = next
        }
        return null
    }

    private fun watch(dialog: Dialog) {
        val root = dialog.window?.decorView ?: return
        val resources = root.resources
        val titleId = resources.getIdentifier("uninstall_title", "id", "com.bbk.launcher2")
        val panelId = resources.getIdentifier("parentPanel", "id", "com.bbk.launcher2")
        // Resource identity rather than translated text also handles renamed app labels.
        if (titleId == 0 || root.findViewById<View>(titleId) == null || panelId == 0) return
        val panel = root.findViewById<View>(panelId) ?: return
        if (cards.containsKey(panel)) return
        val backdrop = activity(dialog.context)?.window?.decorView ?: home.get()
        val card = Card(WeakReference(backdrop?.takeUnless { it === root }))
        cards[panel] = card
        fun collect(view: View) {
            if (view is TextView) card.text[view] = view.textColors
            if (view is ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
        }
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            runCatching { update(panel) }
        }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                restore(v, card)
                cards.remove(v)
                v.removeOnAttachStateChangeListener(this)
            }
        })
        // Dialog.show posts the ROM OnShow callback. Capture its final palette
        // afterwards, including the destructive button colour set by that callback.
        panel.post { runCatching {
            collect(panel)
            card.ready = true
            update(panel)
            tint(panel)
        } }
    }

    private fun update(panel: View) {
        val card = cards[panel] ?: return
        if (!card.ready) return
        if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.MENU)) {
            restore(panel, card)
            return
        }
        if (panel.width <= 0 || panel.height <= 0) return
        changing = true
        try {
            // Keep the measured ROM corner, including ROM configuration changes.
            val outline = Outline()
            panel.outlineProvider?.getOutline(panel, outline)
            val radius = outline.radius.takeIf { it.isFinite() && it > 0f }
                ?: runCatching {
                    // OriginUI can publish a path outline rather than a round-rect.
                    panel.javaClass.getField("f13233a").getInt(panel).toFloat().takeIf { it > 0f }
                }.getOrNull()
                ?: HookGlassController.romRadiusOf(panel)
                ?: card.radius.takeIf { it > 0f } ?: return
            clearMaterial?.invoke(panel)
            if (HookGlassController.hasGlassBackground(panel) && card.radius == radius) {
                HookGlassController.setHostBackdropBlur(panel, blur)
                return
            }
            card.radius = radius
            GlassSampling.setScene(panel, GlassSampling.Scene.MENU)
            HookGlassController.attach(panel, radius, alignRomRadius = true)
            com.LiquidVivo.xposed.hooks.systemui.Os7NativeGlassRim.submitLens(panel, "launcher-uninstall-dialog")
            HookGlassController.followHostLayoutOnly(panel)
            HookGlassController.followSystemTheme(panel)
            HookGlassController.setHostBackdropBlur(panel, blur)
            HookGlassController.useHomeWallpaperBackdrop(panel)
            // The dialog has a separate window: sample the real Home root, never its own decor.
            HookGlassController.useSceneBackdrop(panel, card.source.get())
            HookGlassController.includeLauncherScene(panel, card.source.get() != null)
        } finally { changing = false }
    }

    private fun tint(panel: View) {
        val card = cards[panel] ?: return
        if (!HookGlassController.hasGlassBackground(panel)) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - card.sampledAt < 120L) return
        card.sampledAt = now
        val color = HookGlassController.adaptiveLauncherCardColor(panel) ?: return
        card.text.forEach { (text, original) ->
            // VButton owns its destructive foreground as well as its outline.
            if (generateSequence(text as View?) { it.parent as? View }
                    .any { it.id == android.R.id.button1 }) return@forEach
            val native = original.defaultColor
            val spread = maxOf(Color.red(native), Color.green(native), Color.blue(native)) -
                minOf(Color.red(native), Color.green(native), Color.blue(native))
            // Preserve destructive red, disabled state and native button/ripple outlines.
            if (spread < 32 && text.isEnabled) {
                val foreground = (color and 0x00ffffff) or (Color.alpha(native).coerceAtLeast(216) shl 24)
                if (text.currentTextColor != foreground) text.setTextColor(foreground)
            }
        }
    }

    private fun restore(panel: View, card: Card) {
        changing = true
        try {
            val attached = HookGlassController.hasGlassBackground(panel)
            if (attached) HookGlassController.detach(panel)
            card.text.forEach { (text, colors) -> if (text.textColors !== colors) text.setTextColor(colors) }
            if (attached) runCatching { panel.javaClass.getMethod("updateBlur").invoke(panel) }
        } finally { changing = false }
    }

    fun refresh() { cards.keys.toList().forEach { it.post { runCatching { update(it); tint(it) } } } }

    fun applyLivePreference(key: String, value: Int) {
        when (key) {
            KEY_ENABLED -> enabled = value != 0
            KEY_BLUR -> blur = value.coerceIn(0, 80).toFloat()
            else -> return
        }
        refresh()
    }
}
