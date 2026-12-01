package com.LiquidVivo.xposed.hooks.gallery

import android.app.Activity
import android.app.Instrumentation
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.RelativeLayout
import com.LiquidVivo.xposed.HookEntry
import com.LiquidVivo.xposed.hooks.gallery.glass.GalleryGlassHost
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Native-bar reparenting follows liuran001/WeChat-LiquidGlass's MIT installer.
 * Per-app discovery is explicit, and every layout change is restorable.
 */
object GalleryBottomBarController {
    private data class Target(val home: String, val bar: String, val packageName: String,
        val pageId: String, val transparencyKey: String, val blurKey: String, val offsetKey: String, val clock: Boolean = false,
        val minTabs: Int = 3, val maxTabs: Int = 4, val frameParent: Boolean = false,
        val captureParent: Boolean = false, val nativeAccent: Boolean = false,
        val nativeId: String? = null, val rowId: String? = null, val rowSelf: Boolean = false,
        val tabClass: String = "com.originui.widget.navigation.navigation.VNavMenuItem",
        val relativeParent: Boolean = false, val chromeIds: List<String> = emptyList(),
        val backgroundIds: List<String> = emptyList(), val hiddenIds: List<String> = emptyList(),
        val protectedIds: List<String> = emptyList())
    private val gallery = Target("com.android.gallery3d.vivo.GalleryTabActivity",
        "com.android.gallery3d.vivo.main.base.GalleryBottomBar", "com.vivo.gallery", "gallery_tab_root",
        GalleryGlassSettings.TRANSPARENCY, GalleryGlassSettings.BLUR, GalleryGlassSettings.VERTICAL_OFFSET)
    private val clock = Target("com.android.BBKClock.Timer", "com.originui.widget.navigation.VBottomNavigationView",
        "com.android.BBKClock", "fl_fragment_container", "clock_glass_transparency_percent", "clock_glass_blur_dp", GalleryGlassSettings.CLOCK_VERTICAL_OFFSET, true, minTabs = 4)
    private val fileManager = Target("com.android.filemanager.FileManagerActivity",
        "com.originui.widget.navigation.VBottomNavigationView", "com.android.filemanager", "main_recent_fragment",
        "filemanager_glass_transparency_percent", "filemanager_glass_blur_dp", "filemanager_glass_vertical_offset_dp",
        minTabs = 2, maxTabs = 3, captureParent = true, nativeAccent = true)
    private val contacts = Target("com.android.dialer.BBKTwelveKeyDialer",
        "com.originui.widget.navigation.VBottomNavigationView", "com.android.contacts", "fos_main_fl",
        "contacts_glass_transparency_percent", "contacts_glass_blur_dp", "contacts_glass_vertical_offset_dp",
        minTabs = 2, maxTabs = 3, frameParent = true, nativeAccent = true)
    // IDs and parent/row shapes were checked in the installed APK resources.
    // Versions are diagnostic evidence, never an enablement gate.
    private val appStore = Target("com.bbk.appstore.ui.AppStoreTabActivity", "android.widget.TabWidget",
        "com.bbk.appstore", "android:id/tabcontent", "appstore_glass_transparency_percent",
        "appstore_glass_blur_dp", "appstore_glass_vertical_offset_dp", minTabs = 3, maxTabs = 5,
        frameParent = true, nativeAccent = true, nativeId = "android:id/tabs", rowSelf = true,
        tabClass = "com.bbk.appstore.ui.tab.TabView", backgroundIds = listOf("android:id/tabhost"),
        hiddenIds = listOf("bottom_bg", "tab_container_line"))
    private val music = Target("com.android.bbkmusic.MusicMainActivity", "android.widget.RelativeLayout",
        "com.android.bbkmusic", "imusic_main_activity_viewpager", "music_glass_transparency_percent",
        "music_glass_blur_dp", "music_glass_vertical_offset_dp", minTabs = 3, maxTabs = 5,
        frameParent = true, nativeAccent = true, nativeId = "bottom_tab_layout_outer",
        rowId = "bottom_tab_layout_inner", tabClass = "android.widget.FrameLayout",
        chromeIds = listOf("blur_navigation_bar"))
    private val notes = Target("com.android.notes.Notes", "com.android.notes.widget.navigation.CustomNavigationView",
        "com.android.notes", "side_view", "notes_glass_transparency_percent", "notes_glass_blur_dp",
        "notes_glass_vertical_offset_dp", minTabs = 2, nativeAccent = true,
        nativeId = "navigation", rowSelf = true,
        tabClass = "com.android.notes.widget.navigation.NavigationItemView", relativeParent = true,
        chromeIds = listOf("nav_container"), protectedIds = listOf("add_icon_layout"))
    // Each host has its own process/class loader; a process installs exactly one profile.
    private var target = gallery
    private const val ROW = "com.originui.widget.navigation.VMenuViewLayout"
    fun diagnosticState() = "target=${target.packageName} componentVersion=$componentVersion discovery=$discovery nativeType=$lastNativeType prefsBound=${appearanceListener != null} sessions=${sessions.values.count { it.get() != null }} pending=${pending.size} transparency=$transparency blurDp=$blur verticalOffset=$verticalOffset renderVerified=false hover=${if (target == appStore) AppStoreHoverController.diagnosticState() else "not-appstore"} dialpad=${ContactsDialpadController.diagnosticState()} optics=${sessions.values.mapNotNull { it.get() }.take(2).joinToString(";") { it.diagnosticState() }}"
    private val sessions = WeakHashMap<Activity, WeakReference<Session>>()
    private val pending = WeakHashMap<Activity, Boolean>()
    private var appearanceListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var transparency = GalleryGlassSettings.DEFAULT_TRANSPARENCY
    private var blur = GalleryGlassSettings.DEFAULT_BLUR
    private var verticalOffset = GalleryGlassSettings.DEFAULT_VERTICAL_OFFSET
    private var discovery = "not-initialized"
    private var componentVersion = "unknown"
    private var lastNativeType = "not-seen"
    private val materialGetter = runCatching { View::class.java.getMethod("getMaterialCrossFadeAlpha") }.getOrNull()
    private val materialSetter = runCatching { View::class.java.getMethod("setMaterialCrossFadeAlpha", Float::class.javaPrimitiveType) }.getOrNull()
    private val backgroundNodeGetter = runCatching { View::class.java.getMethod("getBackgroundRenderNode") }
        .getOrNull()?.takeIf { it.returnType == android.graphics.RenderNode::class.java }

