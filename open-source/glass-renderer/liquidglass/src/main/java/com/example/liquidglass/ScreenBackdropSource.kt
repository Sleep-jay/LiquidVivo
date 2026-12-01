/**
 * 真实屏幕像素来源（AGSL 透镜的 content 输入）
 *
 * 为什么不能用 View.draw() 采样背景：
 * OriginOS 的面板/磁贴模糊是 **SurfaceFlinger 窗口级效果**
 * （View.setMaterialForce → VivoMaterialBlurDelegator → setWindowBlurEffect，
 * 见 ROM 反编译 VivoDynamicSurfaceBlurBg / VivoMaterialBlurDelegator）。
 * 模糊结果只存在于合成器里，任何 View 的 Canvas 上都拿不到那些像素 ——
 * 这正是之前"边缘高光能画出来、背景却是全黑/全透明"的根因。
 *
 * 所以这里改走 ROM 自己用的那条截图通道：
 *   IWindowManager.captureDisplayExcludeLayers(displayId, CaptureArgs,
 *       ScreenCaptureListener, String[] excludeLayers)
 * SystemUI / SystemUIPlugin 都持有 android.permission.READ_FRAME_BUFFER
 * （实机 dumpsys package 已确认 granted=true），因此进程内可以调用。
 * 排除掉下拉面板自己的窗口图层，截出来的就是面板**背后**的真实画面，
 * 再交给 GlassLensRenderer 的折射/色散着色器，得到和参考项目一致的
 * 实时液态玻璃效果。
 *
 * 全部走反射：ScreenCapture / CaptureArgs / ScreenshotHardwareBuffer 都是
 * hidden API，编译期不可见。任何一步失败都返回 null，调用方回退旧路径，
 * 不会影响既有功能。
 */
