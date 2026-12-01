/**
 * 背景捕获：把背景来源视图画进给定画布，并把玻璃自身排除掉
 *
 * 直接 `source.draw(canvas)` 只在玻璃是 source 的**直接子级**时安全。
 * source 是更高层级的祖先时，source → 玻璃 这条路径上的中间容器有两个问题：
 *
 * 1. **录制重入**：中间容器的 RenderNode 此刻正在 beginRecording 里（玻璃的
 *    onDraw 就发生在它的录制过程中），而硬件画布上 dispatchDraw → drawChild
 *    走的是 updateDisplayListIfDirty，会对同一个节点再次 beginRecording，
 *    抛 IllegalStateException 直接崩溃。
 * 2. **引用成环**：drawChild 记录的是中间容器 RenderNode 的**引用**而不是像素，
 *    而这个节点又引用着玻璃自己的节点，于是形成
 *    玻璃 → 背景 → 中间容器 → 玻璃 的环，光栅化时无限递归。
 *
 * 所以路径上的每一层都改用公开的 [View.draw]：这条路不碰该 View 自己的
 * RenderNode（既不重入也不成环），dispatchDraw 实时执行，被临时置为 INVISIBLE
 * 的下一层会被跳过。每层的定位取屏幕坐标差，各级滚动与平移自动带上。
 *
 * 已知取舍（只影响 source 是跨层级祖先的情况）：
 * - 路径上的容器带缩放/旋转/透明度时，这些变换不会作用到它的内容上；
 * - 玻璃所在的分支单独补画在最后，同层里排在它之后的兄弟视图会被它盖住。
 *
 * **嵌套采样只允许一层。** 采样时若录制区盖到了别的玻璃（邻居离得比采样外扩还近），
 * 硬件画布会顺手重录那块玻璃的显示列表，它的 onDraw 又去采样父容器、又画到自己的
 * 邻居……层数随互相靠近的玻璃数指数增长（15 块动态玻璃一帧要录上万次）。所以一旦
 * 发现自己已经处在别的玻璃的采样里，就把 host 下其余的玻璃一并藏掉：这一层录出来的
 * 邻居玻璃，其采样区里只剩背景，没有别的玻璃。玻璃本来就不该折射玻璃，视觉上无损。
 *
 * 只藏 host 的**直接子级**里的玻璃，不钻进中间容器：host 走的是公开的 [View.draw]，不会被
 * 记成"已刷新"；中间容器却会在录制中被顺带刷新——它因为里面玻璃的 invalidate 正等着
 * 刷新，框架刷新时跳过不可见的子级、把容器标成已刷新，被藏的玻璃挂着的那次重绘就丢了，
 * 之后它自己的 invalidate 也不再往上传，从此冻在旧的一帧（ChipGroup / ListGroup 里的
 * 玻璃都会这样）。而容器不脏时画的是它缓存的显示列表，藏里面的玻璃本来也不起作用。
 * 容器里的玻璃于是可能在嵌套里被重录一次，它自己的采样照样只藏它那个 host 的直接子级；
 * 采样路径上的祖先链由 [drawLevel] 逐层用公开 draw 画、把分支藏掉，不会成环。
 */
package com.example.liquidglass

import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup

internal class BackdropCapture {
    companion object {
        var capturingLauncherScene = false
            private set
    }
    // 复用，避免每帧分配
    private val hiddenGlass = ArrayList<View>()
    private data class SceneFrame(val bitmap: android.graphics.Bitmap, val crop: android.graphics.Rect, val at: Long,
        val viewportToken: Long = 0L)
    private val sceneFrames = java.util.WeakHashMap<View, SceneFrame>()
    private val launcherWorkspaces = java.util.WeakHashMap<View, java.lang.ref.WeakReference<View>>()

    fun scenePixel(glass: View, x: Int, y: Int): Int? {
        val frame = sceneFrames[glass] ?: return null
        if (!frame.crop.contains(x, y) || frame.bitmap.isRecycled) return null
        val bx = ((x - frame.crop.left).toLong() * frame.bitmap.width / frame.crop.width()).toInt()
        val by = ((y - frame.crop.top).toLong() * frame.bitmap.height / frame.crop.height()).toInt()
        return frame.bitmap.getPixel(bx, by)
    }

