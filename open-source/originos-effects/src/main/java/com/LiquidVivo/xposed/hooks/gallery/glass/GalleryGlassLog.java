package com.LiquidVivo.xposed.hooks.gallery.glass;

/** Upstream renderer diagnostics stay in the gallery process. */
final class GalleryGlassLog {
    static void error(String message, Throwable error) {
        android.util.Log.e("LiquidVivoGallery", message, error);
    }
}
