package com.LiquidVivo.xposed.hooks.launcher

import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ListView
import com.example.liquidglass.HookGlassController
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** A result card spans several ListView rows. Render one plate behind the group. */
internal object SearchResultGlassController {
    private val states = WeakHashMap<ListView, State>()
    private val owners = WeakHashMap<View, WeakReference<View>>()
    private val glass = WeakHashMap<View, Boolean>()
    fun owner(view: View): View? = generateSequence(view as View?) { it.parent as? View }.take(24)
        .mapNotNull { owners[it]?.get() ?: it.takeIf { glass[it] == true } }
        .firstOrNull { HookGlassController.hasGlassBackground(it) }

    fun discover(view: View) {
        if (view !is ListView || runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull() != "listview") return
        if (states.containsKey(view)) return
        val parent = view.parent as? FrameLayout ?: return
        val state = State(view, parent)
        states[view] = state
        state.bind()
    }
    private class State(list: ListView, parent: FrameLayout) : ViewTreeObserver.OnPreDrawListener,
        View.OnAttachStateChangeListener {
        private val listRef = WeakReference(list)
        private val layer = FrameLayout(list.context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false; isFocusable = false
            clipChildren = true
        }
        private val cards = ArrayList<View>()
        private val fills = WeakHashMap<View, Drawable?>()
        private var observer: ViewTreeObserver? = null
        private var busy = false
        private var signature = ""
        private val radius: Float? by lazy {
            runCatching {
                val helper = list.context.classLoader.loadClass("com.vivo.globalsearch.business_common.osstyle.SystemStyleHelper")
                val fields = helper.fields.filter { field -> java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                    field.type.methods.any { it.name == "a" && it.parameterCount == 0 && it.returnType == helper } }
                val companion = fields.single().get(null)
                val instance = companion.javaClass.getMethod("a").invoke(companion)
                (helper.getMethod("j", android.content.Context::class.java).invoke(instance, list.context) as Number)
                    .toFloat().takeIf { it.isFinite() && it > 0f }
            }.getOrNull()
        }
        init { parent.addView(layer, parent.indexOfChild(list), FrameLayout.LayoutParams(0, 0)) }
        fun bind() {
            val list = listRef.get() ?: return
            list.addOnAttachStateChangeListener(this)
            observer = list.viewTreeObserver.takeIf { it.isAlive }?.also { it.addOnPreDrawListener(this) }
        }
        override fun onViewAttachedToWindow(v: View) {
            if (observer?.isAlive == true) observer?.removeOnPreDrawListener(this)
            observer = v.viewTreeObserver.takeIf { it.isAlive }?.also { it.addOnPreDrawListener(this) }
        }
        override fun onViewDetachedFromWindow(v: View) {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            cards.forEach { HookGlassController.detach(it); glass.remove(it) }
            fills.entries.toList().forEach { (view, original) -> if (view.background == null) view.background = original }
            fills.clear()
            (layer.parent as? ViewGroup)?.removeView(layer)
            (v as? ListView)?.let { states.remove(it) }
            v.removeOnAttachStateChangeListener(this)
        }
        private fun entry(view: View) = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
        private data class Group(val rect: Rect, val rows: MutableList<View>)
        override fun onPreDraw(): Boolean {
            val list = listRef.get() ?: return true
            if (busy || HookGlassController.isBackdropRecording() || !list.isAttachedToWindow) return true
            busy = true
            try {
                if (!GlobalSearchGlassController.resultsEnabled()) {
                    layer.visibility = View.GONE
                    cards.forEach { HookGlassController.detach(it); glass.remove(it) }
                    fills.entries.toList().forEach { (view, original) -> if (view.background == null) view.background = original }
                    fills.clear(); signature = ""
                    return true
                }
                val nativeRadius = radius ?: return true
                layer.visibility = list.visibility
                layer.layout(list.left, list.top, list.right, list.bottom)
                val headerId = list.resources.getIdentifier("item_header", "id", GlobalSearchGlassController.PACKAGE)
                val groups = ArrayList<Group>()
                for (i in 0 until list.childCount) {
                    val row = list.getChildAt(i)
                    val header = row.findViewById<View>(headerId)?.takeIf { it.visibility == View.VISIBLE }
                    if (header != null || groups.isEmpty()) {
                        val top = if (header != null && row is ViewGroup) {
                            val r = Rect(0, 0, header.width, header.height)
                            row.offsetDescendantRectToMyCoords(header, r); row.top + r.top
                        } else row.top
                        groups.add(Group(Rect(row.left, top, row.right, row.bottom), ArrayList()))
                    }
                    groups.last().apply { rect.bottom = row.bottom; rows.add(row) }
                }
                while (cards.size < groups.size) {
                    val card = View(list.context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                    layer.addView(card, FrameLayout.LayoutParams(0, 0)); cards.add(card)
                }
                val newSignature = groups.joinToString { g -> g.rows.joinToString { System.identityHashCode(it).toString() } }
                groups.forEachIndexed { index, group ->
                    val card = cards[index]; card.visibility = View.VISIBLE
                    card.layout(group.rect.left, group.rect.top, group.rect.right, group.rect.bottom)
                    if (!HookGlassController.hasGlassBackground(card)) {
                        com.example.liquidglass.GlassSampling.setScene(card, com.example.liquidglass.GlassSampling.Scene.SEARCH)
                        HookGlassController.attach(card, nativeRadius)
                        HookGlassController.followHostLayoutOnly(card)
                        HookGlassController.followSystemTheme(card)
                        HookGlassController.allowLayoutRerecording(card)
                    }
                    glass[card] = true
                    HookGlassController.setHostBackdropBlur(card, GlobalSearchGlassController.resultBlur())
                    group.rows.forEach { row ->
                        owners[row] = WeakReference(card)
                        val queue = ArrayDeque<View>(); queue.add(row)
                        var count = 0
                        while (queue.isNotEmpty() && count++ < 128) {
                            val part = queue.removeFirst()
                            if (part === row || entry(part) in setOf("item_header", "list_view_item", "list_view_item_footer",
                                    "list_view_item_footer_expand", "list_view_item_footer_jumpmore")) {
                                if (part.background != null) { fills[part] = part.background; part.background = null }
                            }
                            if (part is ViewGroup) for (j in 0 until part.childCount) queue.add(part.getChildAt(j))
                        }
                    }
                    if (signature != newSignature) WidgetForegroundController.prepare(card, list)
                }
                for (i in groups.size until cards.size) { cards[i].visibility = View.GONE; glass.remove(cards[i]) }
                signature = newSignature
            } catch (t: Throwable) {
                com.LiquidVivo.xposed.hooks.systemui.DiagnosticRecorder.record("search-results-error", "[search-results] $t")
            } finally { busy = false }
            return true
        }
    }
}
