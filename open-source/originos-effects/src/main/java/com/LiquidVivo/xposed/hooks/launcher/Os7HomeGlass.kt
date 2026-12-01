package com.LiquidVivo.xposed.hooks.launcher

import android.view.View
import com.LiquidVivo.xposed.OriginOsCompatibility
import java.util.WeakHashMap

internal object Os7HomeGlass {
    enum class Surface(
        val scene: String,
        val hosts: Set<String>,
        val blurKey: String? = null,
        val refractionKey: String? = null,
        val tintKey: String? = null,
        val blurMaximum: Int = 300,
        val opacityKey: String? = null,
    ) {
        DESKTOP_WIDGET("desktopWidget", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            "os7_desktop_widget_blur_percent", "os7_desktop_widget_refraction_percent", "os7_desktop_widget_tint_percent"),
        HIBOARD_WIDGET("hiboardWidget", setOf(OriginOsCompatibility.HIBOARD_HOST),
            "os7_hiboard_widget_blur_percent", "os7_hiboard_widget_refraction_percent", "os7_hiboard_widget_tint_percent"),
        HIBOARD_BACKDROP("hiboardBackdrop", setOf(OriginOsCompatibility.HIBOARD_HOST, OriginOsCompatibility.ISLAND_GESTURE_HOST),
            blurKey = "os7_hiboard_backdrop_blur_percent", blurMaximum = 100),
        SEARCH_BACKDROP("homeSearchBackdrop", setOf(OriginOsCompatibility.SEARCH_HOST, OriginOsCompatibility.ISLAND_GESTURE_HOST),
            blurKey = "os7_home_search_blur_percent", blurMaximum = 100),
        SEARCH_CARD("homeSearch", setOf(OriginOsCompatibility.SEARCH_HOST),
            "os7_home_search_card_blur_percent", "os7_home_search_refraction_percent", "os7_home_search_tint_percent"),
        DESKTOP_SEARCH_BUTTON("desktopSearchButton", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            "os7_desktop_search_blur_percent", "os7_desktop_search_refraction_percent"),
        LAUNCHER_POPUP("launcherPopup", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            "os7_launcher_popup_blur_percent", "os7_launcher_popup_refraction_percent", "os7_launcher_popup_tint_percent"),
        LAUNCHER_POPUP_BACKDROP("launcherPopupBackdrop", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            blurKey = "os7_launcher_popup_backdrop_blur_percent", blurMaximum = 100),
        FOLDER("launcherFolder", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            "os7_launcher_folder_blur_percent", "os7_launcher_folder_refraction_percent", "os7_launcher_folder_tint_percent"),
        FOLDER_BACKDROP("launcherFolderBackdrop", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            blurKey = "os7_launcher_folder_backdrop_blur_percent", blurMaximum = 100),
        DOCK("launcherDock", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST),
            "os7_launcher_dock_blur_percent", "os7_launcher_dock_refraction_percent", "os7_launcher_dock_tint_percent"),
        RECENTS_MENU("recentsMenu", setOf(OriginOsCompatibility.ISLAND_GESTURE_HOST, OriginOsCompatibility.RECENTS_HOST),
            refractionKey = "os7_recents_menu_refraction_percent", opacityKey = "os7_recents_menu_opacity_percent"),
        SIDEBAR("sidebar", OriginOsCompatibility.os7SidebarHosts,
            "os7_sidebar_blur_percent", "os7_sidebar_refraction_percent"),
        LOCK_WIDGET("lockWidget", setOf(OriginOsCompatibility.STATUS_BAR_HOST, OriginOsCompatibility.ISLAND_PACKAGE),
            "os7_lock_widget_blur_percent", "os7_lock_widget_refraction_percent", "os7_lock_widget_tint_percent"),
        LOCK_SHORTCUT("lockShortcut", setOf(OriginOsCompatibility.STATUS_BAR_HOST, OriginOsCompatibility.ISLAND_PACKAGE),
            "os7_lock_shortcut_blur_percent", "os7_lock_shortcut_refraction_percent"),
        LOCK_KEYPAD_BACKDROP("lockKeypadBackdrop", setOf(OriginOsCompatibility.STATUS_BAR_HOST),
            blurKey = "os7_lock_keypad_backdrop_blur_percent", blurMaximum = 100),
        LOCK_KEYPAD("lockKeypad", setOf(OriginOsCompatibility.STATUS_BAR_HOST),
            "os7_lock_keypad_blur_percent", "os7_lock_keypad_refraction_percent");

