package com.LiquidVivo.xposed

/** ROM identity is independent of Android API level. Unknown ROMs use the established path. */
internal object OriginOsCompatibility {
    enum class Family { OS5, OS6, OS7, UNKNOWN }
    private val identity by lazy {
        val get = runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java) }.getOrNull()
        val labels = listOf("ro.vivo.os.build.display.id", "ro.iqoo.os.build.display.id")
            .map { key -> runCatching { get?.invoke(null, key, "") as? String }.getOrNull().orEmpty() }
        val family = familyFromLabels(labels)
        family to labels.joinToString("|")
    }
    val family: Family get() = identity.first
    val isOs5: Boolean get() = family == Family.OS5
    val isOs7: Boolean get() = family == Family.OS7
    val diagnostic: String get() = "family=$family labels=${identity.second}"
    internal const val STATUS_BAR_HOST = "com.android.systemui"
    internal const val ISLAND_PACKAGE = "com.vivo.systemuiplugin"
    internal const val ISLAND_PROCESS = "$ISLAND_PACKAGE:island"
    internal const val ISLAND_GESTURE_HOST = "com.bbk.launcher2"
    internal const val MUSIC_CARD_HOST = "com.vivo.musicwidgetmix"
    internal const val RECENTS_HOST = "com.vivo.recents"
    internal const val HIBOARD_HOST = "com.vivo.hiboard"
    internal const val SEARCH_HOST = "com.vivo.globalsearch"
    internal val os7SidebarHosts = setOf("com.vivo.upslide", "com.vivo.card")
    internal val os7HomeHosts = setOf(ISLAND_GESTURE_HOST, RECENTS_HOST, HIBOARD_HOST, SEARCH_HOST) + os7SidebarHosts
    internal val os7Scope = setOf(STATUS_BAR_HOST, ISLAND_PACKAGE, MUSIC_CARD_HOST, "system") + os7HomeHosts
    val hookScope: String get() = if (isOs7) "status-bar-panels-island-launcher-gesture-music-card-home-glass" else "existing"

    internal fun allowsPackageHooks(family: Family, process: String?, packageName: String): Boolean =
        family != Family.OS7 || (process == STATUS_BAR_HOST && packageName == STATUS_BAR_HOST) ||
            (process == ISLAND_PACKAGE && packageName == ISLAND_PACKAGE) ||
            (process == ISLAND_PROCESS && packageName == ISLAND_PACKAGE) ||
            (process == MUSIC_CARD_HOST && packageName == MUSIC_CARD_HOST) ||
            (process == packageName && packageName in os7HomeHosts)

    internal fun familyFromLabels(labels: List<String>): Family {
        val explicit = labels.firstNotNullOfOrNull { label ->
            Regex("(?i)OriginOS\\s*([0-9]+)").find(label)?.groupValues?.get(1)?.toIntOrNull()
        }
        return when (explicit) { 5 -> Family.OS5; 6 -> Family.OS6; 7 -> Family.OS7; else -> Family.UNKNOWN }
    }
}
