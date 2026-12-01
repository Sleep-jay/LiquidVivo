package com.example.liquidglass

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View

/** Isolated raw wallpaper cache: never registers/excludes windows, publishes card frames or captures a scene. */
internal object LockGlyphBackdropSource {
    private var bitmap: Bitmap? = null
    private var checkedAt = -1000L
    private var reads = 0L
    private var last = "not-read"
    fun peek(view: View): Bitmap? {
        LockscreenWallpaperMapping.bitmap(view)?.let {
            bitmap = it; last = "ready:actual-wallpaper-image"; return it
        }
        val now = SystemClock.uptimeMillis()
        val previous = bitmap?.takeUnless { it.isRecycled }
        if (previous != null && now - checkedAt < 250L) return previous
        checkedAt = now
        val loaders = LinkedHashSet<ClassLoader>()
        var node: View? = view
        repeat(16) {
            val current = node ?: return@repeat
            current.javaClass.classLoader?.let { loaders.add(it) }
            current.context.classLoader?.let { loaders.add(it) }
            node = current.parent as? View
        }
        for (loader in loaders) {
            readVivoLockWallpaper(loader)?.let { bitmap = it; reads++; last = "ready:raw-cache"; return it }
        }
        last = if (previous != null) "retained:last-raw-cache" else "native:no-raw-cache"
        return previous
    }
    fun diagnosticState() = "glyphBackdrop=isolated-raw-cache glyphBackdropReads=$reads glyphBackdropLast=$last sharedCardCacheWrites=0 windowRegistrations=0"
    private fun readVivoLockWallpaper(loader: ClassLoader?): Bitmap? {
        if (loader == null) return null
        val magazine = runCatching {
            val cls = loader.loadClass("com.vivo.magazine.classloader.MagazineRemoteController")
            val instance = cls.getDeclaredMethod("get").invoke(null)
            // Vivo's non-foldable path reads the active wallpaper ImageView.
            (cls.getDeclaredMethod("getCurrentWallpaper").invoke(instance) as? Bitmap)
                ?: (cls.getDeclaredMethod("getWallpaperBitmap", Boolean::class.javaPrimitiveType)
                    .invoke(instance, false) as? Bitmap)
        }.getOrNull()?.takeUnless { it.isRecycled }
        if (magazine != null) return magazine
        return runCatching {
            val cls = loader.loadClass("com.vivo.systemuiplugin.keyguard.legacy.keyguard.wallpaper.KeyguardWallpaperCache")
            val instance = cls.getField("INSTANCE").get(null)
            val identified = cls.getDeclaredMethod("getIdentifiedBitmapCache", Boolean::class.javaPrimitiveType)
                .invoke(instance, false)
            identified?.javaClass?.getDeclaredMethod("getBitmap")?.invoke(identified) as? Bitmap
        }.getOrNull()?.takeUnless { it.isRecycled }
    }

}
