package com.LiquidVivo.xposed.hooks.launcher

import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.LiquidVivo.xposed.HookEntry
import com.example.liquidglass.GlassSampling
import com.example.liquidglass.HookGlassController
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap
import java.lang.ref.WeakReference

/** Resource IDs verified on GlobalSearch 8.80.31.1; no app artwork is replaced. */
internal object GlobalSearchGlassController {
    const val PACKAGE = "com.vivo.globalsearch"
    const val KEY_ENABLED = "enable_global_search_glass"
    const val KEY_BLUR = "global_search_card_blur_px"
    const val KEY_SCENE = "global_search_scene_blur_percent"
    private val surfaces = setOf("search_box_content", "historic_record_title_layout",
        "homepage_a_favorite_apps", "homepage_a_toolbar", "toolbar_keyboard_button", "toolbar_setting_button",
        "delete_all_records_view", "favorite_apps_unfold_arrow_click_response")
    private val glyphs = setOf("search_img_btn", "scan_img_btn", "delete_all_records_btn", "favorite_apps_unfold")
    private val plates = WeakHashMap<View, Boolean>()
    private val pending = WeakHashMap<View, Boolean>()
    private val main = Handler(Looper.getMainLooper())
    private var enabled = true
    private var blur = 0f
    private var changing = false
    fun diagnosticState() = "installed=$installed enabled=$enabled cardBlurPx=$blur prefsBound=${listener != null} hosts=${plates.size} active=${plates.values.count { it }} pending=${pending.size}"
    private var installed = false
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private data class TextExtras(val hints: android.content.res.ColorStateList, val icons: Array<Drawable?>,
        var applied: Int? = null)
    private val textExtras = WeakHashMap<android.widget.TextView, TextExtras>()
    private val clear = runCatching { View::class.java.getMethod("clearMaterial") }.getOrNull()

