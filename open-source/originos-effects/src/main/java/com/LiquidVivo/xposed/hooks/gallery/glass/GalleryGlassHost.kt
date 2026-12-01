package com.LiquidVivo.xposed.hooks.gallery.glass

import android.content.Context
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Rect
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** Native taps stay with the ROM. Position, speed, press and two scales have
 * independent springs, following the KernelSU/WeChat-LiquidGlass interaction model.
 */
class GalleryGlassHost(context: Context, private val page: ViewGroup,
                       private val native: ViewGroup, private val row: ViewGroup, clock: Boolean = false, nativeAccent: Boolean = false,
                       private val selectionReader: (() -> Int)? = null) : FrameLayout(context), Choreographer.FrameCallback {
    private val density = resources.displayMetrics.density
    private var night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val glass = LiquidGlassPanel(context, page, density, night)
    private val ink = GalleryTabInk(context, row, night, clock, nativeAccent)
    private val drop = DropletPanel(context, page, row, density, night)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val position = Spring(1f, 1000f, .001f, 0f)
    private val speed = Spring(.5f, 300f, .01f, 0f)
    private val press = Spring(1f, 1000f, .001f, 0f)
    private val scaleXSpring = Spring(.6f, 250f, .001f, 1f)
    private val scaleYSpring = Spring(.7f, 250f, .001f, 1f)
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var held = false
    private var targetIndex = -1
    private var lastTabCount = 0
    private fun tabCount(): Int = TabBarBridge.count(row)
    private var selectionReadFailures = 0L
    private fun selectedIndex(): Int = runCatching { selectionReader?.invoke() }
        .onFailure { selectionReadFailures++ }.getOrNull()?.takeIf { it in 0 until tabCount() }
        ?: TabBarBridge.selectedIndex(row)
    private var releasePending = false
    private var framePosted = false
    private var lastFrame = 0L
    private var paused = false
    private var disposing = false
    private var refreshUntil = 0L
    private var refreshPosted = false
    private val refreshScene = object : Runnable {
        override fun run() {
            refreshPosted = false
            if (paused || disposing || !isAttachedToWindow || windowVisibility != VISIBLE) return
            SurfaceBackdrop.requestRefresh(page)
            glass.requestBackdropRefresh()
            if (android.os.SystemClock.uptimeMillis() < refreshUntil) {
                refreshPosted = true
                postDelayed(this, 150L)
            }
        }
    }

    init {
        GlassColorSpace.configure(this)
        glass.setDemandDriven(context.packageName == "com.vivo.gallery")
        ink.setFlexibleReadiness(selectionReader != null || row is android.widget.TabWidget)
        // Only the native menu is clipped. The optical droplet must expand past the pill.
        clipChildren = false
        clipToPadding = false
        clipToOutline = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(glass, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(ink, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        drop.setPill(glass)
        drop.setInk(ink)
        drop.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        glass.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(drop, LayoutParams(0, 0))
        SurfaceBackdrop.watch(page, glass, drop)
        Backdrop.excludeNavigation(page, this)
    }

    fun attachNative(originalHeight: Int) {
        native.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, width, height, height / 2f)
            }
        }
        native.clipToOutline = true
        addView(native, 1, LayoutParams(LayoutParams.MATCH_PARENT, originalHeight))
    }

    fun setAppearance(transparency: Int, blurDp: Int) {
        glass.setAppearance(transparency.coerceIn(0, 100) / 100f, blurDp.coerceIn(0, 12).toFloat())
        drop.setAppearance(transparency.coerceIn(0, 100) / 100f, blurDp.coerceIn(0, 12).toFloat())
    }

    private fun bounds(index: Int): Rect {
        val tab = requireNotNull(TabBarBridge.tabAt(row, index))
        return Rect(0, 0, tab.width, tab.height).also { offsetDescendantRectToMyCoords(tab, it) }
    }
    private fun stride(): Float = if (tabCount() > 1) abs(bounds(1).exactCenterX() - bounds(0).exactCenterX()).coerceAtLeast(1f) else width.toFloat()
    private fun centre(index: Float): Float {
        val first = bounds(0).exactCenterX()
        val direction = if (tabCount() > 1 && bounds(1).exactCenterX() < first) -1f else 1f
        return first + direction * stride() * index
    }
    private fun atFinger(x: Float): Float {
        val first = bounds(0).exactCenterX()
        val direction = if (bounds(1).exactCenterX() < first) -1f else 1f
        val value = (x - first) / (stride() * direction)
        val last = (tabCount() - 1).toFloat()
        // Soft resistance rather than a hard wall at the first and last tab.
        return when {
            value < 0f -> (value * .22f).coerceAtLeast(-.28f)
            value > last -> last + ((value - last) * .22f).coerceAtMost(.28f)
            else -> value
        }
    }

    fun excludeFromBackdrop(view: View) { Backdrop.excludeView(page, view) }
    fun excludeDynamicActions(ids: IntArray, classes: Array<String>) { Backdrop.excludeDynamic(page, ids, classes) }
    fun preferListBackdrop(pagerId: Int, listId: Int) { Backdrop.preferListContent(page, pagerId, listId) }
    fun changeStoreBackdropPage(recommendation: Boolean) {
        Backdrop.setRecommendationTab(page, recommendation)
        SurfaceBackdrop.resetSource(page)
        refreshBackdrop()
        refreshAfterGesture()
    }
    fun diagnosticState(): String = "demandBackdrop=${context.packageName == "com.vivo.gallery"} selectionInterface=${selectionReader != null} selectionReadFailures=$selectionReadFailures " + drop.diagnosticState() + " " + ink.diagnosticState() + " " + SurfaceBackdrop.diagnosticState(page) + " " + Backdrop.diagnosticState(page)

    fun sync() {
        if (disposing || tabCount() !in 2..5 || row.width <= 0) return
        val count = tabCount()
        if (count != lastTabCount) {
            // Menu changes can remove the old target while a spring is active.
            Choreographer.getInstance().removeFrameCallback(this)
            framePosted = false; lastFrame = 0L
            dragging = false; held = false; releasePending = false
            press.snapTo(0f); speed.snapTo(0f)
            scaleXSpring.snapTo(1f); scaleYSpring.snapTo(1f)
            targetIndex = -1
            lastTabCount = count
        }
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if (dark != night) { night = dark; glass.setTheme(night); drop.setTheme(night); ink.setTheme(night) }
        // The ROM may bring its navigation view forward during page changes.
        // It remains an invisible event/accessibility tree beneath our optical layers.
        if (indexOfChild(drop) != childCount - 1 || indexOfChild(ink) != childCount - 2) {
            ink.bringToFront()
            drop.bringToFront()
        }
        val selected = selectedIndex()
        if (targetIndex != selected) ink.requestSync()
        if (ink.sync()) drop.refresh()
        val inset = (4 * density).roundToInt()
        val h = (height - inset * 2).coerceAtLeast(1)
        // The droplet is a rounded bead, not an entire rectangular tab cell.
        // Its narrower resting width leaves room for the pressed lens to bulge at the edges.
        val w = minOf((bounds(0).width() - 4 * density).roundToInt(), (h * 1.12f).roundToInt()).coerceAtLeast(1)
        val lp = drop.layoutParams as LayoutParams
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; drop.layoutParams = lp }
        drop.translationY = inset.toFloat()
        if (targetIndex < 0) {
            targetIndex = selected
            position.snapTo(selected.toFloat())
            applyPhysics()
        } else if (!dragging && selected != targetIndex) {
            targetIndex = selected
            beginPress()
            position.animateTo(selected.toFloat())
            held = false
            releasePending = true
            schedule()
        }
    }

    fun refreshBackdrop() { SurfaceBackdrop.requestRefresh(page); glass.requestBackdropRefresh(); drop.refresh() }

    fun refreshAfterGesture() {
        refreshUntil = android.os.SystemClock.uptimeMillis() + 1500L
        if (!refreshPosted && !paused && !disposing) { refreshPosted = true; post(refreshScene) }
    }
    private fun beginPress() {
        press.animateTo(1f)
        scaleXSpring.animateTo(78f / 56f)
        scaleYSpring.animateTo(78f / 56f)
        releasePending = false
        schedule()
    }
    private fun releaseToSelection() {
        if (tabCount() !in 2..5) return
        held = false
        dragging = false
        targetIndex = selectedIndex()
        position.animateTo(targetIndex.toFloat())
        releasePending = true
        schedule()
    }
    private fun schedule() {
        if (framePosted || paused || disposing) return
        framePosted = true
        lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }
    override fun doFrame(frameTimeNanos: Long) {
        framePosted = false
        if (paused || disposing || tabCount() !in 2..5) return
        val dt = if (lastFrame == 0L) 1f / 60f else ((frameTimeNanos - lastFrame) / 1e9f).coerceIn(0f, .064f)
        lastFrame = frameTimeNanos
        position.update(dt)
        speed.animateTo(position.velocity() / 3f)
        speed.update(dt)
        press.update(dt)
        scaleXSpring.update(dt)
        scaleYSpring.update(dt)
        if (releasePending && !held && abs(position.value() - position.target()) < .075f) {
            releasePending = false
            press.animateTo(0f)
            scaleXSpring.animateTo(1f)
            scaleYSpring.animateTo(1f)
        }
        applyPhysics()
        if (position.isRunning || speed.isRunning || press.isRunning || scaleXSpring.isRunning || scaleYSpring.isRunning || releasePending) {
            framePosted = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    private fun applyPhysics() {
        if (tabCount() !in 2..5 || row.width <= 0) return
        val w = (drop.layoutParams.width.takeIf { it > 0 } ?: drop.width).toFloat()
        val centre = centre(position.value())
        drop.translationX = centre - w / 2f
        val stretch = (abs(speed.value()) * .055f).coerceAtMost(.20f)
        drop.scaleX = scaleXSpring.value() * (1f + stretch)
        drop.scaleY = scaleYSpring.value() / (1f + stretch * .65f)
        drop.setProgress(press.value().coerceIn(0f, 1f))
        drop.refresh()
        glass.setInteraction(press.value().coerceIn(0f, 1f), centre)
        val breath = 1f + .018f * press.value().coerceIn(0f, 1f)
        glass.scaleX = breath
        glass.scaleY = breath
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) SurfaceBackdrop.requestRefresh(page)
        sync()
        applyPhysics()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x; downY = event.y; dragging = false; held = true
            parent?.requestDisallowInterceptTouchEvent(true)
            val centre = centre(position.value())
            if (abs(event.x - centre) <= drop.width * .65f) beginPress()
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (!dragging) { held = false; releasePending = true; schedule() }
        }
        return handled
    }
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_MOVE && abs(event.x - downX) > slop && abs(event.x - downX) > abs(event.y - downY)) {
            if (!dragging) { dragging = true; beginPress() }
        }
        return dragging
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging || tabCount() !in 2..5) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> { position.animateTo(atFinger(event.x)); schedule() }
            MotionEvent.ACTION_UP -> {
                val index = position.target().roundToInt().coerceIn(0, tabCount() - 1)
                val target = requireNotNull(TabBarBridge.tabAt(row, index))
                val rect = Rect(0, 0, target.width, target.height)
                native.offsetDescendantRectToMyCoords(target, rect)
                val now = android.os.SystemClock.uptimeMillis()
                for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val copy = MotionEvent.obtain(now, android.os.SystemClock.uptimeMillis(), action, rect.exactCenterX(), rect.exactCenterY(), 0)
                    try { native.dispatchTouchEvent(copy) } finally { copy.recycle() }
                }
                releaseToSelection()
            }
            MotionEvent.ACTION_CANCEL -> releaseToSelection()
        }
        return true
    }
    fun pauseAnimations() {
        paused = true
        Choreographer.getInstance().removeFrameCallback(this)
        framePosted = false
        removeCallbacks(refreshScene); refreshPosted = false
        dragging = false; held = false; releasePending = false
        press.snapTo(0f); speed.snapTo(0f); scaleXSpring.snapTo(1f); scaleYSpring.snapTo(1f)
        if (targetIndex >= 0) position.snapTo(targetIndex.toFloat())
        applyPhysics()
    }
    fun resumeAnimations() { paused = false; refreshBackdrop(); sync() }
    fun dispose() { disposing = true; pauseAnimations(); SurfaceBackdrop.release(page)
        Backdrop.release(page) }
}
