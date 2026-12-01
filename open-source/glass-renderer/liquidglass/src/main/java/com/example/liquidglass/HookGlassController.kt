/**
 * SystemUI 适配层：把参考项目的 LiquidGlassView 渲染管线安装到已有宿主。
 *
 * 宿主仍然负责文字、图标和触摸；玻璃只作为宿主背景绘制，因此不会再有
 * 覆盖层压住内容，也不会继续调用 vivo 的旧 material/render-effect 链路。
 */
package com.example.liquidglass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
object HookGlassController {
    init { GlassRimSettings.invalidateLenses = ::refresh }
    private data class AdaptiveTextReadback(
        val source: Bitmap,
        val pixels: Bitmap,
        val capture: ScreenBackdropSource.CaptureFrame?,
    )
    @Volatile private var adaptiveTextReadback: AdaptiveTextReadback? = null
    private val adaptiveTextReadbackBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var adaptiveTextReadbackAt = 0L
    @Volatile private var panelReadbackSoftwareResizes = 0L
    @Volatile private var panelReadbackLegacyResizes = 0L
    @Volatile private var panelReadbackLast = "not-requested"
    private val adaptiveTextReadbackWorker by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "lv-text-readback").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }


    private const val TAG = "HookGlassController"

    /**
     * 每次「不可见 → 可见」后预抓背景帧的帧数（≈130ms @60fps）。
     *
     * 背景帧有 500ms 有效期，面板收起期间不抓帧，再次展开时缓存已过期 →
     * 首帧渲染失败 → 回退 ROM 磨砂材质。预热这几帧只为覆盖截图延迟，
     * 有上限所以不会变成常驻截图。
     */
    private const val WARM_FRAMES = 8
    private const val BEVEL_PX = 48f
    private const val REFRACT_PX = 160f
    private const val FALLOFF = 2f
    private const val DISPERSION = 0.10f
    private const val SPEC_STRENGTH = 1.0f
    private const val SAT_FACTOR = 1.4f
    private const val TINT_A = 0.14f
    // 锁屏数字键不保留 ROM 的实色底图；深色壁纸上使用略强的浅色透射，
    // 否则液态层虽然正常绘制，底色仍会沉成近黑色。
    private const val KEYGUARD_KEY_TINT_A = 0.08f
    private const val ADAPTIVE_REF_DP = 110f
    private const val ADAPTIVE_BEVEL_RATIO = 0.3f
    private const val ADAPTIVE_REFRACT_RATIO = 0.7f

    /**
     * **宽扁宿主**（原子岛）的折射增强比例，见
     * [GlassBackdropDrawable.lensBoost]。
     *
     * 位移上限 = 短边 × 该值（默认路径是 短边 × 0.7 × scale，短边 112 时只有 58px）；
     * 取 1.0 ⇒ 112px，与磁贴量级相当 ✓
     */
    private const val ISLAND_REFRACT_RATIO = 0.85f

    /** 宽扁宿主的剖面宽度 = 短边 × 该值（默认 0.3）。0.4 ⇒ 112 短边得 45px。 */
    private const val ISLAND_BEVEL_RATIO = 0.4f

    /** 宽扁宿主剖面宽度的上限（默认路径受 `style.bevel = 48` 钳制，不够用）。 */
    private const val ISLAND_BEVEL_MAX_PX = 72f

    /**
     * 宽扁宿主的**磨砂下限**（px）。
     *
     * ⭐ 为什么需要：原子岛背后是**平滑的壁纸渐变**，折射位移在平滑区域上
     * 几乎不可见（位移后的颜色与原地几乎一致），玻璃自身 24px 的模糊同样看不出
     * ⇒ 观感就是「透明」，与磁贴/卡片那种**磨砂玻璃**完全不一致 ✗
     * 而磁贴之所以看着磨砂，是因为它背后是 ROM 已模糊的面板背景，不是玻璃自己的功劳。
     * ⇒ 给原子岛一个**明显的自身磨砂**，让玻璃在平滑背景上也读得出是「一块玻璃」✓
     */
    private const val ISLAND_BLUR_MIN_PX = 48f
    private const val ADAPTIVE_RIM_RATIO = 0.05f
    private const val RIM_BAND_MAX_PX = 6f
    private const val LIGHT_X = 0.866f
    private const val LIGHT_Y = 0.5f

    /** 打开后在 logcat 里输出每次透镜绘制用的尺寸/裁剪，排查尺寸不匹配。 */
    @Volatile
    var detailedDiagnostics: (() -> Boolean)? = null
    val glassDiag: Boolean get() = detailedDiagnostics?.invoke() == true

    fun setWallpaperClassLoader(loader: ClassLoader) {
        if (runCatching { loader.loadClass("com.vivo.magazine.classloader.MagazineRemoteController") }.isSuccess)
            ScreenBackdropSource.wallpaperClassLoader = loader
    }

    fun backdropDiagnosticState(): String = ScreenBackdropSource.diagnosticState() +
        " panelScheduler=[policy=shared-shade-music-recovery-v6 groups=panel+notification displayPolicy=per-tick-identity-v1 displayReads=$panelDisplayReads displayReuses=$panelDisplayReuses hosts=${panelFrameStates.size} ticks=$panelTicks entryWakes=$panelEntryWakes shadeFreshnessChanges=$panelShadeFreshnessChanges musicShadeDrawMisses=$musicShadeDrawMisses musicShadeDrawRepairs=$musicShadeDrawRepairs " +
        "visible=$panelVisibleHosts notificationJoins=$panelNotificationJoins notificationVisible=$panelNotificationVisible invalidations=$panelInvalidations maxCpuUs=${panelMaxCpuNs / 1000} " +
        "overBudget=$panelOverBudget lastState=$panelSchedulerState renderVerified=false]" +
        " frameScheduling=[policy=on-demand-token-v1 token=$frameToken requests=$frameTokenRequests " +
        "pending=$frameTokenPending panelDisplaySkips=$panelDisplaySkips hostDisplaySkips=$hostDisplaySkips]" +
        " controlCaptureMappingReads=$controlCaptureMappingReads notificationCaptureMappingReads=$notificationCaptureMappingReads shadeDrawSceneReuses=$shadeDrawSceneReuses lensWork=[${GlassLensRenderer.lensWorkDiagnosticState()}]" +
        " samplingLenses=[" + synchronized(states) { states.values.take(8).map { it.drawable.renderer.samplingDiagnosticState() }.joinToString(";") } + "]"
    fun unlockDiagnosticState(): String = UnlockTrace.snapshot()
    fun traceUnlockEvent(key: String, detail: String) = UnlockTrace.event(key, { detail })

    private val compositionTimes = LinkedHashMap<String, Long>()
    private val compositionLatest = LinkedHashMap<String, String>()
    fun compositionDiagnosticState(): String = synchronized(compositionLatest) {
        compositionLatest.values.joinToString("\n").take(14000)
    }
    /** Stable keys and bounded storage; geometry and stack reads happen after admission. */
    fun recordComposition(key: String, detail: () -> String) {
        if (!glassDiag) return
        val now = android.os.SystemClock.uptimeMillis()
        synchronized(compositionTimes) {
            if (now - (compositionTimes[key] ?: -5000L) < 5000L) return
            if (compositionTimes.size >= 64 && key !in compositionTimes) compositionTimes.remove(compositionTimes.keys.first())
            compositionTimes[key] = now
        }
        runCatching {
            val text = "uptime=$now composition $key ${detail().take(2200)}"
            synchronized(compositionLatest) {
                compositionLatest.remove(key)
                compositionLatest[key] = text
                while (compositionLatest.size > 32 || compositionLatest.values.sumOf { it.length } > 14000) {
                    compositionLatest.remove(compositionLatest.keys.first())
                }
            }
            onLensDiag?.invoke(text)
        }
    }

    fun setBackdropDiagnostic(callback: ((String) -> Unit)?) {
        ScreenBackdropSource.onDiagnostic = callback
    }

    private val lensDiagCounts = LinkedHashMap<String, Int>()
    private val lensDiagTimes = LinkedHashMap<String, Long>()

    /** 尺寸排查用：每个宿主只打前几次，避免刷屏。 */
    private fun lensDiag(msg: String, failure: Boolean = false) {
        if (!failure && !glassDiag) return
        val key = if (msg.startsWith("shape=")) "shape:" + msg.substringAfter("cls=").substringBefore(" ") else msg.substringBefore(" view=")
        val n = synchronized(lensDiagCounts) {
            if (lensDiagCounts.size >= 256 && key !in lensDiagCounts) {
                val oldest = lensDiagCounts.keys.first()
                lensDiagCounts.remove(oldest)
                lensDiagTimes.remove(oldest)
            }
            ((lensDiagCounts[key] ?: 0) + 1).also { lensDiagCounts[key] = it }
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (n <= 3 || now - (lensDiagTimes[key] ?: 0L) >= 5000L) {
            lensDiagTimes[key] = now
            android.util.Log.i(TAG, "[lens#$n] $msg")
            runCatching { onLensDiag?.invoke("lens#$n $msg") }
        }
    }

    /**
     * 宿主可挂一个落盘回调（SystemUI 进程 logcat 常被吞，写文件更可靠）。
     * 注意：只允许在低频路径（附着/布局）调用，绝不能在渲染热路径每帧落盘。
     */
    @Volatile
    var onLensDiag: ((String) -> Unit)? = null

    /** 宿主形状：圆角矩形 / 整圆 / 胶囊（stadium）。 */    private const val SHAPE_ROUND_RECT = 0
    private const val SHAPE_CIRCLE = 1
    private const val SHAPE_PILL = 2

    /** 三挡来自参考项目 ProfessionalDemoActivity 的核心透镜参数。 */
    @Volatile private var styleMaterial = 0 // 0=Regular, 1=Clear
    @Volatile private var stylePreset = 1 // 0=轻透, 1=标准, 2=强折射

    private data class StylePreset(
        val bevel: Float,
        val refract: Float,
        val falloff: Float,
        val dispersion: Float,
        val saturation: Float,
    )

    /** Same material/preset values used by the control-center lens, without changing any host. */
    internal fun lockscreenOptics(): FloatArray {
        val preset = when (stylePreset) {
            0 -> StylePreset(24f, 80f, 1.5f, 0.04f, 120f)
            2 -> StylePreset(72f, 220f, 2.5f, 0.18f, 150f)
            else -> StylePreset(BEVEL_PX, REFRACT_PX, FALLOFF, DISPERSION, 140f)
        }
        return floatArrayOf(preset.bevel, preset.refract, preset.falloff, preset.dispersion, preset.saturation,
            if (stylePreset == 2) 1f else -1f, if (styleMaterial == 1) .04f else TINT_A,
            if (styleMaterial == 0) 1f else 0f, if (styleMaterial == 1) .06f else .32f)
    }
    /** Clear lock glass must retain wallpaper detail; notification blur is intentionally independent. */
    internal fun lockscreenBackdropBlur(strength: Float): Float =
        .8f * strength.coerceIn(0f, 1f).let { it * it }

    internal fun standardCardRefractionCap(shortSide: Float, density: Float): Float =
        shortSide * (shortSide / (ADAPTIVE_REF_DP * density)).coerceIn(0.75f, 1f) * ADAPTIVE_REFRACT_RATIO

    internal fun standardCardBevelCap(shortSide: Float): Float = shortSide * ADAPTIVE_BEVEL_RATIO

    fun applyStyle(material: Int, preset: Int) {
        styleMaterial = material.coerceIn(0, 1)
        stylePreset = preset.coerceIn(0, 2)
        refresh()
    }

    /**
     * 由宿主注入：**当前**是否有悬浮弹窗正在显示（实时）。
     *
     * 与 `noBackdropBlur` 组合使用：只有「该宿主是 heads-up 宿主」**且**
     * 「此刻确实有弹窗」时才关掉玻璃的背景模糊 —— 否则通知卡片在通知中心里
     * 会失去磨砂折射效果 ✗
     */
    @Volatile
    var headsUpShowingCheck: (() -> Boolean)? = null

    /** Host-window evidence overrides stale global panel expansion for card routing. */
    @Volatile
    var headsUpHostShowingCheck: ((View) -> Boolean)? = null

    /**
     * 玻璃**自身**的背景模糊半径（px）。
     *
     * 用户需求（2026-10-05 22:3x）：卡片折射的应当是**磨砂后的面板背景**，
     * 而不是永远清晰的桌面壁纸（参考 OriginOS 7 / iOS 27 控制中心的观感）。
     * 该值由宿主按「背景磨砂强度」注入，透镜渲染时在折射之后再叠一次模糊
     *（见 `GlassLensRenderer` 的 `createChainEffect(lens, blur)`）。
     */
    @Volatile
    private var backdropBlurPx = 2f
    @Volatile private var notificationCardBlurPx: Float? = null
    @Volatile private var controlCardBlurPx: Float? = null

    /** Card frosting is independent of the full-screen shade's native material. */
    fun setCenterCardBlur(notificationPx: Float, controlPx: Float) {
        if (!notificationPx.isFinite() || !controlPx.isFinite()) return
        val notification = notificationPx.coerceIn(0f, 160f)
        val control = controlPx.coerceIn(0f, 160f)
        if (notificationCardBlurPx == notification && controlCardBlurPx == control) return
        notificationCardBlurPx = notification
        controlCardBlurPx = control
        refresh()
    }

    /** RemoteViews can retain the music provider's Context. Use the verified
     * notification music host instead of that Context's package for frosting. */
    fun followNotificationCardBlur(view: View, controlCenterMusic: Boolean = false) {
        val state = states[view] ?: return
        val drawable = state.drawable
        if (drawable.notificationMusicCard && drawable.controlCenterMusicCard == controlCenterMusic) return
        drawable.notificationMusicCard = true
        if (drawable.controlCenterMusicCard != controlCenterMusic) {
            drawable.controlCenterMusicCard = controlCenterMusic
            drawable.shadeDrawAwaitingSample = false
            if (!controlCenterMusic || !panelFrameStates.contains(state)) {
                cancelFrames(state)
                scheduleFrames(state)
            }
        }
        view.invalidate()
    }

    /** 设置玻璃自身的背景模糊半径（px）。值变化时会触发重绘。 */
    fun setBackdropBlur(px: Float) {
        val v = px.coerceIn(0f, 160f)
        if (kotlin.math.abs(v - backdropBlurPx) < 0.01f) return
        backdropBlurPx = v
        refresh()
    }

    /** A launcher popup has a separate blur value from stationary Home plates. */
    fun setHostBackdropBlur(view: View, px: Float) {
        val drawable = states[view]?.drawable ?: return
        val value = px.coerceIn(0f, 160f)
        if (drawable.backdropBlurOverride == value) return
        drawable.backdropBlurOverride = value
        drawable.invalidateSelf()
    }

    fun setHostBodyAppearance(view: View, tintPercent: Int, transparencyPercent: Int): Boolean {
        val drawable = states[view]?.drawable ?: return false
        val tint = tintPercent.coerceIn(0, 100) / 100f
        val opacity = 1f - transparencyPercent.coerceIn(0, 100) / 100f
        if (drawable.bodyTintScale != tint || drawable.bodyBackdropOpacity != opacity) {
            drawable.bodyTintScale = tint
            drawable.bodyBackdropOpacity = opacity
            drawable.invalidateSelf()
        }
        return true
    }

    /** Follow the panel's submitted radius without refreshing every host per drag frame. */
    fun updatePanelMaterialBlur(normalizedRadius: Float, extraBlurPx: Float, fullRadiusPx: Float) {
        if (!normalizedRadius.isFinite() || !extraBlurPx.isFinite() || !fullRadiusPx.isFinite()) return
        val base = normalizedRadius.coerceIn(0f, 1f) * fullRadiusPx.coerceAtLeast(0f)
        val extra = extraBlurPx.coerceAtLeast(0f)
        // Independent blur passes combine by variance, not by adding radii.
        backdropBlurPx = kotlin.math.sqrt(base * base + extra * extra).coerceIn(0f, 160f)
    }

    /**
     * **悬浮弹窗（heads-up）自己的**背景模糊半径（px）。
     *
     * 用户要求它独立于通知中心那套（2026-10-05 23:3x：「通知弹窗的磨砂调整拉条没有加上」）。
     * 由宿主按独立滑块注入；`2f` = 原本的透明液态观感 ✓
     */
    @Volatile
    private var headsUpBlurPx = 2f

    fun setHeadsUpBackdropBlur(px: Float) {
        val v = px.coerceIn(0f, 80f)
        if (kotlin.math.abs(v - headsUpBlurPx) < 0.01f) return
        headsUpBlurPx = v
        refresh()
    }

    /**
     * **侧边栏（upslide）及其展开卡片**自己的背景模糊半径（px）。
     *
     * 用户要求侧边栏像弹窗一样有**独立**的磨砂调节（2026-10-05 23:4x）。
     */
    @Volatile
    private var sidebarBlurPx = 2f

    fun setSidebarBackdropBlur(px: Float) {
        val v = px.coerceIn(0f, 80f)
        if (kotlin.math.abs(v - sidebarBlurPx) < 0.01f) return
        sidebarBlurPx = v
        refresh()
    }

    /** Lock-screen clock and numeric-key glass has its own app-controlled blur. */
    @Volatile
    private var keyguardBlurPx = 2f

    fun setKeyguardBackdropBlur(px: Float) {
        val v = px.coerceIn(0f, 80f)
        if (kotlin.math.abs(v - keyguardBlurPx) < 0.01f) return
        keyguardBlurPx = v
        refresh()
    }

    /**
     * 预热背景帧采集通道（模块启动时调用，见 [ScreenBackdropSource.warmUp]）。
     *
     * `ScreenBackdropSource` 是 internal，宿主模块通过这里间接调用 ✓
     */
    fun warmUpBackdrop(context: android.content.Context) {
        ScreenBackdropSource.warmUp(context)
    }

    /**
     * 预热 AGSL 着色器（模块启动时调用，见 [GlassLensRenderer.warmUpShader]）。
     *
     * 消除「弹窗是第一个冷启动玻璃面」时的**着色器首次编译**代价 ✓
     */
    private val shaderWarmupStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    fun warmUpShader() {
        if (!shaderWarmupStarted.compareAndSet(false, true)) return
        // The offscreen renderer waits for GPU presentation. Startup/lockscreen
        // rendering must not wait for that fence on SystemUI's main Looper.
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val startedAt = android.os.SystemClock.uptimeMillis()
            runCatching { GlassLensRenderer.warmUpShader() }
                .onFailure { android.util.Log.w(TAG, "Shader prewarm failed", it) }
            runCatching { onLensDiag?.invoke("shader-prewarm workerMs=${android.os.SystemClock.uptimeMillis() - startedAt}") }
        }, "LiquidVivo-shader-prewarm").apply { isDaemon = true }.start()
    }

    /** 模糊分组：0 = 面板；1 = 悬浮弹窗；2 = 侧边栏；3 = 锁屏卡片。 */
    const val BLUR_GROUP_PANEL = 0
    const val BLUR_GROUP_HEADS_UP = 1
    const val BLUR_GROUP_SIDEBAR = 2
    const val BLUR_GROUP_KEYGUARD = 3

    private class HookState(
        source: View,
        val drawable: GlassBackdropDrawable,
        var cornerRadius: Float,
        var originalBackground: Drawable?,
        /** 形状：0=普通圆角矩形 1=整圆/椭圆 2=胶囊（stadium，半径=短边一半）。 */
        val shape: Int,
    ) {
        val source = WeakReference(source)
        var attachListener: View.OnAttachStateChangeListener? = null
        var layoutListener: View.OnLayoutChangeListener? = null
        var frameCallback: android.view.Choreographer.FrameCallback? = null
        var panelFrameVersion = -1L
        var panelNightMode = -1
        var panelSceneRefreshAt = 0L
        var panelPopupFresh: Boolean? = null
        var panelShadeFresh: Boolean? = null
        val panelLocation = IntArray(2)
        var panelX = Int.MIN_VALUE
        var panelY = Int.MIN_VALUE
        var panelWidth = -1
        var panelHeight = -1
        var panelScaleX = Float.NaN
        var panelScaleY = Float.NaN
        var frameScheduled = false
        var homePreDrawEnabled = false
        var desktopFolderMotionAtPreDraw = false
        var homeObserver: android.view.ViewTreeObserver? = null
        var homePreDraw: android.view.ViewTreeObserver.OnPreDrawListener? = null
        val homeMatrix = android.graphics.Matrix()
        val homeValues = FloatArray(9)
        val homePrevious = FloatArray(9) { Float.NaN }
        var homeRevision = -1L
    }

    private val states =
        Collections.synchronizedMap(WeakHashMap<View, HookState>())
    private class NativeEffectState(
        view: View,
        val shader: RuntimeShader,
        var cornerRadius: Float,
    ) {
        val source = WeakReference(view)
        lateinit var effect: RenderEffect
        var layoutListener: View.OnLayoutChangeListener? = null
    }

    private var createdHosts = 0L
    private var releasedResources = 0L
    private var lifecycleSampleAt = -15_000L
    private var lifecycleSample = "not-sampled"

    /** Sample infrequently: map cleanup/counting must not run for every rendered frame. */
    fun lifecycleDiagnosticState(): String {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lifecycleSampleAt < 15_000L) return lifecycleSample
        lifecycleSampleAt = now
        val snapshot = synchronized(states) { states.values.toList() }
        val attached = snapshot.count { it.source.get()?.isAttachedToWindow == true }
        val callbacks = snapshot.count { it.frameScheduled }
        val nativeCount = synchronized(nativeEffects) { nativeEffects.size }
        lifecycleSample = "created=$createdHosts cachedHosts=${snapshot.size} attachedHosts=$attached " +
            "frameCallbacks=$callbacks nativeHosts=$nativeCount resourceReleases=$releasedResources"
        return lifecycleSample
    }

    private val nativeEffects =
        Collections.synchronizedMap(WeakHashMap<View, NativeEffectState>())

    private val installing = ThreadLocal.withInitial { false }
    private val drawing = ThreadLocal.withInitial { false }

    /**
     * 同一帧内已经画过玻璃的宿主。
     *
     * 每个 [GlassBackdropDrawable] 实例各有一个 [GlassBackdropDrawable.lastDrawFrame]，
     * 只能拦住「同一个 drawable 被画多次」；当同一块矩形上存在**两个不同
     * drawable**（例如锁屏音乐卡：外层容器一层 + 卡片自身一层）时，两个实例
     * 各自的去重互不相干，同一帧就真的画了两层半透明玻璃 → 逐帧越来越白。
     *
     * 这里按 **View 宿主** 做帧内去重：同一个宿主在一帧内只允许渲染一次，
     * 第二条路径直接跳过。帧序号变化后自然恢复，所以实时背景仍然每帧刷新。
     */
    private val drawnHostsThisFrame =
        Collections.synchronizedMap(WeakHashMap<View, Long>())

    // Only a draw or geometry read requests the next token. One callback advances
    // it before the next traversal and then goes idle until another consumer reads it.
    @Volatile
    private var frameToken = 1L

    @Volatile
    private var frameTokenPending = false
    private var frameTokenRequests = 0L
    private val frameTokenCallback = android.view.Choreographer.FrameCallback {
        frameToken++
        frameTokenPending = false
    }

    private fun currentFrameToken(): Long {
        if (!frameTokenPending && android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) {
            frameTokenPending = true
            try {
                choreographer.postFrameCallback(frameTokenCallback)
                frameTokenRequests++
            } catch (_: IllegalStateException) {
                frameTokenPending = false
            }
        }
        return frameToken
    }

    private val lensDisplaySizes = HashMap<Int, Pair<Long, android.graphics.Point>>()
    private var controlCaptureMappingReads = 0L
    private var notificationCaptureMappingReads = 0L

    /** Display geometry is shared by all lenses drawn in the same vsync. */
    private fun lensDisplaySize(source: View): android.graphics.Point? {
        val display = source.display ?: return null
        val token = currentFrameToken()
        val cached = lensDisplaySizes[display.displayId]
        if (cached != null && cached.first == token) return cached.second
        val size = android.graphics.Point()
        display.getRealSize(size)
        lensDisplaySizes[display.displayId] = token to size
        return size
    }


    private val choreographer: android.view.Choreographer
        get() = android.view.Choreographer.getInstance()

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /** 供宿主 hook 判断 setBackground 是否来自本适配层。 */
    fun isInstalling(): Boolean = installing.get() == true

    /** 供 BackdropCapture 排除普通背景宿主和通知的自有玻璃背景。 */
    fun isGlassHost(view: View): Boolean =
        view.background is GlassBackdropDrawable ||
            states.containsKey(view) ||
            nativeEffects.containsKey(view)

    /** Registration alone must never suppress native notification content fills. */
    fun hasRenderedGlass(view: View): Boolean =
        states[view]?.drawable?.renderedFrame?.let { it >= 0L } == true

    /**
     * 该 Drawable 是否为本适配层的液态玻璃背景。
     *
     * ⚠️ 必须用 `is` 做**类型判断**，绝不能用
     * `javaClass.simpleName == "GlassBackdropDrawable"` 这类**按类名字符串**比较 ——
     * Release 包对全部类/成员做了「咕嘎」重度混淆
     *（app/proguard-rules.pro: -classobfuscationdictionary obfuscation/class-dict.txt），
     * `GlassBackdropDrawable` 运行时类名会变成 `咕嘎咕嘎嘎嘎咕嘎嘎嘎`，
     * 按名字比较的结果恒为 false → 所有「摘掉玻璃 / 判断是否已挂玻璃」的逻辑
     * 在 Release 包上**全部失效**，玻璃被反复重挂、层层叠加
    （实机 _diag_v11.log：`volume_dialog_content bg=咕嘎咕嘎嘎嘎咕嘎嘎嘎`）。
     *
     * 这是 debug 包正常、Release 包异常这类问题的典型根因。
     */
    fun isGlassDrawable(drawable: android.graphics.drawable.Drawable?): Boolean =
        drawable is GlassBackdropDrawable

    /** 宿主当前背景是否已经是本适配层的玻璃。 */
    fun hasGlassBackground(view: View?): Boolean =
        view != null && view.background is GlassBackdropDrawable

    /** A repeated QS material write can reuse the installed background and its frame callback. */
    fun canReuseQsBackground(view: View, background: Drawable, radius: Float): Boolean {
        val state = states[view] ?: return false
        return view.isAttachedToWindow && state.drawable === background && view.background === background &&
            state.shape == SHAPE_ROUND_RECT && state.drawable.blurGroup == BLUR_GROUP_PANEL &&
            !state.drawable.lensBoost && state.drawable.radiusSync != null &&
            state.frameScheduled && state.cornerRadius == radius &&
            state.drawable.cornerRadius == radius
    }

    /** Restore an existing lens after a ROM animation replaces its background.
     * Retain the new native background for disable, without discarding the lens
     * RenderNode, successful-frame state, or scheduled frame callback.
     */
    fun reapplyGlassBackground(view: View): Boolean {
        val state = states[view] ?: return false
        if (view.background === state.drawable) return true
        if (view.background is GlassBackdropDrawable) return false
        val replacement = view.background
        state.originalBackground = replacement
        state.drawable.fallback = replacement
        installing.set(true)
        try {
            view.background = state.drawable
        } finally {
            installing.set(false)
        }
        view.invalidate()
        return true
    }

    /** Diagnostic samples from the same immutable frame that the lens consumes. */
    fun diagnosticBackdropSamples(view: View): String = runCatching {
        val source = ScreenBackdropSource.current(1500L) ?: return@runCatching "no-frame"
        val frame = readableAdaptiveTextFrame(source) ?: return@runCatching "no-readable-frame"
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val scale = frame.width.toFloat() / view.resources.displayMetrics.widthPixels
        (0..4).joinToString { i ->
            val x = ((location[0] + view.width * i / 4f) * scale).toInt().coerceIn(0, frame.width - 1)
            val y = ((location[1] + view.height / 2f) * scale).toInt().coerceIn(0, frame.height - 1)
            Integer.toHexString(frame.getPixel(x, y))
        }
    }.getOrElse { "sample-failed:${it.javaClass.simpleName}" }

    /** Use the same immutable pixels/crop pair as foreground sampling. Missing
     * frames return null so the decoration retains its last accepted color. */
    fun islandBackdropColor(view: View): Int? = runCatching {
        val readback = acquireIslandReadback(view) ?: return@runCatching null
        if (android.os.SystemClock.uptimeMillis() - readback.at > 500L) return@runCatching null
        val frame = readback.pixels
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val crop = readback.crop
        if (crop != null && (location[0] < crop.left || location[1] < crop.top ||
                location[0] + view.width > crop.right || location[1] + view.height > crop.bottom)) return@runCatching null
        val sx = frame.width.toFloat() / (crop?.width() ?: view.resources.displayMetrics.widthPixels)
        val sy = frame.height.toFloat() / (crop?.height() ?: view.resources.displayMetrics.heightPixels)
        var red = 0; var green = 0; var blue = 0
        for (i in 0..4) {
            val x = ((location[0] - (crop?.left ?: 0) + view.width * (i + .5f) / 5f) * sx).toInt().coerceIn(0, frame.width - 1)
            val y = ((location[1] - (crop?.top ?: 0) + view.height / 2f) * sy).toInt().coerceIn(0, frame.height - 1)
            val color = frame.getPixel(x, y)
            red += Color.red(color); green += Color.green(color); blue += Color.blue(color)
        }
        Color.rgb(red / 5, green / 5, blue / 5)
    }.getOrNull()

    private var panelTextSampleAt = 0L
    private var panelTextForeground: Int? = null
    @Volatile private var panelForegroundBias = 50
    @Synchronized
    fun setPanelForegroundBias(value: Int) {
        val next = value.coerceIn(0, 100)
        if (panelForegroundBias == next) return
        panelForegroundBias = next
        panelForegroundEpoch++
        panelForegroundDecision.setBias(next)
        cardTextDecisions.values.forEach { it.setBias(next) }
        cardTextSamples.clear()
        panelTextSampleAt = -1000L
        panelForegroundFrame = null
    }
    @Synchronized
    fun panelForegroundDiagnosticState(): String = "clipPaths={${LensClipPaths.diagnosticState()}} samplePolicy=worker-grid-v1 readbackPolicy=color-preserving-software-resize-v2 last=$panelReadbackLast softwareResizes=$panelReadbackSoftwareResizes legacyResizes=$panelReadbackLegacyResizes samplePending=$panelForegroundPending sampleRuns=$panelForegroundRuns sampleFailures=$panelForegroundFailures sampleSuperseded=$panelForegroundSuperseded configuredBias=$panelForegroundBias ${panelForegroundDecision.diagnosticState()} cardTargets=${cardTextDecisions.size}"
    private val panelForegroundDecision = AdaptiveForegroundDecision()

    fun adaptiveLockCardColor(host: View, card: LockCardForeground.Card, hold: Boolean): Int? =
        LockCardForeground.color(host, card, panelForegroundBias, hold)
    private val widgetForegroundDecisions = java.util.WeakHashMap<View, AdaptiveForegroundDecision>()
    private val launcherForegroundDecisions = java.util.WeakHashMap<View, AdaptiveForegroundDecision>()
    private class HiboardForegroundState {
        val decision = AdaptiveForegroundDecision()
        var sampledAt = -1000L
        var color: Int? = null
        var pending: Int? = null
        var pendingAt = 0L
        var samples = 0L
        var switches = 0L
        var holds = 0L
        var last = "waiting-background"
    }
    private val hiboardForegroundStates = java.util.WeakHashMap<View, HiboardForegroundState>()

    private var hiboardForegroundBias = 50
    fun setHiboardForegroundBias(value: Int) {
        val next = value.coerceIn(0, 100)
        if (next == hiboardForegroundBias) return
        hiboardForegroundBias = next
        hiboardForegroundStates.values.forEach {
            it.decision.setBias(next)
            it.pending = null
            it.sampledAt = -1000L
            it.last = "threshold-updated"
        }
    }

    fun hiboardForegroundDiagnosticState(): String = synchronized(hiboardForegroundStates) {
        "policy=single-wallpaper-viewport-v1 configuredBias=$hiboardForegroundBias roots=${hiboardForegroundStates.size} " +
            hiboardForegroundStates.values.take(4).joinToString(";") {
                "color=${it.color?.let(Integer::toHexString)} samples=${it.samples} switches=${it.switches} holds=${it.holds} last=${it.last} decision={${it.decision.diagnosticState()}}"
            } + " renderVerified=false"
    }

    /** All HiBoard cards read one decision from a fixed wallpaper grid. No card
     * geometry, foreground pixels or per-card local scene can vote on this state. */
    fun adaptiveHiboardForeground(host: View): Int? {
        val root = host.rootView
        val state = hiboardForegroundStates.getOrPut(root) { HiboardForegroundState().also { it.decision.setBias(hiboardForegroundBias) } }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - state.sampledAt < 120L) return state.color
        state.sampledAt = now
        if (!host.isAttachedToWindow || !host.isShown) return state.color
        val frame = runCatching {
            ScreenBackdropSource.homeWallpaperCapture(host)?.bitmap?.let(::readableAdaptiveTextFrame)
        }.getOrNull()
        if (frame == null || frame.isRecycled || frame.width <= 0 || frame.height <= 0) {
            state.pending = null
            state.holds++
            state.last = "hold-background-unavailable"
            return state.color
        }
        return runCatching {
            val samples = DoubleArray(96)
            for (i in samples.indices) {
                val x = ((i % 8 + .5f) * frame.width / 8).toInt().coerceIn(0, frame.width - 1)
                val y = ((i / 8 + .5f) * frame.height / 12).toInt().coerceIn(0, frame.height - 1)
                val pixel = frame.getPixel(x, y)
                if (Color.alpha(pixel) < 240) error("incomplete-background")
                samples[i] = .2126 * textLinearChannels[Color.red(pixel)] +
                    .7152 * textLinearChannels[Color.green(pixel)] + .0722 * textLinearChannels[Color.blue(pixel)]
            }
            state.samples++
            val candidate = state.decision.observeTone(samples, now)
            when {
                state.color == null -> { state.color = candidate; state.pending = null; state.last = "initialized" }
                candidate == state.color -> { state.pending = null; state.last = "stable" }
                state.pending != candidate -> { state.pending = candidate; state.pendingAt = now; state.last = "confirming" }
                now - state.pendingAt >= 360L -> {
                    state.color = candidate; state.pending = null; state.switches++; state.last = "switched"
                }
            }
            state.color
        }.getOrElse {
            state.pending = null; state.holds++; state.last = "hold-${it.javaClass.simpleName}"
            state.color
        }
    }
    private val textLinearChannels = DoubleArray(256) { channel ->
        val v = channel / 255.0
        if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }

    /** Contrast from the already captured launcher pixels, without another capture. */
    fun adaptiveLauncherCardColor(host: View, cards: List<View> = listOf(host), toneOnly: Boolean = false,
        widgetBias: Int? = null): Int? = runCatching {
        val drawable = states[host]?.drawable ?: return null
        val source = ScreenBackdropSource.homeWallpaperCapture(host)?.bitmap ?: return Color.WHITE
        val frame = readableAdaptiveTextFrame(source) ?: return Color.WHITE
        val position = IntArray(2)
        val rootPosition = IntArray(2)
        val area = android.graphics.Rect()
        for (card in cards) {
            card.getLocationOnScreen(position)
            area.union(position[0], position[1], position[0] + card.width, position[1] + card.height)
        }
        host.rootView.getLocationOnScreen(rootPosition)
        val scale = host.resources.displayMetrics.widthPixels.toFloat() / frame.width
        val samples = DoubleArray(96)
        var index = 0
        for (row in 0 until 12) for (column in 0 until 8) {
            val sx = area.left + area.width() * (column + 0.5f) / 8f
            val sy = area.top + area.height() * (row + 0.5f) / 12f
            val base = frame.getPixel((sx / scale).toInt().coerceIn(0, frame.width - 1),
                (sy / scale).toInt().coerceIn(0, frame.height - 1))
            val sampleHost = cards.firstOrNull { card ->
                card.getLocationOnScreen(position)
                sx >= position[0] && sx < position[0] + card.width && sy >= position[1] && sy < position[1] + card.height
            } ?: host
            val local = (states[sampleHost]?.drawable ?: drawable).renderer.launcherScenePixel(sampleHost,
                sx.toInt() - rootPosition[0], sy.toInt() - rootPosition[1]) ?: Color.TRANSPARENT
            val alpha = Color.alpha(local) / 255f
            fun channel(baseValue: Int, localValue: Int): Int =
                (localValue * alpha + baseValue * (1f - alpha)).toInt().coerceIn(0, 255)
            samples[index++] = 0.2126 * textLinearChannels[channel(Color.red(base), Color.red(local))] +
                0.7152 * textLinearChannels[channel(Color.green(base), Color.green(local))] +
                0.0722 * textLinearChannels[channel(Color.blue(base), Color.blue(local))]
        }
        val decision = if (widgetBias != null) {
            widgetForegroundDecisions.getOrPut(host) { AdaptiveForegroundDecision() }.apply { setBias(widgetBias) }
        } else launcherForegroundDecisions.getOrPut(host.rootView) { AdaptiveForegroundDecision() }
        val now = android.os.SystemClock.uptimeMillis()
        // Widget palettes need the semantic branch before global foreground colors
        // are resolved; custom red/blue system colors are not black/white tokens.
        if (toneOnly) decision.observeTone(samples, now) else decision.observe(samples, now)
    }.getOrDefault(Color.WHITE)

    // The island rotates its canvas without changing the Android view hierarchy.
    private val islandScreenTransforms = java.util.WeakHashMap<View, android.graphics.Matrix>()

    fun setIslandScreenTransform(root: View, transform: android.graphics.Matrix?) {
        if (transform == null) {
            islandScreenTransforms.remove(root.rootView)
            return
        }
        val location = IntArray(2)
        root.getLocationOnScreen(location)
        islandScreenTransforms.getOrPut(root.rootView) { android.graphics.Matrix() }.apply {
            set(transform)
            preTranslate(-location[0].toFloat(), -location[1].toFloat())
            postTranslate(location[0].toFloat(), location[1].toFloat())
        }
    }

    internal fun islandScreenTransform(host: View): android.graphics.Matrix? =
        islandScreenTransforms[host.rootView]

    private val cardTextDecisions = java.util.WeakHashMap<View, AdaptiveForegroundDecision>()
    private val cardTextSamples = java.util.WeakHashMap<View, Pair<Long, Int>>()

    /** Contrast for embedded cards from the same screen capture as the glass. */
    fun adaptiveScreenCardTextColor(host: View, useVisibleScreenRegion: Boolean = false): Int? = runCatching {
        val now = android.os.SystemClock.uptimeMillis()
        cardTextSamples[host]?.let { if (now - it.first < 160L) return it.second }
        val previousColor = if (useVisibleScreenRegion) cardTextSamples[host]?.second else null
        val capture = ScreenBackdropSource.currentCapture(1500L) ?: return previousColor
        val controlCard = !useVisibleScreenRegion &&
            GlassSampling.areaOf(host, BLUR_GROUP_PANEL) == GlassSampling.Scene.CONTROL
        val frame = readableAdaptiveTextFrame(capture.bitmap, if (useVisibleScreenRegion) capture else null,
            panelContrast = controlCard)
            ?: return previousColor
        val position = IntArray(2)
        host.getLocationOnScreen(position)
        var sampleWidth = host.width
        var sampleHeight = host.height
        var crop: android.graphics.Rect? = null
        val displaySize = if (useVisibleScreenRegion) lensDisplaySize(host) else null
        if (useVisibleScreenRegion) {
            crop = capture.sourceCrop
            val displayWidth = displaySize?.x ?: host.resources.displayMetrics.widthPixels
            val displayHeight = displaySize?.y ?: host.resources.displayMetrics.heightPixels
            val visible = android.graphics.Rect(position[0], position[1], position[0] + sampleWidth, position[1] + sampleHeight)
            if (!visible.intersect(crop ?: android.graphics.Rect(0, 0, displayWidth, displayHeight)))
                return cardTextSamples[host]?.second
            position[0] = visible.left - (crop?.left ?: 0)
            position[1] = visible.top - (crop?.top ?: 0)
            sampleWidth = visible.width()
            sampleHeight = visible.height()
        }
        val sx = frame.width.toFloat() / (crop?.width() ?: displaySize?.x ?: host.resources.displayMetrics.widthPixels).coerceAtLeast(1)
        val sy = frame.height.toFloat() / (crop?.height() ?: displaySize?.y ?: host.resources.displayMetrics.heightPixels).coerceAtLeast(1)
        val samples = DoubleArray(48)
        var i = 0
        for (row in 0 until 8) for (col in 0 until 6) {
            val x = ((position[0] + sampleWidth * (col + .5f) / 6f) * sx).toInt().coerceIn(0, frame.width - 1)
            val y = ((position[1] + sampleHeight * (row + .5f) / 8f) * sy).toInt().coerceIn(0, frame.height - 1)
            val pixel = frame.getPixel(x, y)
            samples[i++] = .2126 * textLinearChannels[Color.red(pixel)] + .7152 * textLinearChannels[Color.green(pixel)] + .0722 * textLinearChannels[Color.blue(pixel)]
        }
        val color = cardTextDecisions.getOrPut(host) { AdaptiveForegroundDecision().apply { setBias(panelForegroundBias) } }.observe(samples, now)
        cardTextSamples[host] = now to color
        color
    }.getOrNull()

    /** Island-specific palette, independent of the panel custom-color switch. */
    private data class IslandReadback(
        val source: Bitmap, val pixels: Bitmap, val crop: android.graphics.Rect?, val at: Long,
        val sampledAt: Long, val scene: Long, val includesShade: Boolean,
    )
    @Volatile private var islandReadback: IslandReadback? = null
    private val islandReadbackBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Module decoration can composite its color at the exact screen sample.
     * The underlying readback remains shared, cropped and asynchronous. */
    var islandColorOverlay: ((View, Int, Float, Float) -> Int)? = null
    private fun acquireIslandReadback(host: View, statusBar: Boolean = false): IslandReadback? {
        // Unattached/rebound content has no screen geometry yet. Sampling (0,0)
        // here initializes the wrong palette before the first real layout.
        if (!host.isAttachedToWindow || host.width <= 0 || host.height <= 0) return null
        val capture = ScreenBackdropSource.currentIslandCapture(100L, host.display?.rotation) ?: return null
        if (statusBar && capture.islandIncludesShade) return null
        if (capture.bitmap.config != Bitmap.Config.HARDWARE) {
            islandReadback = IslandReadback(capture.bitmap, capture.bitmap, capture.sourceCrop, capture.publishedAt,
                capture.sampledAt, capture.islandScene, capture.islandIncludesShade)
        } else if (islandReadback?.source !== capture.bitmap && islandReadbackBusy.compareAndSet(false, true)) {
            adaptiveTextReadbackWorker.execute {
                try {
                    // At most 256px on the longest side for 48 luminance samples.
                    // Hardware-to-software readback remains entirely off main.
                    val factor = minOf(1f, 256f / maxOf(capture.bitmap.width, capture.bitmap.height))
                    val scaled = Bitmap.createScaledBitmap(capture.bitmap,
                        (capture.bitmap.width * factor).toInt().coerceAtLeast(1),
                        (capture.bitmap.height * factor).toInt().coerceAtLeast(1), true)
                    val pixels = scaled.copy(Bitmap.Config.ARGB_8888, false)
                    if (pixels != null) islandReadback = IslandReadback(capture.bitmap, pixels,
                        capture.sourceCrop?.let { android.graphics.Rect(it) }, capture.publishedAt,
                        capture.sampledAt, capture.islandScene, capture.islandIncludesShade)
                } catch (_: Exception) { } finally { islandReadbackBusy.set(false) }
            }
        }
        val readback = islandReadback ?: return null
        return readback.takeIf {
            if (statusBar) !it.includesShade && it.scene == capture.islandScene &&
                android.os.SystemClock.uptimeMillis() - it.sampledAt in 0L until 100L
            else android.os.SystemClock.uptimeMillis() - it.at <= 500L
        }
    }

    fun adaptiveIslandTextColor(host: View, bright: Int, dark: Int, bias: Int = 50): Int? = runCatching {
        val readback = acquireIslandReadback(host) ?: return null
        val samples = islandLuminanceSamples(host, readback, applyOverlay = true) ?: return null
        val tone = islandTextDecisions.getOrPut(host) { IslandForegroundDecision() }
            .observeTone(samples, readback.at, android.os.SystemClock.uptimeMillis(), bias)
        (if (tone == Color.BLACK) bright else dark) or 0xFF000000.toInt()
    }.getOrNull()

    /** Read only an already available frame of the current scene. */
    fun cachedStatusBarLuminance(host: View): Double? = runCatching {
        val readback = acquireIslandReadback(host, statusBar = true) ?: return null
        islandLuminanceSamples(host, readback, applyOverlay = false)?.average()
    }.getOrNull()

    private fun islandLuminanceSamples(host: View, readback: IslandReadback, applyOverlay: Boolean): DoubleArray? {
        val frame = readback.pixels
        val location = IntArray(2); host.getLocationOnScreen(location)
        val crop = readback.crop
        val originX = crop?.left ?: 0
        val originY = crop?.top ?: 0
        var left = location[0]
        var top = location[1]
        var right = left + host.width
        var bottom = top + host.height
        // The island requires complete coverage. The status bar can use the
        // part of its row already covered by the shared capture.
        if (crop != null && !crop.contains(left, top, right, bottom)) {
            if (applyOverlay) return null
            left = maxOf(left, crop.left)
            top = maxOf(top, crop.top)
            right = minOf(right, crop.right)
            bottom = minOf(bottom, crop.bottom)
            if (left >= right || top >= bottom) return null
        }
        val sx = frame.width.toFloat() / (crop?.width() ?: host.resources.displayMetrics.widthPixels)
        val sy = frame.height.toFloat() / (crop?.height() ?: host.resources.displayMetrics.heightPixels)
        val samples = DoubleArray(48)
        for (i in samples.indices) {
            val screenX = left + (right - left) * (i % 8 + .5f) / 8f
            val screenY = top + (bottom - top) * (i / 8 + .5f) / 6f
            val x = ((screenX - originX) * sx).toInt().coerceIn(0, frame.width - 1)
            val y = ((screenY - originY) * sy).toInt().coerceIn(0, frame.height - 1)
            val raw = frame.getPixel(x, y)
            val pixel = if (!applyOverlay) raw else islandColorOverlay?.invoke(host, raw,
                screenX, screenY) ?: raw
            samples[i] = .2126 * textLinearChannels[Color.red(pixel)] + .7152 * textLinearChannels[Color.green(pixel)] + .0722 * textLinearChannels[Color.blue(pixel)]
        }
        return samples
    }
    private val islandTextDecisions = java.util.WeakHashMap<View, IslandForegroundDecision>()

    private var panelForegroundFrame: java.lang.ref.WeakReference<Bitmap>? = null
    private var panelForegroundPending = false
    private var panelForegroundEpoch = 0L
    private var panelForegroundRuns = 0L
    private var panelForegroundFailures = 0L
    private var panelForegroundSuperseded = 0L

    /** Share a completed decision; no pixel reads or grid allocation on the UI thread. */
    @Synchronized
    fun adaptivePanelTextColor(): Int? {
        val now = android.os.SystemClock.uptimeMillis()
        val previous = panelTextForeground?.let { panelForegroundDecision.currentColor() } ?: Color.WHITE
        if (now - panelTextSampleAt < 64L || panelForegroundPending) return previous
        panelTextSampleAt = now
        val source = ScreenBackdropSource.current(1500L) ?: return previous
        val frame = readableAdaptiveTextFrame(source, panelContrast = true) ?: return previous
        if (frame.isRecycled || frame.width <= 0 || frame.height <= 0) return previous
        if (panelForegroundFrame?.get() === frame && panelTextForeground != null) return previous
        val epoch = panelForegroundEpoch
        panelForegroundPending = true
        try {
            adaptiveTextReadbackWorker.execute {
                try {
                    val samples = samplePanelForeground(frame)
                    synchronized(this@HookGlassController) {
                        if (epoch == panelForegroundEpoch && !frame.isRecycled &&
                            android.os.SystemClock.uptimeMillis() - now in 0L..1500L) {
                            panelTextForeground = panelForegroundDecision.observe(samples, now)
                            panelForegroundFrame = java.lang.ref.WeakReference(frame)
                            panelForegroundRuns++
                        } else panelForegroundSuperseded++
                    }
                } catch (_: Throwable) {
                    synchronized(this@HookGlassController) { panelForegroundFailures++ }
                } finally {
                    synchronized(this@HookGlassController) { panelForegroundPending = false }
                }
            }
        } catch (_: Throwable) {
            panelForegroundPending = false
            panelForegroundFailures++
        }
        return previous
    }

    private fun samplePanelForeground(frame: Bitmap): DoubleArray {
        val samples = DoubleArray(96)
        var index = 0
        // Keep the existing display-wide grid, linear luminance and decision policy.
        for (row in 0 until 12) {
            for (column in 0 until 8) {
                val x = ((column + 0.5) * frame.width / 8).toInt().coerceIn(0, frame.width - 1)
                val y = ((row + 0.5) * frame.height / 12).toInt().coerceIn(0, frame.height - 1)
                val pixel = frame.getPixel(x, y)
                samples[index++] = 0.2126 * textLinearChannels[Color.red(pixel)] +
                    0.7152 * textLinearChannels[Color.green(pixel)] + 0.0722 * textLinearChannels[Color.blue(pixel)]
            }
        }
        return samples
    }

    /** Foreground sampling must never wait for a GPU fence on the UI thread. */
    private fun readableAdaptiveTextFrame(
        source: Bitmap,
        regionCapture: ScreenBackdropSource.CaptureFrame? = null,
        panelContrast: Boolean = false,
    ): Bitmap? {
        if (source.isRecycled) return null
        if (source.config != Bitmap.Config.HARDWARE) return source
        val now = android.os.SystemClock.uptimeMillis()
        val readback = adaptiveTextReadback
        val cached = readback?.takeIf {
            !it.pixels.isRecycled && (regionCapture == null || it.capture?.let { captured ->
                captured.sourceCrop == regionCapture.sourceCrop && captured.islandScene == regionCapture.islandScene &&
                    captured.fullLockScene == regionCapture.fullLockScene && now - captured.sampledAt in 0L..500L
            } == true)
        }
        if ((cached?.source !== source) && now - adaptiveTextReadbackAt >= 64L &&
            adaptiveTextReadbackBusy.compareAndSet(false, true)) {
            adaptiveTextReadbackAt = now
            adaptiveTextReadbackWorker.execute {
                try {
                    val next = runCatching {
                        val scale = minOf(1f, 256f / maxOf(source.width, source.height))
                        if (panelContrast && scale < 1f) {
                            val software = runCatching { resizePanelContrastBitmap(source, scale) }
                                .onFailure { panelReadbackLast = "exception:${it.javaClass.simpleName}" }.getOrNull()
                            if (software != null) {
                                panelReadbackSoftwareResizes++
                                return@runCatching software
                            }
                            panelReadbackLegacyResizes++
                        }
                        val reduced = if (scale < 1f) Bitmap.createScaledBitmap(source,
                            (source.width * scale).toInt().coerceAtLeast(1),
                            (source.height * scale).toInt().coerceAtLeast(1), true) else source
                        if (reduced.config == Bitmap.Config.HARDWARE)
                            reduced.copy(Bitmap.Config.ARGB_8888, false) else reduced
                    }.getOrNull()
                    if (next != null && !next.isRecycled && next.config != Bitmap.Config.HARDWARE) {
                        adaptiveTextReadback = AdaptiveTextReadback(source, next, regionCapture)
                        // Readers can still hold the old bitmap. Let GC release it
                        // instead of recycling pixels concurrently with getPixel().
                    }
                } finally { adaptiveTextReadbackBusy.set(false) }
            }
        }
        return cached?.pixels
    }

    private fun resizePanelContrastBitmap(source: Bitmap, scale: Float): Bitmap? {
        if (Build.VERSION.SDK_INT < 31) { panelReadbackLast = "api-before-31"; return null }
        val sourceSpace = source.colorSpace
        if (sourceSpace == null) { panelReadbackLast = "missing-color-space"; return null }
        if (Build.VERSION.SDK_INT >= 34 && source.hasGainmap()) {
            panelReadbackLast = "gainmap"; return null
        }
        // Bitmap may return a cached buffer wrapper. Only inspect its format.
        val format = source.hardwareBuffer.format
        if (format != android.hardware.HardwareBuffer.RGBA_8888 &&
            format != android.hardware.HardwareBuffer.RGBX_8888) {
            panelReadbackLast = "unsupported-format:$format"; return null
        }
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        val pixels = source.copy(Bitmap.Config.ARGB_8888, false)
            ?: run { panelReadbackLast = "copy-null"; return null }
        // An 8-bit wide-gamut copy is eligible only when Android preserves its
        // color space. Never reinterpret or force these pixels into sRGB.
        if (pixels.colorSpace != sourceSpace) {
            pixels.recycle()
            panelReadbackLast = "copy-color-space-changed"
            return null
        }
        // Scaling a hardware bitmap would upload the small result again before
        // the contrast sampler reads it. Keep the remaining work on this worker.
        var resized: Bitmap? = null
        try {
            resized = Bitmap.createScaledBitmap(pixels, width, height, true)
            panelReadbackLast = "software:format=$format:srgb=${sourceSpace.isSrgb}"
            return resized
        } finally {
            if (resized !== pixels) pixels.recycle()
        }
    }

    fun attach(view: View) = attach(view, resolveCornerRadius(view))

    /** 供宿主 hook 复用同一套圆角解析（系统圆角 → Outline → 背景 → 兜底）。 */
    fun cornerRadiusOf(view: View): Float = resolveCornerRadius(view)

    /** 诊断用：该宿主当前生效的玻璃圆角。 */
    fun glassRadiusOf(view: View?): Float? = view?.let { states[it]?.cornerRadius }

    fun copyBackgroundRimGeometry(view: View, frame: android.graphics.Rect): Float? {
        val drawable = states[view]?.drawable ?: return null
        if (view.background !== drawable || !GlassSampling.isEnabled(view)) return null
        val visible = drawable.drawingBounds
        if (visible != null) frame.set(visible) else frame.set(0, 0, view.width, view.height)
        return drawable.cornerRadius.takeIf { it.isFinite() && it > 0f && !frame.isEmpty }
    }

    fun holdGestureBackdrop(view: View, hold: Boolean) {
        val drawable = states[view]?.drawable ?: return
        if (!hold) {
            drawable.gestureBackdrop = null
            drawable.gestureLocation = null
            view.invalidate()
            return
        }
        if (drawable.gestureBackdrop != null) return
        // Home lenses use their own wallpaper source throughout transitions.
        if (drawable.followSystemTheme && (drawable.homeWallpaperBackdrop || view.context.packageName == "com.bbk.launcher2")) return
        val frame = ScreenBackdropSource.current(1500L) ?: return
        // Published captures are immutable. Holding this reference is sufficient;
        // a GPU readback on ACTION_DOWN stalls the very first gesture frame.
        drawable.gestureBackdrop = GlassLensRenderer.ScreenBackdrop(
            frame, view.resources.displayMetrics.widthPixels.toFloat() / frame.width.coerceAtLeast(1),
        )
        drawable.gestureLocation = IntArray(2).also { view.getLocationOnScreen(it) }
    }

    /** 诊断用：ROM 下发给该宿主的真实圆角（拿不到返回 null）。 */
    fun romRadiusOf(view: View?): Float? = view?.let { romCornerRadiusOf(it) }

    /**
     * @param alignRomRadius 为 true 时，玻璃圆角每帧对齐 ROM 下发给宿主的真实圆角
     *   （[syncRomRadius]）。只对「ROM 自己决定圆角」的宿主开启（通知卡片、原子岛），
     *   控制中心/音量等由本模块主动设定圆角的宿主必须保持 false，否则会把这边的
     *   调优值冲掉。
     */
    fun attach(
        view: View,
        cornerRadiusPx: Float,
        alignRomRadius: Boolean = false,
        /** 模糊分组：0 = 面板场景；1 = 悬浮弹窗；2 = 侧边栏。 */
        blurGroup: Int = BLUR_GROUP_PANEL,
        /** 宽扁宿主（原子岛）的折射增强，见 [GlassBackdropDrawable.lensBoost]。 */
        lensBoost: Boolean = false,
    ) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        attachInternal(
            view, cornerRadiusPx,
            installBackground = true, shape = SHAPE_ROUND_RECT,
            alignRomRadius = alignRomRadius,
            blurGroup = blurGroup,
            lensBoost = lensBoost,
        )
    }

    /** 动画帧暂用最近的真实采样，继续按当前几何绘制透镜，最多容忍 1.5s。 */
    /** In-app device cards sample their page through the guarded BackdropCapture. */
    fun useLocalBackdrop(view: View) {
        states[view]?.drawable?.localBackdropOnly = true
    }

    /** A standalone background sibling, never an ancestor of the player lens.
     * AlbumBlurView owns the current immersive artwork, including its overlays.
     * Keeping it weak avoids retaining an old lock-screen window.
     */
    fun useSceneBackdrop(view: View, backdrop: View?) {
        val state = states[view] ?: return
        val drawable = state.drawable
        val safe = backdrop?.takeIf { source ->
            source !== view && source.isAttachedToWindow &&
                generateSequence(view.parent as? View) { it.parent as? View }.none { it === source }
        }
        if (drawable.sceneBackdrop?.get() === safe) return
        drawable.sceneBackdrop = safe?.let { java.lang.ref.WeakReference(it) }
        cancelFrames(state)
        scheduleFrames(state)
        view.invalidate()
    }

    /** Immutable externally composed scene; never retains active task RenderNodes. */
    fun useBitmapBackdrop(view: View, bitmap: Bitmap, scale: Float, originX: Int, originY: Int) {
        val drawable = states[view]?.drawable ?: return
        if (bitmap.isRecycled || !scale.isFinite() || scale <= 0f) return
        drawable.bitmapBackdrop = GlassLensRenderer.ScreenBackdrop(bitmap, scale, originX, originY)
        view.invalidate()
    }

    fun useKeyguardContent(view: View) {
        val state = states[view] ?: return
        if (state.drawable.keyguardContent) return
        state.drawable.keyguardContent = true
        cancelFrames(state)
        scheduleFrames(state)
        view.invalidate()
    }

    fun isKeyguardContent(view: View): Boolean = states[view]?.drawable?.keyguardContent == true

    fun isBackdropRecording(): Boolean = BackdropCapture.capturingLauncherScene
    /** Reapply RenderNode outline clipping during the software launcher pass. */
    fun clipLauncherCapture(view: View, canvas: Canvas, contentCoordinates: Boolean = true): Int {
        val save = canvas.save()
        if (!view.clipToOutline) return save
        val outline = android.graphics.Outline()
        runCatching {
            view.outlineProvider?.getOutline(view, outline)
            val rect = android.graphics.Rect()
            if (outline.getRect(rect)) {
                val path = android.graphics.Path()
                path.addRoundRect(android.graphics.RectF(rect), outline.radius.coerceAtLeast(0f),
                    outline.radius.coerceAtLeast(0f), android.graphics.Path.Direction.CW)
                if (contentCoordinates) path.offset(view.scrollX.toFloat(), view.scrollY.toFloat())
                canvas.clipPath(path)
            } else {
                // Smooth ROM outlines carry a path instead of a numeric radius.
                val fields = android.graphics.Outline::class.java.declaredFields
                    .filter { it.type == android.graphics.Path::class.java }
                if (fields.size == 1) {
                    val path = fields.single().apply { isAccessible = true }.get(outline) as? android.graphics.Path
                    if (path != null && !path.isEmpty) {
                        val clip = android.graphics.Path(path)
                        if (contentCoordinates) clip.offset(view.scrollX.toFloat(), view.scrollY.toFloat())
                        canvas.clipPath(clip)
                    }
                }
            }
        }
        return save
    }
    /** RemoteViews retain the provider context while rendering inside Home. */
    fun useHomeWallpaperBackdrop(view: View) {
        states[view]?.drawable?.homeWallpaperBackdrop = true
        view.invalidate()
    }

    private var homeMotionChecks = 0L
    private var homeRecordingRepairs = 0L
    private var homeMotionInvalidations = 0L
    private var homeFrameInvalidations = 0L
    private var homeMotionFailures = 0L
    private var homeMotionLast = "not-hit"
    private var desktopFolderWallpaperChecks = 0L
    private var desktopFolderWallpaperInvalidations = 0L
    private const val DESKTOP_FOLDER_WALLPAPER_CHECK_MS = 120L

    fun homeMotionDiagnosticState(): String {
        val snapshot = synchronized(states) { states.values.toList() }
        return "adapter=home-pre-draw-v1 hosts=${snapshot.count { it.homePreDrawEnabled }} " +
            "observers=${snapshot.count { it.homeObserver?.isAlive == true }} checks=$homeMotionChecks " +
            "motionInvalidations=$homeMotionInvalidations frameInvalidations=$homeFrameInvalidations " +
            "failures=$homeMotionFailures last=$homeMotionLast wallpaperRevision=${ScreenBackdropSource.homeWallpaperRevision()} " +
            "desktopFolderPolicy=predraw-motion-publication-repair-v2 homeRecordingRepairs=$homeRecordingRepairs desktopFolderHosts=${snapshot.count { it.desktopFolderMotionAtPreDraw }} " +
            "desktopFolderWallpaperChecks=$desktopFolderWallpaperChecks desktopFolderWallpaperInvalidations=$desktopFolderWallpaperInvalidations " +
            "renderVerified=false"
    }

    /** The launcher resolves desktop-folder transforms during its own pre-draw pass. */
    fun useDesktopFolderMotionAtPreDraw(view: View) {
        states[view]?.desktopFolderMotionAtPreDraw = true
    }

    /** Public consumers use the same internal immutable publication/async queue. */
    fun homeBackdropRevision(): Long = ScreenBackdropSource.homeWallpaperRevision()

    fun requestShadeEntryBackdrop(view: View) {
        ScreenBackdropSource.requestFrame(view)
        if (android.os.Looper.myLooper() === android.os.Looper.getMainLooper()) wakePanelFrames()
    }

    /** A scene-capture recording may have replaced the background display list
     * with the recursion-safe wallpaper fill. Repair at the next existing
     * pre-draw, without posting a callback or starting another capture. */
    fun consumeHomeRecordingRepair(view: View): Boolean {
        val drawable = states[view]?.drawable ?: return false
        if (!drawable.homeRecordingRepairPending || BackdropCapture.capturingLauncherScene) return false
        drawable.homeRecordingRepairPending = false
        homeRecordingRepairs++
        return true
    }

    /** Page transforms settle after animation callbacks. Dirty the cached background
     * at pre-draw, using the same final coordinates its shader reads during draw.
     * This listener neither captures pixels nor requests another layout/traversal.
     * A stationary Dock must also consume wallpaper frames published asynchronously. */
    fun followHomeBackdropAtPreDraw(view: View) {
        val state = states[view] ?: return
        state.homePreDrawEnabled = true
        bindHomePreDraw(state)
    }

    private fun bindHomePreDraw(state: HookState) {
        if (!state.homePreDrawEnabled) return
        val host = state.source.get()?.takeIf { it.isAttachedToWindow } ?: return
        val next = host.viewTreeObserver
        if (state.homeObserver === next && next.isAlive) return
        unbindHomePreDraw(state)
        if (!next.isAlive) return
        state.homePrevious.fill(Float.NaN)
        state.homeRevision = -1L
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            val current = state.source.get()
            if (current != null && states[current] === state && current.isShown) {
                try {
                    homeMotionChecks++
                    state.homeMatrix.reset()
                    current.transformMatrixToGlobal(state.homeMatrix)
                    state.homeMatrix.getValues(state.homeValues)
                    val revision = ScreenBackdropSource.homeWallpaperRevision()
                    val moved = !state.homeValues.contentEquals(state.homePrevious)
                    val published = revision != state.homeRevision
                    val repair = consumeHomeRecordingRepair(current)
                    if (moved || published || repair) {
                        current.invalidate()
                        state.homeValues.copyInto(state.homePrevious)
                        state.homeRevision = revision
                        if (moved) homeMotionInvalidations++
                        if (published) homeFrameInvalidations++
                        homeMotionLast = if (moved) "transform-invalidated" else "wallpaper-invalidated"
                    }
                } catch (error: Throwable) {
                    homeMotionFailures++
                    homeMotionLast = "failed-${error.javaClass.simpleName}"
                }
            }
            true
        }
        state.homePreDraw = listener
        state.homeObserver = next
        next.addOnPreDrawListener(listener)
    }

    private fun unbindHomePreDraw(state: HookState) {
        state.homePreDraw?.let { listener ->
            state.homeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
        }
        state.homeObserver = null
        state.homePreDraw = null
    }

    /** RemoteViews may be scaled by several launcher ancestors. */
    fun widgetBackdropMappingDiagnosticState(): String = GlassLensRenderer.widgetMappingDiagnosticState()

    fun detailSliderBlurDiagnosticState(): String = GlassLensRenderer.detailSliderBlurDiagnosticState()

    fun followWidgetScreenTransform(view: View) {
        states[view]?.drawable?.widgetScreenTransform = true
    }

    /** Keep the capture anchored to the screen while the detail slider scales. */
    fun followQsDetailSliderScreenTransform(view: View) {
        val drawable = states[view]?.drawable ?: return
        drawable.qsDetailSliderScreenTransform = true
        drawable.drawEveryRecording = true
    }

    fun isHomeWallpaperHost(view: View): Boolean = states[view]?.drawable?.homeWallpaperBackdrop == true

    /** A moving widget lens samples a fixed root-coordinate scene, not a trailing crop. */
    fun useStableLauncherSceneViewport(view: View) {
        states[view]?.drawable?.stableLauncherSceneViewport = true
    }

    fun hasStableLauncherSceneViewport(view: View): Boolean = states[view]?.drawable?.stableLauncherSceneViewport == true

    fun includeLauncherScene(view: View, enabled: Boolean) {
        states[view]?.drawable?.launcherSceneBackdrop = enabled
    }

    fun setSystemRadiusProvider(host: View, provider: () -> Float?) {
        val state = states[host] ?: return
        state.drawable.radiusSync = {
            provider()?.takeIf { it.isFinite() && it >= 0f }?.let { radius ->
                state.cornerRadius = radius
                state.drawable.cornerRadius = radius
            }
        }
    }

    /** Same display tick across ROM display-list re-recordings. */
    fun geometryFrameToken(): Long = currentFrameToken()

    /** Read the system card's geometry immediately before clipping and shader uniforms. */
    fun followSystemCardRadius(host: View, card: View, original: Drawable?) {
        val state = states[host] ?: return
        val cardRef = WeakReference(card)
        state.drawable.radiusSync = {
            cardRef.get()?.let { source ->
                val own = systemCornerRadiusOf(source)
                    ?: if (source.outlineProvider !== android.view.ViewOutlineProvider.BACKGROUND) romCornerRadiusOf(source) else null
                val backgroundRadius = (original as? android.graphics.drawable.GradientDrawable)?.let {
                    it.cornerRadii?.maxOrNull() ?: it.cornerRadius
                }?.takeIf { it > 0.5f }
                val radius = own ?: backgroundRadius
                if (radius != null && radius.isFinite() && radius >= 0f) {
                    state.cornerRadius = radius
                    state.drawable.cornerRadius = radius
                }
            }
        }
    }

    fun keepBackdropDuringTransition(view: View, graceMs: Long = 200L) {
        states[view]?.drawable?.backdropGraceUntil = android.os.SystemClock.uptimeMillis() + graceMs.coerceIn(0L, 1500L)
        ScreenBackdropSource.requestFrame(view)
    }

    /** Layout animations can replace a View display list twice in one vsync. */
    /** A wrap-content device card must never measure itself from its previous glass size. */
    fun followHostLayoutOnly(view: View) {
        states[view]?.drawable?.intrinsicFromHost = false
        view.requestLayout()
    }

    /**
     * Follow the ROM's animated card path for QS detail transitions. The detail
     * content remains full-sized while VivoQsTransitionContainer.mPath morphs
     * from the expanded detail card to its source tile. Using that path as the
     * lens bounds keeps both the glass edge and its shader geometry on the
     * shrinking card instead of leaving a full-screen lens behind.
     */
    fun followTransitionClipPath(host: View, transitionCover: View): Boolean {
        val drawable = states[host]?.drawable ?: return false
        if (transitionCover.javaClass.simpleName !in setOf("VivoQsTransitionContainer", "VivoQsMusicTransitionContainer")) return false
        val pathField = findHierarchyField(transitionCover.javaClass, "mPath") ?: return false
        val radiusField = findHierarchyField(transitionCover.javaClass, "mRoundCorner") ?: return false
        drawable.transitionClipSource = WeakReference(transitionCover)
        drawable.transitionPathOwner = null
        drawable.transitionPathField = pathField
        drawable.transitionRadiusField = radiusField
        host.invalidate()
        return true
    }

    fun isFollowingTransitionClipPath(host: View, transitionCover: View): Boolean =
        states[host]?.drawable?.transitionClipSource?.get() === transitionCover

    /** Classic combined QS keeps a full-height host while its native material
     * path follows the collapsed/expanded panel. The lens must use that path,
     * including in landscape, rather than the host's measured rectangle. */
    fun followClassicPanelClipPath(host: View): Boolean {
        if (host.javaClass.name != "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectFrameLayout") return false
        if (runCatching { host.resources.getResourceEntryName(host.id) }.getOrNull() != "qs_panel_effect_layout") return false
        val drawable = states[host]?.drawable ?: return false
        val helperField = findHierarchyField(host.javaClass, "mEffectHelper") ?: return false
        val helper = runCatching { helperField.get(host) }.getOrNull() ?: return false
        val pathField = findHierarchyField(helper.javaClass, "mPath") ?: return false
        if (!android.graphics.Path::class.java.isAssignableFrom(pathField.type)) return false
        drawable.transitionPathOwner = WeakReference(helper)
        drawable.transitionPathField = pathField
        drawable.transitionRadiusField = null
        drawable.transitionClipSource = WeakReference(host)
        host.invalidate()
        return true
    }

    private fun findHierarchyField(type: Class<*>, name: String): java.lang.reflect.Field? {
        var cls: Class<*>? = type
        while (cls != null && cls != View::class.java) {
            val current = cls
            val found = runCatching { current.getDeclaredField(name).apply { isAccessible = true } }
                .getOrNull()
            if (found != null) return found
            cls = cls.superclass
        }
        return null
    }

    /**
     * Every hardware display-list recording needs its own lens reference even
     * within one vsync. Static launcher folders must opt in: their final
     * recording can otherwise retain an empty background indefinitely.
     */
    fun allowLayoutRerecording(view: View) {
        states[view]?.drawable?.drawEveryRecording = true
    }

    /**
     * Dynamic floating surfaces such as Atom Island should not composite the
     * same translucent lens more than once in a display frame. ROM animation
     * containers can record a child repeatedly in one vsync; doing so brightens
     * the lens and leaves a short ghost behind moving content.
     */
    fun drawOncePerFrame(view: View) {
        states[view]?.drawable?.drawEveryRecording = false
    }

    /** Adjust the material body without fading the refracted image or highlights. */
    fun setMaterialStrength(view: View, strength: Float) {
        val drawable = states[view]?.drawable ?: return
        val value = strength.coerceIn(0f, 1f)
        if (drawable.materialStrength == value) return
        drawable.materialStrength = value
        drawable.invalidateSelf()
    }

    /** Apply the selected island material and its own background blur together. */
    fun setIslandMaterial(view: View, frosted: Boolean, blurPx: Float) {
        val drawable = states[view]?.drawable ?: return
        val blur = blurPx.coerceIn(0f, 160f)
        if (drawable.islandFrost == frosted && drawable.backdropBlurOverride == blur &&
            drawable.materialStrength == 0f) return
        drawable.islandFrost = frosted
        drawable.backdropBlurOverride = blur
        drawable.materialStrength = 0f
        drawable.invalidateSelf()
    }

    /** Opt-in for launcher plates: read the current uiMode on every recording. */
    fun followSystemTheme(view: View) {
        val drawable = states[view]?.drawable ?: return
        if (drawable.followSystemTheme) return
        drawable.followSystemTheme = true
        // The shader already selects its dark palette. A second framework/night
        // conversion can erase or flatten the custom folder background.
        view.isForceDarkAllowed = false
        runCatching { View::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType).invoke(view, 0) }
        view.invalidate()
    }

    /** Spread large-panel refraction across the bevel instead of a compressed edge stripe. */
    fun useDistributedEdgeRefraction(view: View) {
        val drawable = states[view]?.drawable ?: return
        if (drawable.distributedEdgeRefraction) return
        drawable.distributedEdgeRefraction = true
        drawable.invalidateSelf()
    }

    /** Animated cards may occupy only part of their fixed-size window host. */
    fun setDrawingBounds(view: View, bounds: android.graphics.Rect) {
        val drawable = states[view]?.drawable ?: return
        val rect = drawable.drawingBounds ?: android.graphics.Rect().also { drawable.drawingBounds = it }
        rect.set(bounds)
    }

    /** Stop presenting an old captured screen frame as live glass after this age. */
    fun onIslandForegroundChanged() = ScreenBackdropSource.advanceIslandScene()

    fun enableIslandPanelBackdrop() { ScreenBackdropSource.islandPanelBackdropEnabled = true }

    fun setIslandMaterialFps(requested: Int) = ScreenBackdropSource.setIslandMaterialFps(requested)

    fun islandMaterialFpsDiagnosticState() = ScreenBackdropSource.islandMaterialFpsDiagnosticState()

    fun setBackdropFreshnessWindow(view: View, maxAgeMs: Long) {
        states[view]?.drawable?.maxBackdropAgeMs = maxAgeMs.coerceIn(50L, 1500L)
    }
    /** Volume overlays need clocks/widgets below their own excluded window. */
    fun useFullLockscreenScene(view: View) {
        states[view]?.drawable?.fullLockscreenScene = true
    }

    /** 用于 ROM 自己持有背景 Drawable 的宿主（例如 NotificationBackgroundView）。 */
    fun attachOverlay(
        view: View,
        cornerRadiusPx: Float = resolveCornerRadius(view),
        alignRomRadius: Boolean = true,
        relaxHeight: Boolean = false,
        /**
         * 模糊分组：0 = 面板；1 = 悬浮弹窗；2 = 侧边栏；3 = 锁屏卡片。
         * 见 [BLUR_GROUP_PANEL] 等常量。
         */
        blurGroup: Int = BLUR_GROUP_PANEL,
    ) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        attachInternal(
            view, cornerRadiusPx,
            installBackground = false, shape = SHAPE_ROUND_RECT,
            alignRomRadius = alignRomRadius,
            relaxHeight = relaxHeight,
            blurGroup = blurGroup,
        )
    }

    /**
     * 圆形图标按钮（通知中心展开/收起箭头、清除全部 ×）。
     * 玻璃裁成整圆并画在图标**下面**，所以宿主需要在 super.onDraw 之前调用
     * [drawOverlay]；这里只负责注册与每帧重绘。
     */
    fun setLockscreenShowing(showing: Boolean) = ScreenBackdropSource.setLockscreenShowing(showing)

    fun setUnlockBackdropTransition(active: Boolean) = ScreenBackdropSource.setUnlockBackdropTransition(active)
    fun isUnlockBackdropHeld(): Boolean = ScreenBackdropSource.isUnlockBackdropHeld()


    fun invalidateWakeBackdrop() = ScreenBackdropSource.setLockscreenShowing(
        ScreenBackdropSource.requiresLockWallpaper(), forceRefresh = true,
    )

    /** Native clear button circle is inset within a larger touch target. */
    fun attachClearButton(view: View): Boolean {
        val bounds = clearButtonBounds(view, view.width, view.height) ?: return false
        ScreenBackdropSource.hookContext = view.context.applicationContext
        attachInternal(view, bounds.width() / 2f, installBackground = false, shape = SHAPE_CIRCLE)
        return true
    }

    fun attachCircle(view: View) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        attachInternal(view, circleRadiusOf(view), installBackground = false, shape = SHAPE_CIRCLE)
    }

    /**
     * 圆形按钮的**背景**版本：玻璃直接作为宿主 background。
     * 宿主自己会裁剪成圆形（例如 VivoEffectImageView.canvasClipPath），
     * View.draw 会先画背景（玻璃）再画内容，图标不会被盖住，
     * 也就不需要在宿主里插 onDraw/draw hook。
     */
    fun attachCircleBackground(view: View, blurGroup: Int = BLUR_GROUP_PANEL) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        attachInternal(
            view, circleRadiusOf(view),
            installBackground = true, shape = SHAPE_CIRCLE,
            blurGroup = blurGroup,
        )
    }

    // ---------- 面板「整体背景模糊」（模块自绘，与卡片玻璃解耦） ----------
    //
    // 为什么必须自绘：ROM 的「材质」是**面板级、全有或全无**的
    //（作用在 `VivoPanelViewHolder` 上）。想用 ROM 材质做背景模糊，
    // 系数一 > 0 就会连面板遮罩一起恢复，**把每张卡片自己的液态玻璃一起埋掉**
    //（实机验证：滑块 0 → 卡片液态正常；拉到任意 >0 → 立刻变磨砂）。
    // 所以这里改成：ROM 材质保持恒定清零，背景模糊由模块自己画一层 ——
    // 它挂在面板根的 **background** 上，位于所有卡片之下，物理分层、互不干扰。

    /**
     * 由宿主模块注入的「面板是否完全展开」判据。
     *
     * 为什么必须由 ROM 侧提供（2026-10-05 21:0x，逐条实测）：
     * - 窗口可见性在收起全程恒为 `VISIBLE`；
     * - 面板根与内容视图**都没有任何位移**（`top0`、`translationY=0`）；
     * - 内容视图只在动画**末尾**才被置 `INVISIBLE`；
     * - 宿主/窗口根/`light_reveal_scrim` 的 alpha 全程恒为 1.0。
     * ⇒ **收起是改「窗口布局参数」实现的**（见 `NotificationPanelViewController
     *   .setExpandedHeightInternal` → `batchApplyWindowLayoutParams`），
     *   View 树完全不参与 ⇒ 任何「看 View 属性」的判据都必然晚约 1 秒。
     * 所以改由宿主 hook ROM 的展开回调来提供这个信号。
     */
    @Volatile
    var panelExpandedCheck: (() -> Boolean)? = null

    /** Unlock admission applies to every panel route, including the tile editor. */
    @Volatile
    var panelUnlockDrawCheck: (() -> Boolean)? = null

    /**
     * 面板背景模糊层的**不透明度系数**（0~1），由宿主模块注入。
     *
     * 用于实现「下拉过程中模糊逐渐出现」：随展开量淡入，而不是等完全展开才整块弹出。
     */
    @Volatile
    var panelBackdropAlpha: (() -> Float)? = null

    private val panelBackdropDrawables = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<View, PanelBackdropDrawable>(),
    )

    /** 挂上/更新面板背景模糊层。`blurPx <= 0` 时等价于 [detachPanelBackdrop]。 */
    fun attachPanelBackdrop(view: View, blurPx: Float) {
        if (GlassSampling.systemDefaultMaterial) { detachPanelBackdrop(view); return }
        if (!GlassSampling.isEnabled(view)) { detachPanelBackdrop(view); return }
        if (blurPx <= 0.01f) {
            detachPanelBackdrop(view)
            return
        }
        ScreenBackdropSource.hookContext = view.context.applicationContext
        val d = panelBackdropDrawables.getOrPut(view) {
            PanelBackdropDrawable(java.lang.ref.WeakReference(view))
        }
        d.blurPx = blurPx
        if (view.background !== d) {
            runCatching {
                installing.set(true)
                view.background = d
            }
            installing.set(false)
        }
        view.invalidate()
    }

    fun detachPanelBackdrop(view: View) {
        val d = panelBackdropDrawables.remove(view) ?: return
        if (view.background === d) {
            runCatching {
                installing.set(true)
                view.background = null
            }
            installing.set(false)
        }
        view.invalidate()
    }

    /** 设置变更时实时更新所有已挂面板的模糊半径。 */
    fun updatePanelBackdropBlur(blurPx: Float) {
        val snapshot = synchronized(panelBackdropDrawables) {
            panelBackdropDrawables.keys.toList()
        }
        for (v in snapshot) {
            if (blurPx <= 0.01f) detachPanelBackdrop(v) else attachPanelBackdrop(v, blurPx)
        }
    }

    /**
     * 统一开关面板背景层：`false` 时**主动摘除**（`background = null`）。
     *
     * ⭐ 为什么必须「主动摘」而不是「在 `draw()` 里判断」（2026-10-05 21:5x 实测）：
     * `panel-draw` 探针显示 —— 下拉过程中 `draw()` 正常被调用（alpha 0.86~1.0），
     * 但**收起过程中一次都不被调用**（否则必然出现接近 0 的样本）。
     * 即收起是**窗口级动画、App 侧不产帧**，屏幕上始终是收起前录好的那一帧。
     * ⇒ 「随收起动画按比例淡出」在 App 侧**物理上不可能**；
     *    唯一有效的是在**手指抬起那一刻**（App 仍在渲染）把层摘掉，
     *    那一帧就会被合成 ⇒ 模糊当帧消失、不残留 ✓
     */
    fun setPanelBackdropEnabled(enabled: Boolean, blurPx: Float) {
        val snapshot = synchronized(panelBackdropDrawables) {
            panelBackdropDrawables.keys.toList()
        }
        if (snapshot.isEmpty()) return
        for (v in snapshot) {
            if (enabled && blurPx > 0.01f) attachPanelBackdrop(v, blurPx)
            else detachPanelBackdrop(v)
        }
    }

    /**
     * 请求面板背景层**重绘**。
     *
     * ⭐ 这是「按比例淡出」能生效的关键一环（2026-10-05 21:3x 定位）：
     * 硬件渲染下，View 的**背景 drawable 只在 View 被 invalidate 时才重新录制**。
     * 收起动画期间面板根并不会自己重绘，所以放在 `draw()` 里的判据**一次都不会执行**，
     * 屏幕上留着的是收起前录好的那一帧全强度模糊 —— 直到 ROM 最后重绘/隐藏它（约 1 秒后）。
     * 这正是「改了三个版本的显示条件、关闭时机却纹丝不动」的真正原因。
     *
     * 由宿主在展开量回调里调用（该回调逐帧触发），把 alpha 的变化**推**进渲染。
     */
    fun invalidatePanelBackdrop() {
        val snapshot = synchronized(panelBackdropDrawables) {
            panelBackdropDrawables.keys.toList()
        }
        for (v in snapshot) {
            runCatching { v.invalidate() }
        }
    }

    private var panelCustomizer = WeakReference<View>(null)

    fun setPanelCustomizer(view: View, customizing: Boolean) {
        if (customizing) panelCustomizer = WeakReference(view)
        else if (panelCustomizer.get() === view) panelCustomizer.clear()
        val hosts = synchronized(panelBackdropDrawables) { panelBackdropDrawables.keys.toList() }
        for (host in hosts) if (host.rootView === view.rootView) host.invalidate()
        ScreenBackdropSource.requestFrame(view)
    }

    private fun isPanelCustomizerVisible(host: View): Boolean {
        val editor = panelCustomizer.get() ?: return false
        return editor.isAttachedToWindow && editor.isShown && editor.rootView === host.rootView
    }

    /** Live panel blur shares the capture-resolution GPU filter used by card lenses. */
    private class PanelBackdropDrawable(private val host: java.lang.ref.WeakReference<View>) :
        android.graphics.drawable.Drawable() {

        private companion object {
            const val FROST_ALPHA = 0x40
        }

        @Volatile var blurPx = 24f
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val frostPaint = android.graphics.Paint().apply {
            color = android.graphics.Color.WHITE
            isAntiAlias = true
        }
        private val loc = IntArray(2)
        private val dst = android.graphics.RectF()
        private val tmpRect = android.graphics.Rect()
        private val tmpChild = android.graphics.Rect()
        private var skipLogged = 0

        /**
         * 面板是否处于「**完全展开且静止**」状态。
         *
         * 为什么需要（2026-10-05 20:29/20:35，用户实测「关闭控制中心后模糊的界面闪一下」）：
         * 这层是挂在**面板根 background** 上的模糊截图。关闭动画期间面板还在被绘制，
         * 于是这层「模糊的整屏」会跟着露出来 ⇒ 表现为关掉面板后闪一下。
         * 它本质上是「过渡态不该画」，不是性能问题（降采样只压缩了时长，没解决存在性）。
         *
         * ⚠️ 只查宿主自身**不够**（实测仍闪）—— 动画发生在**祖先**上。
         * 这里沿父链一路查到窗口根，任何一层不满足就判为过渡态：
         * · 可见 alpha（横向切页允许渐变，由父 Canvas 合成）
         * · `translationY == 0`（允许横向切页位移）
         * · `isShown`
         * 最后再要求宿主**几乎完整可见**（露出不足 = 正在滑出）。
         * 全部 O(1)、无分配（`tmpRect` 复用）。
         */
        private fun panelSettled(v: View): Boolean {
            // The editor bypasses expansion/alpha below. It must never bypass
            // unlock admission while its native view is still briefly visible.
            if (panelUnlockDrawCheck?.let { runCatching { it() }.getOrDefault(false) } == false) {
                logSkip("unlockHandoff")
                return false
            }
            // During editing, normal tile containers deliberately fade/hide. They
            // cannot decide whether the editor's shared live backdrop is visible.
            if (isPanelCustomizerVisible(v)) return v.isShown && v.getGlobalVisibleRect(tmpRect)
            // ⓪ ROM 侧展开判据**优先**：由 `NotificationPanelViewController` 的
            //    展开回调驱动，是唯一在「收起一开始」就会变化的量 ✓
            panelExpandedCheck?.let { check ->
                if (!runCatching { check() }.getOrDefault(false)) {
                    logSkip("romNotExpanded")
                    return false
                }
            }
            // ① 父链静止（动画可能挂在任意祖先上）
            var cur: View? = v
            var depth = 0
            while (cur != null && depth++ < 16) {
                val c = cur
                val bad = when {
                    // Horizontal paging and cross-fades are visible states.
                    // Canvas already inherits their transforms/alpha; dropping
                    // the backdrop here exposes a dark empty frame mid-swipe.
                    c.alpha <= 0.01f -> "alpha=${c.alpha}"
                    c.translationY != 0f -> "ty=${c.translationY}"
                    !c.isShown -> "notShown"
                    else -> null
                }
                if (bad != null) {
                    logSkip("${c.javaClass.simpleName} $bad (d=$depth)")
                    return false
                }
                cur = c.parent as? View
            }
            // ② 宿主几乎完整可见
            if (!v.getGlobalVisibleRect(tmpRect)) {
                logSkip("noVisibleRect")
                return false
            }
            if (tmpRect.height() < v.height * 0.98f) {
                logSkip("partial ${tmpRect.height()}/${v.height}")
                return false
            }
            // ③ ⭐ **内容还在屏幕上**。
            //
            // 实机证据（2026-10-05 20:40）：关闭控制中心/通知中心后整屏持续模糊，
            // 且 `liquidvivo_panel.txt` **完全没有生成** ⇒ ①② 从未失败 ⇒
            // **面板根自身在收起过程中完全静止**，真正移走/隐藏的是它的**子节点**。
            // 于是挂在面板根 background 上的这层会一直留着，把整屏糊住。
            // 判据：至少有一个子节点在屏幕上露出 ≥50% 高度。
            val vg = v as? android.view.ViewGroup
            if (vg != null && vg.childCount > 0) {
                var best = 0
                val n = minOf(vg.childCount, 4)
                for (i in 0 until n) {
                    val ch = vg.getChildAt(i) ?: continue
                    if (ch.width <= 0 || ch.height <= 0 || !ch.isShown) continue
                    if (ch.getGlobalVisibleRect(tmpChild)) {
                        if (tmpChild.height() > best) best = tmpChild.height()
                    }
                }
                // ⛔ 已移除全部诊断探针（2026-10-05 22:5x）：
                // 这里原先每 10 帧会拼一次状态签名 + 候选信号并落盘 ——
                // **跑在绘制路径上的探针是帧率杀手**（本项目已有两次前车之鉴）。
                // 诊断已完成使命，全部拆掉。
                if (best < v.height * 0.5f) {
                    logSkip("contentOffScreen best=$best/${v.height}")
                    return false
                }
            }
            return true
        }

        /** 过渡态跳过时落盘原因（**只前 8 条**，绝不做逐帧写文件）。 */
        private fun logSkip(reason: String) {
            if (skipLogged >= 8) return
            skipLogged++
            ScreenBackdropSource.notePanel("panel-skip $reason")
        }

        private val panelRenderer = PanelBackdropRenderer()

        override fun draw(canvas: android.graphics.Canvas) {
            val v = host.get() ?: return
            val w = v.width
            val h = v.height
            if (w <= 0 || h <= 0) return
            // ⭐ 过渡态（关闭/打开动画中）不画，避免「关掉面板后闪一下」
            if (!panelSettled(v)) {
                if (skipLogged < 3) {
                    skipLogged++
                    android.util.Log.i(
                        "LiquidVivoPanelBackdrop",
                        "skip transition a=${v.alpha} ty=${v.translationY} shown=${v.isShown}",
                    )
                }
                return
            }
            // 下拉过程中按展开量淡入（宿主注入的系数）；收起时该系数会归 0，
            // 配合 ⓪ 判据实现「缩起来的一瞬间立刻去掉」
            val alphaMul = if (isPanelCustomizerVisible(v)) 1f
                else (panelBackdropAlpha?.invoke() ?: 1f).coerceIn(0f, 1f)
            if (alphaMul <= 0.01f) return
            paint.alpha = (alphaMul * 255f).toInt()
            if (!canvas.isHardwareAccelerated) return
            val capture = ScreenBackdropSource.currentShadeCapture() ?: run {
                ScreenBackdropSource.requestFrame(v)
                return
            }
            val display = lensDisplaySize(v) ?: return
            if (display.x <= 0 || display.y <= 0) return
            val crop = capture.sourceCrop
            val screenWidth = if (capture.bitmap.width > capture.bitmap.height)
                maxOf(display.x, display.y) else minOf(display.x, display.y)
            val screen = GlassLensRenderer.ScreenBackdrop(
                capture.bitmap,
                (crop?.width() ?: screenWidth).toFloat() / capture.bitmap.width.coerceAtLeast(1),
                crop?.left ?: 0, crop?.top ?: 0,
            )
            v.getLocationOnScreen(loc)
            panelRenderer.draw(canvas, screen, blurPx,
                loc[0], loc[1], w, h, paint.alpha)
            recordComposition("panel:${v.javaClass.name}") {
                @Suppress("DEPRECATION")
                "source=displayCapture frame=${screen.bitmap.width}x${screen.bitmap.height} ageMs=${android.os.SystemClock.uptimeMillis() - capture.publishedAt} crop=$crop scale=${screen.scale} origin=${screen.originX},${screen.originY} host=${w}x$h screenLocation=${loc.joinToString()} blurPx=$blurPx alpha=${paint.alpha} background=${v.background?.javaClass?.name} foreground=${v.foreground?.javaClass?.name} hostScale=${v.scaleX},${v.scaleY} canvas=${canvas.matrix} ${ScreenBackdropSource.diagnosticState()}"
            }
            dst.set(0f, 0f, w.toFloat(), h.toFloat())
            frostPaint.alpha = (alphaMul * FROST_ALPHA).toInt().coerceIn(0, 255)
            canvas.drawRect(dst, frostPaint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

        @Deprecated("Drawable opacity is not used here")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /**
     * 胶囊按钮（通知分组展开按钮 expand_button_pill 等）：整条短边做半径，
     * 形状是 stadium，圆角跟着实际尺寸走。
     */
    fun attachPill(view: View) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        val r = minOf(view.width, view.height).takeIf { it > 0 }?.toFloat() ?: 0f
        attachInternal(view, r / 2f, installBackground = false, shape = SHAPE_PILL)
    }

    /**
     * 胶囊按钮的**叠加**版本（宿主自己持有背景/自绘，玻璃画在其上）：
     * 用于 NotificationExpandButton 这种整块就是胶囊、没有独立 pill 子 View 的宿主。
     * 宿主需要在 super.onDraw 之前调用 [drawUnder]。
     */
    fun attachPillOverlay(view: View) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        val r = minOf(view.width, view.height).takeIf { it > 0 }?.toFloat() ?: 0f
        attachInternal(view, r / 2f, installBackground = false, shape = SHAPE_PILL)
    }

    /**
     * 胶囊按钮的**背景**版本：直接把玻璃装成宿主背景 Drawable。
     * 通知分组展开按钮的可见胶囊是子 View（expand_button_pill），
     * 它自己的 background 才是那块圆角填充；换成玻璃后箭头/数字子 View
     * 仍画在背景之上，不会被盖住。
     */
    fun attachPillBackground(view: View) {
        ScreenBackdropSource.hookContext = view.context.applicationContext
        val r = minOf(view.width, view.height).takeIf { it > 0 }?.toFloat() ?: 0f
        attachInternal(view, r / 2f, installBackground = true, shape = SHAPE_PILL)
    }

    /** 圆形按钮半径：优先读 ROM 自己给图标留的内边距，保证玻璃圈和图标圈同径。 */
    private fun circleRadiusOf(view: View): Float {
        clearButtonBounds(view, view.width, view.height)?.let { return it.width() / 2f }
        val minDim = minOf(view.width, view.height)
            .takeIf { it > 0 }
            ?.toFloat()
            ?: (48f * view.resources.displayMetrics.density)
        var cls: Class<*>? = view.javaClass
        while (cls != null && cls != View::class.java) {
            val padding = runCatching {
                cls.getDeclaredField("mIconPadding").apply { isAccessible = true }
                    .get(view) as? Int
            }.getOrNull()
            if (padding != null && padding > 0 && padding < minDim / 2f) {
                return minDim / 2f - padding
            }
            cls = cls.superclass
        }
        return minDim / 2f
    }

    /**
     * Applies the same reference-project lens to a ROM surface that already
     * renders its own live backdrop. The shader samples the View's content,
     * so it never records an ancestor RenderNode and cannot form a backdrop
     * cycle with neighboring cards.
     */
    fun attachNativeEffect(view: View) {
        if (!GlassSampling.isEnabled(view)) return
        if (!isSupported()) return
        val radius = resolveCornerRadius(view)
        val existing = nativeEffects[view]
        if (existing != null) {
            existing.cornerRadius = radius
            applyNativeUniforms(existing)
            view.setRenderEffect(existing.effect)
            return
        }
        val shader = runCatching { RuntimeShader(GlassLensRenderer.LENS_AGSL) }
            .getOrElse {
                android.util.Log.e(TAG, "native lens compile failed", it)
                return
            }
        val state = NativeEffectState(
            view = view,
            shader = shader,
            cornerRadius = radius,
        )
        nativeEffects[view] = state
        runCatching {
            applyNativeUniforms(state)
            view.setRenderEffect(state.effect)
            // Use the callback argument: capturing view would keep a weak-map key alive.
            val layoutListener = View.OnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
                nativeEffects[changed]?.let {
                    it.cornerRadius = resolveCornerRadius(changed)
                    applyNativeUniforms(it)
                    changed.setRenderEffect(it.effect)
                }
            }
            state.layoutListener = layoutListener
            view.addOnLayoutChangeListener(layoutListener)
        }.onFailure {
            nativeEffects.remove(view)
            android.util.Log.e(TAG, "native lens attach failed", it)
        }
    }

    /** TEMP-PROBE：所有玻璃挂载的唯一入口回调（诊断用，用完置空并删除）。 */
    var onAttachProbe: ((View, Float, Int) -> Unit)? = null

    private fun attachInternal(
        view: View,
        cornerRadiusPx: Float,
        installBackground: Boolean,
        shape: Int,
        alignRomRadius: Boolean = false,
        relaxHeight: Boolean = false,
        /**
         * 模糊分组（见 [BLUR_GROUP_PANEL] 等）：
         * 0 = 面板；1 = 悬浮弹窗；2 = 侧边栏；3 = 锁屏卡片。
         */
        blurGroup: Int = BLUR_GROUP_PANEL,
        /** 宽扁宿主的折射增强，见 [GlassBackdropDrawable.lensBoost]。 */
        lensBoost: Boolean = false,
    ) {
        // Window-sized native island roots must never receive a generic lens.
        // Actual contours are carried by dedicated child layers.
        if (view.javaClass.name == "com.vivo.island.view.DynamicCapsuleContainer") {
            if (isGlassHost(view)) detach(view)
            return
        }
        if (!isSupported()) return
        if (!GlassSampling.isEnabled(view, blurGroup)) return
        ScreenBackdropSource.registerHost(view)
        val existing = states[view]
        if (existing != null) {
            existing.cornerRadius = when (existing.shape) {
                SHAPE_CIRCLE -> circleRadiusOf(view)
                SHAPE_PILL -> minOf(view.width, view.height).takeIf { it > 0 }?.toFloat()
                    ?.div(2f) ?: cornerRadiusPx
                // 已开启 ROM 对齐的宿主（通知卡片/原子岛）：
                // 优先用 ROM 当前真实圆角；拿不到就**保留已生效的圆角**，
                // 绝不回退到调用方传入的值 —— 因为宿主背景被本模块替换后，
                // resolveCornerRadius(view) 再算一次只会得到兜底值（短边×0.18），
                // 每次重复 attach 都会把已经对齐好的圆角冲小，玻璃于是比卡片"更方"。
                else -> {
                    if (alignRomRadius) {
                        romCornerRadiusOf(view) ?: existing.cornerRadius
                    } else {
                        cornerRadiusPx
                    }
                }
            }
            existing.drawable.cornerRadius = existing.cornerRadius
            existing.drawable.invalidateSelf()
            // ROM may have replaced the background while the row was rebound.
            // Re-install the lens drawable so the host keeps rendering it.
            if (installBackground && view.background !== existing.drawable) {
                runCatching {
                    installing.set(true)
                    view.background = existing.drawable
                }.also { installing.set(false) }
            }
            if (alignRomRadius && existing.drawable.radiusSync == null) {
                existing.drawable.radiusSync = radiusSyncFor(existing)
            }
            if (relaxHeight) existing.drawable.relaxHeight = true
            existing.drawable.blurGroup = blurGroup
            existing.drawable.lensBoost = lensBoost
            scheduleFrames(existing)
            runCatching { onAttachProbe?.invoke(view, existing.cornerRadius, shape) }
            return
        }

        val originalBackground = view.background
        val drawable = GlassBackdropDrawable(view, cornerRadiusPx, shape, originalBackground)
        val state = HookState(view, drawable, cornerRadiusPx, originalBackground, shape)
        drawable.relaxHeight = relaxHeight
        drawable.blurGroup = blurGroup
        drawable.lensBoost = lensBoost
        states[view] = state
        createdHosts++
        // 绘制期几何对齐：每帧把玻璃圆角同步到宿主当前真实值（见 syncRomRadius）。
        // 仅通知卡片 / 原子岛这类「ROM 决定圆角」的宿主开启。
        if (alignRomRadius) {
            drawable.radiusSync = radiusSyncFor(state)
        }

        if (installBackground) {
            runCatching {
                installing.set(true)
                view.background = drawable
            }.onFailure {
                states.remove(view)
                drawable.release()
                android.util.Log.e(TAG, "glass background attach failed", it)
                lensDiag("attach-exception ${view.javaClass.name} ${android.util.Log.getStackTraceString(it)}", failure = true)
            }.also {
                installing.set(false)
            }
        }

        if (states[view] !== state) return
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                ScreenBackdropSource.registerHost(v)
                states[v]?.let {
                    it.drawable.invalidateSelf()
                    bindHomePreDraw(it)
                    scheduleFrames(it)
                    runCatching { onAttachProbe?.invoke(v, it.cornerRadius, it.shape) }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                states[v]?.let {
                    cancelFrames(it)
                    unbindHomePreDraw(it)
                    // Keep the reusable drawable, but discard captured pixels and GPU recordings.
                    it.drawable.release()
                    runCatching { onAttachProbe?.invoke(v, it.cornerRadius, it.shape) }
                }
            }
        }
        // No captured host: the map owns this listener through HookState.
        val layoutListener = View.OnLayoutChangeListener { changed, _, _, _, _, _, _, _, _ ->
            states[changed]?.let { current ->
                current.cornerRadius = when (current.shape) {
                    SHAPE_CIRCLE -> circleRadiusOf(changed)
                    SHAPE_PILL -> minOf(changed.width, changed.height).takeIf { it > 0 }
                        ?.toFloat()?.div(2f) ?: current.cornerRadius
                    else -> current.cornerRadius
                }
                current.drawable.cornerRadius = current.cornerRadius
                current.drawable.invalidateSelf()
                runCatching { onAttachProbe?.invoke(changed, current.cornerRadius, current.shape) }
            }
        }
        state.attachListener = attachListener
        state.layoutListener = layoutListener
        view.addOnAttachStateChangeListener(attachListener)
        view.addOnLayoutChangeListener(layoutListener)
        drawable.invalidateSelf()
        scheduleFrames(state)
        runCatching { onAttachProbe?.invoke(view, state.cornerRadius, shape) }
    }

    /**
     * SystemUI hosts often stay in the same RenderNode while the shade is open.
     * A background Drawable alone therefore renders only when the host happens
     * to invalidate, which is why the lens appeared only during the close
     * animation. Keep the glass layer dirty while the host is visible.
     */
    /** Only HookState is captured; its source is weak, so map values cannot retain keys. */
    private fun radiusSyncFor(state: HookState): () -> Unit = {
        state.source.get()?.let { host ->
            if (states[host] === state) syncRomRadius(host, state)
        }
    }

    // QS contains dozens of independent surfaces. Their capture refresh is one
    // panel operation; native View transforms continue at display refresh rate.
    private val panelFrameStates = Collections.synchronizedSet(LinkedHashSet<HookState>())
    private var panelFrameScheduled = false
    private var panelFrameDelayed = false
    private var panelEntryWakes = 0L
    private var panelShadeFreshnessChanges = 0L
    private var musicShadeDrawMisses = 0L
    private var musicShadeDrawRepairs = 0L
    private var shadeDrawSceneReuses = 0L
    // Immutable iteration snapshot changes only on membership updates. Host callbacks
    // may reenter attach/detach while visibility is queried; never iterate the live set.
    private var panelFrameSnapshot: List<HookState> = emptyList()
    private var panelTicks = 0L
    private var panelVisibleHosts = 0
    private var panelNotificationJoins = 0L
    private var panelNotificationVisible = 0
    private var panelInvalidations = 0L
    private var panelMaxCpuNs = 0L
    private var panelOverBudget = 0L
    private var panelSchedulerState = "not-initialized"
    private var panelDisplaySkips = 0L
    private var panelDisplayReads = 0L
    private var panelDisplayReuses = 0L
    private var hostDisplaySkips = 0L

    private fun View.canRefreshGlass(): Boolean {
        if (windowVisibility != View.VISIBLE) return false
        return when (display?.state) {
            android.view.Display.STATE_OFF, android.view.Display.STATE_DOZE_SUSPEND,
            android.view.Display.STATE_ON_SUSPEND -> false
            else -> true
        }
    }

    private fun addPanelFrameState(state: HookState) = synchronized(panelFrameStates) {
        if (panelFrameStates.add(state)) {
            panelFrameSnapshot = panelFrameStates.toList()
            if (state.drawable.blurGroup == BLUR_GROUP_HEADS_UP) panelNotificationJoins++
        }
    }
    private fun removePanelFrameState(state: HookState) = synchronized(panelFrameStates) {
        if (panelFrameStates.remove(state)) panelFrameSnapshot = panelFrameStates.toList()
    }
    private val panelVisibleRect = android.graphics.Rect()

    private fun wakePanelFrames() {
        if (!panelFrameDelayed) return
        choreographer.removeFrameCallback(panelFrameCallback)
        panelFrameDelayed = false
        choreographer.postFrameCallback(panelFrameCallback)
        panelEntryWakes++
    }

    private val panelFrameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            panelTicks++
            panelVisibleHosts = 0
            panelNotificationVisible = 0
            panelFrameScheduled = false
            panelFrameDelayed = false
            var captureHost: View? = null
            var visibleWindow = false
            val version = ScreenBackdropSource.frameVersion
            val now = android.os.SystemClock.uptimeMillis()
            var shadeFresh: Boolean? = null
            val frameStates = panelFrameSnapshot
            // Scope this observation to one callback. Never retain display state
            // across frames or equate distinct Display wrappers by their ID.
            var lastDisplay: android.view.Display? = null
            var displayAllowsRefresh = true
            for (state in frameStates) {
                val view = state.source.get()
                if (view == null || !view.isAttachedToWindow || states[view] !== state) {
                    removePanelFrameState(state)
                    state.frameScheduled = false
                    continue
                }
                val windowVisible = view.windowVisibility == View.VISIBLE
                val currentDisplay = if (windowVisible) view.display else null
                val displayReady = if (currentDisplay == null) true else if (currentDisplay === lastDisplay) {
                    panelDisplayReuses++
                    displayAllowsRefresh
                } else {
                    panelDisplayReads++
                    lastDisplay = currentDisplay
                    displayAllowsRefresh = when (currentDisplay.state) {
                        android.view.Display.STATE_OFF, android.view.Display.STATE_DOZE_SUSPEND,
                        android.view.Display.STATE_ON_SUSPEND -> false
                        else -> true
                    }
                    displayAllowsRefresh
                }
                if (!windowVisible || !displayReady) {
                    panelDisplaySkips++
                    state.panelFrameVersion = -1L
                    state.panelPopupFresh = null
                    state.panelShadeFresh = null
                    state.drawable.shadeDrawAwaitingSample = false
                    continue
                }
                visibleWindow = true
                if (!view.isShown || view.alpha <= 0f || !view.getGlobalVisibleRect(panelVisibleRect)) {
                    state.panelFrameVersion = -1L
                    state.panelPopupFresh = null
                    state.panelShadeFresh = null
                    state.drawable.shadeDrawAwaitingSample = false
                    continue
                }
                panelVisibleHosts++
                if (state.drawable.blurGroup == BLUR_GROUP_HEADS_UP) panelNotificationVisible++
                val scene = GlassSampling.areaOf(view, state.drawable.blurGroup)
                val liveLockCard = scene == GlassSampling.Scene.LOCKSCREEN
                val popupFresh = if (state.drawable.blurGroup == BLUR_GROUP_HEADS_UP &&
                    scene == GlassSampling.Scene.POPUP_NOTIFICATIONS)
                    ScreenBackdropSource.hasFreshPopupFrame(now) else null
                val popupFreshnessChanged = popupFresh != state.panelPopupFresh
                state.panelPopupFresh = popupFresh
                val hostShadeFresh = if (scene == GlassSampling.Scene.CONTROL ||
                    scene == GlassSampling.Scene.NOTIFICATIONS) {
                    shadeFresh ?: ScreenBackdropSource.hasFreshShadeFrame(now).also { shadeFresh = it }
                } else null
                val shadeFreshnessChanged = hostShadeFresh != state.panelShadeFresh
                if (shadeFreshnessChanged && state.panelShadeFresh != null) panelShadeFreshnessChanges++
                // A recovered sample needs a draw even if the publication version
                // stayed constant. Expiry alone must not force a visible fill flash.
                val shadeRecovered = hostShadeFresh == true && state.panelShadeFresh == false
                val shadeDrawRepair = state.drawable.controlCenterMusicCard && state.drawable.shadeDrawAwaitingSample &&
                    !liveLockCard && scene != GlassSampling.Scene.POPUP_NOTIFICATIONS &&
                    (shadeFresh ?: ScreenBackdropSource.hasFreshShadeFrame(now).also { shadeFresh = it })
                if (shadeDrawRepair) {
                    state.drawable.shadeDrawAwaitingSample = false
                    musicShadeDrawRepairs++
                }
                state.panelShadeFresh = hostShadeFresh
                if (!liveLockCard && captureHost == null) captureHost = view
                // Notification rows can become lock-screen rows without reattaching.
                // Live window content advances independently of display capture version.
                val lockRefresh = liveLockCard &&
                    now - state.panelSceneRefreshAt >= LockCardBackdrop.FRAME_INTERVAL_MS
                if (lockRefresh) state.panelSceneRefreshAt = now
                val nightMode = view.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK
                view.getLocationOnScreen(state.panelLocation)
                val moved = state.panelLocation[0] != state.panelX || state.panelLocation[1] != state.panelY ||
                    view.width != state.panelWidth || view.height != state.panelHeight ||
                    view.scaleX != state.panelScaleX || view.scaleY != state.panelScaleY
                if (state.panelFrameVersion != version || lockRefresh || popupFreshnessChanged || shadeRecovered || shadeDrawRepair ||
                    moved ||
                    (state.drawable.followSystemTheme && state.panelNightMode != nightMode)) {
                    view.invalidate()
                    panelInvalidations++
                    state.panelFrameVersion = version
                    state.panelNightMode = nightMode
                    state.panelX = state.panelLocation[0]
                    state.panelY = state.panelLocation[1]
                    state.panelWidth = view.width
                    state.panelHeight = view.height
                    state.panelScaleX = view.scaleX
                    state.panelScaleY = view.scaleY
                }
            }
            captureHost?.let { ScreenBackdropSource.requestFrame(it) }
            val elapsed = android.os.SystemClock.elapsedRealtimeNanos() - started
            panelMaxCpuNs = maxOf(panelMaxCpuNs, elapsed)
            if (elapsed > 2_000_000L) panelOverBudget++
            panelSchedulerState = if (captureHost == null) "no-visible-host" else "visible-capture-requested"
            // A visibility/native callback can attach another card and queue
            // this callback reentrantly. Keep exactly one pending shared tick.
            if (panelFrameStates.isNotEmpty() && !panelFrameScheduled) {
                panelFrameScheduled = true
                // Consume a completed capture on the next display frame. Capture
                // itself stays rate limited; another 32ms polling delay adds latency.
                val delay = if (!visibleWindow) 250L else if (panelVisibleHosts == 0) 100L else 0L
                panelFrameDelayed = delay > 0L
                if (panelFrameDelayed) choreographer.postFrameCallbackDelayed(this, delay)
                else choreographer.postFrameCallback(this)
            }
        }
    }

    private fun scheduleFrames(state: HookState) {
        if (state.frameScheduled) return
        val view = state.source.get() ?: return
        if (!view.isAttachedToWindow) return
        state.frameScheduled = true
        val panelScene = GlassSampling.scene(view, state.drawable.blurGroup)
        val panelTile = (state.drawable.blurGroup == BLUR_GROUP_PANEL || state.drawable.blurGroup == BLUR_GROUP_HEADS_UP) &&
            !state.drawable.localBackdropOnly && !state.drawable.keyguardContent && state.drawable.sceneBackdrop?.get() == null &&
            !state.drawable.homeWallpaperBackdrop &&
            (state.drawable.controlCenterMusicCard || panelScene == GlassSampling.Scene.CONTROL ||
                panelScene == GlassSampling.Scene.NOTIFICATIONS ||
                panelScene == GlassSampling.Scene.POPUP_NOTIFICATIONS ||
                panelScene == GlassSampling.Scene.MUSIC && view.context.packageName != "com.vivo.musicwidgetmix")
        if (panelTile) {
            state.panelFrameVersion = -1L
            state.panelPopupFresh = null
            state.panelShadeFresh = null
            state.drawable.shadeDrawAwaitingSample = false
            addPanelFrameState(state)
            if (!panelFrameScheduled) {
                panelFrameScheduled = true
                choreographer.postFrameCallback(panelFrameCallback)
            }
            return
        }
        // 本次「可见周期」内的预热状态：由「不可见 → 可见」触发，
        // 预热 WARM_FRAMES 帧后自然停止（见 doFrame 里的说明）。
        var wasShown = false
        var warmFramesLeft = 0
        val visibleBounds = android.graphics.Rect()
        val frameLocation = IntArray(2)
        var lastFrameVersion = -1L
        var lastX = Int.MIN_VALUE
        var lastY = Int.MIN_VALUE
        var lastWidth = -1
        var lastHeight = -1
        var lastScaleX = Float.NaN
        var lastScaleY = Float.NaN
        var lastNightMode = -1
        var lastSceneRefresh = 0L
        var lastPopupFresh: Boolean? = null
        var lastIslandFresh: Boolean? = null
        val callback = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val current = state.source.get()
                if (current == null || states[current] !== state) {
                    state.frameScheduled = false
                    state.frameCallback = null
                    state.drawable.release()
                    return
                }
                // 面板收起动画/重建瞬间 isShown 会短暂为 false。这里不能退出
                // 循环，否则那一帧之后再也不会自我重绘（"只渲染一瞬间"）。
                // 保持轮询，等宿主重新可见时自动恢复。
                if (!current.isAttachedToWindow) {
                    state.frameScheduled = false
                    state.frameCallback = null
                    state.drawable.release()
                    return
                }
                if (!current.canRefreshGlass()) {
                    hostDisplaySkips++
                    wasShown = false
                    warmFramesLeft = 0
                    lastFrameVersion = -1L
                    lastPopupFresh = null
                    lastIslandFresh = null
                    choreographer.postFrameCallbackDelayed(this, 250L)
                    return
                }
                if (state.desktopFolderMotionAtPreDraw) {
                    // Only check for wallpaper/theme changes here. The folder
                    // pre-draw listener handles the final page transform.
                    desktopFolderWallpaperChecks++
                    if (current.isShown && current.getGlobalVisibleRect(visibleBounds)) {
                        ScreenBackdropSource.requestFrame(current)
                        val revision = ScreenBackdropSource.homeWallpaperRevision()
                        val nightMode = current.resources.configuration.uiMode and
                            android.content.res.Configuration.UI_MODE_NIGHT_MASK
                        if (revision != lastFrameVersion || nightMode != lastNightMode) {
                            lastFrameVersion = revision
                            lastNightMode = nightMode
                            desktopFolderWallpaperInvalidations++
                            current.invalidate()
                        }
                    } else {
                        lastFrameVersion = -1L
                    }
                    choreographer.postFrameCallbackDelayed(this, DESKTOP_FOLDER_WALLPAPER_CHECK_MS)
                    return
                }
                // ⚠️ 预热：**每次「变为可见」后**都要重新抓背景帧，不能只在
                // 「从未渲染过」时预热。
                //
                // 背景帧有 500ms 有效期（`ScreenBackdropSource.current()`），
                // 面板收起期间不会抓帧，再次展开时缓存已过期 → 首帧渲染失败 →
                // `fallbackFrame()` 什么都不画 → 控制中心那条 `else` 分支照常
                // `chain.proceed()` → **ROM 的磨砂材质直接露出来**。
                // 实机表现就是「重启后第一次打开 / 再次打开连接中心变成磨砂」。
                //
                // 预热**有上限**（[WARM_FRAMES] 帧 ≈ 130ms），只覆盖截图延迟，
                // 不会变成常驻截图。每次由「不可见 → 可见」重新触发。
                val shown = current.isShown && current.getGlobalVisibleRect(visibleBounds)
                val passwordKey = GlassSampling.areaOf(current, state.drawable.blurGroup) == GlassSampling.Scene.PASSWORD_KEYS
                if (shown && !wasShown) warmFramesLeft = WARM_FRAMES
                if (!shown) {
                    lastFrameVersion = -1L
                    lastPopupFresh = null
                    lastIslandFresh = null
                }
                wasShown = shown
                if (warmFramesLeft > 0) {
                    if (!passwordKey && (state.drawable.sceneBackdrop?.get() == null || state.drawable.homeWallpaperBackdrop)) ScreenBackdropSource.requestFrame(current)
                    warmFramesLeft--
                }
                if (!shown) {
                    // Hidden attached pages should not poll all their tiles at
                    // display refresh rate. Normal drawing resumes immediately;
                    // this callback only maintains live background captures.
                    choreographer.postFrameCallbackDelayed(this, 100L)
                    return
                }
                // 背景是 SurfaceFlinger 层的模糊，View 画布取不到；每帧
                // 通过 ROM 的截图通道取一帧真实屏幕像素给折射着色器。
                val sceneSource = state.drawable.sceneBackdrop?.get()?.takeIf { it.isAttachedToWindow && it.isShown }
                val opaqueIsland = (current.tag == "island-main" || current.tag == "island-sub") &&
                    state.drawable.materialStrength >= 1f && !state.drawable.islandFrost
                val liveLockCard = GlassSampling.areaOf(current, state.drawable.blurGroup) == GlassSampling.Scene.LOCKSCREEN
                if (!passwordKey && !liveLockCard && !opaqueIsland && (sceneSource == null || state.drawable.homeWallpaperBackdrop))
                    ScreenBackdropSource.requestFrame(current)
                val sceneNow = android.os.SystemClock.uptimeMillis()
                val popupFresh = if (state.drawable.blurGroup == BLUR_GROUP_HEADS_UP &&
                    GlassSampling.areaOf(current, state.drawable.blurGroup) == GlassSampling.Scene.POPUP_NOTIFICATIONS)
                    ScreenBackdropSource.hasFreshPopupFrame(sceneNow) else null
                val popupFreshnessChanged = popupFresh != lastPopupFresh
                val islandFresh = if (!opaqueIsland && (current.tag == "island-main" || current.tag == "island-sub"))
                    ScreenBackdropSource.currentIslandRenderCapture(state.drawable.maxBackdropAgeMs,
                        current.display?.rotation, recordHold = false) != null else null
                val islandFreshnessChanged = islandFresh != lastIslandFresh
                lastIslandFresh = islandFresh
                lastPopupFresh = popupFresh
                val sceneInterval = if (liveLockCard) LockCardBackdrop.FRAME_INTERVAL_MS else 100L
                // PIN lenses already sample the shared wallpaper. Replaying the
                // complete bouncer for each of ten keys defeats the input cache.
                val sceneChanged = (liveLockCard || sceneSource != null || state.drawable.keyguardContent && !passwordKey) &&
                    sceneNow - lastSceneRefresh >= sceneInterval
                if (sceneChanged) lastSceneRefresh = sceneNow
                // Capture runs independently of redraw. Faster display refreshes
                // must not trigger duplicate blur passes for the same screen frame.
                // Moving/resizing lenses still update on every display frame;
                // normal View invalidations cover content, clipping and parameters.
                current.getLocationOnScreen(frameLocation)
                val version = ScreenBackdropSource.frameVersion
                val nightMode = current.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK
                val themeChanged = state.drawable.followSystemTheme && nightMode != lastNightMode
                if (themeChanged || sceneChanged || popupFreshnessChanged || islandFreshnessChanged || state.drawable.localBackdropOnly || version != lastFrameVersion || frameLocation[0] != lastX ||
                    frameLocation[1] != lastY || current.width != lastWidth ||
                    current.height != lastHeight || current.scaleX != lastScaleX ||
                    current.scaleY != lastScaleY
                ) {
                    current.invalidate()
                    lastFrameVersion = version
                    lastX = frameLocation[0]
                    lastY = frameLocation[1]
                    lastWidth = current.width
                    lastHeight = current.height
                    lastScaleX = current.scaleX
                    lastScaleY = current.scaleY
                    lastNightMode = nightMode
                }
                choreographer.postFrameCallback(this)
            }
        }
        state.frameCallback = callback
        choreographer.postFrameCallback(callback)
    }

    private fun cancelFrames(state: HookState) {
        removePanelFrameState(state)
        if (panelFrameStates.isEmpty() && panelFrameScheduled) {
            choreographer.removeFrameCallback(panelFrameCallback)
            panelFrameScheduled = false
            panelFrameDelayed = false
        }
        state.frameCallback?.let { choreographer.removeFrameCallback(it) }
        state.frameCallback = null
        state.frameScheduled = false
    }

    /** 在宿主 onDraw 回调中绘制透镜，调用方决定是否执行 ROM 绘制。 */
    fun drawOverlay(view: View, canvas: Canvas): Boolean = drawAt(view, canvas)

    /**
     * 在宿主 super.onDraw 之前画同一套透镜（图标/文字随后盖在上面）。
     * 圆形按钮（展开箭头、清除全部 ×）用这个入口，避免玻璃把图标吃掉。
     */
    fun drawUnder(view: View, canvas: Canvas): Boolean = drawAt(view, canvas)

    private fun drawAt(view: View, canvas: Canvas): Boolean {
        val state = states[view] ?: return false
        if (view.context.packageName != "com.bbk.launcher2" && !state.drawable.homeWallpaperBackdrop &&
            ScreenBackdropSource.isUnlockBackdropHeld()) return false
        if (!GlassSampling.isEnabled(view, state.drawable.blurGroup)) return false
        if (!view.isAttachedToWindow || !canvas.isHardwareAccelerated) return false
        if (drawing.get() == true) return false
        // 与背景 Drawable 路径共用同一张帧内登记表：同一宿主每帧只渲染一层玻璃。
        // 背景路径先画时这里直接跳过。
        //
        // ⚠️ 登记必须放在 drawInternal（内部会调 GlassBackdropDrawable.draw）**之后**。
        // draw() 里也会查这张表做去重 —— 如果在这里先登记，drawable 自己的检查会
        // 立刻命中并 `return`，overlay 路径（通知卡片 / 锁屏通知 / 展开箭头等）
        // 就永远画不出玻璃，只剩 ROM 原生磨砂。这正是「锁屏与通知中心退回磨砂」的根因。
        val token = currentFrameToken()
        // An installed background already owns this host. Other recordings in
        // the same vsync still need pixels; a global frame token cannot dedup them.
        if (view.background === state.drawable) return true
        drawing.set(true)
        try {
            val ok = drawInternal(view, canvas, state)
            // Only successful lens output owns this frame. If the backdrop is
            // not ready, let a notification draw its original ROM background.
            if (ok) synchronized(drawnHostsThisFrame) { drawnHostsThisFrame[view] = token }
            return ok
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "glass overlay draw failed for ${view.javaClass.name}", t)
            lensDiag("draw-exception ${view.javaClass.name} ${android.util.Log.getStackTraceString(t)}", failure = true)
            return false
        } finally {
            drawing.set(false)
        }
    }

    private fun drawInternal(view: View, canvas: Canvas, state: HookState): Boolean {
        val save = canvas.save()
        return try {
            // 先对齐 ROM 真实圆角再裁剪，否则这一帧裁剪用的还是 attach 时的旧半径。
            // radiusSync 仅在通知卡片/原子岛这类宿主上被注入。
            runCatching { state.drawable.radiusSync?.invoke() }
            // 裁剪必须用与渲染**同一块**可见区域：内容比宿主高的卡片
            // （mActualHeight > view.height）玻璃要画到宿主之外，
            // 用 view 尺寸裁剪会把多出来的那一段切掉。
            val lockNotification = view.javaClass.simpleName == "NotificationBackgroundView" &&
                GlassSampling.areaOf(view, state.drawable.blurGroup) == GlassSampling.Scene.LOCKSCREEN
            if (!lockNotification) {
                val effective = state.drawable.drawingBounds ?: effectiveBoundsOf(
                    view, view.width, view.height, state.drawable.relaxHeight,
                )
                clipToHostShape(view, canvas, state.cornerRadius, state.shape, effective)
            }
            state.drawable.draw(canvas)
            state.drawable.renderedFrame == frameToken
        } finally {
            canvas.restoreToCount(save)
        }
    }

    fun detach(view: View?) {
        if (view == null) return
        nativeEffects.remove(view)?.layoutListener?.let {
            view.removeOnLayoutChangeListener(it)
        }
        runCatching { view.setRenderEffect(null) }
        val state = states.remove(view)
        if (state == null) {
            // ⚠️ 关键兜底：state 缺失（WeakHashMap 被 GC / 首次 attach 未登记 /
            // 已被摘过一次）时，旧实现直接 `?: return`，**不会还原 background** ——
            // 玻璃 drawable 就永久留在 view.background 上。而
            // `hasGlassBackground(view)` 只看 `view.background is GlassBackdropDrawable`，
            // 于是会判定"仍然挂着玻璃"，下一次 apply 又重新 attach 一块新的，
            // 旧的却永远摘不掉 → 展开态内部 seekbar「越叠越白」且 detach 看似无效。
            //
            // 这里补上还原：只要当前 background 是本适配层的玻璃 drawable 就换回
            // 一个透明 ColorDrawable（构造期拿不到 originalBackground 时的最安全值）。
            if (view.background is GlassBackdropDrawable) {
                runCatching {
                    installing.set(true)
                    view.background = android.graphics.drawable.ColorDrawable(0)
                }.onFailure {
                    android.util.Log.w(TAG, "glass background detach(no-state) failed", it)
                }.also {
                    installing.set(false)
                }
                runCatching { view.invalidate() }
            }
            return
        }
        cancelFrames(state)
        unbindHomePreDraw(state)
        state.attachListener?.let { view.removeOnAttachStateChangeListener(it) }
        state.layoutListener?.let { view.removeOnLayoutChangeListener(it) }
        state.attachListener = null
        state.layoutListener = null
        state.drawable.radiusSync = null
        runCatching {
            installing.set(true)
            if (view.background === state.drawable) {
                view.background = state.originalBackground
            } else if (view.background is GlassBackdropDrawable) {
                // 背景被换成了另一块玻璃 drawable（重挂过一次）时，state.drawable
                // 引用对不上、上面的分支不成立，这里仍要保证不留玻璃。
                view.background = state.originalBackground
            }
        }.onFailure {
            android.util.Log.w(TAG, "glass background detach failed", it)
        }.also {
            installing.set(false)
        }
        state.drawable.release()
    }

    fun detachAll() {
        synchronized(nativeEffects) {
            nativeEffects.values.toList().forEach { state ->
                state.source.get()?.let { view ->
                    state.layoutListener?.let { view.removeOnLayoutChangeListener(it) }
                    runCatching { view.setRenderEffect(null) }
                }
            }
            nativeEffects.clear()
        }
        val list = synchronized(states) { states.values.toList() }
        list.forEach { it.source.get()?.let(::detach) }
        ScreenShaderCache.clear()
        GlassLensRenderer.clearControlEffects()
    }

    fun detachScene(scene: GlassSampling.Scene) {
        if (scene == GlassSampling.Scene.CONTROL) GlassLensRenderer.clearControlEffects()
        val snapshot = synchronized(states) { states.entries.map { it.key to it.value } }
        val hosts = snapshot.filter { GlassSampling.areaOf(it.first, it.second.drawable.blurGroup) == scene }.map { it.first }
        for (host in hosts) runCatching { detach(host) }
        val nativeHosts = synchronized(nativeEffects) { nativeEffects.keys.toList() }
        nativeHosts.filter { GlassSampling.areaOf(it) == scene }.forEach { runCatching { detach(it) } }
        val panels = synchronized(panelBackdropDrawables) { panelBackdropDrawables.keys.toList() }
        panels.filter { GlassSampling.areaOf(it) == scene }.forEach { runCatching { detachPanelBackdrop(it) } }
    }

    fun refresh() {
        synchronized(nativeEffects) {
            nativeEffects.values.toList().forEach {
                runCatching {
                    applyNativeUniforms(it)
                    it.source.get()?.setRenderEffect(it.effect)
                }.onFailure { error -> android.util.Log.w(TAG, "native lens refresh failed", error) }
            }
        }
        synchronized(states) { states.values.toList() }
            .forEach { it.drawable.invalidateSelf() }
    }

    private fun applyNativeUniforms(state: NativeEffectState) {
        val view = state.source.get() ?: return
        configureVivoMaterialShader(view, state.shader, state.cornerRadius)
        state.effect = RenderEffect.createRuntimeShaderEffect(state.shader, "content")
    }

    internal fun configureVivoMaterialShader(
        view: View, shader: RuntimeShader, radius: Float,
        surfaceWidth: Float = view.width.toFloat(), surfaceHeight: Float = view.height.toFloat(),
    ) {
        val w = surfaceWidth.coerceAtLeast(1f)
        val h = surfaceHeight.coerceAtLeast(1f)
        val minDim = minOf(w, h)
        val density = view.resources.displayMetrics.density
        val refPx = ADAPTIVE_REF_DP * density
        val refractCap = ADAPTIVE_REFRACT_RATIO * minDim *
            minOf(1f, minDim / refPx)
        val style = when (stylePreset) {
            0 -> StylePreset(24f, 80f, 1.5f, 0.04f, 120f)
            2 -> StylePreset(72f, 220f, 2.5f, 0.18f, 150f)
            else -> StylePreset(BEVEL_PX, REFRACT_PX, FALLOFF, DISPERSION, 140f)
        }
        val bevel = minOf(style.bevel, minDim * ADAPTIVE_BEVEL_RATIO).coerceAtLeast(2f)
        val refract = minOf(style.refract, refractCap)
        val rim = minOf(RIM_BAND_MAX_PX, minDim * ADAPTIVE_RIM_RATIO).coerceAtLeast(2f)
        val r = radius.coerceAtMost(minDim * 0.5f)
        shader.setFloatUniform("margin", 0f)
        shader.setFloatUniform("viewSize", w, h)
        shader.setFloatUniform("shape1", w / 2f, h / 2f, w / 2f, h / 2f)
        shader.setFloatUniform("radii1", r, r, r, r)
        shader.setFloatUniform("shape1L", w / 2f, h / 2f, w / 2f, h / 2f)
        shader.setFloatUniform("rimSoft", minOf(6f, bevel * 0.12f))
        shader.setFloatUniform("shape2", 0f, 0f, 0f, 0f)
        shader.setFloatUniform("radius2", 0f)
        shader.setFloatUniform("blendK", 0f)
        shader.setFloatUniform("bevel", bevel)
        shader.setFloatUniform("refractPx", refract)
        shader.setFloatUniform("falloff", style.falloff)
        shader.setFloatUniform("refractDir", -1f)
        shader.setFloatUniform("sampleLo", 1f, 1f)
        shader.setFloatUniform("sampleHi", w - 1f, h - 1f)
        shader.setFloatUniform("dispersion", style.dispersion)
        shader.setFloatUniform("lightDir", LIGHT_X, LIGHT_Y)
        shader.setFloatUniform("specStrength", SPEC_STRENGTH)
        shader.setFloatUniform("directionalRim", if (GlassRimSettings.enabled) 1f else 0f)
        shader.setFloatUniform("rimBandMax", rim)
        shader.setFloatUniform("tintColor", 1f, 1f, 1f, if (styleMaterial == 1) 0.04f else TINT_A)
        shader.setFloatUniform("adaptiveTint", if (styleMaterial == 0) 1f else 0f)
        shader.setFloatUniform("materialStrength", 1f)
        shader.setFloatUniform("backdropOpacity", 1f)
        shader.setFloatUniform("glassTint", 0f, 0f, 0f, 0f)
        shader.setFloatUniform("dimAmount", 0f)
        shader.setFloatUniform("highlightProtection", 1f)
        shader.setFloatUniform("transmissionAttenuation", if (styleMaterial == 1) 0.06f else 0.32f)
        shader.setFloatUniform("satFactor", style.saturation / 100f)
        shader.setFloatUniform("press", 0f)
        shader.setFloatUniform("touchPos", 0f, 0f)
        shader.setFloatUniform("touchAmp", 0f)
    }

    private class GlassBackdropDrawable(
        source: View,
        var cornerRadius: Float,
        private val shape: Int,
        var fallback: Drawable?,
    ) : Drawable() {
        private val source = WeakReference(source)
        val renderer = GlassLensRenderer()
        private var backdropRef = WeakReference<View>(null)

        /**
         * 本 drawable 上一次真正渲染所用的**全局帧序号**（见 [frameToken]）。
         *
         * ⚠️ 这里**绝不能**用 `SystemClock.uptimeMillis() / 16` 之类的分桶去重：
         * 时间分桶与 Choreographer 帧边界不同步，两次绘制有时落进同一桶
         * （被误判为重复而跳过 → 该帧不画，用户看到「前几秒闪屏」），
         * 有时落进相邻桶（去重失效 → 仍叠加）。必须用帧回调驱动的稳定序号。
         */
        private var lastDrawFrame = -1L

        /** Only a successfully submitted lens frame can replace the ROM fill. */
        var renderedFrame = -1L
            private set
        var shadeDrawAwaitingSample = false

        /**
         * 由 [attachInternal] 注入：每次绘制前把圆角/几何同步到宿主当前真实值。
         * 见 [syncRomRadius] —— 解决 ROM 在 attach 之后才下发圆角导致的
         * 「玻璃圆角 ≠ 卡片圆角」错位。
         */
        var radiusSync: (() -> Unit)? = null
        var gestureBackdrop: GlassLensRenderer.ScreenBackdrop? = null
        var gestureLocation: IntArray? = null
        var widgetScreenTransform = false
        var qsDetailSliderScreenTransform = false

        /**
         * 悬浮弹窗（heads-up）专用：放宽 `mActualHeight` 对玻璃高度的约束。
         * 见 [effectiveBoundsOf] 的 relaxHeight 说明。
         * 通知中心的卡片必须保持 false。
         */
        var relaxHeight: Boolean = false

        /**
         * 模糊分组：0 = 面板场景（跟随面板磨砂）；1 = 悬浮弹窗；2 = 侧边栏。
         *
         * 用户要求弹窗与侧边栏各自有**独立**的磨砂调节（2026-10-05 23:3x/23:4x）。
         * 见 [HookGlassController.BLUR_GROUP_PANEL] 等常量。
         */
        @Volatile
        var blurGroup: Int = BLUR_GROUP_PANEL
        var notificationMusicCard: Boolean = false
        var controlCenterMusicCard: Boolean = false
        var fullLockscreenScene = false
        var keyguardContent = false

        /**
         * **宽扁宿主**的折射增强开关（原子岛专用，2026-10-06）。
         *
         * ⭐ 为什么需要：原子岛胶囊是 483x112（宽高比 4.3:1），短边只有 112px，
         * 而折射的自适应上限是按**短边**算的：
         *   `refract = 0.7 * minDim * max(0.75, minDim/refPx)` → 只有 **58px**
         *   `bevel   = min(48, minDim * 0.3)`                  → 只有 **33px**
         * 而剖面只铺在距边缘 `bevel` 的范围内 ⇒ 竖直方向上下各 33px 之外、
         * 水平方向左右各 33px 之外**都没有弯折**，中间大片是平的
         * ⇒ 观感就是「平玻璃、只有边缘一圈有效果」，与磁贴/卡片完全不一致 ✗
         * （磁贴短边 443 ⇒ `refract = min(160, 310) = 160px`，位移大得多，所以看着液态 ✓）
         *
         * 开启后按**短边**放宽上限：位移上限 = 短边 × [ISLAND_REFRACT_RATIO]，
         * 剖面宽度 = 短边 × [ISLAND_BEVEL_RATIO]（上限 [ISLAND_BEVEL_MAX_PX]）✓
         */
        @Volatile
        var lensBoost: Boolean = false

        var materialStrength: Float = 1f
        var islandFrost: Boolean = false
        var distributedEdgeRefraction: Boolean = false
        var drawingBounds: android.graphics.Rect? = null
        var backdropBlurOverride: Float? = null
        var bodyTintScale: Float = 1f
        var bodyBackdropOpacity: Float = 1f
        var followSystemTheme = false

        var backdropGraceUntil: Long = 0L
        var localBackdropOnly = false
        var sceneBackdrop: java.lang.ref.WeakReference<View>? = null
        var bitmapBackdrop: GlassLensRenderer.ScreenBackdrop? = null
        var homeWallpaperBackdrop = false
        var homeRecordingRepairPending = false
        var stableLauncherSceneViewport = false
        var launcherSceneBackdrop = false
        var maxBackdropAgeMs: Long = 500L
        private var lastShapeDiagnosticAt = -5000L
        private var wasKeyguardScene = false
        private var keyguardSceneStartedAt = 0L

        var intrinsicFromHost: Boolean = true
        var drawEveryRecording: Boolean = true
        var transitionClipSource: WeakReference<View>? = null
        var transitionPathOwner: WeakReference<Any>? = null
        var transitionPathField: java.lang.reflect.Field? = null
        var transitionRadiusField: java.lang.reflect.Field? = null

        private class TransitionGeometry {
            var path: android.graphics.Path? = null
            val bounds = android.graphics.Rect()
            var radius: Float = 0f
            var offsetX: Float = 0f
            var offsetY: Float = 0f
        }

        private val transitionGeometryScratch = TransitionGeometry()
        private val transitionPathBoundsScratch = android.graphics.RectF()
        private val transitionHostLocation = IntArray(2)
        private val transitionCoverLocation = IntArray(2)

        /** Path and radius are mutated by the ROM on each transition frame. */
        private fun transitionGeometry(host: View): TransitionGeometry? {
            return runCatching {
                val cover = transitionClipSource?.get() ?: return null
                // A hidden/reparented transition cover retains its last ROM Path.
                // It must not draw a stale card at the old screen coordinates.
                if (!cover.isAttachedToWindow || !cover.isShown || cover.alpha <= 0f ||
                    cover.rootView !== host.rootView || cover.width <= 0 || cover.height <= 0) return null
                val pathOwner = transitionPathOwner?.let { it.get() ?: return null } ?: cover
                val path = transitionPathField?.get(pathOwner) as? android.graphics.Path ?: return null
                if (path.isEmpty) return null
                val pathBounds = transitionPathBoundsScratch
                path.computeBounds(pathBounds, true)
                if (pathBounds.isEmpty) return null
                host.getLocationOnScreen(transitionHostLocation)
                cover.getLocationOnScreen(transitionCoverLocation)
                val dx = (transitionCoverLocation[0] - transitionHostLocation[0]).toFloat()
                val dy = (transitionCoverLocation[1] - transitionHostLocation[1]).toFloat()
                val bounds = transitionGeometryScratch.bounds
                bounds.set(
                    kotlin.math.floor(pathBounds.left + dx).toInt().coerceAtLeast(0),
                    kotlin.math.floor(pathBounds.top + dy).toInt().coerceAtLeast(0),
                    kotlin.math.ceil(pathBounds.right + dx).toInt().coerceAtMost(host.width),
                    kotlin.math.ceil(pathBounds.bottom + dy).toInt().coerceAtMost(host.height),
                )
                if (bounds.isEmpty) return null
                transitionGeometryScratch.path = path
                transitionGeometryScratch.radius =
                    (transitionRadiusField?.get(cover) as? Number)?.toFloat()
                        ?.takeIf { it.isFinite() && it >= 0f } ?: cornerRadius
                transitionGeometryScratch.offsetX = dx
                transitionGeometryScratch.offsetY = dy
                transitionGeometryScratch
            }.getOrNull()
        }

        private fun clipTransitionPath(canvas: Canvas, geometry: TransitionGeometry) {
            val path = geometry.path ?: return
            canvas.translate(geometry.offsetX, geometry.offsetY)
            canvas.clipPath(path)
            canvas.translate(-geometry.offsetX, -geometry.offsetY)
        }

        /**
         * 瞬时失败时不画回 ROM 的原始材质（磨砂/实色）。
         *
         * 旧实现会在"从未画出过玻璃"时 fallback 到 ROM 原始背景，于是设备互联卡
         * 在首次展开 / SystemUI 重启后、屏幕帧还没就绪的那一帧会先闪一次 ROM 的
         * 磨砂材质（用户看到的"第一次开启就是磨砂效果"）。这张卡既然已经被接管为
         * 液态玻璃，就不该再出现上一代效果：跳过这一帧，下一帧屏幕帧就绪即为玻璃。
         * 宿主被整体移除时由 detach() 恢复原始背景。
         */
        private val fallbackPaint = android.graphics.Paint().apply {
            isAntiAlias = true
            color = 0x1FFFFFFF
        }
        private val homeFallbackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val homeFallbackMatrix = android.graphics.Matrix()
        private val homeFallbackLocation = IntArray(2)
        private var homeFallbackBitmap: android.graphics.Bitmap? = null
        private var homeFallbackShader: android.graphics.BitmapShader? = null

        private fun fallbackFrame(canvas: Canvas) {
            // ⚠️ 渲染失败时画一层**中性淡面**，不要空实现。
            //
            // 原实现刻意什么都不画（避免玻璃接管后仍闪出旧的磨砂效果），
            // 但那**只有在「ROM 材质仍然保留」时才安全**。
            // 上层 `hookMaterialTagger` 会抑制已接管宿主的 ROM 材质，
            // 此时「玻璃没画 + ROM 材质被抑制」= **整张卡全透明**，
            // 直接透出桌面内容（实机：控制中心磁贴看起来"尺寸不适配"，
            // 实际是透明的）。
            //
            // 这里画一层很淡的中性面，保证任何失败路径下都不会出现透明卡片；
            // 它**不是 ROM 原始材质**，所以不会引入「旧磨砂闪一下」的问题。
            val src = source.get() ?: return
            // A white fallback stacks with the ROM's initial lock-screen material
            // during a reload. Use a neutral dark body while its wallpaper warms.
            fallbackPaint.color = when {
                src.tag == "island-main" || src.tag == "island-sub" -> 0x66000000
                !homeWallpaperBackdrop && src.context.packageName != "com.bbk.launcher2" &&
                    (blurGroup == BLUR_GROUP_KEYGUARD || ScreenBackdropSource.requiresLockWallpaper()) -> 0x18202020
                else -> 0x1FFFFFFF
            }
            UnlockTrace.event("fallback:${src.javaClass.simpleName}", {
                "kind=neutralFill color=${Integer.toHexString(fallbackPaint.color)} hardware=${canvas.isHardwareAccelerated} alpha=${src.alpha} shown=${src.isShown} ${ScreenBackdropSource.diagnosticState()}"
            })
            val w = src.width.toFloat()
            val h = src.height.toFloat()
            if (w <= 0f || h <= 0f) return
            val transition = transitionGeometry(src)
            if (transitionClipSource != null && transition == null) return
            val bounds = transition?.bounds ?: drawingBounds
            val left = bounds?.left?.toFloat() ?: 0f
            val top = bounds?.top?.toFloat() ?: 0f
            val right = bounds?.right?.toFloat() ?: w
            val bottom = bounds?.bottom?.toFloat() ?: h
            val r = minOf(transition?.radius ?: cornerRadius, minOf(right - left, bottom - top) * 0.5f)
                .coerceAtLeast(0f)
            val save = canvas.save()
            if (transition != null) clipTransitionPath(canvas, transition)
            val home = (homeWallpaperBackdrop || src.context.packageName == "com.bbk.launcher2") &&
                !BackdropCapture.capturingLauncherScene
            // Keep validated wallpaper visible if a fast page transition loses
            // one shader recording. Never substitute an opaque native material.
            val wallpaper = if (home) ScreenBackdropSource.homeWallpaperCapture(src)?.bitmap else null
            if (wallpaper != null && !wallpaper.isRecycled) {
                if (homeFallbackBitmap !== wallpaper || homeFallbackShader == null) {
                    homeFallbackBitmap = wallpaper
                    homeFallbackShader = android.graphics.BitmapShader(wallpaper,
                        android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
                    homeFallbackPaint.shader = homeFallbackShader
                }
                src.getLocationOnScreen(homeFallbackLocation)
                val scale = src.resources.displayMetrics.widthPixels.toFloat() / wallpaper.width
                homeFallbackMatrix.setScale(scale, scale)
                homeFallbackMatrix.postTranslate(-homeFallbackLocation[0].toFloat(), -homeFallbackLocation[1].toFloat())
                homeFallbackShader?.setLocalMatrix(homeFallbackMatrix)
                canvas.drawRoundRect(left, top, right, bottom, r, r, homeFallbackPaint)
            } else canvas.drawRoundRect(left, top, right, bottom, r, r, fallbackPaint)
            canvas.restoreToCount(save)
        }

        private val canvasNightGetter by lazy {
            runCatching { Canvas::class.java.getMethod("getNightMode") }.getOrNull()
        }
        private val canvasNightSetter by lazy {
            runCatching { Canvas::class.java.getMethod("setNightMode", Int::class.javaPrimitiveType) }.getOrNull()
        }
        private var recordingLens = false

        override fun draw(canvas: Canvas) {
            val host = source.get() ?: return
            if ((host.tag == "island-main" || host.tag == "island-sub") &&
                materialStrength >= 1f && !islandFrost) {
                // Scope-excluded native black body: keep the mounted contour but
                // do not capture/blur a screen image that will be fully obscured.
                canvas.drawColor(android.graphics.Color.BLACK)
                return
            }
            // Native global-search transitions may re-record the desktop in a
            // hardware canvas. Never submit this lens's active RenderNode again.
            if (recordingLens) { fallbackFrame(canvas); return }
            // OEM theme/force-dark conversion must not invert the already
            // rendered lens a second time. Scope this to the background draw;
            // restore the canvas before the ROM draws labels and active icons.
            recordingLens = true
            var originalNight: Int? = null
            try {
                val lockCard = (!homeWallpaperBackdrop && host.context.packageName != "com.bbk.launcher2") &&
                    (blurGroup == BLUR_GROUP_KEYGUARD || ScreenBackdropSource.requiresLockWallpaper())
                // Use the scene for this draw only so recycled rows still resolve live.
                val scene = GlassSampling.areaOf(host, blurGroup)
                if (lockCard || scene == GlassSampling.Scene.CONTROL) {
                    originalNight = runCatching { canvasNightGetter?.invoke(canvas) as? Int }.getOrNull()
                    if (originalNight != null) runCatching { canvasNightSetter?.invoke(canvas, 0) }
                }
                drawFrame(canvas, host, scene)
            } finally {
                if (originalNight != null) runCatching { canvasNightSetter?.invoke(canvas, originalNight) }
                recordingLens = false
            }
        }

        private fun drawFrame(canvas: Canvas, host: View, scene: GlassSampling.Scene) {
            if (!CardPerformanceAudit.enabled(host)) { drawFrameMeasured(canvas, host, scene); return }
            val key = CardPerformanceAudit.key(host)
            if (CardPerformanceAudit.skip(key)) return
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            android.os.Trace.beginSection("LV.card." + key)
            try { drawFrameMeasured(canvas, host, scene) }
            finally {
                android.os.Trace.endSection()
                CardPerformanceAudit.record(key, android.os.SystemClock.elapsedRealtimeNanos() - started, host)
            }
        }

        private fun drawFrameMeasured(canvas: Canvas, src: View, samplingScene: GlassSampling.Scene) {
            // Do not replace a departing lock surface with a cached lens or a
            // neutral fallback flash. Overlay callers can draw native content.
            if (src.context.packageName != "com.bbk.launcher2" && !homeWallpaperBackdrop &&
                ScreenBackdropSource.isUnlockBackdropHeld()) { renderedFrame = -1L; return }
            if (!GlassSampling.enabled(samplingScene)) return
            // QS grids retain rows below their scroll viewport. Reject them
            // before geometry lookup, backdrop resolution or effect recording.
            if (canvas.isHardwareAccelerated && src.width > 0 && src.height > 0 &&
                canvas.quickReject(0f, 0f, src.width.toFloat(), src.height.toFloat())) return
            val shadeCard = samplingScene == GlassSampling.Scene.CONTROL || samplingScene == GlassSampling.Scene.NOTIFICATIONS
            if (shadeCard) shadeDrawSceneReuses++
            if (canvas.isHardwareAccelerated && panelFrameDelayed &&
                (shadeCard || controlCenterMusicCard) &&
                src.isAttachedToWindow && src.isShown && src.alpha > 0f &&
                states[src]?.let { it.drawable === this && panelFrameStates.contains(it) } == true) {
                wakePanelFrames()
            }
            val liveLockCard = samplingScene == GlassSampling.Scene.LOCKSCREEN
            GlassSampling.noteVisible(src, samplingScene)
            val keyguardScene = (!homeWallpaperBackdrop && src.context.packageName != "com.bbk.launcher2") &&
                (blurGroup == BLUR_GROUP_KEYGUARD || ScreenBackdropSource.requiresLockWallpaper())
            val sceneNow = android.os.SystemClock.uptimeMillis()
            if (keyguardScene && !wasKeyguardScene) keyguardSceneStartedAt = sceneNow
            wasKeyguardScene = keyguardScene
            // Reload creates all lock-screen lenses before the new wallpaper
            // and native material teardown have settled. Do not composite a
            // speculative bright lens during this bounded cold-start interval.
            if (keyguardScene && !liveLockCard && sceneBackdrop?.get() == null && sceneNow - keyguardSceneStartedAt < 120L) {
                ScreenBackdropSource.requestFrame()
                fallbackFrame(canvas)
                src.postInvalidateOnAnimation()
                return
            }
            val launcherHost = (homeWallpaperBackdrop || src.context.packageName == "com.bbk.launcher2")
            if (launcherHost && BackdropCapture.capturingLauncherScene) {
                // Software scene snapshots do not replace the hardware list.
                if (canvas.isHardwareAccelerated) homeRecordingRepairPending = true
                fallbackFrame(canvas)
                return
            }
            // Software drag-cache recording is independent of the screen frame.
            // Never consume the hardware frame token or submit RenderNodes here.
            if (!canvas.isHardwareAccelerated) {
                // Launcher records icons into a software drag bitmap. Baking the
                // ROM fallback here covers the live lens on the moving DragView.
                // Keep only foreground icons; DragView owns its own live glass.
                if (followSystemTheme) return
                fallback?.let {
                    it.bounds = bounds
                    it.draw(canvas)
                }
                return
            }
            // ---- 帧内去重（稳定帧序号） ----
            //
            // 实测（diag `draw-multi 3/tick`）：同一个 GlassBackdropDrawable 实例
            // 在同一帧内会被绘制 2~3 次。玻璃是**半透明**的，每叠一次就多加
            // 一层白，视觉上就是「一层层渲染叠加、越叠越白」。
            //
            // 重复来源是 ROM 的 View 结构：这些宿主（VivoVolumeSeekbar /
            // VivoVolumeFrameLayout / VivoVolumeScaleFrameForNew）在窗口动画/
            // 材质更新期间会被父容器多次绘制，而 background 每次都会被重画。
            //
            // 帧序号由按需安排的 Choreographer 回调推进，
            // 与合成帧一一对应：同一帧内无论被调多少次都只渲染第一次，
            // 下一帧序号变化后自然恢复渲染。
            val frameToken = currentFrameToken()
            val lockNotification = liveLockCard && src.javaClass.simpleName == "NotificationBackgroundView"
            val deduplicate = !lockNotification && (!drawEveryRecording || keyguardScene)
            if (frameToken == lastDrawFrame && deduplicate) {
                // Do not re-composite a translucent lens in the same frame.
                // Its successful result is tracked separately by renderedFrame.
                return
            }
            // 同一帧内该宿主是否已由**另一条玻璃路径**画过。
            // 只有 View 背景 Drawable 路径会走到这里；onDraw overlay 路径在
            // drawAt() 里做同样的登记，两条路径共用这张表，因此同一宿主
            // 每帧最多输出一层玻璃。
            synchronized(drawnHostsThisFrame) {
                if (drawnHostsThisFrame[src] == frameToken && deduplicate) return
            }
            if (drawEveryRecording && lastDrawFrame == frameToken && glassDiag) {
                lensDiag("layout-rerecord ${src.javaClass.simpleName}${src.width}x${src.height}")
            }
            lastDrawFrame = frameToken
            if (lockNotification) renderedFrame = -1L
            // 绘制期几何对齐：ROM 可能在 attach 之后才下发真实圆角，
            // 每帧同步一次，保证玻璃圆角始终等于卡片圆角。
            runCatching { radiusSync?.invoke() }
            val srcTag = if (glassDiag) src.javaClass.simpleName + src.width + "x" + src.height else null
            if (!canvas.isHardwareAccelerated || !src.isAttachedToWindow) {
                if (srcTag != null) lensDiag("draw-skip $srcTag hw=${canvas.isHardwareAccelerated} att=${src.isAttachedToWindow}")
                fallbackFrame(canvas)
                return
            }
            val source = src
            val sceneSource = sceneBackdrop?.get()?.takeIf { it.isAttachedToWindow && it.isShown }
            if (keyguardScene && !liveLockCard && sceneSource == null && screenBackdrop() == null) {
                // Never fall back to recording the shade/keyguard tree: it contains
                // other liquid lenses, which feed their own pixels into the next frame.
                ScreenBackdropSource.requestFrame()
                fallbackFrame(canvas)
                return
            }
            val w = source.width
            val h = source.height
            if (w <= 0 || h <= 0) {
                if (srcTag != null) lensDiag("draw-skip $srcTag zero-size")
                fallbackFrame(canvas)
                return
            }
            val livePopup = blurGroup == BLUR_GROUP_HEADS_UP && samplingScene == GlassSampling.Scene.POPUP_NOTIFICATIONS
            val capturedBackdrop = if (liveLockCard) null
            else if (samplingScene == GlassSampling.Scene.ISLAND) {
                screenBackdrop() ?: run { fallbackFrame(canvas); return }
            } else if (livePopup) screenBackdrop(livePopup = true)
            else bitmapBackdrop?.takeUnless { it.bitmap.isRecycled }
                // A Home dialog lives in another window: wallpaper plus its explicit
                // launcher scene are both required. Other scene backdrops stay opaque.
                ?: if (sceneSource != null && !homeWallpaperBackdrop) null
                else if (keyguardScene || (homeWallpaperBackdrop || source.context.packageName == "com.bbk.launcher2")) screenBackdrop()
                else if (localBackdropOnly) null else gestureBackdrop ?: screenBackdrop(
                    // The retained RemoteViews lens can have the provider's context.
                    // Its explicit QS music marker identifies the shade capture path.
                    shade = shadeCard || controlCenterMusicCard ||
                        samplingScene == GlassSampling.Scene.MUSIC && source.context.packageName == "com.android.systemui",
                    panelScene = samplingScene.takeIf { shadeCard },
                    trackShadeDraw = controlCenterMusicCard,
                )
            // A compositor frame already contains the background. Looking for
            // sibling views here is wasted work, especially for scrolling grids
            // whose fallback root can never pass the sibling-cache predicate.
            // In immersive music mode the AlbumBlurView-only reconstruction can
            // submit an empty input while reporting a successful lens. Replay the
            // actual layers behind the player, just as for the notification below it.
            val parent = (if (liveLockCard) source.rootView
                else sceneSource ?: if (capturedBackdrop != null || localBackdropOnly || followSystemTheme)
                source.rootView else resolveBackdrop(source)) ?: run {
                if (srcTag != null) lensDiag("draw-skip $srcTag no-backdrop")
                fallbackFrame(canvas)
                return
            }
            // 通知卡片折叠时宿主仍是展开高度，真正可见的是 mActualHeight
            // 那一段；玻璃的几何、圆角、斜面都必须按这块可见区域算。
            val transition = if (lockNotification) null else transitionGeometry(source)
            if (!lockNotification && transitionClipSource != null && transition == null) return
            val effective = if (lockNotification) lockNotificationBounds(source, w, h) ?: return
                else transition?.bounds ?: drawingBounds ?: effectiveBoundsOf(source, w, h, relaxHeight)
            val gw = effective?.width() ?: w
            val gh = effective?.height() ?: h
            if (gw <= 0 || gh <= 0) return
            val minDim = minOf(gw.toFloat(), gh.toFloat())
            val density = source.resources.displayMetrics.density
            val refPx = ADAPTIVE_REF_DP * density
            // 折射强度上限。
            //
            // 旧实现 = REFRACT_RATIO * minDim * (minDim / refPx)，短边越小衰减越快：
            // 音量竖条短边只有 140px，refPx=385，于是 refract 只有
            // 0.7 * 140 * 0.3636 ≈ 35.6px —— 折射几乎看不出来，玻璃退化成
            // 一层"灰白膜"（实机 _v10_crop.png），与通知中心（270 短边 → refract 160）
            // 的液态观感完全对不上。
            //
            // 窄长条（如音量/亮度竖条）需要**和宽卡片同样强的边缘折射**才像液态玻璃。
            // 这里给短边一个小下限：缩放系数不再低于 0.75，即
            //   refractCap >= 0.7 * minDim * 0.75 ≈ 0.525 * minDim
            // 140px 短边 → 至少 73.5px 折射；配合 bevel 42px，边缘就有明显的
            // 透镜弯折和高光，玻璃不再是灰白膜。
            val boost = lensBoost
            // 主岛/侧岛在收起时为胶囊或圆，展开后变为圆角卡片。
            // 按真实圆角连续混合两套剖面，避免展开卡片仍套用胶囊的宽剖面。
            val capsuleWeight = if (boost) {
                (cornerRadius / (minDim * 0.5f).coerceAtLeast(1f)).coerceIn(0f, 1f)
            } else 0f
            val normalScale = minOf(1f, minDim / refPx).coerceAtLeast(0.75f)
            val scale = normalScale + (1f - normalScale) * capsuleWeight
            val refractCap = if (!boost) standardCardRefractionCap(minDim, density) else
                minDim * scale * (ADAPTIVE_REFRACT_RATIO +
                    (ISLAND_REFRACT_RATIO - ADAPTIVE_REFRACT_RATIO) * capsuleWeight)
            val style = when (stylePreset) {
                0 -> StylePreset(24f, 80f, 1.5f, 0.04f, 120f)
                2 -> StylePreset(72f, 220f, 2.5f, 0.18f, 150f)
                else -> StylePreset(BEVEL_PX, REFRACT_PX, FALLOFF, DISPERSION, 140f)
            }
            // 宽扁宿主（原子岛）放宽剖面宽度上限：默认受 `style.bevel` 钳制，
            // 短边 112 只能拿到 33px 剖面 ⇒ 中间大片没有弯折，看着是平玻璃 ✗
            val bevelCap = style.bevel +
                (maxOf(style.bevel, ISLAND_BEVEL_MAX_PX) - style.bevel) * capsuleWeight
            val bevelRatio = ADAPTIVE_BEVEL_RATIO +
                (ISLAND_BEVEL_RATIO - ADAPTIVE_BEVEL_RATIO) * capsuleWeight
            val bevel = if (distributedEdgeRefraction) {
                // Follow the card size; keep the center flat and the corner profile bounded.
                minOf(minDim * 0.12f, maxOf(bevelCap, cornerRadius)).coerceAtLeast(2f)
            } else minOf(bevelCap, minDim * bevelRatio).coerceAtLeast(2f)
            // Card lenses retain their liquid refraction in every surface group.
            // Full-screen shade shrink is controlled separately by the ROM
            // background owner's setMaterialScale hook, not by flattening cards.
            // Use the scene already resolved for this draw, including host-window
            // evidence and lockscreen exclusion. A second global query can disagree
            // with sampling and silently replace zero notification blur with 2px.
            val activeHeadsUp = livePopup
            // Use the existing cached scene classification, including lockscreen
            // and heads-up boundaries; never overwrite per-host secondary panels.
            val centerPackage = source.context.packageName
            val centerCardBlur = when {
                activeHeadsUp || samplingScene == GlassSampling.Scene.LOCKSCREEN -> null
                qsDetailSliderScreenTransform -> controlCardBlurPx
                CenterCardBlurScope.usesNotificationBlur(samplingScene.id, notificationMusicCard) -> notificationCardBlurPx
                CenterCardBlurScope.usesControlBlur(samplingScene.id, centerPackage) -> controlCardBlurPx
                else -> null
            }
            val refract = if (distributedEdgeRefraction) {
                // For the quadratic bevel profile, displacement derivative is
                // bounded by 2 * refract / bevel. Keep it below one so the
                // background cannot fold back into a thin mirrored stripe.
                minOf(style.refract, refractCap, bevel * 0.45f)
            } else minOf(style.refract, refractCap)
            val rimBandMax = minOf(RIM_BAND_MAX_PX, minDim * ADAPTIVE_RIM_RATIO).coerceAtLeast(2f)
            // 圆角按宿主传入值走，不再用「短边一半」钳制。
            //
            // 旧实现这里 coerceAtMost(minDim * 0.5f)：音量/亮度/专注这些卡片
            // 短边只有 188，188/2 = 94，于是 ROM 下发的真实圆角 104 被压成 94，
            // 渲染出来就是"两头全圆的胶囊"，和 WiFi/震动磁贴的圆角矩形对不上
            // （实机截图 z_vol.png / z_wifi.png 对比可复现）。
            // 宿主传入的 cornerRadius 已经是 ROM 真值，直接采用。
            val radius = (transition?.radius ?: cornerRadius).coerceAtLeast(0f)
            // 圆形图标按钮：形状本身收成圆（半径跟宿主内边距走），
            // 而不是一个半径较小的圆角矩形。
            // 圆形/胶囊按钮：形状本身收成圆（半径跟宿主实际尺寸走），
            // 而不是一个半径较小的圆角矩形。
            val isCircle = shape == SHAPE_CIRCLE
            val shapeHW = if (isCircle) radius else gw / 2f
            val shapeHH = if (isCircle) radius else gh / 2f
            val systemDark = followSystemTheme &&
                (source.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val themeChannel = if (systemDark) 20 else 255
            val params = GlassLensRenderer.LensParams(
                // ⭐ 玻璃自身的背景模糊（2026-10-05 22:3x 用户需求）：
                // 卡片折射的应当是**磨砂后的面板背景**，而不是永远清晰的桌面壁纸。
                // 由宿主按「背景磨砂强度」注入（见 setBackdropBlur）。
                //
                // ⚠️ 弹窗例外（23:0x 实测）：`blurGroup=1` 只表示「可能是 heads-up 宿主」，
                // **还必须实时确认此刻确有弹窗** —— 否则会把通知卡片在通知中心里的
                // 磨砂折射也一起关掉 ✗；且 30px 逐帧模糊代价高，弹窗必须用小半径 ✗
                // ⭐ 侧边栏（`blurGroup=2`）用**自己**的 `sidebarBlurPx` ✓
                blurRadius = backdropBlurOverride ?: centerCardBlur ?: when (blurGroup) {
                    BLUR_GROUP_HEADS_UP ->
                        if (activeHeadsUp) {
                            headsUpBlurPx
                        } else {
                            backdropBlurPx
                        }
                    BLUR_GROUP_SIDEBAR -> sidebarBlurPx
                    BLUR_GROUP_KEYGUARD -> keyguardBlurPx
                    else -> backdropBlurPx
                }.let {
                    // Shade and in-shade notification lenses use the radius
                    // injected by the panel blur slider in BOTH materials.
                    // Clear changes tint/transmission, not backdrop sharpness.
                    if (boost && backdropBlurOverride == null) maxOf(it, ISLAND_BLUR_MIN_PX) else it
                },
                shape1CX = gw / 2f, shape1CY = gh / 2f,
                shape1HW = shapeHW, shape1HH = shapeHH,
                radius1TL = radius, radius1TR = radius,
                radius1BR = radius, radius1BL = radius,
                lens1CX = gw / 2f, lens1CY = gh / 2f,
                lens1HW = gw / 2f, lens1HH = gh / 2f,
                rimSoft = minOf(6f, bevel * 0.12f),
                shape2CX = 0f, shape2CY = 0f, shape2HW = 0f, shape2HH = 0f,
                radius2 = 0f, blendK = 0f, bevel = bevel, refract = if (islandFrost) 0f else refract,
                falloff = if (distributedEdgeRefraction) 0f else style.falloff,
                outward = stylePreset == 2, rimBandMax = rimBandMax,
                dispersion = if (islandFrost) 0f else style.dispersion, lightX = LIGHT_X, lightY = LIGHT_Y,
                spec = if (islandFrost) 0f else SPEC_STRENGTH,
                tint = Color.argb(
                    ((if (followSystemTheme) { if (systemDark) 0.06f else 0.025f }
                        else if (blurGroup == BLUR_GROUP_SIDEBAR) 0f
                        else if (blurGroup == BLUR_GROUP_KEYGUARD) KEYGUARD_KEY_TINT_A
                        else if (styleMaterial == 1) 0.04f else TINT_A) * bodyTintScale * 255f).toInt(),
                    themeChannel, themeChannel, themeChannel,
                ),
                adaptiveTint = !followSystemTheme && styleMaterial == 0 && blurGroup != BLUR_GROUP_KEYGUARD &&
                    blurGroup != BLUR_GROUP_SIDEBAR,
                glassTint = Color.TRANSPARENT,
                dim = 0f,
                saturation = style.saturation, press = 0f,
                touchX = 0f, touchY = 0f, touchAmp = 0f,
                highlightProtection = 1f,
                transmissionAttenuation = if (followSystemTheme || keyguardScene) 0f
                    else if (blurGroup == BLUR_GROUP_SIDEBAR) 0f
                    else if (styleMaterial == 1) 0.06f else 0.32f,
                materialStrength = materialStrength,
                backdropOpacity = bodyBackdropOpacity,
                bottomEdgeSoftening = if (distributedEdgeRefraction) 1f else 0f,
                includeLocalScene = launcherSceneBackdrop || keyguardContent && samplingScene != GlassSampling.Scene.PASSWORD_KEYS,
                samplingScale = GlassSampling.scale(samplingScene),
            )
            val margin = (refract + 16f).toInt().coerceIn(8, 220)
            // 必须有真实屏幕帧才画透镜：没有帧时 view-tree 录制会采到卡片自己的
            // 深色背景，渲染出来就是黑块（"突然变黑/只渲染一瞬间"）。这时宁可
            // 回退 ROM 原始背景，也不要留下黑色矩形。
            // A launcher lens must never consume a display/gesture snapshot:
            // global search can put already refracted folders into that snapshot.
            val frame = capturedBackdrop
            if (frame == null && !liveLockCard && (livePopup || sceneSource == null &&
                (keyguardScene || !localBackdropOnly || homeWallpaperBackdrop || source.context.packageName == "com.bbk.launcher2"))) {
                if (srcTag != null) lensDiag("draw-noframe $srcTag")
                fallbackFrame(canvas)
                return
            }
            val save = canvas.save()
            if (transition != null) {
                clipTransitionPath(canvas, transition)
            } else {
                clipToHostShape(source, canvas, radius, shape, effective)
            }
            // TEMP-DIAG（2026-10-05）：把「画布裁剪区 + 这个 drawable 是否真的是
            // 该 View 的 background + 宿主可见性/透明度」一起落盘。
            //
            // 动机：音乐卡实测「玻璃是不透明的、`lens` 行也在，但画面里完全看不到它」，
            // 而同一时刻卡片是一块 **标准差仅 4.2 的平色板**（不是模糊）。
            // 所以要么它没被画、要么被裁掉了 —— 这两条信息能直接分开。
            val diagnosticNow = android.os.SystemClock.uptimeMillis()
            if (glassDiag && diagnosticNow - lastShapeDiagnosticAt >= 5000L) {
                lastShapeDiagnosticAt = diagnosticNow
                lensDiag(
                "shape=${gw}x$gh view=${w}x$h margin=$margin " +
                    "tag=${source.tag} " +
                    "r=${radius.toInt()} bevel=${bevel.toInt()} refract=${refract.toInt()} " +
                    "blur=${params.blurRadius} material=$styleMaterial preset=$stylePreset " +
                    "cardBlurPolicy=host-scene-v1 scene=${samplingScene.id} activeHeadsUp=$activeHeadsUp " +
                    "notificationBlur=$notificationCardBlurPx controlBlur=$controlCardBlurPx override=$backdropBlurOverride " +
                    "cls=${source.javaClass.simpleName} " +
                    "clip=${canvas.clipBounds.toShortString()} " +
                    "bgSelf=${source.background === this} " +
                    "a=${source.alpha} vis=${source.visibility}",
            )
            }
            val ok = try {
                renderer.draw(canvas, source, parent, params,
                    margin, frame, effective, if (livePopup || liveLockCard) null else gestureLocation,
                    // Notification rows and heads-up surfaces use the same screen
                    // capture as QS; large blur must use the reduced input too.
                    downsampleBlur = !localBackdropOnly,
                    followScreenTransform = widgetScreenTransform || qsDetailSliderScreenTransform,
                    keepScreenBlurRadius = qsDetailSliderScreenTransform,
                    lockCardScene = liveLockCard,
                    controlCard = samplingScene == GlassSampling.Scene.CONTROL,
                    notificationCard = samplingScene == GlassSampling.Scene.NOTIFICATIONS && !livePopup && !liveLockCard)
            } catch (t: Throwable) {
                lensDiag("renderer-exception ${t.javaClass.simpleName}: ${t.message}", failure = true)
                renderer.recoverSamplingFailure()
                // Recovery used to wait a full second without requesting another draw.
                // Retry this lens once after its short bounded renderer cooldown.
                val retryHost = java.lang.ref.WeakReference(source)
                source.postDelayed({ retryHost.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.invalidate() }, 40L)
                false
            }
            if (!ok) {
                // 着色器/通道不可用时回退 ROM 原始背景，绝不留下黑色矩形。
                if (srcTag != null) lensDiag("draw-renderer-fail $srcTag")
                canvas.restoreToCount(save)
                if (liveLockCard) {
                    // Notification overlays report a miss to their native draw hook.
                    // A lens installed as a background must replay its saved drawable.
                    // The immersive artwork is visible behind the player. A
                    // stock opaque fill would turn a missed sample into a black card.
                    if (source.background === this && sceneSource == null) fallback?.let { original ->
                        original.bounds = bounds
                        original.draw(canvas)
                    }
                    if (sceneSource != null && srcTag != null) lensDiag("lock-album-window pending $srcTag")
                } else fallbackFrame(canvas)
                return
            }
            canvas.restoreToCount(save)
            renderedFrame = frameToken
            if (samplingScene == GlassSampling.Scene.ISLAND && frame != null) {
                ScreenBackdropSource.recordIslandDraw(frame.sampledAt)
            }
            // Do not pin an old wallpaper after the normal lens has recovered.
            if (homeFallbackBitmap != null) {
                homeFallbackPaint.shader = null
                homeFallbackShader = null
                homeFallbackBitmap = null
            }
            UnlockTrace.event("draw:${source.javaClass.simpleName}", {
                "returned=true frame=${frame?.bitmap?.width}x${frame?.bitmap?.height} source=${if (liveLockCard) "live-lock-scene" else if (localBackdropOnly) "local" else if (gestureBackdrop != null) "gesture" else "screen"} alpha=${source.alpha} shown=${source.isShown} scale=${source.scaleX},${source.scaleY} translation=${source.translationX},${source.translationY}"
            })
            recordComposition("lens-result:${source.javaClass.name}") {
                "drawReturned=true source=${if (liveLockCard && sceneSource != null) "live-lock-album-window" else if (liveLockCard) "live-lock-scene" else if (localBackdropOnly) "viewTree" else if (gestureBackdrop != null) "gesture" else "displayCapture"} bgSelf=${source.background === this} foreground=${source.foreground?.javaClass?.name} host=${w}x$h clip=${canvas.clipBounds} backdrop=${ScreenBackdropSource.diagnosticState()}"
            }
            synchronized(drawnHostsThisFrame) { drawnHostsThisFrame[source] = frameToken }
        }

        /**
         * 真实屏幕像素优先。OriginOS 的面板模糊是 SurfaceFlinger 窗口级效果，
         * View.draw() 采样不到，只有截图通道能拿到面板背后的真实画面。
         */
        private fun screenBackdrop(
            livePopup: Boolean = false, shade: Boolean = false, panelScene: GlassSampling.Scene? = null,
            trackShadeDraw: Boolean = false,
        ): GlassLensRenderer.ScreenBackdrop? {
            val host = source.get() ?: return null
            val compositeLock = fullLockscreenScene && ScreenBackdropSource.requiresLockWallpaper()
            if (compositeLock) ScreenBackdropSource.requestFullLockScene(host)
            if ((!homeWallpaperBackdrop && host.context.packageName != "com.bbk.launcher2") &&
                !compositeLock && (blurGroup == BLUR_GROUP_KEYGUARD || ScreenBackdropSource.requiresLockWallpaper())) {
                val wallpaper = ScreenBackdropSource.lockCardWallpaperCapture(host.context) ?: return null
                return GlassLensRenderer.ScreenBackdrop(
                    bitmap = wallpaper.bitmap,
                    scale = host.resources.displayMetrics.widthPixels.toFloat() / wallpaper.bitmap.width,
                )
            }
            if ((homeWallpaperBackdrop || host.context.packageName == "com.bbk.launcher2")) {
                val home = ScreenBackdropSource.homeWallpaperCapture(host) ?: return null
                return GlassLensRenderer.ScreenBackdrop(
                    bitmap = home.bitmap,
                    scale = host.context.resources.displayMetrics.widthPixels.toFloat() / home.bitmap.width,
                )
            }
            // Live pop-ups use the existing asynchronous capture cadence.
            // A gesture snapshot or a frame stuck behind an in-flight capture
            // cannot supply a current background.
            val capture = (if (livePopup) {
                ScreenBackdropSource.currentPopupCapture()
            } else if (shade) {
                ScreenBackdropSource.currentShadeCapture().also {
                    // The worker can make a sample usable between scheduler ticks.
                    // Record the draw's miss so the next tick can repair its display list.
                    if (trackShadeDraw && shadeDrawAwaitingSample != (it == null)) {
                        shadeDrawAwaitingSample = it == null
                        if (shadeDrawAwaitingSample) musicShadeDrawMisses++
                    }
                }
            } else {
                val inTransition = android.os.SystemClock.uptimeMillis() < backdropGraceUntil
                val islandScene = GlassSampling.areaOf(host, blurGroup) == GlassSampling.Scene.ISLAND
                if (islandScene) ScreenBackdropSource.currentIslandRenderCapture(maxBackdropAgeMs, host.display?.rotation)
                else ScreenBackdropSource.currentCapture(if (inTransition) 1500L else maxBackdropAgeMs)
            }) ?: return null
            if (compositeLock && !capture.fullLockScene) return null
            val frame = capture.bitmap
            val source = source.get() ?: return null
            val displaySize = lensDisplaySize(source) ?: return null
            if (displaySize.x <= 0 || displaySize.y <= 0) return null
            // OriginOS can retain portrait DisplayInfo in the plugin context while
            // its full-screen root and capture already use landscape coordinates.
            val landscape = if (capture.sourceCrop != null) displaySize.x > displaySize.y else frame.width > frame.height
            val screenW = if (landscape) maxOf(displaySize.x, displaySize.y)
                else minOf(displaySize.x, displaySize.y)
            val screenH = if (landscape) minOf(displaySize.x, displaySize.y)
                else maxOf(displaySize.x, displaySize.y)
            val root = source.rootView
            // A full-display root is authoritative during rotation. Popup roots
            // are smaller and must not be mistaken for the physical display.
            if (root.width > 0 && root.height > 0 &&
                kotlin.math.abs(root.width.toLong() * root.height -
                    screenW.toLong() * screenH) < screenW.toLong() * screenH / 20 &&
                (root.width > root.height) != landscape) return null
            val crop = capture.sourceCrop
            if (crop != null) {
                return GlassLensRenderer.ScreenBackdrop(
                    bitmap = frame,
                    scale = crop.width().toFloat() / frame.width.coerceAtLeast(1),
                    originX = crop.left,
                    originY = crop.top,
                    sampledAt = capture.sampledAt,
                )
            }
            if (shade && panelScene != null) {
                if (panelScene == GlassSampling.Scene.CONTROL) controlCaptureMappingReads++
                else notificationCaptureMappingReads++
                return capture.shadeBackdrop(screenW)
            }
            return GlassLensRenderer.ScreenBackdrop(
                bitmap = frame,
                scale = screenW.toFloat() / frame.width.coerceAtLeast(1),
                sampledAt = capture.sampledAt,
            )
        }

        private fun resolveBackdrop(source: View): View? {
            val cached = backdropRef.get()
            if (cached != null && cached.isAttachedToWindow &&
                cached.width > 0 && cached.height > 0 &&
                !isAncestorOf(cached, source)
            ) {
                return cached
            }
            val found = findLiveBackdropSibling(source) ?: backdropRootOf(source)
            backdropRef = WeakReference(found)
            return found
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

        @Deprecated("Drawable opacity is not used by the renderer")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

        override fun getIntrinsicWidth(): Int = if (intrinsicFromHost) source.get()?.width ?: -1 else -1
        override fun getIntrinsicHeight(): Int = if (intrinsicFromHost) source.get()?.height ?: -1 else -1

        fun release() {
            releasedResources++
            gestureBackdrop = null
            gestureLocation = null
            backdropRef.clear()
            renderer.release()
        }
    }

    /**
     * 只返回 **ROM 真实提供** 的圆角（mCornerRadii / mCornerRadius / Outline），
     * 拿不到就返回 null —— 不做任何猜测。
     *
     * 与 [resolveCornerRadius] 的区别：后者在拿不到 ROM 值时会退到启发式兜底
     * （短边 × 0.18），用于 attach 时必须给一个初始值；而本函数用于
     * 「绘制期对齐」——只有在 ROM 确实下发了圆角时才覆盖，避免把宿主
     * 传入的真实半径用兜底值冲掉（见 [attachInternal] 里关于连接中心的注释）。
     */
    private fun romCornerRadiusOf(view: View): Float? {
        // ROM 自绘的宿主（NotificationBackgroundView 等）把系统圆角存在
        // mCornerRadii[8]（左上,右上,右下,左下 各 2 个分量）里，由系统在
        // setRadius() 时写入。直接读它才能跟着系统设置走。
        systemCornerRadiusOf(view)?.let { return it }
        val outline = Outline()
        return runCatching {
            view.outlineProvider.getOutline(view, outline)
            outline.radius.takeIf { it > 0.5f }
        }.getOrNull()
    }

    /**
     * 把玻璃圆角对齐到宿主当前的真实圆角。
     *
     * 必要性：宿主在 attach **之后** 才由 ROM 下发圆角的情况很常见 ——
     * 悬浮通知弹出、原子岛展开、通知行复用、主题切换都会走这条时序。
     * attach 时刻解析到的圆角会偏小（退到兜底值），玻璃圆角于是比卡片
     * 真实圆角"更方"，玻璃的边缘描边/高光弧落在卡片圆角内部，视觉上
     * 就表现为「内外各一层玻璃」。
     *
     * 每帧调用一次，只在值真正变化时写回，开销可忽略。
     */
    private fun syncRomRadius(view: View, state: HookState) {
        if (state.shape != SHAPE_ROUND_RECT) return
        val rom = romCornerRadiusOf(view) ?: return
        if (kotlin.math.abs(rom - state.cornerRadius) <= 0.5f) return
        state.cornerRadius = rom
        state.drawable.cornerRadius = rom
    }

    private fun resolveCornerRadius(view: View): Float {
        romCornerRadiusOf(view)?.let { return it }
        val bg = view.background
        if (bg is ColorDrawable && Color.alpha(bg.color) == 0) {
            return 28f * view.resources.displayMetrics.density
        }
        val r = runCatching {
            bg?.javaClass?.getMethod("getCornerRadius")?.invoke(bg) as? Float
        }.getOrNull()
        return r?.takeIf { it > 0.5f }
            ?: (minOf(view.width, view.height).takeIf { it > 0 }?.toFloat()
                ?.times(0.18f)
                ?.coerceAtLeast(8f * view.resources.displayMetrics.density)
                ?: 28f * view.resources.displayMetrics.density)
    }

    /**
     * 读宿主的系统圆角。NotificationBackgroundView 用 mCornerRadii（float[8]，
     * 上/下各 4 个分量），部分 ROM 用单个 mCornerRadius。取上圆角作为透镜半径
     * （通知卡片上下同径；展开动画中以下方半径为准会让卡片变形，取上更稳）。
     */
    private val radiusFieldAccess = java.util.concurrent.ConcurrentHashMap<Class<*>, List<java.lang.reflect.Field>>()

    private fun systemCornerRadiusOf(view: View): Float? {
        val fields = radiusFieldAccess.computeIfAbsent(view.javaClass) { type ->
            val result = ArrayList<java.lang.reflect.Field>()
            var cls: Class<*>? = type
            while (cls != null && cls != View::class.java) {
                val current = cls
                for (name in arrayOf("mCornerRadii", "mCornerRadius")) {
                    runCatching { current.getDeclaredField(name).apply { isAccessible = true } }
                        .getOrNull()?.let(result::add)
                }
                cls = current.superclass
            }
            result
        }
        for (field in fields) {
            val value = runCatching { field.get(view) }.getOrNull()
            val radius = when (value) {
                is FloatArray -> value.maxOrNull()
                is Float -> value
                else -> null
            }
            if (radius != null && radius > 0.5f) return radius
        }
        return null
    }

    /** 系统改了圆角（setRadius）后由 hook 调进来，立即跟随。 */
    fun updateCornerRadius(view: View, radiusPx: Float) {
        if (!radiusPx.isFinite() || radiusPx < 0f) return
        states[view]?.let { state ->
            if (kotlin.math.abs(state.cornerRadius - radiusPx) < 0.01f) return@let
            state.cornerRadius = radiusPx
            state.drawable.cornerRadius = radiusPx
            state.drawable.invalidateSelf()
        }
        nativeEffects[view]?.let { state ->
            if (kotlin.math.abs(state.cornerRadius - radiusPx) < 0.01f) return@let
            state.cornerRadius = radiusPx
            applyNativeUniforms(state)
            runCatching { view.setRenderEffect(state.effect) }
        }
    }

    /**
     * 通知卡片**当前可见区域**（相对宿主左上角）。
     *
     * 返回 null = 整块宿主矩形都归玻璃（调用方按 view 尺寸处理）。
     *
     * ## 高度判据（2026-10-06 实机测量）
     *
     * | 形态 | 行的可见高度(权威) | 宿主 view.height | mActualHeight |
     * |------|------------------|-----------------|---------------|
     * | 折叠 | 227              | 334（完整高度）  | 227           |
     * | 展开 | 334              | 334             | 334（动画末值）|
     *
     * 两个「高度」都不能直接用：
     *  · `NotificationBackgroundView.height` 对可展开卡**恒为 334**（完整高度），
     *    折叠态比可见高度大 107px ⇒ 曾据此改成 max(宿主高, mActualHeight)，
     *    结果折叠卡玻璃溢出、底部圆角被撑没 ✗
     *  · `row.height` 在本 ROM 上同样等于宿主高度 ⇒ 一样会溢出 ✗
     *  ⇒ 权威值取 **行的 `getGlobalVisibleRect()` 高度**（与 uiautomator 同源）。
     *
     * 结论：`max(mActualHeight, 行的可见高度)` ⇒ 折叠 227 / 展开 334 ✓
     *
     * @param relaxHeight 历史参数，当前实现不使用（保留以免改动调用点）。
     */
    /** Same local rectangle used by ROM onDraw/setMaterialRegion; never the touch target. */
    private fun clearButtonBounds(view: View, width: Int, height: Int): android.graphics.Rect? {
        if (view.javaClass.simpleName !in setOf("NotificationClearAllImageView", "VivoNotificationMenuItemView") || width <= 0 || height <= 0) return null
        val size = readIntField(view, "mIconSize") ?: return null
        val padding = readIntField(view, "mIconPadding") ?: return null
        if (size <= 0 || size > minOf(width, height) || padding < 0 || padding * 2 >= size) return null
        return android.graphics.Rect(padding, padding, size - padding, size - padding)
    }

    private val notificationDrawAreaMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, List<java.lang.reflect.Method>>()

    /** Only the notification-to-freeform morph has extra width independent of
     * the laid-out host. Let the ROM supply width, RTL, translation and clipping
     * together instead of reconstructing a second mismatched card rectangle. */
    private fun notificationFreeformBounds(view: View): android.graphics.Rect? {
        val row = view.parent as? View ?: return null
        if (!readBooleanField(row, "mIsDragFreefromShowing")) return null
        val methods = notificationDrawAreaMethods.getOrPut(view.javaClass) {
            runCatching { listOf(view.javaClass.getMethod("getViewDrawArea",
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)) }.getOrDefault(emptyList())
        }
        val method = methods.firstOrNull() ?: return null
        return runCatching {
            val area = method.invoke(view, false, false) as? FloatArray ?: return@runCatching null
            if (area.size != 4 || area.any { !it.isFinite() || kotlin.math.abs(it) > 50000f }) return@runCatching null
            android.graphics.Rect(kotlin.math.floor(area[0]).toInt(), kotlin.math.floor(area[1]).toInt(),
                kotlin.math.ceil(area[2]).toInt(), kotlin.math.ceil(area[3]).toInt())
        }.getOrNull()
    }

    private fun lockNotificationBounds(view: View, width: Int, height: Int): android.graphics.Rect? {
        val row = view.parent as? View ?: return null
        val root = view.rootView
        val maxWidth = minOf(width, row.width, root.width)
        val maxHeight = minOf(height, row.height)
        val actual = readIntField(view, "mActualHeight")?.takeIf { it >= 0 } ?: maxHeight
        val top = readIntField(view, "mClipTopAmount") ?: 0
        val bottomClip = readIntField(view, "mClipBottomAmount") ?: 0
        val cardHeight = minOf(actual, maxHeight)
        val bottom = cardHeight - bottomClip
        if (maxWidth <= 0 || cardHeight <= 0 || maxHeight >= root.height ||
            actual >= root.height || top < 0 || bottomClip < 0 || bottom <= top) {
            lensDiag("lock-card-geometry-rejected host=${width}x$height row=${row.width}x${row.height} actual=$actual root=${root.width}x${root.height} clips=$top,$bottomClip")
            return null
        }
        return android.graphics.Rect(0, top, maxWidth, bottom)
    }

    private fun effectiveBoundsOf(
        view: View,
        viewW: Int,
        viewH: Int,
        relaxHeight: Boolean = false,
    ): android.graphics.Rect? {
        if (view.javaClass.simpleName in setOf("NotificationClearAllImageView", "VivoNotificationMenuItemView")) {
            return clearButtonBounds(view, viewW, viewH)
        }
        if (view.javaClass.simpleName != "NotificationBackgroundView") return null
        notificationFreeformBounds(view)?.let { return it }
        val expandRunning = readBooleanField(view, "mExpandAnimationRunning")
        val expandHeight = readIntField(view, "mExpandAnimationHeight")
        val clipTop = readIntField(view, "mClipTopAmount")
        val clipBottom = readIntField(view, "mClipBottomAmount")
        // ⚠️ 只读 mActualHeight：本 ROM 的 mExpandAnimationHeight 不可靠
        // （2.1.4 曾据此把展开态玻璃压到 184），动画高度仅作诊断记录。
        val actualHeight = readIntField(view, "mActualHeight")
        if (actualHeight == null && clipTop == null && clipBottom == null) return null

        // 卡片可见高度 = mActualHeight。
        //
        // 本 ROM 实测（模块自带探针 + uiautomator 交叉验证）：
        //   · 折叠：mActualHeight = 227 = 卡片可见高度 ✓
        //   · 展开：mActualHeight 随动画涨到 334 = 卡片可见高度 ✓
        // ⇒ 两态都正确，**直接用它**。
        //
        // ⚠️ 三个曾经踩过的坑，都不要再用：
        //   · `NotificationBackgroundView.height` —— 可展开卡恒为 334（完整高度），
        //     折叠态比可见高度大 107px ⇒ 玻璃溢出、底部圆角被撑没。
        //   · `ExpandableNotificationRow.height` —— 本 ROM 上同样等于 334，同上。
        //   · `mExpandAnimationHeight` —— 不可靠，曾把展开态玻璃压到 184。
        val gvH = rowGlobalVisibleHeight(view)
        // OS5 can publish -1 before row measurement; it is not a real height.
        val cardHeight = actualHeight?.takeIf { it > 0 } ?: viewH
        val top = (clipTop ?: 0).coerceIn(0, cardHeight)
        val raw = cardHeight - (clipBottom ?: 0)
        val bottom = raw.coerceIn(top, cardHeight)

        cardHeightProbe(
            view, viewH, actualHeight, gvH, expandRunning, expandHeight,
            clipTop, clipBottom, top, bottom,
        )

        if (bottom - top <= 0) return null
        if (top == 0 && bottom == viewH) return null
        return android.graphics.Rect(0, top, viewW, bottom)
    }

    /** 卡片高度探针的全局行数上限（临时排查用）。 */
    private val CARD_PROBE_MAX_LINES = 120

    /**
     * 卡片高度探针（临时排查用，验证结束后连同调用点一并删除）。
     *
     * 只在「算出的几何相对上次发生实质变化」时落盘，每宿主各自去重，
     * 全局上限 [CARD_PROBE_MAX_LINES] 行 ⇒ 放在逐帧路径上开销也可忽略。
     */
    private val probeLastSig = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<View, Int>(),
    )
    private val probeLines = java.util.concurrent.atomic.AtomicInteger(0)

    private fun cardHeightProbe(
        view: View,
        viewH: Int,
        actualHeight: Int?,
        gvH: Int,
        expandRunning: Boolean,
        expandHeight: Int?,
        clipTop: Int?,
        clipBottom: Int?,
        top: Int,
        bottom: Int,
    ) {
        if (probeLines.get() >= CARD_PROBE_MAX_LINES) return
        val sig = viewH * 1000003 + (actualHeight ?: -1) * 1009 + gvH * 41 +
            (if (expandRunning) 1 else 0) * 7 + (expandHeight ?: -1) * 11 +
            (clipTop ?: 0) * 101 + (clipBottom ?: 0) * 97 + top * 13 + bottom
        synchronized(probeLastSig) {
            if (probeLastSig[view] == sig) return
            probeLastSig[view] = sig
        }
        if (probeLines.incrementAndGet() > CARD_PROBE_MAX_LINES) return
        writeProbeLine(
            "cardh hostH=$viewH actual=${actualHeight ?: -1} gvH=$gvH " +
                "expRun=$expandRunning expH=${expandHeight ?: -1} " +
                "clipT=${clipTop ?: -1} clipB=${clipBottom ?: -1} " +
                "top=$top bottom=$bottom h=${bottom - top}",
        )
    }

    private fun writeProbeLine(text: String) {
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? android.app.Application
                ?: return@runCatching
            val dir = app.getExternalFilesDir(null) ?: return@runCatching
            java.io.File(dir, "lv_cardh.txt")
                .appendText("${android.os.SystemClock.uptimeMillis()} $text\n")
        }
    }

    /** 已诊断过的宿主（有上限，不会无限增长）✓ */

    /**
     * 向上找到承载这张背景的「通知行」（`ExpandableNotificationRow`）。
     *
     * 行的 **layout 高度**与 `uiautomator` 里 `expandableNotificationRow` 的
     * bounds 高度一致，即卡片**真实可见高度**：
     *   折叠 227 / 展开 334（实测）。
     *
     * ⚠️ 不能用背景宿主自己的 `height`：可展开卡的
     * `NotificationBackgroundView.height` **恒为 334**（完整高度，含折叠起来
     * 的那部分），折叠态下它比可见高度大 107px ⇒ 直接拿它当卡片高度会让
     * **折叠卡玻璃溢出**。
     */
    /**
     * 通知行在屏幕上的**可见高度** —— 与 uiautomator 里
     * `expandableNotificationRow` 的 bounds 同源（实测折叠 227 / 展开 334）。
     *
     * 这是卡片真实可见高度的权威值。不能改用 `row.height`：本 ROM 上行高
     * 等于宿主高度（完整高度），折叠态比可见高度大 107px。
     * 也拿不到时返回 0，由调用方回退到 `mActualHeight`。
     */
    private fun rowGlobalVisibleHeight(view: View): Int {
        val row = rowAncestorOf(view) ?: return 0
        val rect = android.graphics.Rect()
        return if (row.getGlobalVisibleRect(rect)) rect.height() else 0
    }

    private fun rowAncestorOf(view: View): View? {
        var cur: View? = view.parent as? View
        var depth = 0
        while (cur != null && depth++ < 6) {
            if (cur.javaClass.simpleName.contains("NotificationRow")) return cur
            cur = cur.parent as? View
        }
        return null
    }

    private fun readBooleanField(target: Any, name: String): Boolean {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != View::class.java) {
            runCatching {
                cls.getDeclaredField(name).apply { isAccessible = true }.get(target)
            }.getOrNull()?.let { return it as? Boolean ?: false }
            cls = cls.superclass
        }
        return false
    }

    private fun readIntField(target: Any, name: String): Int? {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != View::class.java) {
            runCatching {
                cls.getDeclaredField(name).apply { isAccessible = true }.get(target)
            }.getOrNull()?.let { return (it as? Number)?.toInt() }
            cls = cls.superclass
        }
        return null
    }

    private fun clipToHostShape(
        view: View,
        canvas: Canvas,
        radius: Float,
        shape: Int,
        effective: android.graphics.Rect? = null,
    ) {
        val path = LensClipPaths.get(view, radius, shape == SHAPE_CIRCLE, effective) ?: return
        canvas.clipPath(path)
    }

    /**
     * Capture from the window host instead of the notification row itself.
     * The row owns the old dark card background; using it as the backdrop would
     * reproduce that black rectangle inside the new glass.
     */
    private fun backdropRootOf(view: View): View {
        var parent = view.parent as? View
        // Prefer the nearest ancestor that can supply local backdrop pixels.
        // Walking to the highest transparent ancestor recorded the whole shade
        // in landscape; the lens must sample only the area behind its host.
        var fallback = parent ?: view
        var depth = 0
        while (parent != null && depth++ < 32) {
            if (parent.width > 0 && parent.height > 0 &&
                !hasOpaqueBackground(parent) &&
                (parent is android.view.ViewGroup)
            ) {
                return parent
            }
            fallback = parent
            parent = parent.parent as? View
        }
        return fallback
    }

    /**
     * Find the ROM's live blur surface in the same window. Drawing an ancestor
     * while it is recording causes the RenderNode re-entry crash; the panel
     * blur background is normally a sibling of the tile/notification list, so
     * recording that sibling gives real-time backdrop pixels safely.
     */
    private fun findLiveBackdropSibling(view: View): View? {
        val root = view.rootView
        if (root === view) return null
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        var staticFallback: View? = null
        while (queue.isNotEmpty() && visited++ < 400) {
            val current = queue.removeFirst()
            if (current !== view && !isAncestorOf(current, view) &&
                current.isAttachedToWindow && current.isShown &&
                current.width > 0 && current.height > 0 &&
                isLiveBackdropCandidate(current) &&
                coversView(current, view)
            ) {
                // Prefer the ROM's live blur surface. A static screenshot blur
                // would freeze the refraction while the shade animates.
                if (isStaticBackdrop(current)) {
                    if (staticFallback == null) staticFallback = current
                } else {
                    return current
                }
            }
            if (current is android.view.ViewGroup) {
                for (i in 0 until current.childCount) {
                    queue.add(current.getChildAt(i))
                }
            }
        }
        return staticFallback
    }

    /** The candidate must actually sit behind the glass host, not in another panel. */
    private fun coversView(candidate: View, view: View): Boolean {
        val candidateLocation = IntArray(2)
        val viewLocation = IntArray(2)
        candidate.getLocationOnScreen(candidateLocation)
        view.getLocationOnScreen(viewLocation)
        val left = viewLocation[0] - candidateLocation[0]
        val top = viewLocation[1] - candidateLocation[1]
        val right = left + view.width
        val bottom = top + view.height
        return right > 0 && bottom > 0 &&
            left < candidate.width && top < candidate.height
    }

    private fun isStaticBackdrop(view: View): Boolean =
        view.javaClass.simpleName.contains("Static", ignoreCase = true)

    private fun isLiveBackdropCandidate(view: View): Boolean {
        val name = view.javaClass.simpleName
        // Only true blur surfaces. Matching NotificationShade here would record
        // the whole panel again (the landscape full-screen bug).
        return name.contains("DynamicSurfaceBlurBg", ignoreCase = true) ||
            name.contains("DynamicBlurBg", ignoreCase = true) ||
            name.contains("StaticBlurBg", ignoreCase = true) ||
            name.contains("VivoBlurBg", ignoreCase = true) ||
            (name.contains("Blur", ignoreCase = true) &&
                name.contains("Bg", ignoreCase = true))
    }

    private fun isAncestorOf(candidate: View, view: View): Boolean {
        var current: View? = view.parent as? View
        var depth = 0
        while (current != null && depth++ < 64) {
            if (current === candidate) return true
            current = current.parent as? View
        }
        return false
    }

    private fun hasOpaqueBackground(view: View): Boolean {
        val drawable = view.background ?: return false
        if (!drawable.isVisible) return false
        if (drawable is ColorDrawable) return Color.alpha(drawable.color) >= 245
        return drawable.opacity == android.graphics.PixelFormat.OPAQUE
    }
}