    /**
     * 把 [source] 的内容画进 [canvas]，跳过 [glass]
     *
     * @param canvas 画布原点需已对齐 [source] 左上角
     */
    fun draw(canvas: Canvas, source: View, glass: View, recoveryScale: Float = 1f) {
        if (source === glass || HookGlassController.isGlassHost(source)) return
        if (source.javaClass.name == "com.vivo.musicwidgetmix.view.steep.lockview.albumblur.AlbumBlurView") {
            drawAlbumScene(canvas, source, glass)
            return
        }
        if (glass.context.packageName == "com.bbk.launcher2" || HookGlassController.isHomeWallpaperHost(glass) || HookGlassController.isKeyguardContent(glass)) {
            drawLauncherScene(canvas, source, glass, recoveryScale)
            return
        }
        if (glass.context.packageName == "com.vivo.connbase.connectcenter") {
            drawPageBackground(canvas, source, glass)
        } else drawContent(canvas, source, glass)
    }

    // Only the standalone album background is sampled. No player controls or
    // lock-screen ancestor RenderNodes can enter this software snapshot.
    private val softwareAlbumBitmaps = java.util.WeakHashMap<android.graphics.Bitmap, android.graphics.Bitmap>()
    private fun drawAlbumScene(canvas: Canvas, album: View, glass: View) {
        val crop = android.graphics.Rect(canvas.clipBounds)
        if (!crop.intersect(0, 0, album.width, album.height) || crop.isEmpty) return
        val now = android.os.SystemClock.uptimeMillis()
        val scale = GlassSampling.scale(GlassSampling.scene(glass)).coerceAtMost(0.5f)
        val width = (crop.width() * scale).toInt().coerceAtLeast(1)
        val height = (crop.height() * scale).toInt().coerceAtLeast(1)
        val previous = sceneFrames[glass]
        if (previous != null && previous.crop == crop && now - previous.at < 100L &&
            previous.bitmap.width == width && previous.bitmap.height == height) {
            canvas.drawBitmap(previous.bitmap, null, crop, null)
            return
        }
        val bitmap = if (previous != null && previous.bitmap.width == width && previous.bitmap.height == height)
            previous.bitmap.apply { eraseColor(android.graphics.Color.TRANSPARENT) }
        else android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
        val target = Canvas(bitmap)
        target.scale(width.toFloat() / crop.width(), height.toFloat() / crop.height())
        target.translate(-crop.left.toFloat(), -crop.top.toFloat())
        // AlbumBlurView uses GPU-only blur/effect children. Recording its whole
        // tree on a bitmap canvas can produce an opaque black material. Paint
        // the current native artwork and gradient drawables directly instead.
        val albumLocation = IntArray(2)
        album.getLocationOnScreen(albumLocation)
        for (name in listOf("imerImg", "imerFaceImageView", "imerTopLayerImageView", "imerBottomLayerImageView")) {
            val image = runCatching {
                album.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(album) as? android.widget.ImageView
            }.getOrNull() ?: continue
            if (!image.isShown || image.alpha <= 0f || image.width <= 0 || image.height <= 0) continue
            val original = image.drawable ?: continue
            val drawable = if (original is android.graphics.drawable.BitmapDrawable && original.bitmap.config == android.graphics.Bitmap.Config.HARDWARE) {
                val software = softwareAlbumBitmaps[original.bitmap] ?: original.bitmap.copy(android.graphics.Bitmap.Config.ARGB_8888, false)?.also {
                    softwareAlbumBitmaps[original.bitmap] = it
                } ?: continue
                android.graphics.drawable.BitmapDrawable(image.resources, software)
            } else original
            val location = IntArray(2)
            image.getLocationOnScreen(location)
            val save = target.save()
            val bounds = android.graphics.Rect(drawable.bounds)
            val alpha = drawable.alpha
            try {
                target.translate((location[0] - albumLocation[0]).toFloat(), (location[1] - albumLocation[1]).toFloat())
                target.clipRect(0, 0, image.width, image.height)
                target.translate(image.paddingLeft.toFloat(), image.paddingTop.toFloat())
                target.concat(image.imageMatrix)
                drawable.alpha = (alpha * image.alpha).toInt()
                drawable.setBounds(0, 0, drawable.intrinsicWidth.takeIf { it > 0 } ?: image.width,
                    drawable.intrinsicHeight.takeIf { it > 0 } ?: image.height)
                drawable.draw(target)
            } finally {
                drawable.bounds = bounds
                drawable.alpha = alpha
                target.restoreToCount(save)
            }
        }
        sceneFrames[glass] = SceneFrame(bitmap, crop, now)
        canvas.drawBitmap(bitmap, null, crop, null)
    }