package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object ScreenBackdropSource {

    private const val TAG = "ScreenBackdropSource"

    /** 截图缩放。0.5 ≈ 608x1320，折射边缘仍清晰，拷贝成本可接受。 */
    /**
     * 截图相对屏幕的缩放比。
     *
     * ⚡ 2026-10-06 00:2x 由 **0.5 降到 0.35**：
     * `captureDisplayExcludeLayers` 是「同步 binder 进 SurfaceFlinger + GPU 回读」，
     * 每 30 次/秒强制刷新一次显示流水线 ⇒ **系统级停顿**，帧统计看不到，
     * 但会让整个界面（含通知弹窗）发涩 ✗
     * 降频不可行（玻璃采的就是这张帧，降频 = 画面变旧，2.0.70 已踩过）✗
     * ⇒ 改为**降低单次采集代价**：回读量按面积下降 ≈51%（0.35²/0.5² ≈ 0.49）✓
     * **观感不受影响**：背景最终会被 20~30px 的模糊糊掉，分辨率损失不可见 ✓
     */
    private val CAPTURE_SCALE: Float get() = SamplingBudget.scale(
        displayWidth.takeIf { it > 0 } ?: hookContext?.resources?.displayMetrics?.widthPixels ?: MAX_WIDTH,
        displayHeight.takeIf { it > 0 } ?: hookContext?.resources?.displayMetrics?.heightPixels ?: 3000,
        captureRecovery.scale(GlassSampling.captureScale()))
    private val captureRecovery = SamplingRecovery()
    @Volatile private var attemptedCaptureScale = 0.25f
    @Volatile private var samplingKeepFrame = java.lang.ref.WeakReference<CaptureFrame>(null)
    @Volatile private var samplingKeepUntil = 0L

    /** 原子岛局部采集的外扩范围，覆盖透镜折射、剖面与抗锯齿采样区。 */
    private const val ISLAND_CAPTURE_MARGIN_PX = 192

    /** 截图上限分辨率，防止某些 ROM 忽略 setFrameScale 后返回整屏大图。 */
    private const val MAX_WIDTH = 720

    /** Full-display/other-scene capture budget. A validated island crop uses
     * its separate 16ms request budget below; actual cadence also depends on
     * capture latency, single-flight admission and display callbacks.
     */
    private const val MIN_INTERVAL_MS = 32L
    @Volatile private var islandCropAccepted = true
    @Volatile private var islandCaptureRequests = 0L
    @Volatile private var islandCaptureIntervalMs = 32L
    @Volatile private var islandRequestedHz = -1
    @Volatile private var islandDisplayHz = 0f
    @Volatile private var islandTargetHz = 0

    fun setIslandMaterialFps(requested: Int) {
        islandRequestedHz = if (requested < 30) 0 else requested.coerceAtMost(144)
    }

    fun islandMaterialFpsDiagnosticState() =
        "islandFps={requested=$islandRequestedHz display=$islandDisplayHz target=$islandTargetHz " +
            "intervalMs=$islandCaptureIntervalMs crop=$islandCropAccepted requests=$islandCaptureRequests " +
            "lastGapMs=$islandCaptureGapMs}"
    @Volatile private var islandCaptureGapMs = -1L
    @Volatile private var lastIslandRequestAt = 0L
    @Volatile private var strictFrameRejects = 0L

    /** 连续失败多少次后放弃截图通道，回退旧的视图树采样。 */
    private const val MAX_FAILURES = 30

    /** 放弃后重新探测的冷却时间（ms）。避免一次瞬时失败就永久关掉通道。 */
    private const val RETRY_AFTER_MS = 4000L

    /**
     * 从截图里排除的图层名。下拉面板（NotificationShade）必须排除，
     * 否则玻璃会采样到它自己，形成自反馈。
     */
    private val EXCLUDE_LAYERS = arrayOf(
        // One-tap drag-and-drop uses its own floating window, outside SystemUI.
        "TransIsland",
        "SettingsQsSecondaryUI",
        "com.vivo.connbase.connectcenter/com.vivo.connect.center.MainActivity",
        "com.vivo.connbase.connectcenter",
        "NotificationShade",
        "StatusBar",
        "FakeStatusBar",
        // 锁屏音乐卡（OriginOS「原子随身听」）运行在独立窗口
        // `com.vivo.musicwidgetmix` 的 MusicWidgetToast 里，而不是
        // NotificationShade 的 View 树内。若这里不排除，截图帧会包含上一帧
        // 已经画好的音乐卡玻璃；玻璃每帧把上一帧的自己当背景再折射一次，
        // 形成正反馈 → 卡片一层层变白，最终糊成一片纯白。
        //
        // 实测窗口 title（adb shell dumpsys window windows）：
        //   Window{com.vivo.musicwidgetmix:... MusicWidgetToast type=2009}
        // 必须写窗口真实 title，写类名匹配不上。
        "MusicWidgetToast",
        "MusicWidget",
        "musicwidgetmix",
        // 控制中心音乐卡「长按展开的二级播放面板」——同样是
        // `com.vivo.musicwidgetmix` 的独立窗口，但 title 是 `MusicCard`
        //（实测 `Window{com.vivo.musicwidgetmix:... MusicCard type=2009}`）。
        // 上面那三个名字**都匹配不到它**（title 精确匹配，不含包名），
        // 若不在玻璃宿主所在进程里排除，截图会采到二级面板自己的像素 →
        // 玻璃把玻璃当背景，逐帧变白糊成一片。
        "MusicCard",
        // 音量面板窗口。面板自身也用液态玻璃，若不排除，截图会采到面板
        // 自己的像素形成自反馈（玻璃把玻璃当背景）——表现就是整块卡片
        // 渲染成一片均匀的浅绿/白磨砂色块。
        //
        // 实测窗口 title（adb shell dumpsys window windows）：
        //   Window{com.android.systemui:... BriefDialog type=2020}
        // 注意 title 是 "BriefDialog"，**不是** VolumeDialog：这里必须写窗口
        // 的真实 title，写类名一律匹配不上，等于没排除。
        "BriefDialog",
        "VolumeDialog",
        "VolumeDialogImpl",
        "VivoVolumeDialog",
        // OriginOS 智能侧边栏（com.vivo.upslide）窗口。侧边栏卡片同样用这套
        // 液态玻璃，若不排除，截图会采到侧边栏自己 → 玻璃把玻璃当背景，
        // 整块卡片渲染成一片均匀色块。
        //
        // 实测窗口 title（adb shell dumpsys window windows）：
        //   Window{com.vivo.upslide:... SideSlideDisplayPanel type=2024}   ← 侧边栏内容
        //   Window{com.vivo.upslide:... @@__MinScreen__@@_SuperCard type=2009}
        //   Window{com.vivo.upslide:... SideSlideGestureBar-Right/Left/Bottom type=2024}
        "SideSlideDisplayPanel",
        "SuperCard",
        "SideSlideGestureBar",
        // 原子岛（OriginOS「原子岛」胶囊）窗口。它**不在** SystemUI 的窗口里，
        // 而是 `com.vivo.systemuiplugin:island` 进程的独立窗口
        //（实测 `dumpsys window windows`：
        //   `Window{SystemUI:... SmartIsland type=2009}`）。
        //
        // 原子岛的液态玻璃宿主是**模块自建的玻璃层 View**（见
        // BlurStyleController 的原子岛段落），同样靠截图通道采样背景。
        // 若不排除，玻璃会采到自己上一帧已经画好的像素 → 正反馈 →
        // 胶囊一层层变白、最终糊成一块白斑。
        //
        // ⚠️ 必须写窗口真实 title（`SmartIsland`），写类名
        //（`DynamicCapsuleContainer` / `IslandWindowView`）一律匹配不上。
        "SmartIsland",
    )

    internal data class CaptureFrame(
        val bitmap: Bitmap,
        /** 非 null 表示 bitmap 仅包含这块屏幕区域；null 表示完整显示帧。 */
        val sourceCrop: Rect?,
        val publishedAt: Long,
        val expectedWidth: Int = 0,
        val expectedHeight: Int = 0,
        val fullLockScene: Boolean = false,
        val sampledAt: Long = publishedAt,
        val islandScene: Long = 0L,
        val islandIncludesShade: Boolean = false,
    ) {
        // The mapping belongs to this capture. A new capture cannot inherit it.
        @Volatile private var shadeMapping: Pair<Int, GlassLensRenderer.ScreenBackdrop>? = null

        fun shadeBackdrop(screenWidth: Int): GlassLensRenderer.ScreenBackdrop {
            shadeMapping?.let { if (it.first == screenWidth) return it.second }
            val backdrop = GlassLensRenderer.ScreenBackdrop(
                bitmap = bitmap,
                scale = screenWidth.toFloat() / bitmap.width.coerceAtLeast(1),
                sampledAt = sampledAt,
            )
            shadeMapping = screenWidth to backdrop
            return backdrop
        }
    }

    @Volatile private var islandScene = 0L
    @Volatile private var islandSceneChangedAt = 0L
    @Volatile private var islandSceneDrops = 0L
    @Volatile private var islandFirstFrameMs = -1L
    private data class IslandFrame(val frame: CaptureFrame, val exclusions: Array<String>, val rotation: Int)
    @Volatile private var latestIslandFrame: IslandFrame? = null
    @Volatile private var islandEmptyRetries = 0L
    @Volatile private var islandFramePublishes = 0L

    private var islandDraws = 0L
    private var islandDistinctDrawSamples = 0L
    private var islandLastDrawSample = 0L
    private var islandDrawAgeMs = -1L
    private var islandDrawMaxAgeMs = 0L
    private var islandNewSampleGapMs = -1L
    private var islandLastNewSampleDrawAt = 0L

    // RenderNode recording succeeded. Actual display presentation is measured separately.
    fun recordIslandDraw(sampledAt: Long) {
        if (sampledAt <= 0L) return
        val now = SystemClock.uptimeMillis()
        islandDraws++
        islandDrawAgeMs = (now - sampledAt).coerceAtLeast(0L)
        islandDrawMaxAgeMs = maxOf(islandDrawMaxAgeMs, islandDrawAgeMs)
        if (sampledAt <= islandLastDrawSample) return
        islandDistinctDrawSamples++
        islandLastDrawSample = sampledAt
        if (islandLastNewSampleDrawAt > 0L) islandNewSampleGapMs = now - islandLastNewSampleDrawAt
        islandLastNewSampleDrawAt = now
    }

    // Called on the host main thread after the native foreground package changes.
    fun advanceIslandScene() {
        islandSceneChangedAt = SystemClock.uptimeMillis()
        islandFirstFrameMs = -1L
        islandScene++
        latestIslandFrame = null
        lastCaptureAt = 0L
    }

    private fun matchingIslandFrame(rotation: Int?): CaptureFrame? {
        if (unlockBackdropHeld || rotation == null) return null
        val sample = latestIslandFrame ?: return null
        val frame = sample.frame
        return frame.takeIf { sample.exclusions === excludedLayers && sample.rotation == rotation &&
            it.islandScene == islandScene && matchesIslandPanelRoute(it) && !it.bitmap.isRecycled }
    }

    fun currentIslandCapture(maxAgeMs: Long, rotation: Int?): CaptureFrame? {
        if (!available) return null
        return matchingIslandFrame(rotation)?.takeIf {
            SystemClock.uptimeMillis() - it.sampledAt in 0L until maxAgeMs
        }
    }

    @Volatile private var islandRenderHolds=0L
    /** Swap only on a new valid sample or a real source change, never on a retry timer. */
    fun currentIslandRenderCapture(maxAgeMs: Long, rotation: Int?, recordHold: Boolean = true): CaptureFrame? {
        val frame = matchingIslandFrame(rotation) ?: return null
        val age = SystemClock.uptimeMillis() - frame.sampledAt
        if (age < 0) return null
        if (recordHold && age >= maxAgeMs) islandRenderHolds++
        return frame
    }

    @Volatile private var latestFrame: CaptureFrame? = null
    @Volatile private var fullLockSceneUntil = 0L
    fun requestFullLockScene(host: android.view.View) {
        fullLockSceneUntil = SystemClock.uptimeMillis() + 500L
        requestFrame(host)
    }
    @Volatile var frameVersion = 0L
        private set
    @Volatile private var excludedLayers = EXCLUDE_LAYERS
    @Volatile var islandPanelBackdropEnabled = false
    @Volatile private var islandPanelBackdrop = "legacy-exclusions"
    @Volatile private var islandPanelCaptureRequests = 0L
    private data class IslandPanelLayers(val source: Array<String>, val layers: Array<String>)
    @Volatile private var islandPanelLayers: IslandPanelLayers? = null

    private fun islandPanelExclusions(exclusions: Array<String>): Array<String> {
        islandPanelLayers?.takeIf { it.source === exclusions }?.let { return it.layers }
        return exclusions.filterNot { it == "NotificationShade" }.toTypedArray().also {
            islandPanelLayers = IslandPanelLayers(exclusions, it)
        }
    }

    private fun matchesIslandPanelRoute(frame: CaptureFrame): Boolean =
        !islandPanelBackdropEnabled || (islandPanelBackdrop == "shade-included-island-excluded") == frame.islandIncludesShade
    private val registeredRoots = java.util.WeakHashMap<android.view.View, String>()
    @Volatile private var displayWidth = 0
    @Volatile private var displayHeight = 0
    @Volatile private var displayObservedAt = -500L
    /** Called from a real host, including narrow sidebar windows. Never promote
     * guessed 720px validation limits to permanent physical display geometry. */
    private fun observeDisplay(view: android.view.View) {
        val now = SystemClock.uptimeMillis()
        if (displayWidth > 0 && displayHeight > 0 && now - displayObservedAt < 500L) return
        val physical = Point()
        runCatching { view.display?.getRealSize(physical) }
        if (physical.x > 0 && physical.y > 0) {
            displayWidth = physical.x
            displayHeight = physical.y
            displayObservedAt = now
        }
    }
    private data class IslandRegion(val bounds: Rect, val observedAt: Long)
    private val islandRegions = java.util.WeakHashMap<android.view.View, IslandRegion>()

    /** Exclude the actual glass window title, including ROM-specific lock-screen windows. */
    @Synchronized
    fun registerHost(view: android.view.View) {
        observeDisplay(view)
        val root = view.rootView
        if (root.width >= view.resources.displayMetrics.widthPixels / 2) {
            lockWallpaperRoot = java.lang.ref.WeakReference(root)
        }
        val title = (root.layoutParams as? android.view.WindowManager.LayoutParams)
            ?.title?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (registeredRoots[root] == title) return
        registeredRoots[root] = title
        // Exclude the glass window itself; retain other apps behind it.
        // HiBoard is above Home during its slide, not behind Home's lenses.
        val aboveHome = if (view.context.packageName == "com.bbk.launcher2") listOf("HiBoard", "com.vivo.hiboard") else emptyList()
        val next = (EXCLUDE_LAYERS.asList() + registeredRoots.values + aboveHome)
            .distinct()
        val previous = excludedLayers
        if (next.size == previous.size && previous.all(next::contains)) return
        excludedLayers = next.toTypedArray()
        // Frames captured before this window was excluded can contain our own lens.
        latestFrame = null
        latestIslandFrame = null
        lastSuccessAt = 0L
    }
    @Volatile private var lastSuccessAt = 0L
    @Volatile private var lastCaptureAt = 0L

    /** 上次**同步**采集时刻 + 最小间隔（见 captureNowThrottled）。 */
    @Volatile private var lastSyncCaptureAt = 0L
    private const val SYNC_CAPTURE_MIN_MS = 400L
    @Volatile private var available = true
    @Volatile private var failureLogged = false
    @Volatile private var failures = 0
    @Volatile private var disabledAt = 0L
    @Volatile private var successLogged = 0
    @Volatile private var probeLogged = 0

    /** 诊断落盘用的 Context（由宿主注入，可为 null）。 */
    @Volatile var hookContext: android.content.Context? = null

    @Volatile private var unlockBackdropHeld = false
    private var unlockBackdropBegins = 0L
    private var unlockBackdropEnds = 0L
    private var unlockBackdropReadRejects = 0L
    private var unlockBackdropPublishRejects = 0L

    fun isUnlockBackdropHeld(): Boolean = unlockBackdropHeld
    @Volatile internal var lockCardEpoch = 0L
        private set

    /** Native fade lifecycle, not elapsed time, owns the transition barrier. */
    @Synchronized
    fun setUnlockBackdropTransition(active: Boolean) {
        if (unlockBackdropHeld == active) return
        unlockBackdropHeld = active
        lockCardEpoch++
        if (active) unlockBackdropBegins++ else unlockBackdropEnds++
        // Change request identity at BOTH boundaries. Work submitted during the
        // departing lock scene may not publish after the native end callback.
        excludedLayers = excludedLayers.copyOf()
        latestFrame = null
        latestIslandFrame = null
        lastSuccessAt = 0L
        lastCaptureAt = 0L
        frameVersion++
        UnlockTrace.event("native-unlock-barrier", { "active=$active version=$frameVersion" }, 0L)
        if (!active) requestFrame()
    }

    @Volatile private var lockscreenShowing = false
    private data class KeyguardProbe(val at: Long, val locked: Boolean)
    @Volatile private var keyguardProbe: KeyguardProbe? = null

    @Synchronized
    fun setLockscreenShowing(showing: Boolean, forceRefresh: Boolean = false) {
        if (lockscreenShowing == showing && !forceRefresh) return
        UnlockTrace.begin("lockscreen=$lockscreenShowing->$showing force=$forceRefresh oldFrame=${latestFrame?.bitmap?.width}x${latestFrame?.bitmap?.height} inFlight=${inFlight.get()}")
        lockscreenShowing = showing
        lockCardEpoch++
        if (showing) unlockBackdropHeld = false // Relock cancels an interrupted fade.
        keyguardProbe = null
        liveLockWallpaper = null
        liveLockWallpaperAt = 0L
        homeWallpaperEpoch++
        homeWallpaper = null
        // Reject in-flight captures from the previous scene as well as cached pixels.
        excludedLayers = excludedLayers.copyOf()
        latestFrame = null
        latestIslandFrame = null
        lastSuccessAt = 0L
        frameVersion++
        // Wake/keyguard transitions start a new source. Do not inherit a capture
        // failure cooldown from the previous scene and leave every card flat.
        available = true
        failures = 0
        disabledAt = 0L
        lastCaptureAt = 0L
        UnlockTrace.event("invalidate", { "lockscreen=$showing version=$frameVersion oldFrameCleared=true" }, 0L)
        requestFrame()
    }

    fun requiresLockWallpaper(): Boolean {
        if (lockscreenShowing) return true
        val now = SystemClock.uptimeMillis()
        keyguardProbe?.let { if (now - it.at < 8L) return it.locked }
        // isKeyguardLocked is a Binder call. Share the result across the dozens
        // of lenses in a frame; state callbacks invalidate it immediately.
        val locked = runCatching {
            hookContext?.getSystemService(android.app.KeyguardManager::class.java)
                ?.isKeyguardLocked == true
        }.getOrDefault(false)
        keyguardProbe = KeyguardProbe(now, locked)
        return lockscreenShowing || locked
    }


    private var islandLateFrames = 0L
    private val inFlight = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
            runnable.run()
        }, "liquidvivo-screen-backdrop").apply { isDaemon = true }
    }

    private val copyPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var wallpaperFrame: Bitmap? = null
    private var wallpaperKey = ""
    private var lastWallpaperProbeAt = 0L

    @Volatile var wallpaperClassLoader: ClassLoader? = null
    @Volatile private var lockWallpaperRoot = java.lang.ref.WeakReference<android.view.View>(null)
    @Volatile private var liveLockWallpaper: Bitmap? = null
    @Volatile private var liveLockWallpaperAt = 0L
    private val lockWallpaperReadPending = AtomicBoolean(false)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hardwareBitmapMethod by lazy {
        runCatching {
            Class.forName("android.graphics.HardwareRenderer").getDeclaredMethod(
                "createHardwareBitmap", android.graphics.RenderNode::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }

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

    /** Record only the wallpaper sibling, never the shade tree or any glass host. */
    private fun requestLockWallpaperViewFrame() {
        if (!lockWallpaperReadPending.compareAndSet(false, true)) return
        mainHandler.post {
            try {
                if (!requiresLockWallpaper()) return@post
                val root = lockWallpaperRoot.get()?.takeIf { it.isAttachedToWindow } ?: return@post
                val queue = java.util.ArrayDeque<android.view.View>()
                queue.add(root)
                var wallpaper: android.view.View? = null
                var visited = 0
                while (queue.isNotEmpty() && visited++ < 4096) {
                    val node = queue.removeFirst()
                    val entry = runCatching { node.resources.getResourceEntryName(node.id) }.getOrDefault("")
                    if (entry == "vivo_keyguard_view_wallpaper" && node.isShown && node.width > 0 && node.height > 0) {
                        wallpaper = node
                        break
                    }
                    if (node is android.view.ViewGroup) {
                        for (index in 0 until node.childCount) queue.add(node.getChildAt(index))
                    }
                }
                val target = wallpaper ?: return@post
                val width = (root.width * CAPTURE_SCALE).toInt().coerceAtLeast(1)
                val height = (root.height * CAPTURE_SCALE).toInt().coerceAtLeast(1)
                // Magazine wallpapers have no WallpaperManager file. Use the same
                // bitmap accessor as Vivo's WallpaperLoader before recording views.
                var bitmapSource: Bitmap? = readVivoLockWallpaper(wallpaperClassLoader)
                val candidates = java.util.ArrayDeque<android.view.View>()
                candidates.add(target)
                var checked = 0
                val checkedLoaders = HashSet<ClassLoader>()
                while (candidates.isNotEmpty() && checked++ < 256 && bitmapSource == null) {
                    val candidate = candidates.removeFirst()
                    val entry = runCatching { candidate.resources.getResourceEntryName(candidate.id) }.getOrDefault("")
                    val loader = candidate.javaClass.classLoader
                    if (bitmapSource == null && loader != null && checkedLoaders.add(loader)) {
                        bitmapSource = readVivoLockWallpaper(loader)
                    }
                    if (bitmapSource == null) {
                        bitmapSource = runCatching {
                            generateSequence(candidate.javaClass as Class<*>?) { it.superclass }
                                .mapNotNull { cls -> runCatching { cls.getDeclaredMethod("getCurrentBitmap", Boolean::class.javaPrimitiveType) }.getOrNull() }
                                .firstOrNull()?.apply { isAccessible = true }?.invoke(candidate, false) as? Bitmap
                        }.getOrNull()?.takeUnless { it.isRecycled }
                    }
                    if (candidate is android.widget.ImageView && bitmapSource == null) {
                        bitmapSource = (candidate.drawable as? android.graphics.drawable.BitmapDrawable)
                            ?.bitmap?.takeUnless { it.isRecycled }
                    }
                    if (candidate is android.view.ViewGroup) {
                        for (index in 0 until candidate.childCount) candidates.add(candidate.getChildAt(index))
                    }
                }
                val wallpaperBitmap = bitmapSource
                if (wallpaperBitmap != null) {
                    val readable = if (wallpaperBitmap.config == Bitmap.Config.HARDWARE)
                        wallpaperBitmap.copy(Bitmap.Config.ARGB_8888, false) else wallpaperBitmap
                    if (readable != null) {
                        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        val scale = maxOf(width.toFloat() / readable.width, height.toFloat() / readable.height)
                        val dw = readable.width * scale
                        val dh = readable.height * scale
                        Canvas(output).drawBitmap(readable, null, android.graphics.RectF(
                            (width - dw) / 2f, (height - dh) / 2f,
                            (width + dw) / 2f, (height + dh) / 2f,
                        ), copyPaint)
                        if (readable !== wallpaperBitmap) readable.recycle()
                        dumpNote("lock wallpaper bitmap: ${target.javaClass.name} ${readable.width}x${readable.height}")
                        liveLockWallpaper = output
                        liveLockWallpaperAt = SystemClock.uptimeMillis()
                        available = true
                        failures = 0
                        disabledAt = 0L
                        requestFrame()
                        return@post
                    }
                }
                val recording = android.graphics.RenderNode("LiquidVivo-lock-wallpaper")
                recording.setPosition(0, 0, width, height)
                val canvas = recording.beginRecording(width, height)
                try {
                    canvas.scale(width.toFloat() / target.width, height.toFloat() / target.height)
                    target.draw(canvas)
                } finally {
                    recording.endRecording()
                }
                val bitmap = try {
                    hardwareBitmapMethod?.invoke(null, recording, width, height) as? Bitmap
                } finally {
                    recording.discardDisplayList()
                } ?: return@post
                // The captured RenderNode contains only the wallpaper subtree. It
                // cannot form a cycle with NotificationBackgroundView render nodes.
                val pixels = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return@post
                var hasWallpaper = false
                for (y in 1..8) for (x in 1..8) {
                    val color = pixels.getPixel(x * (pixels.width - 1) / 9, y * (pixels.height - 1) / 9)
                    if (android.graphics.Color.alpha(color) > 0 && (color and 0x00ffffff) > 0x101010) hasWallpaper = true
                }
                if (!hasWallpaper) {
                    pixels.recycle()
                    bitmap.recycle()
                    dumpNote("lock wallpaper rejected empty hardware recording")
                    return@post
                }
                liveLockWallpaper = pixels
                bitmap.recycle()
                liveLockWallpaperAt = SystemClock.uptimeMillis()
                available = true
                failures = 0
                disabledAt = 0L
                requestFrame()
            } catch (t: Throwable) {
                dumpNote("lock wallpaper view failed: ${t.javaClass.simpleName}:${t.message}")
            } finally {
                lockWallpaperReadPending.set(false)
            }
        }
    }

    /** Host-owned lock cards must stay on wallpaper even before lock-state callbacks after reload. */
    internal fun lockCardWallpaperCapture(context: android.content.Context, allowFileRead: Boolean = true): CaptureFrame? {
        val bitmap = lockWallpaperFromView()
            ?: (if (allowFileRead) runCatching { lockWallpaper(context) }.getOrNull() else null)
            ?: return null
        return bitmap.takeUnless { it.isRecycled }?.let { CaptureFrame(it, null, liveLockWallpaperAt) }
    }

    private fun lockWallpaperFromView(): Bitmap? {
        val age = SystemClock.uptimeMillis() - liveLockWallpaperAt
        if (age >= 250L) requestLockWallpaperViewFrame()
        return liveLockWallpaper?.takeIf { !it.isRecycled && age < 1500L }
    }

    /** Lock-screen lenses sample the wallpaper, never a display containing UI cards. */
    private fun lockWallpaper(context: android.content.Context): Bitmap? {
        val manager = android.app.WallpaperManager.getInstance(context)
        val metrics = context.resources.displayMetrics
        val width = (metrics.widthPixels * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        val height = (metrics.heightPixels * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        val now = SystemClock.uptimeMillis()
        if (wallpaperFrame != null && now - lastWallpaperProbeAt < 1000L) return wallpaperFrame
        lastWallpaperProbeAt = now
        val lockId = manager.getWallpaperId(android.app.WallpaperManager.FLAG_LOCK)
        val which = if (lockId > 0) android.app.WallpaperManager.FLAG_LOCK
            else android.app.WallpaperManager.FLAG_SYSTEM
        val key = "${manager.getWallpaperId(which)}:$width:$height"
        if (key == wallpaperKey && wallpaperFrame != null) return wallpaperFrame
        val descriptor = manager.getWallpaperFile(which) ?: return null
        val decoded = descriptor.use {
            android.graphics.BitmapFactory.decodeFileDescriptor(it.fileDescriptor)
        } ?: return null
        try {
            val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val scale = maxOf(width.toFloat() / decoded.width, height.toFloat() / decoded.height)
            val scaledWidth = decoded.width * scale
            val scaledHeight = decoded.height * scale
            Canvas(result).drawBitmap(decoded, null, android.graphics.RectF(
                (width - scaledWidth) / 2f, (height - scaledHeight) / 2f,
                (width + scaledWidth) / 2f, (height + scaledHeight) / 2f,
            ), copyPaint)
            wallpaperFrame = result
            wallpaperKey = key
            return result
        } finally {
            decoded.recycle()
        }
    }

    @Volatile private var homeWallpaper: CaptureFrame? = null
    @Volatile private var stableHomeWallpaper: CaptureFrame? = null
    private var stableHomeIsBlack = false
    private var stableHomeWallpaperIdentity: String? = null
    private var pendingHomeDarkMask: Long? = null
    private var pendingHomeDarkAt = 0L
    private var pendingHomeDarkEpoch = -1L
    @Volatile private var homeWallpaperEpoch = 0L
    fun invalidateSampling() {
        synchronized(this) {
            captureRecovery.reset()
            samplingKeepFrame = java.lang.ref.WeakReference(latestFrame)
            samplingKeepUntil = SystemClock.uptimeMillis() + 1500L
            available = true
            failures = 0
            failureLogged = false
            excludedLayers = excludedLayers.copyOf()
            // Keep the last complete frame until its higher-resolution successor
            // is published; changing quality is not a scene/content change.
            homeWallpaperEpoch++
            lastWallpaperProbeAt = 0L
            homeWallpaperRequestedAt = -1000L
            lastCaptureAt = 0L
            frameVersion++
        }
    }
    private val homeWallpaperPending = AtomicBoolean(false)
    private var homeWallpaperRequestedAt = -1000L
    @Volatile private var homeCaptureStatus = "not-requested"
    @Volatile private var homeCaptureAttempts = 0L
    @Volatile private var homeCaptureSuccesses = 0L
    @Volatile private var homeIdenticalFrames = 0L
    @Volatile private var homeIdenticalRun = 0
    private var homeIdenticalEpoch = -1L
    @Volatile private var homeCaptureIntervalMs = 120L
    @Volatile private var homePartialSurfaceRejects = 0L
    @Volatile private var homeStaticFallbackAttempts = 0L
    @Volatile private var homeStaticFallbackFrames = 0L
    /** Only accepted wallpaper publications advance this; reading never requests capture. */
    fun homeWallpaperRevision(): Long = homeCaptureSuccesses
    @Volatile private var homeCaptureSource = "none"
    @Volatile private var homeSurfaceAvailable = false
    @Volatile private var homeSurfaceFailure = "none"
    private var homeCaptureNoteAt = -5000L

    @Synchronized private fun homeCaptureNote(status: String) {
        val now = SystemClock.uptimeMillis()
        homeCaptureStatus = status
        if (now - homeCaptureNoteAt >= 5000L) {
            homeCaptureNoteAt = now
            dumpNote("home-wallpaper status=$status source=$homeCaptureSource attempts=$homeCaptureAttempts successes=$homeCaptureSuccesses")
        }
    }

    // Only use the system Home wallpaper drawable for a static wallpaper.
    // Never sample the launcher root or a full display containing glass hosts.
    private fun staticHomeWallpaper(host: android.view.View, width: Int, height: Int): Bitmap? {
        val manager = android.app.WallpaperManager.getInstance(host.context)
        if (manager.wallpaperInfo != null) {
            homeCaptureNote("surface-unavailable-live-wallpaper")
            return null
        }
        val systemDrawable = manager.drawable ?: return null
        val drawable = systemDrawable.constantState?.newDrawable(host.resources)?.mutate() ?: return null
        if (drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val bounds = android.graphics.Rect(drawable.bounds)
        try {
            val scale = maxOf(width.toFloat() / drawable.intrinsicWidth, height.toFloat() / drawable.intrinsicHeight)
            val dw = (drawable.intrinsicWidth * scale).toInt()
            val dh = (drawable.intrinsicHeight * scale).toInt()
            drawable.setBounds((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2)
            drawable.draw(Canvas(bitmap))
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        } finally {
            drawable.bounds = bounds
        }
        return bitmap
    }

    /** Prefer the actual compositor wallpaper; static Home wallpaper is a bounded compatibility fallback. */
    fun homeWallpaperCapture(host: android.view.View): CaptureFrame? {
        requestHomeWallpaper(host)
        // Wallpaper surfaces can be unavailable during the app-to-Home handoff.
        // Keep the last actual wallpaper until its replacement is ready; expiry
        // here would expose the native black material for one recording.
        return (homeWallpaper ?: stableHomeWallpaper)?.takeUnless { it.bitmap.isRecycled }
    }

    private fun requestHomeWallpaper(host: android.view.View) {
        // Home can remain attached/shown below an app or keyguard. Only the
        // focused launcher window may replace the last validated Home backdrop.
        if (!host.isAttachedToWindow || !host.isShown || !host.hasWindowFocus()) {
            if (homeWallpaper == null && stableHomeWallpaper == null)
                homeCaptureNote("waiting-host attached=${host.isAttachedToWindow} shown=${host.isShown} focused=${host.hasWindowFocus()}")
            return
        }
        val now = SystemClock.uptimeMillis()
        synchronized(this) {
            homeCaptureIntervalMs = when {
                !homeSurfaceAvailable -> 1000L
                homeIdenticalEpoch == homeWallpaperEpoch && homeIdenticalRun >= 3 -> 240L
                else -> 120L
            }
            if (now - homeWallpaperRequestedAt < homeCaptureIntervalMs ||
                !homeWallpaperPending.compareAndSet(false, true)) return
            homeWallpaperRequestedAt = now
        }
        val epoch = homeWallpaperEpoch
        val metrics = host.resources.displayMetrics
        val w = (metrics.widthPixels * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        val h = (metrics.heightPixels * CAPTURE_SCALE).toInt().coerceAtLeast(1)
        worker.execute {
            try {
                // Same API used by the launcher's WindowManagerWrapper.screenshotWallpaper().
                // It captures the active wallpaper surface, excluding apps, popup lenses,
                // and Home icons; BackdropCapture supplies the ordered Home content.
                homeCaptureAttempts++
                val surface = runCatching {
                    val wm = Class.forName("android.view.WindowManagerGlobal")
                        .getMethod("getWindowManagerService").invoke(null)
                        ?: error("window-manager-null")
                    // Resolve on the Binder interface, not a vendor proxy implementation.
                    Class.forName("android.view.IWindowManager").getMethod("screenshotWallpaper")
                        .invoke(wm) as? Bitmap
                }
                val surfaceError = surface.exceptionOrNull()?.let {
                    (it as? java.lang.reflect.InvocationTargetException)?.targetException ?: it
                }
                var shot = surface.getOrNull()?.takeUnless { it.isRecycled }
                homeSurfaceAvailable = shot != null
                homeSurfaceFailure = if (shot != null) "none" else surfaceError?.javaClass?.simpleName ?: "empty"
                homeCaptureSource = "wallpaper-surface"
                if (shot == null) {
                    homeCaptureNote("surface-${surfaceError?.javaClass?.simpleName ?: "empty"}")
                    // Re-read a static wallpaper at the slower failure cadence so
                    // wallpaper changes do not leave the fallback permanently frozen.
                    shot = staticHomeWallpaper(host, w, h)
                    if (shot == null) { homeCaptureNote("no-compatible-wallpaper-source"); return@execute }
                    homeCaptureSource = "system-static-wallpaper"
                }
                val readable = if (shot.config == Bitmap.Config.HARDWARE)
                    shot.copy(Bitmap.Config.ARGB_8888, false) else shot
                try {
                    if (readable == null || readable.isRecycled) { homeCaptureNote("unreadable-bitmap"); return@execute }
                    var bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val scale = maxOf(w.toFloat() / readable.width, h.toFloat() / readable.height)
                    val dw = readable.width * scale
                    val dh = readable.height * scale
                    Canvas(bitmap).drawBitmap(readable, null, android.graphics.RectF(
                        (w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f,
                    ), copyPaint)
                    var visible = 0
                    var dark = 0
                    val samples = IntArray(64)
                    fun sampleCandidate() {
                      visible = 0
                      dark = 0
                      for (row in 0 until 8) for (column in 0 until 8) {
                        val pixel = bitmap.getPixel((column * 2 + 1) * w / 16, (row * 2 + 1) * h / 16)
                        samples[row * 8 + column] = pixel
                        if (android.graphics.Color.alpha(pixel) > 240) visible++
                        if (maxOf(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel),
                                android.graphics.Color.blue(pixel)) < 6) dark++
                      }
                    }
                    sampleCandidate()
                    // A non-null compositor bitmap can still contain transparent
                    // holes. Never weaken completeness checks or fill with UI pixels.
                    // For static wallpapers only, retry the existing independent
                    // WallpaperManager source and validate it by the same rule.
                    if (visible < 60 && homeCaptureSource == "wallpaper-surface") {
                        homePartialSurfaceRejects++
                        homeStaticFallbackAttempts++
                        homeSurfaceAvailable = false // retry at the bounded 1s cadence
                        homeSurfaceFailure = "partial-alpha-$visible-of-64"
                        val fallback = staticHomeWallpaper(host, w, h)
                        if (fallback != null) {
                            bitmap.recycle()
                            bitmap = fallback
                            homeCaptureSource = "system-static-wallpaper-after-partial-surface"
                            sampleCandidate()
                            if (visible >= 60) homeStaticFallbackFrames++
                        }
                    }
                    val black = dark >= 62
                    val identity = runCatching {
                        val manager = android.app.WallpaperManager.getInstance(host.context)
                        "${manager.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM)}:${manager.wallpaperInfo?.component}"
                    }.getOrNull()
                    // Transition black frames can outlive any fixed timeout. They
                    // must not replace a nonblack frame of the same wallpaper.
                    // An explicit wallpaper change may legitimately select black.
                    val changedWallpaper = identity != null && stableHomeWallpaperIdentity != null &&
                        identity != stableHomeWallpaperIdentity
                    if (visible < 60 || black && stableHomeWallpaper != null && !stableHomeIsBlack && !changedWallpaper) {
                        homeCaptureNote("rejected visible=$visible dark=$dark changed=$changedWallpaper")
                        pendingHomeDarkMask = null
                        bitmap.recycle()
                        return@execute
                    }
                    // Compare pixels on the worker, outside the lock shared by UI frame requests.
                    val previousFrame = homeWallpaper
                    val samePixels = identity != null && identity == stableHomeWallpaperIdentity &&
                        previousFrame != null && runCatching { bitmap.sameAs(previousFrame.bitmap) }.getOrDefault(false)
                    synchronized(this) {
                        // Reject an in-flight Home frame after entering/exiting keyguard.
                        if (epoch == homeWallpaperEpoch && host.isAttachedToWindow && host.hasWindowFocus()) {
                            if (samePixels && previousFrame === homeWallpaper) {
                                if (homeIdenticalEpoch != epoch) homeIdenticalRun = 0
                                homeIdenticalEpoch = epoch
                                if (homeIdenticalRun < 3) homeIdenticalRun++
                                homeIdenticalFrames++
                                pendingHomeDarkMask = null
                                bitmap.recycle()
                                return@execute
                            }
                            homeIdenticalRun = 0
                            val previous = stableHomeWallpaper?.bitmap?.takeUnless { it.isRecycled }
                            var newlyDark = 0
                            var newlyBright = 0
                            var darkMask = 0L
                            if (!changedWallpaper && !stableHomeIsBlack && previous != null &&
                                previous.width == w && previous.height == h) {
                                for (index in samples.indices) {
                                    val old = previous.getPixel((index % 8 * 2 + 1) * w / 16,
                                        (index / 8 * 2 + 1) * h / 16)
                                    val current = samples[index]
                                    val oldPeak = maxOf(android.graphics.Color.red(old), android.graphics.Color.green(old), android.graphics.Color.blue(old))
                                    val newPeak = maxOf(android.graphics.Color.red(current), android.graphics.Color.green(current), android.graphics.Color.blue(current))
                                    if (oldPeak >= 24 && newPeak < 6) { newlyDark++; darkMask = darkMask or (1L shl index) }
                                    if (oldPeak < 6 && newPeak >= 24) newlyBright++
                                }
                            }
                            // A partially blank compositor frame can pass the old
                            // whole-screen black test. Hold the last complete frame
                            // for one suspicious sample. A real darker/parallax scene
                            // is accepted when the next sample confirms the same area.
                            if (newlyDark >= 8 && newlyDark >= newlyBright * 2 + 4) {
                                val now = SystemClock.uptimeMillis()
                                val pending = pendingHomeDarkMask
                                val confirmed = pending != null && pendingHomeDarkEpoch == epoch && now - pendingHomeDarkAt <= 600L &&
                                    java.lang.Long.bitCount(pending xor darkMask) <= 2
                                pendingHomeDarkMask = darkMask
                                pendingHomeDarkAt = now
                                pendingHomeDarkEpoch = epoch
                                if (!confirmed) { bitmap.recycle(); return@execute }
                            }
                            pendingHomeDarkMask = null
                            homeCaptureNote("ready ${bitmap.width}x${bitmap.height}")
                            homeWallpaper = CaptureFrame(bitmap, null, SystemClock.uptimeMillis())
                            stableHomeWallpaper = homeWallpaper
                            stableHomeIsBlack = black
                            stableHomeWallpaperIdentity = identity
                            // Publish the revision last: pre-draw must never observe
                            // a new revision while still reading the previous bitmap.
                            homeCaptureSuccesses++
                            frameVersion++
                        } else { homeCaptureNote("discarded-host-or-epoch-changed"); bitmap.recycle() }
                    }
                } finally {
                    if (readable !== shot) readable?.recycle()
                    shot.recycle()
                }
            } catch (error: Throwable) {
                val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
                homeCaptureNote("failed-${cause.javaClass.simpleName}")
            } finally {
                homeWallpaperPending.set(false)
            }
        }
    }

    /** Never render stale pixels as a "live" lock-screen backdrop. */
    fun currentCapture(maxAgeMs: Long = 500L, allowStaleWhileCapturing: Boolean = true): CaptureFrame? {
        if (unlockBackdropHeld) { unlockBackdropReadRejects++; return null }
        val now = SystemClock.uptimeMillis()
        val normalAge = IslandBackdropTiming.maximumAgeMs(maxAgeMs, inFlight.get(), allowStaleWhileCapturing)
        // Bounded continuity only for this exact already-published frame during a spatial
        // quality transition. Strict popup/island readers retain their existing age limits.
        val keepQualityFrame = allowStaleWhileCapturing && latestFrame === samplingKeepFrame.get() &&
            now < samplingKeepUntil && (inFlight.get() || !captureRecovery.ready(now))
        val maximumAge = if (keepQualityFrame) maxOf(normalAge, 1500L) else normalAge
        val result = latestFrame?.takeIf {
            available && !it.bitmap.isRecycled &&
                IslandBackdropTiming.frameAgeMs(now, it.publishedAt, it.sampledAt, allowStaleWhileCapturing) < maximumAge
        }
        if (result == null && !allowStaleWhileCapturing && latestFrame != null) strictFrameRejects++
        if (result == null) UnlockTrace.event("frame-unavailable", {
            "available=$available cached=${latestFrame != null} inFlight=${inFlight.get()} maxAge=$maxAgeMs age=${latestFrame?.let { SystemClock.uptimeMillis() - it.publishedAt }} lockscreen=$lockscreenShowing"
        })
        return result
    }

    /** The shade expects a full, unlocked display sample. Use acquisition time
     * so a delayed worker cannot turn an old image into a new backdrop. */
    fun currentShadeCapture(): CaptureFrame? = shadeCaptureAt(SystemClock.uptimeMillis(), true)

    internal fun hasFreshShadeFrame(now: Long): Boolean = shadeCaptureAt(now, false) != null

    private fun shadeCaptureAt(now: Long, recordContinuity: Boolean): CaptureFrame? {
        if (!available || unlockBackdropHeld || lockscreenShowing) return null
        val frame = latestFrame ?: return null
        if (frame.fullLockScene || frame.sourceCrop != null || frame.bitmap.isRecycled) return null
        val age = now - frame.sampledAt
        val limit = if (inFlight.get()) 750L else 500L
        if (recordContinuity && age in 500L until limit) shadeContinuityHits++
        return frame.takeIf { age in 0L until limit }
    }

    @Volatile private var shadeContinuityHits = 0L

    private const val POPUP_MAX_FRAME_AGE_MS = 100L
    @Volatile private var popupReads = 0L
    @Volatile private var popupRejectedFrames = 0L
    @Volatile private var popupSampleAgeMs = -1L
    @Volatile private var popupFrameState = "waiting-for-popup"

    private fun freshPopupFrame(frame: CaptureFrame?, now: Long): Boolean =
        available && !unlockBackdropHeld && frame != null && frame.sourceCrop == null &&
            !frame.fullLockScene && !frame.bitmap.isRecycled && frame.sampledAt > 0L &&
            now - frame.sampledAt in 0L until POPUP_MAX_FRAME_AGE_MS

    internal fun hasFreshPopupFrame(now: Long): Boolean = freshPopupFrame(latestFrame, now)

    internal fun currentPopupCapture(): CaptureFrame? {
        val frame = latestFrame
        val now = SystemClock.uptimeMillis()
        popupReads++
        popupSampleAgeMs = frame?.sampledAt?.takeIf { it > 0L }?.let { now - it } ?: -1L
        if (freshPopupFrame(frame, now)) {
            popupFrameState = "fresh-full-display"
            return frame
        }
        popupRejectedFrames++
        popupFrameState = when {
            unlockBackdropHeld -> "unlock-held"
            !available -> "capture-unavailable"
            frame == null -> "waiting-for-capture"
            frame.sourceCrop != null || frame.fullLockScene -> "wrong-source"
            else -> "expired-or-invalid"
        }
        return null
    }

    fun current(maxAgeMs: Long = 500L): Bitmap? = currentCapture(maxAgeMs)?.bitmap

    /** 截图通道是否仍然可用（连续失败后置 false）。 */
    fun isAvailable(): Boolean = available

    /**
     * 请求一帧背景。带节流与去重：同一时间最多一次截图在途，
     * 且两帧间隔不小于 [MIN_INTERVAL_MS]。
     */
    /**
     * **预热采集通道**（模块启动时调用）。
     *
     * ⭐ 为什么必须做（2026-10-06 00:3x 定位）：
     * `captureDisplayExcludeLayers` 的**首次调用**要初始化 binder 通道、分配缓冲、
     * 建立 GPU 回读路径 —— 代价是几百毫秒量级，会**正好压在触发它的那次绘制上**。
     *
     * 现象印证：**通知中心流畅、悬浮弹窗卡**。两者玻璃实现完全相同，
     * 差别只在时机 —— 打开通知中心时采集通道早已预热，
     * 而弹窗是在**桌面**弹出的，此前没有任何玻璃绘制 ⇒ 通道是冷的 ⇒
     * 首次采集的初始化代价落在弹窗入场动画上 ✗
     *
     * ⇒ 启动时主动采一帧，把这笔一次性代价提前到开机阶段 ✓
     */
    private const val CONNECT_PACKAGE = "com.vivo.connbase.connectcenter"
    private const val SYSTEMUI_PACKAGE = "com.android.systemui"
    private const val FRAME_REQUEST = "com.LiquidVivo.internal.CONNECT_BACKDROP_REQUEST"
    private const val FRAME_RESPONSE = "com.LiquidVivo.internal.CONNECT_BACKDROP_RESPONSE"
    private var bridgeRegistered = false
    private var remoteRequestAt = -1000L
    private var servedAt = -1000L
    private var connectionRoot = java.lang.ref.WeakReference<android.view.View>(null)
    @Volatile private var connectionEpoch = 0L

    // OriginOS 6 can retain the popup in captures even when its title is in
    // excludeLayerNames (verified against the live 454 earbud window). Transfer
    // the actual window surface to SystemUI instead of guessing more names.
    private fun windowSurface(root: android.view.View): android.os.Parcelable? = runCatching {
        val viewRoot = android.view.View::class.java.getDeclaredMethod("getViewRootImpl")
            .apply { isAccessible = true }.invoke(root) ?: return@runCatching null
        val surface = viewRoot.javaClass.getMethod("getSurfaceControl").invoke(viewRoot)
            ?: return@runCatching null
        if (surface.javaClass.getMethod("isValid").invoke(surface) != true) return@runCatching null
        surface as? android.os.Parcelable
    }.getOrNull()

    private fun releaseSurface(surface: android.os.Parcelable?) {
        if (surface != null) runCatching { surface.javaClass.getMethod("release").invoke(surface) }
    }

    private fun identifiedBroadcast(context: android.content.Context, intent: android.content.Intent) {
        val options = android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
        context.sendBroadcast(intent, null, options)
    }

    @Synchronized
    private fun registerBackdropBridge(context: android.content.Context) {
        if (bridgeRegistered || android.os.Build.VERSION.SDK_INT < 34) return
        val packageName = context.packageName
        if (packageName != CONNECT_PACKAGE && packageName != SYSTEMUI_PACKAGE) return
        val peer = if (packageName == SYSTEMUI_PACKAGE) CONNECT_PACKAGE else SYSTEMUI_PACKAGE
        val peerUid = runCatching { context.packageManager.getApplicationInfo(peer, 0).uid }.getOrNull() ?: return
        val action = if (packageName == SYSTEMUI_PACKAGE) FRAME_REQUEST else FRAME_RESPONSE
        context.registerReceiver(object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context, intent: android.content.Intent) {
                if (intent.action != action || sentFromUid != peerUid) return
                if (packageName == SYSTEMUI_PACKAGE) {
                    GlassSampling.noteRemote(intent.getIntExtra("sampling", GlassSampling.DEFAULT))
                    val now = SystemClock.uptimeMillis()
                    if (now - servedAt < 100L) return
                    servedAt = now
                    @Suppress("DEPRECATION")
                    val surface = intent.getParcelableExtra<android.os.Parcelable>("windowSurface") ?: return
                    val epoch = intent.getLongExtra("windowEpoch", -1L)
                    worker.execute {
                        runCatching {
                            val exclusions = excludedLayers
                            // A connection-specific capture must not replace the
                            // shared shade frame with a different exclusion set.
                            val captured = captureDisplay(exclusions, null, surface) ?: return@runCatching
                            val pixels = captured.bitmap
                            if (pixels.width > captured.expectedWidth.coerceAtLeast(MAX_WIDTH) ||
                                pixels.height > captured.expectedHeight.coerceAtLeast(3000)) {
                                pixels.recycle()
                                return@runCatching
                            }
                            val readable = if (pixels.config == Bitmap.Config.HARDWARE) {
                                pixels.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching
                            } else pixels
                            val bytes = try {
                                val output = java.io.ByteArrayOutputStream()
                                // Keep the requested spatial resolution within the Binder budget.
                                for (quality in intArrayOf(85, 65, 45, 25)) {
                                    output.reset()
                                    if (!readable.compress(Bitmap.CompressFormat.JPEG, quality, output)) return@runCatching
                                    if (output.size() <= 512_000) break
                                }
                                output.toByteArray()
                            } finally {
                                if (readable !== pixels) readable.recycle()
                                // This frame is private to the bridge; no drawable
                                // retains it after JPEG encoding finishes.
                                pixels.recycle()
                            }
                            if (bytes.size > 512_000) return@runCatching
                            identifiedBroadcast(ctx, android.content.Intent(FRAME_RESPONSE)
                                .setPackage(CONNECT_PACKAGE).putExtra("pixels", bytes)
                                .putExtra("windowEpoch", epoch))
                        }.onFailure { Log.w(TAG, "connection backdrop serve failed", it) }
                        releaseSurface(surface)
                    }
                } else {
                    val epoch = intent.getLongExtra("windowEpoch", -1L)
                    if (epoch != connectionEpoch) return
                    val bytes = intent.getByteArrayExtra("pixels") ?: return
                    if (bytes.size > 512_000) return
                    worker.execute {
                        runCatching {
                            val pixels = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                ?: return@runCatching
                            val metrics = ctx.resources.displayMetrics
                            val requestedScale = GlassSampling.scale(GlassSampling.Scene.CONNECTION)
                            val maximumWidth = maxOf(MAX_WIDTH, (metrics.widthPixels * requestedScale).toInt() + 64)
                            val maximumHeight = maxOf(3000, (metrics.heightPixels * requestedScale).toInt() + 64)
                            if (pixels.width > maximumWidth || pixels.height > maximumHeight) {
                                pixels.recycle()
                                return@runCatching
                            }
                            val immutable = pixels.copy(Bitmap.Config.ARGB_8888, false)
                                ?: run {
                                    pixels.recycle()
                                    return@runCatching
                                }
                            available = true
                            if (epoch != connectionEpoch) {
                                immutable.recycle()
                                pixels.recycle()
                                return@runCatching
                            }
                            publish(CaptureFrame(immutable, null, 0L), excludedLayers)
                            pixels.recycle()
                            if (successLogged++ < 3) Log.i(TAG, "connection backdrop received")
                        }.onFailure { Log.w(TAG, "connection backdrop decode failed", it) }
                    }
                }
            }
        }, android.content.IntentFilter(action), android.content.Context.RECEIVER_EXPORTED)
        bridgeRegistered = true
        Log.i(TAG, "connection backdrop bridge registered in $packageName")
    }

    private fun requestConnectionBackdrop(context: android.content.Context, host: android.view.View?) {
        registerBackdropBridge(context)
        val root = host?.rootView ?: connectionRoot.get() ?: return
        if (!root.isAttachedToWindow) return
        if (connectionRoot.get() !== root) {
            connectionRoot = java.lang.ref.WeakReference(root)
            connectionEpoch++
            latestFrame = null
            lastSuccessAt = 0L
            remoteRequestAt = -1000L
        }
        val now = SystemClock.uptimeMillis()
        if (!bridgeRegistered || now - remoteRequestAt < 120L) return
        val surface = windowSurface(root) ?: return
        remoteRequestAt = now
        runCatching { identifiedBroadcast(context, android.content.Intent(FRAME_REQUEST).setPackage(SYSTEMUI_PACKAGE)
            .putExtra("windowSurface", surface).putExtra("windowEpoch", connectionEpoch)
            .putExtra("sampling", (GlassSampling.scale(GlassSampling.Scene.CONNECTION) * 100f).toInt())) }
    }

    fun warmUp(context: android.content.Context) {
        runCatching {
            hookContext = context.applicationContext
            registerBackdropBridge(context.applicationContext)
            requestFrame()
        }
    }

    /**
     * **同步**采集一帧（限频，默认 400ms 内最多一次）。
     *
     * ⭐ 悬浮弹窗专用（2026-10-06 00:5x 用户选定方案）：
     * 玻璃采样的是最近一次采集帧 ⇒ 异步采集必然带来「落后量」。
     * 弹窗入场动画很短，落后一帧肉眼可见 ✗
     * ⇒ 弹窗期间首次绘制时**当场采一帧**，把那一帧的落后量降到 0 ✓
     *
     * ⚠️ 为什么限频而不是逐帧同步：同步采集是「binder + GPU 回读」，
     *    逐帧做反而会引入新的卡顿 ✗。只在入场那一帧付一次代价 ✓
     */
    fun captureNowThrottled() {
        val now = SystemClock.uptimeMillis()
        if (!captureRecovery.ready(now)) return
        if (now - lastSyncCaptureAt < SYNC_CAPTURE_MIN_MS) return
        if (!available) return
        if (!inFlight.compareAndSet(false, true)) return
        lastSyncCaptureAt = now
        runCatching {
            val exclusions = excludedLayers
            val frame = captureDisplay(exclusions, null) ?: return@runCatching
            publish(frame, exclusions)
        }
        inFlight.set(false)
    }

    fun requestFrame(host: android.view.View? = null) {
        if (host != null) {
            observeDisplay(host)
            GlassSampling.noteVisible(host)
        }
        if (host != null && (host.context.packageName == "com.bbk.launcher2" || HookGlassController.isHomeWallpaperHost(host))) {
            requestHomeWallpaper(host)
            return
        }
        if (unlockBackdropHeld) return
        hookContext?.takeIf { it.packageName == CONNECT_PACKAGE }?.let {
            requestConnectionBackdrop(it, host)
            return
        }
        if (!available) {
            // 冷却后自动恢复探测，避免一次瞬时失败永久关掉通道。
            if (SystemClock.uptimeMillis() - disabledAt < RETRY_AFTER_MS) return
            available = true
            failures = 0
            failureLogged = false
        }
        val now = SystemClock.uptimeMillis()
        // Many lenses request the same frame. Reject duplicates before walking
        // host ancestors to resolve an island crop on the UI thread.
        val islandHost = host?.tag == "island-main" || host?.tag == "island-sub"
        if (!captureRecovery.ready(now) || inFlight.get()) return
        val requestedHz = islandRequestedHz
        val displayHz = if (islandHost && requestedHz >= 0) host?.display?.refreshRate ?: 0f else 0f
        val targetHz = if (islandHost && requestedHz >= 0) IslandBackdropTiming.targetHz(requestedHz, displayHz) else 0
        val earliestInterval = IslandBackdropTiming.intervalMs(islandHost && islandCropAccepted, targetHz)
        if (now - lastCaptureAt < earliestInterval) return
        val crop = host?.let(::islandCaptureCrop)
        val interval = IslandBackdropTiming.intervalMs(islandHost && crop != null && islandCropAccepted, targetHz)
        if (now - lastCaptureAt < interval) return
        // GlobalSearch has READ_FRAME_BUFFER, but title exclusions alone can
        // still capture its own glass. Exclude its actual client window surface.
        val searchSurface = if (hookContext?.packageName == "com.vivo.globalsearch") {
            val root = host?.rootView ?: return
            windowSurface(root) ?: return
        } else null
        if (!inFlight.compareAndSet(false, true)) return
        lastCaptureAt = now
        if (islandHost) {
            islandDisplayHz = displayHz
            islandTargetHz = targetHz
            islandCaptureIntervalMs = interval
            islandCaptureGapMs = if (lastIslandRequestAt == 0L) -1L else now - lastIslandRequestAt
            lastIslandRequestAt = now
            islandCaptureRequests++
        }
        // Bind this request to its submission scene, not the scene when the worker starts.
        val submittedExclusions = excludedLayers
        val includeShade = islandHost && islandPanelBackdropEnabled && host?.let { island ->
            val title = (island.rootView.layoutParams as? android.view.WindowManager.LayoutParams)?.title?.toString()
            title != null && title != "NotificationShade" && title in submittedExclusions
        } == true
        if (islandHost && islandPanelBackdropEnabled) {
            val route = if (includeShade) "shade-included-island-excluded" else "waiting-exclusive-island-window"
            if (islandPanelBackdrop != route) {
                islandPanelBackdrop = route
                advanceIslandScene()
                lastCaptureAt = now
            }
            if (includeShade) islandPanelCaptureRequests++
        }
        val submittedIslandScene = islandScene
        val islandRotation = if (islandHost) host?.display?.rotation else null
        UnlockTrace.event("request", { "lockscreen=$lockscreenShowing crop=$crop version=$frameVersion" })
        worker.execute {
            try {
                val exclusions = submittedExclusions
                if (exclusions !== excludedLayers) {
                    UnlockTrace.event("discard-before-capture", { "sceneChanged=true" }, 0L)
                    return@execute
                }
                var failureReported = false
                val frame = captureDisplay(exclusions, crop, searchSurface, includeShade) { reason ->
                    if (!failureReported) {
                        failureReported = true
                        noteFailure(reason, islandHost)
                    }
                }
                if (frame != null) {
                    // A capture can stall across an app transition. Never publish its
                    // old pixels as a newly fresh island frame when the worker returns.
                    if (islandHost && frame.sampledAt > 0L &&
                        SystemClock.uptimeMillis() - frame.sampledAt > 100L) {
                        islandLateFrames++
                        return@execute
                    }
                    // publish() 内部已在失败路径上报过 noteFailure，这里不重复计数。
                    if (islandHost && submittedIslandScene != islandScene) {
                        islandSceneDrops++
                        return@execute
                    }
                    if (!publish(frame, exclusions, submittedIslandScene, includeShade, islandRotation)) return@execute
                    if (islandHost && crop != null) islandCropAccepted = frame.sourceCrop != null
                    failures = 0
                    if (successLogged++ < 3) {
                        Log.i(TAG, "screen backdrop ok: ${frame.bitmap.width}x${frame.bitmap.height} " +
                            "config=${frame.bitmap.config} crop=${frame.sourceCrop}")
                    }
                    // ⛔ 已移除周期性 dumpDebug（2026-10-05 23:5x）：
                    // 它每 60 帧做一次 PNG 编码 + 落盘，是**排查期临时加的诊断** ✗
                    // 帧率问题排查完毕后必须拆掉（本项目已有多次同类教训）。
                } else if (!failureReported) {
                    noteFailure("capture returned null", islandHost)
                }
            } catch (t: Throwable) {
                noteFailure(t.javaClass.simpleName + ": " + t.message)
            } finally {
                inFlight.set(false)
            }
        }
    }

    fun shutdown() {
        worker.shutdownNow()
        latestFrame = null
        latestIslandFrame = null
        lastSuccessAt = 0L
    }

    @Volatile private var nonInteractiveCaptureFailures = 0L
    @Volatile private var emptyCaptureRetries = 0L
    @Volatile private var captureQualityReductions = 0L

    private fun noteFailure(reason: String, islandHost: Boolean = false) {
        if (reason == "physical display geometry pending; capture not submitted") {
            // Missing metadata is not an allocation failure. A later real host
            // supplies geometry; lowering resolution cannot repair its absence.
            lastFailure = reason
            return
        }
        // A stopped display can return no buffer regardless of resolution.
        // Count the observation separately from interactive quality recovery.
        val interactive = runCatching {
            hookContext?.getSystemService(android.os.PowerManager::class.java)?.isInteractive
        }.getOrNull()
        if (interactive == false) {
            nonInteractiveCaptureFailures++
            return
        }
        val now = SystemClock.uptimeMillis()
        samplingKeepFrame = java.lang.ref.WeakReference(latestFrame)
        samplingKeepUntil = now + 1500L
        when (reason) {
            "capture returned null", "listener.getBuffer() null", "ScreenshotHardwareBuffer.asBitmap returned null" -> {
                emptyCaptureRetries++
                if (islandHost) {
                    islandEmptyRetries++
                    captureRecovery.retryAtSameScale(now, IslandBackdropTiming.EMPTY_RETRY_MS)
                } else captureRecovery.retryAtSameScale(now)
            }
            else -> {
                captureQualityReductions++
                captureRecovery.failed(attemptedCaptureScale, now)
            }
        }
        UnlockTrace.event("capture-failure", { reason })
        lastFailure = reason.take(500)
        failures++
        if (failures == 1) {
            dumpNote("FAIL " + reason)
        }
        if (!failureLogged) {
            failureLogged = true
            Log.w(TAG, "screen backdrop unavailable, falling back to view capture: $reason")
        }
        if (failures >= MAX_FAILURES) {
            available = false
            disabledAt = SystemClock.uptimeMillis()
            Log.w(TAG, "screen backdrop disabled after $failures consecutive failures")
        }
    }

    @Volatile private var lastCaptureMs = 0L
    @Volatile private var maxCaptureMs = 0L
    @Volatile private var captureCount = 0L
    @Volatile private var captureTotalMs = 0L
    @Volatile private var captureGeometry = "not-captured"
    @Volatile private var captureContract = "not-resolved"
    @Volatile private var lastFailure = "none"

    // ---------- 现场证据（诊断用） ----------

    /** 给外部模块调用的诊断通道（运行期 hook 回调里用，此时 hookContext 必定有效）。 */
    fun diagnosticState(): String {
        val frame = latestFrame?.bitmap
        val age = if (lastSuccessAt == 0L) -1L else SystemClock.uptimeMillis() - lastSuccessAt
        return "available=$available failures=$failures version=$frameVersion " +
            "shadeTiming={policy=full-display-sample-age-v1 freshMs=500 pendingLimitMs=750 held=$shadeContinuityHits renderVerified=false} " +
            "unlockBarrier={policy=native-fade-epoch-v1 held=$unlockBackdropHeld begins=$unlockBackdropBegins ends=$unlockBackdropEnds readRejects=$unlockBackdropReadRejects publishRejects=$unlockBackdropPublishRejects} " +
            "frame=${frame?.width}x${frame?.height} ageMs=$age crop=${latestFrame?.sourceCrop} " +
            "config=${frame?.config} captureMs=$lastCaptureMs maxCaptureMs=$maxCaptureMs " +
            "requestedSampling=${GlassSampling.captureScale()} recoverySampling=${captureRecovery.scale(GlassSampling.captureScale())} budgetedSampling=$CAPTURE_SCALE captureRecovery={${captureRecovery.diagnosticState()}} emptyCaptureRetries=$emptyCaptureRetries captureQualityReductions=$captureQualityReductions nonInteractiveCaptureFailures=$nonInteractiveCaptureFailures qualityKeepUntil=$samplingKeepUntil " +
            "popupTiming={policy=live-full-display maxAgeMs=$POPUP_MAX_FRAME_AGE_MS reads=$popupReads rejected=$popupRejectedFrames sampleAgeMs=$popupSampleAgeMs state=$popupFrameState renderVerified=false} " +
            "lockCards={${LockCardBackdrop.diagnosticState()}} " +
            "lockCardForeground={${LockCardForeground.diagnosticState()}} " +
            "islandTiming={policy=dedicated-island-frame-v4 scene=$islandScene sceneDrops=$islandSceneDrops firstFrameMs=$islandFirstFrameMs draws=$islandDraws distinctDrawSamples=$islandDistinctDrawSamples drawAgeMs=$islandDrawAgeMs drawMaxAgeMs=$islandDrawMaxAgeMs newSampleDrawGapMs=$islandNewSampleGapMs requests=$islandCaptureRequests intervalMs=$islandCaptureIntervalMs requestGapMs=$islandCaptureGapMs cropAccepted=$islandCropAccepted lateFrameRejects=$islandLateFrames renderHolds=$islandRenderHolds islandFramePublishes=$islandFramePublishes islandEmptyRetries=$islandEmptyRetries islandEmptyRetryMs=${IslandBackdropTiming.EMPTY_RETRY_MS} fallback=island-dark strictRejects=$strictFrameRejects " +
            "sampleAgeMs=${latestFrame?.let { IslandBackdropTiming.frameAgeMs(SystemClock.uptimeMillis(), it.publishedAt, it.sampledAt, false) } ?: -1L} renderVerified=false} " +
            "meanCaptureMs=${if (captureCount == 0L) 0 else captureTotalMs / captureCount} captureCount=$captureCount " +
            "captureContract=$captureContract geometry=$captureGeometry lastFailure=$lastFailure excluded=${excludedLayers.joinToString(",")} " +
            "islandPanelBackdrop=$islandPanelBackdrop islandPanelRequests=$islandPanelCaptureRequests " +
            "homeWallpaper=[policy=complete-source-identical-frame-reuse-v2 status=$homeCaptureStatus source=$homeCaptureSource surfaceFailure=$homeSurfaceFailure attempts=$homeCaptureAttempts successes=$homeCaptureSuccesses identicalFrames=$homeIdenticalFrames identicalRun=$homeIdenticalRun intervalMs=$homeCaptureIntervalMs partialRejects=$homePartialSurfaceRejects staticRetries=$homeStaticFallbackAttempts staticCompleteFrames=$homeStaticFallbackFrames " +
            "frame=${homeWallpaper?.bitmap?.width}x${homeWallpaper?.bitmap?.height} stable=${stableHomeWallpaper != null} pending=${homeWallpaperPending.get()}]"
    }

    @Volatile var onDiagnostic: ((String) -> Unit)? = null

    fun note(text: String) = dumpNote(text)

    /**
     * 面板背景模糊层的专用诊断落盘（写到独立文件，避免污染
     * `liquidvivo_backdrop.txt` —— 那个文件「存在 = 截图失败」是既有判据）。
     */
    /**
     * 面板诊断落盘 —— **已停用**（2026-10-06 00:1x）。
     *
     * ⛔ 排查期用来记录「收起期间 draw() 是否被逐帧调用」，它写在绘制路径上 ✗
     * 诊断已结束，整体停用（保留签名，调用点无需改动）。需要复现时把 `return` 注释掉。
     */
    fun notePanel(@Suppress("UNUSED_PARAMETER") text: String) {
        return
    }

    private fun dumpDir(): java.io.File? {
        val context = hookContext ?: return null
        return java.io.File(context.getExternalFilesDir(null), "").takeIf { it.isDirectory }
    }

    /**
     * 失败标记落盘 —— **已停用**（2026-10-06 00:1x）。
     *
     * ⛔ 排查期用来区分「截图从未失败」与「截图一直失败」，属于诊断设施。
     * 诊断已结束，整体停用，避免任何文件 I/O 出现在采集/绘制路径上 ✓
     */
    private fun dumpNote(text: String) {
        runCatching { onDiagnostic?.invoke(text) }
    }

    /**
     * 背景帧 PNG 落盘 —— **已停用**（2026-10-06 00:1x）。
     *
     * ⛔ 每 60 帧做一次 PNG 编码 + 落盘，是**排查期临时诊断** ✗
     * 已从 `requestFrame()` 里摘掉调用，这里一并停用。
     */
    private fun dumpDebug(@Suppress("UNUSED_PARAMETER") frame: Bitmap) {
        return
    }

    /**
     * 将不可变截图帧原子发布。
     *
     * @return 是否真的发布了可用帧。返回 false 时调用方必须按失败处理 ——
     *   否则 `lastSuccessAt` 没更新，`current()` 的新鲜度门会挡住这张图，
     *   而调用方却以为截图成功，表现为「截图看起来在跑但玻璃一直不出」。
     */
    @Synchronized
    private fun publish(frame: CaptureFrame, exclusions: Array<String>, submittedIslandScene: Long = 0L,
        includeIslandShade: Boolean = false, islandRotation: Int? = null): Boolean {
        if (unlockBackdropHeld) { unlockBackdropPublishRejects++; return false }
        // A newly attached window invalidates captures already in flight.
        if (exclusions !== excludedLayers) {
            UnlockTrace.event("discard-publish", { "sceneChanged=true" }, 0L)
            return false
        }
        val captured = frame.bitmap
        if (captured.isRecycled) return false
        // asBitmap() wraps the immutable ScreenshotHardwareBuffer. Keep that GPU
        // bitmap as-is: copying it through ARGB_8888 forces a full GPU readback
        // every frame, then a second software->GPU upload when the lens records.
        // Validate against the physical display and the scale used by this
        // capture, not a window's density-adjusted metrics or a newer setting.
        val metrics = hookContext?.resources?.displayMetrics
        val maximumWidth = maxOf(MAX_WIDTH, frame.expectedWidth.takeIf { it > 0 }
            ?: ((metrics?.widthPixels ?: MAX_WIDTH) * CAPTURE_SCALE).toInt() + 64)
        val maximumHeight = maxOf(3000, frame.expectedHeight.takeIf { it > 0 }
            ?: ((metrics?.heightPixels ?: 3000) * CAPTURE_SCALE).toInt() + 64)
        if (!CaptureGeometry.accepts(captured.width, captured.height, maximumWidth, maximumHeight)) {
            noteFailure("capture too large ${captured.width}x${captured.height}; expected=${frame.expectedWidth}x${frame.expectedHeight} display=${displayWidth}x${displayHeight} allowed=${maximumWidth}x${maximumHeight}")
            return false
        }
        lastSuccessAt = SystemClock.uptimeMillis()
        captureRecovery.succeeded(lastSuccessAt)
        val published = frame.copy(sourceCrop = frame.sourceCrop?.let { Rect(it) }, publishedAt = lastSuccessAt,
            sampledAt = frame.sampledAt.takeIf { it > 0L } ?: lastSuccessAt,
            islandScene = submittedIslandScene, islandIncludesShade = includeIslandShade)
        latestFrame = published
        if (islandRotation != null) {
            latestIslandFrame = IslandFrame(published, exclusions, islandRotation)
            islandFramePublishes++
        }
        if (submittedIslandScene != 0L && submittedIslandScene == islandScene && islandFirstFrameMs < 0L) {
            islandFirstFrameMs = lastSuccessAt - islandSceneChangedAt
        }
        // Every completed capture is a new live frame, even when sampled pixels
        // match. Host transforms/refraction can change independently of pixels.
        frameVersion++
        UnlockTrace.event("publish", { "frame=${captured.width}x${captured.height} fullLockScene=${frame.fullLockScene} crop=${frame.sourceCrop} version=$frameVersion lockscreen=$lockscreenShowing" })
        return true
    }

    // ---------- 反射调用 ----------

    private fun captureDisplay(
        exclusions: Array<String>,
        requestedCrop: Rect?,
        windowSurface: android.os.Parcelable? = null,
        includeIslandShade: Boolean = false,
        reportFailure: (String) -> Unit = ::noteFailure,
    ): CaptureFrame? {
        val lockedScene = requiresLockWallpaper()
        val fullLockScene = !includeIslandShade && lockedScene && SystemClock.uptimeMillis() < fullLockSceneUntil
        val context = hookContext
        if (!includeIslandShade && context != null && lockedScene && !fullLockScene) {
            // Excluding NotificationShade can expose the launcher underneath the
            // keyguard. That is neither the lock wallpaper nor a feedback-free
            // source if the ROM composites the music widget into another surface.
            val wallpaper = lockWallpaperFromView() ?: runCatching { lockWallpaper(context) }.getOrNull()
            if (wallpaper == null) dumpNote("lock wallpaper pending: view/file unavailable")
            return wallpaper?.let { CaptureFrame(it, null, 0L) }
        }
        val wm = captureService ?: return null
        val abi = captureAbi
            ?: run {
                reportFailure("exclude-layer capture ABI unavailable: $captureContract")
                return null
            }
        val method = abi.method
        if (displayWidth <= 0 || displayHeight <= 0) {
            val physical = Point()
            runCatching {
                context?.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.getRealSize(physical)
            }
            if (physical.x > 0 && physical.y > 0) {
                displayWidth = physical.x
                displayHeight = physical.y
            } else {
                val metrics = context?.resources?.displayMetrics
                if (metrics != null && metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    displayWidth = metrics.widthPixels
                    displayHeight = metrics.heightPixels
                }
            }
        }
        if (displayWidth <= 0 || displayHeight <= 0) {
            reportFailure("physical display geometry pending; capture not submitted")
            return null
        }
        // Resolve the physical display before calculating this capture's budget.
        val captureScale = CAPTURE_SCALE
        attemptedCaptureScale = captureScale
        val expectedWidth = (displayWidth * captureScale).toInt() + 64
        val expectedHeight = (displayHeight * captureScale).toInt() + 64
        val captureArgs = buildCaptureArgs(abi, requestedCrop, captureScale, windowSurface)
        val args = captureArgs?.first
        if (args == null) {
            // Never degrade an explicit surface exclusion to an unfiltered shot.
            reportFailure("CaptureArgs.Builder unavailable (surface exclusion=${windowSurface != null})")
            return null
        }
        val listener = abi.listenerFactory.invoke(null) ?: return null
        if (probeLogged++ < 2) {
            Log.i(
                TAG,
                "capture probe: method=${method.name}(" +
                    method.parameterTypes.joinToString(",") { it.simpleName } +
                ") args=${args?.javaClass?.name} crop=${captureArgs?.second} listener=${listener.javaClass.name}",
            )
        }
        val layerNames = if (includeIslandShade) islandPanelExclusions(exclusions) else if (fullLockScene) exclusions.filterNot {
            it in setOf("NotificationShade", "StatusBar", "FakeStatusBar", "MusicWidgetToast", "MusicWidget", "musicwidgetmix")
        }.toTypedArray() else exclusions
        val sampledAt = SystemClock.uptimeMillis()
        val captureStarted = SystemClock.elapsedRealtime()
        val traceCapture = android.os.Build.VERSION.SDK_INT >= 29 && android.os.Trace.isEnabled()
        val buffer = run {
            if (traceCapture) android.os.Trace.beginSection("LV.backdrop.capture")
            try {
                method.invoke(wm, 0, args, listener, layerNames)
                invokeNoArg(listener, "getBuffer")
            } finally {
                if (traceCapture) android.os.Trace.endSection()
            }
        }
            ?: run {
                reportFailure("listener.getBuffer() null")
                return null
            }
        val bmp = run {
            if (traceCapture) android.os.Trace.beginSection("LV.backdrop.wrapBitmap")
            try {
                invokeNoArg(buffer, "asBitmap") as? Bitmap
            } finally {
                if (traceCapture) android.os.Trace.endSection()
            }
        }
        lastCaptureMs = SystemClock.elapsedRealtime() - captureStarted
        maxCaptureMs = maxOf(maxCaptureMs, lastCaptureMs)
        captureCount++
        captureTotalMs += lastCaptureMs
        val dm = context?.resources?.displayMetrics
        captureGeometry = "method=${method.name} requestedScale=$CAPTURE_SCALE requestedCrop=$requestedCrop " +
            "appliedCrop=${captureArgs?.second} surfaceExcluded=${windowSurface != null} islandShadeIncluded=$includeIslandShade result=${bmp?.width}x${bmp?.height} " +
            "contextDisplay=${dm?.widthPixels}x${dm?.heightPixels}"
        if (bmp == null) reportFailure("ScreenshotHardwareBuffer.asBitmap returned null")
        val appliedCrop = captureArgs?.second
        if (bmp != null && appliedCrop != null) {
            val expectedAspect = appliedCrop.width().toFloat() / appliedCrop.height().coerceAtLeast(1)
            val actualAspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1)
            if (kotlin.math.abs(actualAspect - expectedAspect) / expectedAspect.coerceAtLeast(0.01f) > 0.15f) {
                if (probeLogged++ < 3) Log.w(TAG, "source crop ignored by capture result ${bmp.width}x${bmp.height}; expected $appliedCrop")
                return CaptureFrame(bmp, null, 0L, expectedWidth, expectedHeight, fullLockScene, sampledAt)
            }
        }
        return bmp?.let { CaptureFrame(it, appliedCrop, 0L, expectedWidth, expectedHeight, fullLockScene, sampledAt) }
    }

    // Reflection discovery is invariant for this process; don't repeat it for
    // every background frame or enumerate proxy methods on each capture.
    private val captureService by lazy {
        Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)
    }
    private class CaptureAbi(val method: Method, val listenerFactory: Method, val builder: Class<*>)

    private val captureAbi by lazy {
        runCatching {
            // The proxy owns this contract. OS7 moved both argument and listener
            // types under ScreenCaptureInternal, so resolve them as one ABI.
            val proxy = requireNotNull(captureService).javaClass
            val method = proxy.declaredMethods.single { candidate ->
                val types = candidate.parameterTypes
                val owner = types.getOrNull(1)?.name?.substringBeforeLast('$')
                candidate.name == "captureDisplayExcludeLayers" && candidate.returnType == Void.TYPE &&
                    types.size == 4 && types[0] == Int::class.javaPrimitiveType &&
                    types[1].name == "$owner\$CaptureArgs" &&
                    types[2].name == "$owner\$ScreenCaptureListener" &&
                    types[3] == Array<String>::class.java && owner in setOf(
                        "android.window.ScreenCapture", "android.window.ScreenCaptureInternal")
            }
            val args = method.parameterTypes[1]
            val owner = Class.forName(args.name.substringBeforeLast('$'), false, args.classLoader)
            val factory = owner.getMethod("createSyncCaptureListener")
            check(java.lang.reflect.Modifier.isStatic(factory.modifiers) &&
                method.parameterTypes[2].isAssignableFrom(factory.returnType))
            val builder = Class.forName(args.name + "\$Builder", false, args.classLoader)
            check(builder.getMethod("build").returnType == args)
            captureContract = args.name
            CaptureAbi(method, factory, builder)
        }.onFailure { captureContract = "unavailable-${it.javaClass.simpleName}" }.getOrNull()
    }

    private fun buildCaptureArgs(abi: CaptureAbi, requestedCrop: Rect?, captureScale: Float, windowSurface: android.os.Parcelable? = null): Pair<Any, Rect?>? = runCatching {
        val builderCls = abi.builder
        val builder = builderCls.getDeclaredConstructor().newInstance()
        if (windowSurface != null) {
            val surfaceClass = Class.forName("android.view.SurfaceControl")
            check(surfaceClass.isInstance(windowSurface) &&
                surfaceClass.getMethod("isValid").invoke(windowSurface) == true)
            val surfaces = java.lang.reflect.Array.newInstance(surfaceClass, 1)
            java.lang.reflect.Array.set(surfaces, 0, windowSurface)
            // Unlike a name filter this excludes the window's actual subtree,
            // including the native material and its changing animation leash.
            builderCls.getMethod("setExcludeLayers", surfaces.javaClass).invoke(builder, surfaces)
        }
        runCatching {
            builderCls
                .getMethod("setFrameScale", Float::class.javaPrimitiveType)
                .invoke(builder, captureScale)
        }
        val appliedCrop = requestedCrop?.let { crop ->
            runCatching {
                builderCls.getMethod("setSourceCrop", Rect::class.java)
                    .invoke(builder, Rect(crop))
                Rect(crop)
            }.getOrNull()
        }
        builderCls.getMethod("build").invoke(builder)?.let { it to appliedCrop }
    }.getOrNull()

    /** 原子岛只需要卡片周围的像素；短暂合并主/副胶囊位置以覆盖交叉过渡。 */
    @Synchronized
    private fun islandCaptureCrop(host: android.view.View): Rect? {
        val tag = host.tag as? String ?: return null
        if (tag != "island-main" && tag != "island-sub") return null
        val display = Point()
        runCatching { host.display?.getRealSize(display) }
        if (display.x <= 0 || display.y <= 0) {
            val metrics = host.resources.displayMetrics
            display.set(metrics.widthPixels, metrics.heightPixels)
        }
        if (display.x <= 0 || display.y <= 0) return null
        val screen = Rect(0, 0, display.x, display.y)
        val bounds = Rect()
        if (!host.getGlobalVisibleRect(bounds) || bounds.isEmpty) {
            islandRegions.remove(host)
            return null
        }
        HookGlassController.islandScreenTransform(host)?.let { transform ->
            val location = IntArray(2)
            host.getLocationOnScreen(location)
            val visible = android.graphics.RectF(location[0].toFloat(), location[1].toFloat(),
                (location[0] + host.width).toFloat(), (location[1] + host.height).toFloat())
            transform.mapRect(visible)
            visible.roundOut(bounds)
        }
        bounds.inset(-ISLAND_CAPTURE_MARGIN_PX, -ISLAND_CAPTURE_MARGIN_PX)
        if (!bounds.intersect(screen) || bounds.isEmpty) return null
        val now = SystemClock.uptimeMillis()
        islandRegions[host] = IslandRegion(Rect(bounds), now)
        val regionIterator = islandRegions.entries.iterator()
        while (regionIterator.hasNext()) {
            if (now - regionIterator.next().value.observedAt > 100L) regionIterator.remove()
        }
        val union = Rect(bounds)
        islandRegions.values.forEach { union.union(it.bounds) }
        if (!union.intersect(screen) || union.isEmpty) return null
        // A nearly full-screen transition is already the appropriate capture.
        if (union.width().toLong() * union.height() >=
            screen.width().toLong() * screen.height() * 3L / 4L
        ) return null
        return union
    }

    private fun invokeNoArg(target: Any, name: String): Any? =
        runCatching {
            target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
                ?.invoke(target)
        }.getOrNull()
}
