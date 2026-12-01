package com.example.liquidglass;

/** Package and scene boundaries shared by native QS sliders and secondary cards. */
public final class CenterCardBlurScope {
    private CenterCardBlurScope() {}

    public static boolean usesNotificationBlur(String scene, boolean notificationMusicHost) {
        return "notifications".equals(scene) || notificationMusicHost;
    }

    public static boolean isQsVolume(String className) {
        return className.startsWith("com.vivo.systemuiplugin.systemui.qs.volume.")
                || className.startsWith("com.vivo.systemui.qs.volume.");
    }

    public static boolean usesControlBlur(String scene, String packageName) {
        if ("connection".equals(scene)) {
            return "com.vivo.connbase.connectcenter".equals(packageName);
        }
        if ("music".equals(scene) && "com.vivo.musicwidgetmix".equals(packageName)) return true;
        return ("control".equals(scene) || "music".equals(scene))
                && ("com.android.systemui".equals(packageName) || "com.vivo.systemuiplugin".equals(packageName));
    }
}