    /** Paint only content below the target, never record an active ancestor node. */
    private fun drawLauncherScene(canvas: Canvas, root: View, glass: View, recoveryScale: Float) {
        if (capturingLauncherScene) return
        val stableViewport = HookGlassController.hasStableLauncherSceneViewport(glass)
        val crop = if (stableViewport) android.graphics.Rect(0, 0, root.width, root.height)
            else android.graphics.Rect(canvas.clipBounds)
        if (!crop.intersect(0, 0, root.width, root.height) || crop.isEmpty) return
        val now = android.os.SystemClock.uptimeMillis()
        val scale = SamplingBudget.scale(crop.width(), crop.height(),
            minOf(GlassSampling.scale(GlassSampling.scene(glass)), recoveryScale))
        val sampleWidth = (crop.width() * scale).toInt().coerceAtLeast(1)
        val sampleHeight = (crop.height() * scale).toInt().coerceAtLeast(1)
        val viewportToken = if (stableViewport) launcherViewportToken(root) else 0L
        sceneFrames[glass]?.takeIf { it.crop == crop && now - it.at < 100L &&
            it.viewportToken == viewportToken &&
            it.bitmap.width == sampleWidth && it.bitmap.height == sampleHeight }?.let {
            canvas.drawBitmap(it.bitmap, null, crop, null)
            return
        }
        // A software snapshot cannot retain/re-enter any live widget RenderNode.
        // Only moving overlays need this pass; normal Home plates use screen pixels.
        val bitmap = android.graphics.Bitmap.createBitmap(
            sampleWidth, sampleHeight, android.graphics.Bitmap.Config.ARGB_8888)
        val target = Canvas(bitmap)
        target.scale(bitmap.width.toFloat() / crop.width(), bitmap.height.toFloat() / crop.height())
        target.translate(-crop.left.toFloat(), -crop.top.toFloat())
        val path = HashSet<View>()
        var ancestor: View? = glass
        while (ancestor != null) {
            path.add(ancestor)
            if (ancestor === root) break
            ancestor = ancestor.parent as? View
        }
        fun isPopupLayer(view: View): Boolean =
            generateSequence(view.javaClass as Class<*>?) { it.superclass }.any {
                it.name.startsWith("com.bbk.launcher2.launcherBasic.popup.") ||
                    it.name.startsWith("com.bbk.launcher2.launcherBasic.shortcut.") ||
                    it.name == "com.bbk.launcher2.launcherCommon.ui.dragndrop.BaseDragView"
            }
        fun paint(view: View) {
            if (view === glass || view.visibility != View.VISIBLE || view.alpha <= 0f) return
            // All popup siblings are foreground, including other shortcut cards
            // and the dragged icon. Never bake them into the current lens.
            if (isPopupLayer(view)) return
            // A folder anywhere in this subtree must not replace native onDraw
            // with background+children: launcher icons are painted in onDraw.
            // Software drawing is safe because glass drawables use a flat,
            // clipped capture fallback while capturingLauncherScene is true.
            if (view !in path) {
                // View.draw expects a content-coordinate canvas. Normally
                // ViewGroup.drawChild applies this scroll before invoking it.
                // Calling it directly without this offset paints page N at
                // page zero and Workspace clips all of its visible children.
                target.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
                view.draw(target)
                return
            }
            if (!HookGlassController.isGlassHost(view)) view.background?.draw(target)
            if (view !is ViewGroup) return
            // Respect elevation and stable child order. Stop at the target branch
            // so foreground cards and menu rows cannot leak into their own lens.
            val children = (0 until view.childCount).map { view.getChildAt(it) }.sortedBy { it.z }
            for (child in children) {
                if (child.visibility != View.VISIBLE || child.alpha <= 0f) continue
                if (child.javaClass.name.endsWith(".PopupBgBlurView")) continue
                val save = target.save()
                try {
                    if (view.clipChildren) target.clipRect(0, 0, view.width, view.height)
                    target.translate((child.left - view.scrollX).toFloat(), (child.top - view.scrollY).toFloat())
                    target.concat(child.matrix)
                    val layer = if (child.alpha < 1f) target.saveLayerAlpha(null, (child.alpha * 255f).toInt()) else -1
                    paint(child)
                    if (layer >= 0) target.restoreToCount(layer)
                } finally { target.restoreToCount(save) }
                if (child in path) break
            }
        }
        capturingLauncherScene = true
        try { paint(root) } finally { capturingLauncherScene = false }
        sceneFrames[glass] = SceneFrame(bitmap, crop, now, viewportToken)
        canvas.drawBitmap(bitmap, null, crop, null)
    }