    private fun id(view: View): String? = runCatching {
        if (view.resources.getResourcePackageName(view.id) == PACKAGE) view.resources.getResourceEntryName(view.id) else null
    }.getOrNull()
    private fun candidate(view: View): Boolean {
        val name = id(view) ?: return false
        if (name in surfaces) return true
        // Result cards vary by provider. Only full-width rounded containers,
        // never their list/scroll root, individual app icons or image artwork.
        return view is ViewGroup && name != "search_container_hole_view" &&
            name !in setOf("fl_container_view", "home_page_root_view", "home_page_container_view") &&
            view.width >= view.resources.displayMetrics.widthPixels * .7f &&
            view.height < view.resources.displayMetrics.heightPixels * .8f &&
            view.background != null && (HookGlassController.romRadiusOf(view) ?: 0f) > 0f
    }
    fun isGlyph(view: View) = id(view) in glyphs
    fun tintTextExtras(view: android.widget.TextView, foreground: Int) {
        if (view.context.packageName != PACKAGE) return
        val original = textExtras.getOrPut(view) { TextExtras(view.hintTextColors, view.compoundDrawablesRelative) }
        if (original.applied == foreground) return
        original.applied = foreground
        if (view is android.widget.EditText) {
            view.setHintTextColor((foreground and 0x00ffffff) or
                (android.graphics.Color.alpha(original.hints.defaultColor) shl 24))
        }
        if (id(view) in setOf("toolbar_keyboard_button", "toolbar_setting_button")) {
            val icons = original.icons.map { drawable ->
                drawable?.constantState?.newDrawable(view.resources)?.mutate()?.also {
                    it.bounds = drawable.bounds
                    it.setTint(foreground)
                } ?: drawable
            }
            view.setCompoundDrawablesRelative(icons[0], icons[1], icons[2], icons[3])
        }
    }
    fun restoreTextExtras(view: android.widget.TextView) {
        textExtras.remove(view)?.let {
            view.setHintTextColor(it.hints)
            view.setCompoundDrawablesRelative(it.icons[0], it.icons[1], it.icons[2], it.icons[3])
        }
    }
    fun activePlateFor(view: View): View? {
        if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.SEARCH)) return null
        return generateSequence(view as View?) { it.parent as? View }.take(24).firstOrNull {
            plates[it] == true && HookGlassController.hasGlassBackground(it)
        } ?: SearchResultGlassController.owner(view)
    }
    fun resultsEnabled() = enabled && GlassSampling.enabled(GlassSampling.Scene.SEARCH)
    fun resultBlur() = blur
    private fun update(view: View) {
        if (changing || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return
        changing = true
        try {
            if (!enabled || !GlassSampling.enabled(GlassSampling.Scene.SEARCH)) {
                if (plates[view] == true) HookGlassController.detach(view)
                plates[view] = false
                return
            }
            if (!HookGlassController.hasGlassBackground(view)) {
                clear?.invoke(view)
                if (!HookGlassController.reapplyGlassBackground(view)) {
                    val radius = HookGlassController.romRadiusOf(view)?.takeIf { it > 0f }
                        ?: if (id(view) in setOf("search_box_content", "historic_record_title_layout", "homepage_a_toolbar"))
                            view.height / 2f else HookGlassController.cornerRadiusOf(view)
                    GlassSampling.setScene(view, GlassSampling.Scene.SEARCH)
                    HookGlassController.attach(view, radius)
                    HookGlassController.followHostLayoutOnly(view)
                    HookGlassController.followSystemTheme(view)
                    HookGlassController.allowLayoutRerecording(view)
                }
            }
            plates[view] = HookGlassController.hasGlassBackground(view)
            HookGlassController.setHostBackdropBlur(view, blur)
        } finally { changing = false }
        if (plates[view] == true) WidgetForegroundController.prepare(view)
    }
    private fun schedule(view: View) {
        if (pending.put(view, true) != null) return
        val ref = WeakReference(view)
        main.post { ref.get()?.let { pending.remove(it); runCatching { update(it) } } }
    }
    fun applyLivePreference(key: String, value: Int) {
        when (key) {
            KEY_ENABLED -> enabled = value != 0
            KEY_BLUR -> blur = value.coerceIn(0, 80).toFloat()
            else -> return
        }
        plates.keys.toList().forEach(::schedule)
        main.post { WidgetForegroundController.restoreInactive() }
    }
    fun install(module: HookEntry) {
        if (installed || !HookGlassController.isSupported()) return
        installed = true
        val prefs = module.hookedPrefs
        GlobalSearchSceneBlurController.installSearch(module)
        GlassSampling.install(prefs)
        WidgetForegroundController.install(module)
        fun read() {
            enabled = prefs.getBoolean(KEY_ENABLED, true)
            blur = prefs.getInt(KEY_BLUR, 0).coerceIn(0, 80).toFloat()
            HookGlassController.applyStyle(prefs.getInt("liquidglass_material", 0), prefs.getInt("liquidglass_preset", 1))
            plates.keys.toList().forEach(::schedule)
        }
        read()
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> main.post { read() } }
            .also { prefs.registerOnSharedPreferenceChangeListener(it) }
        GlassSampling.onMaterialChanged = { _, _ -> plates.keys.toList().forEach(::schedule) }
        module.hook(View::class.java.getDeclaredMethod("layout", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val result = chain.proceed()
                val view = chain.thisObject as? View ?: return result
                if (view is android.widget.ListView && id(view) == "listview") view.post { SearchResultGlassController.discover(view) }
                if (!changing && candidate(view)) { plates.putIfAbsent(view, false); schedule(view) }
                return result
            }
        })
        module.hook(View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val view = chain.thisObject as? View ?: return result
                    if (!changing && !HookGlassController.isInstalling() && plates.containsKey(view)) schedule(view)
                    return result
                }
            })
        module.hook(ViewGroup::class.java.getDeclaredMethod("drawChild", Canvas::class.java, View::class.java,
            Long::class.javaPrimitiveType)).intercept(object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? {
                val view = chain.args[1] as View
                if (!changing && !HookGlassController.isBackdropRecording() && plates.containsKey(view) &&
                    enabled && !HookGlassController.hasGlassBackground(view)) runCatching { update(view) }
                return chain.proceed()
            }
        })
    }
}