    private fun record(message: String) {
        val category = when (target) {
            gallery -> "gallery"
            clock -> "clock"
            fileManager -> "filemanager"
            appStore -> "appstore"
            music -> "music"
            notes -> "notes"
            else -> "contacts"
        }
        android.util.Log.i("LiquidVivo" + category.replaceFirstChar { it.uppercase() }, message)
        com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record(category, message)
    }

    fun install(module: HookEntry, loader: ClassLoader) { installTarget(module, gallery) }
    fun installClock(module: HookEntry) { installTarget(module, clock) }
    fun installFileManager(module: HookEntry) { installTarget(module, fileManager) }
    fun installContacts(module: HookEntry) { installTarget(module, contacts) }
    fun installAppStore(module: HookEntry) { installTarget(module, appStore) }
    fun installMusic(module: HookEntry) { installTarget(module, music) }
    fun installNotes(module: HookEntry) { installTarget(module, notes) }

    fun suspendContactsBar(activity: Activity) {
        if (target != contacts) return
        val existing = sessions.remove(activity)?.get()
        if (existing?.active == true) {
            existing.dispose()
            ContactsDialpadController.recordNativeRestore()
        }
    }
    fun refreshContactsBar(activity: Activity) {
        if (target != contacts || activity.isDestroyed || activity.isFinishing) return
        if (ContactsDialpadController.shouldUseLiquidBar(activity)) schedule(activity)
        else suspendContactsBar(activity)
    }