    /** Invalidate on page scrolling/scaling, independently of the moving lens position. */
    private fun launcherViewportToken(root: View): Long {
        val workspace = launcherWorkspaces[root]?.get() ?: run {
            val id = root.resources.getIdentifier("workspace", "id", "com.bbk.launcher2")
            (if (id != 0) root.findViewById<View>(id) else null)?.also {
                launcherWorkspaces[root] = java.lang.ref.WeakReference(it)
            }
        }
        var token = 17L
        fun mix(view: View) {
            token = token * 31 + view.left
            token = token * 31 + view.top
            token = token * 31 + view.width
            token = token * 31 + view.height
            token = token * 31 + view.visibility
            token = token * 31 + view.scrollX
            token = token * 31 + view.scrollY
            token = token * 31 + view.translationX.toBits()
            token = token * 31 + view.translationY.toBits()
            token = token * 31 + view.scaleX.toBits()
            token = token * 31 + view.scaleY.toBits()
            token = token * 31 + view.alpha.toBits()
        }
        mix(root)
        if (workspace != null) {
            mix(workspace)
            (workspace.parent as? View)?.let(::mix)
            if (workspace is ViewGroup) for (i in 0 until workspace.childCount) mix(workspace.getChildAt(i))
        }
        return token
    }

    /** Background drawables only: never re-record RecyclerView or an active ancestor. */
    private fun drawPageBackground(canvas: Canvas, root: View, glass: View) {
        val ancestors = ArrayList<View>()
        var current = glass.parent as? View
        while (current != null && ancestors.size < 32) {
            ancestors.add(current)
            if (current === root) break
            current = current.parent as? View
        }
        val rootLocation = IntArray(2)
        root.getLocationOnScreen(rootLocation)
        val location = IntArray(2)
        for (view in ancestors.asReversed()) {
            val background = view.background ?: continue
            if (HookGlassController.isGlassHost(view)) continue
            view.getLocationOnScreen(location)
            val save = canvas.save()
            try {
                canvas.translate((location[0] - rootLocation[0]).toFloat(),
                    (location[1] - rootLocation[1]).toFloat())
                background.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }

    /**
     * 画背景树时递归隐藏所有玻璃宿主，而不是只隐藏直接子级。
     * 控制中心的卡片经常嵌套在多个容器里；只隐藏一层会把另一个
     * GlassBackdropDrawable 的 RenderNode 录回当前采样树，形成环。
     */
    private fun drawContent(canvas: Canvas, host: View, hidden: View) {
        val save = canvas.save()
        canvas.translate(-host.scrollX.toFloat(), -host.scrollY.toFloat())
        hiddenGlass.clear()
        hideGlassTree(host, hidden)
        try {
            host.draw(canvas)
        } finally {
            for (view in hiddenGlass) {
                view.setTransitionVisibility(View.VISIBLE)
            }
            hiddenGlass.clear()
            canvas.restoreToCount(save)
        }
    }

    private fun hideGlassTree(root: View, except: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                if (child === except ||
                    child is LiquidGlassView ||
                    HookGlassController.isGlassHost(child)
                ) {
                    if (child.visibility == View.VISIBLE) {
                        child.setTransitionVisibility(View.INVISIBLE)
                        hiddenGlass.add(child)
                    }
                    continue
                }
                hideGlassTree(child, except)
            }
        }
    }
}