        fun settingRange(key: String): IntRange? = when (key) {
            blurKey -> 0..blurMaximum
            refractionKey -> 0..300
            tintKey, opacityKey -> 0..100
            else -> null
        }

        companion object {
            fun forKey(key: String) = entries.firstOrNull { it.settingRange(key) != null }
            fun forScene(scene: String?) = entries.firstOrNull { it.scene == scene }
        }
    }

    private const val DESKTOP_SEARCH = "com.bbk.launcher2.ui.indicator.IndicatorSearchView\$IndicatorSearchBg"
    private const val HIBOARD_SEARCH = "com.vivo.hiboard.news.widget.title.SearchBox"
    private const val POPUP_BACKDROP = "com.bbk.launcher2.launcherBasic.popup.PopupBgBlurView"
    private const val RECENTS_MENU = "com.vivo.recents.views.VivoTaskMenuView"
    private val desktopWidgets = setOf(
        "com.bbk.launcher2.widget.quickcard.LauncherCardHostRootView",
        "com.bbk.launcher2.widget.LauncherAppWidgetView",
    )
    private val hiboardWidgets = setOf(
        "com.vivo.hiboard.news.widget.title.SettingBtn",
        "com.vivo.hiboard.news.widget.title.AddWidgetBtn",
        "com.vivo.hiboard.card.cardimpl.widgetcard.card.apprecommend.AppRecommendWidgetView",
        "com.vivo.hiboard.card.cardimpl.widgetcard.host.HiBoardAppWidgetHostView",
        "com.vivo.hiboard.card.cardimpl.customcard.common.widget.HiBoardStaticCardParent",
        "com.vivo.hiboard.card.cardimpl.recommandcard.BaseRecommandCard",
    )

    private val popupTypes = setOf(
        "com.bbk.launcher2.launcherBasic.popup.PopupFusionLayout",
        "com.bbk.launcher2.launcherBasic.popup.ArrowPopup",
    )
    private val folderContents = setOf(
        "com.bbk.launcher2.folder.FolderMain", "com.bbk.launcher2.folder.OriginFolderMain",
        "com.bbk.launcher2.folder.FolderCellLayout", "com.bbk.launcher2.folder.OriginFolderCellLayout",
    )
    private val folderPlates = setOf(
        "com.bbk.launcher2.folder.FolderIcon", "com.bbk.launcher2.folder.OriginFolderIconBlurView",
        "com.bbk.launcher2.ui.folder.FolderIcon", "com.bbk.launcher2.ui.originfolder.OriginFolderIconBlurView",
    )
    private val folderDragOrigins = folderPlates + setOf(
        "com.bbk.launcher2.folder.OriginFolderIcon", "com.bbk.launcher2.ui.originfolder.OriginFolderIcon",
    )
    private val dockPlates = setOf("com.bbk.launcher2.ui.hotseat.NinePatchInsideBlurView")
    private val folderBackdrops = WeakHashMap<View, Unit>()

    fun isFolderPlate(view: View) = isOneOf(view, folderPlates)

    fun isFolderIconAnchor(view: View) = belongsToWidget(view, folderContents)

    fun setFolderBackdrop(view: View, active: Boolean) = synchronized(folderBackdrops) {
        if (active) folderBackdrops[view] = Unit else folderBackdrops.remove(view)
        Unit
    }
    private val searchPlates = setOf("search_box_bg", "search_box_content", "historic_records_container",
        "historic_records_view", "historic_record_title_layout", "homepage_a_favorite_apps", "homepage_a_toolbar",
        "homepage_a_hot_searches", "toolbar_keyboard_button", "toolbar_setting_button")
    private val searchBackdrops = setOf("com.vivo.blur.VivoBlurSurfaceView", "com.vivo.blur.VivoBlurView",
        "com.vivo.globalsearch.business_common.view.wallpaper.WallpaperBgView",
        "com.vivo.globalsearch.business_common.view.wallpaper.SearchFullScreenBlurView")
    private val searchCardHosts = WeakHashMap<View, Unit>()

    fun markSearchCard(view: View) {
        synchronized(searchCardHosts) { searchCardHosts[view] = Unit }
    }

    private fun isSearchCard(view: View): Boolean =
        entryName(view) in searchPlates || synchronized(searchCardHosts) { view in searchCardHosts }
    private val sidebarTags = setOf("app_area", "sidedock_allbox_bg", "copilot_View")
    private val sidebarIds = setOf("sidedock_allbox_bg", "hotseat_app_area", "copilot_view")

    fun scene(view: View, host: String): String? {
        if (host in OriginOsCompatibility.os7SidebarHosts) {
            return Surface.SIDEBAR.scene.takeIf {
                view.tag in sidebarTags || entryName(view) in sidebarIds ||
                    view.javaClass.name == "com.vivo.sidedockplugin.view.SideDockAllBoxAppContainer"
            }
        }
        return when (host) {
            OriginOsCompatibility.RECENTS_HOST -> Surface.RECENTS_MENU.scene.takeIf { view.javaClass.name == RECENTS_MENU }
            OriginOsCompatibility.ISLAND_GESTURE_HOST -> when {
                view.javaClass.name == POPUP_BACKDROP -> Surface.LAUNCHER_POPUP_BACKDROP.scene
                view.javaClass.name == RECENTS_MENU -> Surface.RECENTS_MENU.scene
                view.javaClass.name == DESKTOP_SEARCH -> Surface.DESKTOP_SEARCH_BUTTON.scene
                belongsToWidget(view, popupTypes) || isUninstallPlate(view) -> Surface.LAUNCHER_POPUP.scene
                isOneOf(view, dockPlates) -> Surface.DOCK.scene
                isOneOf(view, folderPlates) || isFolderDrag(view) -> Surface.FOLDER.scene
                synchronized(folderBackdrops) { view in folderBackdrops } -> Surface.FOLDER_BACKDROP.scene
                belongsToWidget(view, desktopWidgets) -> Surface.DESKTOP_WIDGET.scene
                else -> null
            }
            OriginOsCompatibility.HIBOARD_HOST -> when {
                entryName(view) == "hiboard_blur_view" -> Surface.HIBOARD_BACKDROP.scene
                view.javaClass.name == HIBOARD_SEARCH -> Surface.HIBOARD_WIDGET.scene
                belongsToWidget(view, hiboardWidgets) -> Surface.HIBOARD_WIDGET.scene
                else -> null
            }
            OriginOsCompatibility.SEARCH_HOST -> when {
                view.javaClass.name in searchBackdrops -> Surface.SEARCH_BACKDROP.scene
                isSearchCard(view) -> Surface.SEARCH_CARD.scene
                else -> null
            }
            else -> null
        }
    }

    fun ownsTintDrawable(view: View, surface: Surface): Boolean = when (surface) {
        Surface.DESKTOP_WIDGET -> isOneOf(view, desktopWidgets) || isWidgetTemplatePlate(view)
        Surface.SEARCH_CARD -> isSearchCard(view)
        Surface.LAUNCHER_POPUP -> isOneOf(view, popupTypes) || isUninstallPlate(view)
        Surface.LOCK_WIDGET -> isWidgetTemplatePlate(view) || entryName(view) == "vivo_keyguard_widget_overlay_view"
        else -> false
    }

    fun isWidgetTemplatePlate(view: View): Boolean = entryName(view) == "template_background"

    private fun entryName(view: View): String? = if (view.id == View.NO_ID) null else
        runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()

    fun isUninstallPlate(view: View): Boolean {
        if (entryName(view) != "parentPanel") return false
        val title = view.resources.getIdentifier("uninstall_title", "id", OriginOsCompatibility.ISLAND_GESTURE_HOST)
        return title != 0 && view.findViewById<View>(title) != null
    }

    fun isFolderDrag(view: View): Boolean {
        if (!view.javaClass.name.startsWith("com.bbk.launcher2.ui.dragndrop.")) return false
        val origin = runCatching { view.javaClass.getMethod("getOriginView").invoke(view) as? View }.getOrNull()
        return origin != null && isOneOf(origin, folderDragOrigins)
    }

    private fun belongsToWidget(view: View, hostTypes: Set<String>): Boolean {
        var node: View? = view
        repeat(12) {
            val candidate = node ?: return false
            if (isOneOf(candidate, hostTypes)) return true
            node = candidate.parent as? View
        }
        return false
    }

    private fun isOneOf(view: View, types: Set<String>): Boolean =
        generateSequence<Class<*>>(view.javaClass) { it.superclass }
            .takeWhile { it != View::class.java }.any { it.name in types }
}