    private fun installTarget(module: HookEntry, profile: Target) {
        target = profile
        discovery = "initialized-awaiting-home"
        val preferences = module.getRemotePreferences(HookEntry.PREFS_NAME)
        fun refreshAppearance() {
            transparency = runCatching { preferences.getInt(target.transparencyKey,
                GalleryGlassSettings.DEFAULT_TRANSPARENCY) }.getOrDefault(GalleryGlassSettings.DEFAULT_TRANSPARENCY).coerceIn(0, 100)
            blur = runCatching { preferences.getInt(target.blurKey,
                GalleryGlassSettings.DEFAULT_BLUR) }.getOrDefault(GalleryGlassSettings.DEFAULT_BLUR).coerceIn(0, 12)
            verticalOffset = runCatching { preferences.getInt(target.offsetKey,
                GalleryGlassSettings.DEFAULT_VERTICAL_OFFSET) }.getOrDefault(GalleryGlassSettings.DEFAULT_VERTICAL_OFFSET)
                .coerceIn(0, GalleryGlassSettings.MAX_VERTICAL_OFFSET)
            sessions.values.mapNotNull { it.get() }.forEach { it.refreshAppearance() }
        }
        refreshAppearance()
        appearanceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == target.transparencyKey || key == target.blurKey || key == target.offsetKey) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { refreshAppearance() }
            }
        }.also { preferences.registerOnSharedPreferenceChangeListener(it) }
        // Observe completion of the entire ROM Activity override, as in the reference module.
        module.hook(Instrumentation::class.java.getDeclaredMethod("callActivityOnResume", Activity::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val activity = chain.args.firstOrNull() as? Activity ?: return result
                    if (activity.javaClass.name == target.home) schedule(activity)
                    return result
                }
            })
        module.hook(Instrumentation::class.java.getDeclaredMethod("callActivityOnPause", Activity::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val activity = chain.args.firstOrNull() as? Activity
                    activity?.let { sessions[it]?.get()?.pause() }
                    return chain.proceed()
                }
            })
        module.hook(Activity::class.java.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java))
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity?.javaClass?.name == target.home) sessions[activity]?.get()?.refreshAfterGesture()
                    return result
                }
            })
        record("native-pill adapter installed; renderer=WeChat-LiquidGlass")
    }

    private fun schedule(activity: Activity) {
        if (componentVersion == "unknown") componentVersion = runCatching {
            activity.packageManager.getPackageInfo(target.packageName, 0).versionName ?: "unknown"
        }.getOrDefault("unknown")
        sessions[activity]?.get()?.takeIf { it.active }?.let { it.resume(); return }
        if (pending.put(activity, true) == true) return
        val decor = activity.window.decorView
        // Register synchronously: posting discovery from onResume lets the ROM
        // submit its original material frame before our runnable gets CPU time.
        val observer = decor.viewTreeObserver
        val guard = object : ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
            var attempt = 0
            var finished = false
            val timeout = Runnable { finish() }
            fun finish() {
                if (finished) return
                if (discovery != "mounted") record("native-pill discovery=$discovery attempts=$attempt version=$componentVersion")
                finished = true
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(this)
                decor.removeOnAttachStateChangeListener(this)
                decor.removeCallbacks(timeout)
                pending.remove(activity)
            }
            override fun onPreDraw(): Boolean {
                if (activity.isDestroyed || activity.isFinishing || ++attempt > 24) {
                    finish()
                    return true
                }
                if (target == contacts && !ContactsDialpadController.shouldUseLiquidBar(activity)) {
                    finish()
                    return true
                }
                val session = runCatching { attach(activity) }.getOrElse {
                    record("native-pill attach failed: $it")
                    finish()
                    return true
                } ?: return true
                sessions[activity] = WeakReference(session)
                finish()
                record("native-pill mounted; original visible menu items retained")
                // Reparenting requested layout. Discard this traversal, then draw
                // the correctly measured custom host; never submit the stock bar.
                return false
            }
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { finish() }
        }
        observer.addOnPreDrawListener(guard)
        decor.addOnAttachStateChangeListener(guard)
        decor.postDelayed(guard.timeout, 5000L)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun matchesNavigation(view: View): Boolean =
        if (target == music) view is RelativeLayout else view.javaClass.name == target.bar

    /** Resolve once at attachment, not by scanning classes or reflecting every frame.
     * These apps expose selection separately from View.isSelected(). */
    private fun selectionReader(activity: Activity, row: ViewGroup): (() -> Int)? {
        fun visibleIndex(matches: (View) -> Boolean): Int {
            var index = 0
            for (i in 0 until row.childCount) {
                val item = row.getChildAt(i)
                if (item.visibility != View.VISIBLE) continue
                if (matches(item)) return index
                index++
            }
            return -1
        }
        return try {
            when (target) {
                notes -> {
                    val getter = row.javaClass.getMethod("getCurTabIndex")
                    val read: () -> Int = {
                        val selected = getter.invoke(row) as? Int
                        visibleIndex { it.tag == selected }
                    }
                    read
                }
                music -> {
                    val selected = activity.javaClass.getDeclaredField("mWhichTab").apply { isAccessible = true }
                    val ids = activity.javaClass.getDeclaredField("mTabIds").apply { isAccessible = true }.get(activity) as IntArray
                    val read: () -> Int = {
                        val id = ids.getOrNull(selected.getInt(activity))
                        if (id == null) -1 else visibleIndex { it.findViewById<View>(id) != null }
                    }
                    read
                }
                else -> null
            }
        } catch (failure: ReflectiveOperationException) {
            record("selection-interface-unavailable:${failure.javaClass.simpleName}")
            throw failure // Keep original navigation intact rather than a wrongly placed lens.
        }
    }

    private fun attach(activity: Activity): Session? {
        if (Build.VERSION.SDK_INT < 33) return null
        if (target == contacts && !ContactsDialpadController.shouldUseLiquidBar(activity)) return null
        val content = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content) ?: return null
        fun missing(stage: String): Session? { discovery = stage; return null }
        val nativeName = target.nativeId
        val native = if (nativeName != null) {
            val id = content.resources.getIdentifier(nativeName, "id", target.packageName)
            content.findViewById<ViewGroup>(id)?.also { lastNativeType = it.javaClass.name.take(180) }
                ?.takeIf(::matchesNavigation)
        } else descendants(content).filter { it.javaClass.name == target.bar }.singleOrNull() as? ViewGroup
        if (native == null) return missing("navigation-not-found-or-class-mismatch")
        lastNativeType = native.javaClass.name.take(180)
        val pageId = native.resources.getIdentifier(target.pageId, "id", target.packageName)
        if (pageId == 0) return missing("page-resource-not-found")
        val anchor = content.findViewById<ViewGroup>(pageId) ?: return missing("page-not-ready")
        val page = if (target.captureParent) { anchor.parent as? ViewGroup ?: return null } else anchor
        val parent = native.parent as? ViewGroup ?: return null
        if (!target.clock && !target.frameParent && !target.relativeParent && parent !is LinearLayout) return missing("parent-shape")
        if (target.frameParent && (parent !is FrameLayout ||
            (target == contacts && parent.javaClass.name != "com.originui.widget.navigation.VBottomNavigationShadow"))) return missing("frame-parent-shape")
        if (target.relativeParent && parent !is RelativeLayout) return missing("relative-parent-shape")
        if (target.clock && parent.javaClass.name != "androidx.constraintlayout.widget.ConstraintLayout") return null
        val rowName = target.rowId
        val row = when {
            target.rowSelf -> native
            rowName != null -> native.findViewById<ViewGroup>(native.resources.getIdentifier(rowName, "id", target.packageName))
            else -> descendants(native).filter { it.javaClass.name == ROW }.singleOrNull() as? ViewGroup
        } ?: return missing("row-not-found")
        val visibleCount = (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE }
        if (row.childCount !in target.minTabs..target.maxTabs || visibleCount !in target.minTabs..target.maxTabs ||
            (0 until row.childCount).any {
                if (target == music) row.getChildAt(it) !is FrameLayout
                else row.getChildAt(it).javaClass.name != target.tabClass
            }) return missing("menu-shape-or-count")
        if (target == music && (row !is LinearLayout || !validateMusicItems(native, row)))
            return missing("music-row-or-item-identities")
        if (native.width <= 0 || row.height <= 0 || native.height <= 0) return missing("navigation-unmeasured")
        if (page === parent || (!target.clock && descendants(parent).any { it === page })) return null
        if (!target.captureParent && descendants(page).any { it === parent || it === native }) return null
        // File Manager owns sibling recent/files/device pages under one root.
        // Backdrop excludes the navigation branch to prevent capture feedback.
        if (target.captureParent && (arrayOf("main_file_fragment", "main_cross_device_fragment").any { name ->
            val id = native.resources.getIdentifier(name, "id", target.packageName)
            id == 0 || content.findViewById<View>(id)?.parent !== page
        })) return null
        val session = Session(activity, parent, native, row, page)
        try { session.mount() } catch (failure: Throwable) {
            session.dispose()
            throw failure
        }
        discovery = "mounted"
        record("native-pill applied version=$componentVersion tabs=$visibleCount row=${row.javaClass.name} parent=${parent.javaClass.name} transparency=$transparency blurDp=$blur verticalOffset=$verticalOffset")
        return session
    }

    private fun validateMusicItems(native: ViewGroup, row: ViewGroup): Boolean {
        // Skin inflation preserves base classes but replaces concrete names.
        // Require a unique known native button in each wrapper, not any FrameLayout.
        val ids = arrayOf("concise_bottom_icon_music", "concise_bottom_icon_audiobook",
            "concise_bottom_icon_rcmd", "concise_bottom_icon_local", "concise_bottom_icon_my")
            .map { native.resources.getIdentifier(it, "id", target.packageName) }.filter { it != 0 }
        val seen = HashSet<Int>()
        for (i in 0 until row.childCount) {
            val item = row.getChildAt(i)
            val id = ids.singleOrNull { item.findViewById<View>(it) != null } ?: return false
            if (!seen.add(id)) return false
        }
        return true
    }

    private class SavedView(val view: View, controlBlur: Boolean = false, private val suppressBackgroundNode: Boolean = false) {
        private val backgroundNodes = WeakHashMap<android.graphics.RenderNode, Float>()
        var backgroundNodeHits = 0L
            private set
        val background: Drawable? = view.background
        val foreground: Drawable? = view.foreground
        val elevation = view.elevation
        val visibility = view.visibility
        val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        val alpha = view.alpha
        private val outline = view.outlineProvider
        private val clippedOutline = view.clipToOutline
        private val materialAlpha = runCatching { materialGetter?.invoke(view) as? Float }.getOrNull()
        // Verified VBlurLinearLayout API: combined alpha bypasses Music's
        // setBlurAlpha override which forcibly writes 1 on normal pages.
        private val blurGetter = if (controlBlur) view.javaClass.getMethod("getBlurAlpha") else null
        private val blurSetter = if (controlBlur) view.javaClass.getMethod("setBlurAlphaAndMaterialAlpha", Float::class.javaPrimitiveType) else null
        private val blurAlpha = blurGetter?.invoke(view) as? Float
        fun hideMaterial() {
            if (suppressBackgroundNode) {
                val node = backgroundNodeGetter?.invoke(view) as? android.graphics.RenderNode
                if (node != null) {
                    if (!backgroundNodes.containsKey(node)) backgroundNodes[node] = node.alpha
                    if (node.alpha != 0f) node.alpha = 0f
                    backgroundNodeHits++
                }
            }
            if (blurAlpha != null && blurGetter?.invoke(view) != 0f) blurSetter?.invoke(view, 0f)
            if (materialAlpha != null) {
                val current = runCatching { materialGetter?.invoke(view) as? Float }.getOrNull()
                if (current != 0f) runCatching { materialSetter?.invoke(view, 0f) }
            }
        }
        fun restore() {
            view.background = background
            view.foreground = foreground
            view.elevation = elevation
            view.visibility = visibility
            view.alpha = alpha
            view.outlineProvider = outline
            view.clipToOutline = clippedOutline
            if (materialAlpha != null) runCatching { materialSetter?.invoke(view, materialAlpha) }
            if (blurAlpha != null) runCatching { blurSetter?.invoke(view, blurAlpha) }
            backgroundNodes.forEach { (node, alpha) -> node.alpha = alpha }
            backgroundNodes.clear()
            view.setPadding(padding[0], padding[1], padding[2], padding[3])
        }
    }

    private class Session(private val activity: Activity, private val parent: ViewGroup, private val native: ViewGroup,
                          private val row: ViewGroup, private val page: ViewGroup) :
        ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        private val originalIndex = parent.indexOfChild(native)
        private val originalParams = native.layoutParams
        private val parentState = SavedView(parent, suppressBackgroundNode = target == appStore)
        // Only container chrome is stripped; tab children keep badges, ripple and native colours.
        // TabHost spans the whole page: only remove its backing drawable.
        // Its alpha/material/foreground must not be treated as bottom-only chrome.
        private val backgrounds = target.backgroundIds.map { name ->
            val id = native.resources.getIdentifier(name, "id", target.packageName)
            SavedView(requireNotNull(activity.findViewById<View>(id)) { "background-container-not-ready:$name" },
                suppressBackgroundNode = target == appStore)
        }
        private val states = listOf(native, row).distinct().map { SavedView(it) } + target.chromeIds.map { name ->
            val id = native.resources.getIdentifier(name, "id", target.packageName)
            SavedView(requireNotNull(activity.findViewById<View>(id)) { "chrome-container-not-ready:$name" }, controlBlur = true)
        }
        private val dividers = (0 until native.childCount).map { native.getChildAt(it) }
            .filter { it !== row && it !is ViewGroup && it.height in 0..4 }.map { SavedView(it) } +
            (0 until parent.childCount).map { parent.getChildAt(it) }.filter {
                it.id != View.NO_ID && runCatching { it.resources.getResourceEntryName(it.id) }.getOrNull() == "main_navigation_divider"
            }.map { SavedView(it) } + target.hiddenIds.mapNotNull { name ->
                val id = native.resources.getIdentifier(name, "id", target.packageName)
                activity.findViewById<View>(id)?.let { SavedView(it) }
            }
        private val oldMinimumHeight = parent.minimumHeight
        private val oldParentWidth = parent.layoutParams.width
        private val oldParentHeight = parent.layoutParams.height
        private val originalStripEnabled = (native as? android.widget.TabWidget)?.isStripEnabled
        private val storeTabHost = if (target == appStore) activity.findViewById<android.widget.TabHost>(android.R.id.tabhost) else null
        private var storeTabTag: String? = null
        private var storePageChanges = 0L
        private val storeScrollListener = ViewTreeObserver.OnScrollChangedListener {
            if (active && !paused) host.refreshAfterGesture()
        }
        private var storeScrollObserver: ViewTreeObserver? = null
        private data class ClipState(val group: ViewGroup, val children: Boolean, val padding: Boolean, val outline: Boolean)
        private val clipping = buildList {
            var current: ViewGroup? = parent
            while (current != null) {
                add(ClipState(current, current.clipChildren, current.clipToPadding, current.clipToOutline))
                if (current.id == android.R.id.content) break
                current = current.parent as? ViewGroup
            }
        }
        private val fullHeight = native.height
        private val barHeight = row.height
        private val navInset = maxOf((native.height - row.height).coerceAtLeast(0),
            if (target == notes) activity.window.decorView.rootWindowInsets
                ?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0 else 0)
        private val host = GalleryGlassHost(native.context, page, native, row, target.clock, target.nativeAccent,
            selectionReader(activity, row)).apply {
                if (target == appStore) preferListBackdrop(
                    native.resources.getIdentifier("recommend_home_viewpager", "id", target.packageName),
                    native.resources.getIdentifier("appstore_common_recyclerview", "id", target.packageName))
                if (target == notes) {
                    excludeDynamicActions(target.protectedIds.map {
                        native.resources.getIdentifier(it, "id", target.packageName)
                    }.filter { it != 0 }.toIntArray(), arrayOf("com.originui.widget.button.fab.VFabButton"))
                }
            }
        private var mounted = false
        private var disposed = false
        private var paused = false
        private var sizePending = false
        val active get() = mounted && !disposed
        private fun desiredWidth(): Int {
            val count = (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE }.coerceIn(target.minTabs, target.maxTabs)
            val density = parent.resources.displayMetrics.density
            // Contacts wraps its shadow container. Measure against the outer
            // content width, otherwise each layout would shrink it by 32dp.
            val availableWidth = if (target.frameParent) (parent.parent as? View)?.width ?: parent.width else parent.width
            return minOf((80 * count * density).toInt(), availableWidth - (32 * density).toInt()).coerceAtLeast(1)
        }
        private val updateSize = Runnable {
            sizePending = false
            if (disposed) return@Runnable
            val width = desiredWidth()
            val params = host.layoutParams ?: return@Runnable
            if (params.width != width) { params.width = width; host.layoutParams = params }
            if (target == notes) refreshAppearance()
        }

        fun mount() {
            if (target == appStore) AppStoreHoverController.suspendNative(activity)
            // Reparent before attaching the detach listener.
            (native.parent as? ViewGroup)?.removeView(native)
            if (target.frameParent && parent.layoutParams.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                parent.layoutParams = parent.layoutParams.apply { width = ViewGroup.LayoutParams.MATCH_PARENT }
            }
            host.id = View.generateViewId()
            host.attachNative(fullHeight)
            val width = desiredWidth()
            val params = if (parent is LinearLayout) LinearLayout.LayoutParams(width, barHeight).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = navInset
            } else if (target.frameParent) {
                FrameLayout.LayoutParams(width, barHeight, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    bottomMargin = navInset
                }
            } else if (target.relativeParent) {
                RelativeLayout.LayoutParams(width, barHeight).apply {
                    addRule(RelativeLayout.CENTER_HORIZONTAL)
                    addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    bottomMargin = navInset
                }
            } else {
                // Use the host ROM's ConstraintLayout parameters; no dependency on
                // our bundled ConstraintLayout or guessed resource/constraint IDs.
                originalParams.javaClass.getConstructor(ViewGroup.LayoutParams::class.java)
                    .newInstance(originalParams).also { copy ->
                        copy.width = width
                        copy.height = barHeight
                        (copy as? ViewGroup.MarginLayoutParams)?.bottomMargin = navInset
                        for (field in arrayOf("startToStart", "endToEnd", "bottomToBottom"))
                            copy.javaClass.getField(field).setInt(copy, 0)
                    }
            }
            parent.addView(host, originalIndex.coerceAtMost(parent.childCount), params)
            if (!target.clock) parent.minimumHeight = fullHeight
            clipping.forEach { it.group.clipChildren = false; it.group.clipToPadding = false; it.group.clipToOutline = false }
            if (!target.clock) parent.setPadding(parent.paddingLeft, parent.paddingTop, parent.paddingRight, 0)
            clearChrome()
            refreshAppearance()
            mounted = true
            if (storeTabHost != null) {
                updateStoreBackdropPage()
                storeScrollObserver = page.viewTreeObserver.also { it.addOnScrollChangedListener(storeScrollListener) }
            }
            parent.addOnAttachStateChangeListener(this)
            parent.viewTreeObserver.addOnPreDrawListener(this)
            parent.post(updateSize)
        }

        private fun updateStoreBackdropPage() {
            val tabHost = storeTabHost ?: return
            val tag = tabHost.currentTabTag
            if (tag == storeTabTag) return
            storeTabTag = tag
            storePageChanges++
            // Vivo uses the Fragment class name as its TabSpec tag.
            host.changeStoreBackdropPage(tag == "com.bbk.appstore.ui.presenter.home.RecommendFragment")
        }

        private fun clearChrome() {
            // TabWidget's bottom selection strips are drawn independently from
            // background/foreground. Keep only our optical selection plate.
            (native as? android.widget.TabWidget)?.let { if (it.isStripEnabled) it.setStripEnabled(false) }
            for (saved in backgrounds) {
                if (saved.view.background != null) saved.view.background = null
                saved.hideMaterial()
            }
            // Clock's parent is the entire content root; its theme surface stays.
            if (!target.clock) {
                if (parent.background != null) parent.background = null
                if (parent.foreground != null) parent.foreground = null
                if (parent.elevation != 0f) parent.elevation = 0f
                parentState.hideMaterial()
            }
            for (saved in states) {
                if (saved.view.background != null) saved.view.background = null
                if (saved.view.foreground != null) saved.view.foreground = null
                if (saved.view.elevation != 0f) saved.view.elevation = 0f
                saved.hideMaterial()
            }
            for (saved in dividers) if (saved.view.visibility != View.GONE) saved.view.visibility = View.GONE
            if (native.alpha != 0f) native.alpha = 0f
        }

        override fun onPreDraw(): Boolean {
            if (disposed || paused) return true
            try {
                if (target == contacts && !ContactsDialpadController.shouldUseLiquidBar(activity)) {
                    dispose()
                    ContactsDialpadController.recordNativeRestore()
                    return false // Reparent once, then allow the next native frame.
                }
                updateStoreBackdropPage()
                clearChrome()
                host.visibility = if (native.visibility == View.VISIBLE) View.VISIBLE else View.GONE
                // Layout mutations are posted, rather than repeated inside traversal.
                val notesHeightChanged = target == notes && parent.layoutParams.height !=
                    barHeight + navInset + (verticalOffset * parent.resources.displayMetrics.density).toInt()
                if (!sizePending && (host.width != desiredWidth() || notesHeightChanged)) {
                    sizePending = true
                    parent.post(updateSize)
                }
                host.sync()
                // Asset readiness must never cancel the whole Activity frame.
                // Late icon content refreshes only the optical views.
            } catch (failure: Throwable) {
                record("native-pill update failed: $failure")
                parent.post { dispose() }
            }
            return true
        }

        fun diagnosticState(): String = "layout=bounded-bottom-parent-v2 hostY=${host.top} hostH=${host.height} parentH=${parent.height} parentLpH=${parent.layoutParams.height} margin=${(host.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin} inset=$navInset storePageChanges=$storePageChanges backgroundNodeHits=${parentState.backgroundNodeHits + backgrounds.sumOf { it.backgroundNodeHits }} stripDisabled=${originalStripEnabled != null} backgrounds=${backgrounds.size} chrome=${states.size} hidden=${dividers.size} " + host.diagnosticState()
        fun pause() { paused = true; host.pauseAnimations() }
        fun refreshAppearance() {
            host.setAppearance(transparency, blur)
            val params = host.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            val margin = navInset + (verticalOffset * parent.resources.displayMetrics.density).toInt()
            // RelativeLayout's ALIGN_PARENT_BOTTOM inside WRAP_CONTENT can use
            // the full available screen as its measured height. Give the bottom
            // wrapper an explicit extent so margins lift the bar and hit region.
            if (target == notes) {
                val needed = barHeight + margin
                if (parent.minimumHeight != needed) parent.minimumHeight = needed
                if (parent.layoutParams.height != needed) parent.layoutParams = parent.layoutParams.apply { height = needed }
            }
            if (params.bottomMargin != margin) {
                params.bottomMargin = margin
                // Expand the bottom-only container as well as raising the
                // child, so parent hit testing still reaches the whole bar.
                if (!target.clock) parent.minimumHeight = maxOf(fullHeight, barHeight + margin)
                if ((target == appStore || target == music) && oldParentHeight > 0) {
                    val needed = maxOf(oldParentHeight, barHeight + margin)
                    if (parent.layoutParams.height != needed) parent.layoutParams = parent.layoutParams.apply { height = needed }
                }
                host.layoutParams = params
                host.refreshBackdrop()
            }
        }
        fun refreshAfterGesture() { if (!paused) host.refreshAfterGesture() }
        fun resume() { paused = false; updateStoreBackdropPage(); host.resumeAnimations() }
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) { dispose() }

        fun dispose() {
            if (disposed) return
            disposed = true
            storeScrollObserver?.takeIf { it.isAlive }?.removeOnScrollChangedListener(storeScrollListener)
            storeScrollObserver = null
            parent.removeCallbacks(updateSize)
            parent.removeOnAttachStateChangeListener(this)
            if (parent.viewTreeObserver.isAlive) parent.viewTreeObserver.removeOnPreDrawListener(this)
            host.dispose()
            (native.parent as? ViewGroup)?.removeView(native)
            (host.parent as? ViewGroup)?.removeView(host)
            parent.addView(native, originalIndex.coerceAtMost(parent.childCount), originalParams)
            parent.minimumHeight = oldMinimumHeight
            if ((target == appStore || target == music || target == notes) && parent.layoutParams.height != oldParentHeight) {
                parent.layoutParams = parent.layoutParams.apply { height = oldParentHeight }
            }
            if (target.frameParent && parent.layoutParams.width != oldParentWidth) {
                parent.layoutParams = parent.layoutParams.apply { width = oldParentWidth }
            }
            clipping.forEach { it.group.clipChildren = it.children; it.group.clipToPadding = it.padding; it.group.clipToOutline = it.outline }
            parentState.restore()
            backgrounds.forEach { it.restore() }
            states.forEach { it.restore() }
            if (originalStripEnabled != null) (native as? android.widget.TabWidget)?.setStripEnabled(originalStripEnabled)
            dividers.forEach { it.restore() }
            if (target == appStore) AppStoreHoverController.restoreNative()
            mounted = false
        }
    }
}
