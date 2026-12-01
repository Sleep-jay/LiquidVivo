// Adapted from liuran001/WeChat-LiquidGlass, MIT; copyright (c) 2026 liuran001.
// Upstream revision f2d40f4e40172aa6728cbc70485ca8cf727b930c; see assets/gallery-glass-LICENSE.txt.
package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;

/**
 * Paints the host's pages into a glass capture.
 *
 * <p>Both panels sample the pages under the pill whenever they re-record. They
 * used to do it with {@code page.draw(canvas)}, which runs the page's own
 * drawing code again on top of the pass that has just drawn it, and that code
 * is the host's. WeChat's is the case in point: since 8.0.72 every page is a
 * {@code FrostedContentView}, whose {@code dispatchDraw} records all of its
 * children into an intermediate {@code RenderNode} of its own before drawing
 * that (8.0.78). Drawing the page again re-records that node, and a node with a
 * new display list is damaged over its whole bounds — the whole page, i.e. the
 * whole screen — so every re-capture of a pill-sized strip turned into a
 * full-screen redraw.
 *
 * <p>None of it has to run again. The pill is drawn after the pager, so by the
 * time a panel records, every page already holds this frame's display list, and
 * {@code ViewGroup.drawChild} on a hardware canvas hands that list over instead
 * of drawing the child anew. It is protected, hence the reflection; should it
 * ever be out of reach the gallery adapter retains the themed material.
 */
final class Backdrop {

    private static final java.util.WeakHashMap<ViewGroup, java.lang.ref.WeakReference<View>> navigation = new java.util.WeakHashMap<>();
    private static final class ProtectedViews {
        final java.util.ArrayList<java.lang.ref.WeakReference<View>> views = new java.util.ArrayList<>();
        long skipped;
        int[] ids = new int[0];
        String[] classes = new String[0];
        long scans, exhausted;
        final java.util.ArrayList<java.lang.ref.WeakReference<View>> dynamic = new java.util.ArrayList<>();
    }
    private static final java.util.WeakHashMap<ViewGroup, ProtectedViews> protectedViews = new java.util.WeakHashMap<>();
    private static final class ContentSource {
        final int pagerId, listId;
        boolean recommendationTab;
        long hits, misses, nativeTabCaptures;
        ContentSource(int pagerId, int listId) { this.pagerId = pagerId; this.listId = listId; }
    }
    private static final java.util.WeakHashMap<ViewGroup, ContentSource> contentSources = new java.util.WeakHashMap<>();
    static void preferListContent(ViewGroup page, int pagerId, int listId) {
        contentSources.put(page, new ContentSource(pagerId, listId));
    }
    static void setRecommendationTab(ViewGroup page, boolean selected) {
        ContentSource source = contentSources.get(page);
        if (source != null) source.recommendationTab = selected;
    }
    static void excludeView(ViewGroup page, View view) {
        ProtectedViews state = protectedViews.get(page);
        if (state == null) { state = new ProtectedViews(); protectedViews.put(page, state); }
        state.views.add(new java.lang.ref.WeakReference<>(view));
    }
    static void excludeDynamic(ViewGroup page, int[] ids, String[] classes) {
        ProtectedViews state = protectedViews.get(page);
        if (state == null) { state = new ProtectedViews(); protectedViews.put(page, state); }
        state.ids = ids.clone();
        state.classes = classes.clone();
    }
    static String diagnosticState(ViewGroup page) {
        ProtectedViews state = protectedViews.get(page);
        ContentSource source = contentSources.get(page);
        return "capturePolicy=all-page-actions-v2 listSourceHits=" + (source == null ? 0 : source.hits)
                + " listSourceMisses=" + (source == null ? 0 : source.misses)
                + " storeRecommendationTab=" + (source != null && source.recommendationTab)
                + " storeNativeTabCaptures=" + (source == null ? 0 : source.nativeTabCaptures)
                + " protectedViews=" + (state == null ? 0 : state.views.size())
                + " dynamicActions=" + (state == null ? 0 : state.dynamic.size())
                + " actionScans=" + (state == null ? 0 : state.scans)
                + " scanExhausted=" + (state == null ? 0 : state.exhausted)
                + " protectedSkips=" + (state == null ? 0 : state.skipped);
    }
    static void excludeNavigation(ViewGroup page, View host) {
        navigation.put(page, new java.lang.ref.WeakReference<>(host));
    }
    static void release(ViewGroup page) { navigation.remove(page); protectedViews.remove(page); contentSources.remove(page); }
    private static boolean containsNavigation(ViewGroup root, View branch) {
        java.lang.ref.WeakReference<View> ref = navigation.get(root);
        View current = ref == null ? null : ref.get();
        while (current != null && current != root) {
            if (current == branch) return true;
            current = current.getParent() instanceof View ? (View) current.getParent() : null;
        }
        return false;
    }
    private static Method sDrawChild;
    private static boolean sDrawChildResolved;

    /** Scratch; every caller is on the UI thread. */
    private static final int[] sPos = new int[2];
    private static final Rect sVisible = new Rect();
    /** drawChild's arguments, reused so a capture allocates nothing. */
    private static final Object[] sArgs = new Object[3];

    private Backdrop() {
    }

    /**
     * Draws the pages of {@code pager} that are on screen, with the screen
     * point ({@code left}, {@code top}) at the canvas origin and everything
     * beyond {@code width} x {@code height} from there clipped away.
     */
    static void draw(RecordingCanvas c, ViewGroup pager, boolean night,
                     int left, int top, int width, int height) {
        // Lay down the page colour first. Any part of the capture the pages do
        // not cover — which happens as soon as WeChat slides the bar past the
        // bottom of the content — is otherwise never drawn, and transparent
        // black turns into solid black once it goes through the blur.
        c.drawColor(night ? 0xFF111111 : 0xFFF7F7F7);
        // Gallery's grid already comes from an asynchronously copied Surface.
        // Do not replay the full native page as well as that same pixel source.
        if (pager.getContext().getPackageName().equals("com.vivo.gallery") && SurfaceBackdrop.hasSnapshot(pager)) {
            SurfaceBackdrop.draw(c, pager, left, top, width, height);
            return;
        }
        ProtectedViews state = protectedViews.get(pager);
        if (state != null && (state.ids.length > 0 || state.classes.length > 0)) {
            state.scans++;
            state.dynamic.clear();
            // Run only when a backdrop is recorded, never on spring-only frames.
            // Fail to the themed backdrop if an unfamiliar tree exceeds budget.
            if (!collectProtected(pager, state, 0, new int[]{4096})) {
                state.exhausted++;
                return;
            }
        }
        Method drawChild = drawChild();
        ViewGroup capture = pager;
        ContentSource preferred = contentSources.get(pager);
        if (preferred != null && preferred.recommendationTab) {
            View candidatePager = preferred.pagerId == 0 || preferred.listId == 0
                    ? null : pager.findViewById(preferred.pagerId);
            // Page-specific: only the visible native recommendation list. Other
            // tabs, including Flutter pages, retain their existing source.
            ViewGroup list = candidatePager == null ? null : findList(candidatePager, preferred.listId,
                    new Rect(left, top, left + width, top + height), 0, new int[]{2048});
            if (list != null) { capture = list; preferred.hits++; }
            else preferred.misses++;
        }
        if (drawChild != null) {
            try {
                if (drawRecorded(c, capture, drawChild, left, top, width, height)
                        && preferred != null && !preferred.recommendationTab) preferred.nativeTabCaptures++;
            } catch (Throwable t) {
                // Not retried: a reflective call that fails once will again.
                sDrawChild = null;
                GalleryGlassLog.error("recorded page capture failed; retaining material", t);
            }
        }
        // Gallery pages own a GL surface. Never re-enter their draw methods as a
        // fallback: retain the themed material if recorded capture is unavailable.
        SurfaceBackdrop.draw(c, pager, left, top, width, height);
    }

    private static ViewGroup findList(View view, int id, Rect crop, int depth, int[] budget) {
        if (depth > 24 || --budget[0] < 0 || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) return null;
        Rect visible = new Rect();
        if (!view.getGlobalVisibleRect(visible) || !Rect.intersects(visible, crop)) return null;
        if (view.getId() == id && view.getClass().getName().equals(
                "com.bbk.appstore.widget.recyclerview.PullRefreshRecyclerView") && view instanceof ViewGroup)
            return (ViewGroup) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                ViewGroup result = findList(group.getChildAt(i), id, crop, depth + 1, budget);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static boolean collectProtected(View view, ProtectedViews state, int depth, int[] budget) {
        if (view.getVisibility() != View.VISIBLE) return true;
        if (depth > 32 || --budget[0] < 0) return false;
        boolean protectedAction = false;
        for (int id : state.ids) if (id != 0 && view.getId() == id) { protectedAction = true; break; }
        if (!protectedAction) for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            for (String name : state.classes) if (type.getName().equals(name)) { protectedAction = true; break; }
            if (protectedAction || type == View.class) break;
        }
        if (protectedAction) {
            state.dynamic.add(new java.lang.ref.WeakReference<>(view));
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++)
                if (!collectProtected(group.getChildAt(i), state, depth + 1, budget)) return false;
        }
        return true;
    }

    /**
     * Draws each page from the display list the pager's own pass recorded.
     *
     * @return whether the pager has a visible page at all, drawn or culled
     */
    private static boolean drawRecorded(Canvas c, ViewGroup pager, Method drawChild,
                                        int left, int top, int width, int height)
            throws ReflectiveOperationException {
        // The pages sit in the pager's content space, which its own display
        // list shifts by the scroll before drawing them. That one shift puts
        // every page where it is on screen; drawChild adds each page's own
        // position and transform from its render node.
        ViewGeom.unscaledScreenPos(pager, sPos);
        float ox = sPos[0] - pager.getScrollX() - left;
        float oy = sPos[1] - pager.getScrollY() - top;
        // The capture's bounds, in that same content space.
        float cl = -ox;
        float ct = -oy;
        float cr = cl + width;
        float cb = ct + height;
        Object[] args = sArgs;
        args[0] = c;
        args[2] = pager.getDrawingTime();
        boolean sawPage = false;
        int save = c.save();
        try {
            c.translate(ox, oy);
            c.clipRect(cl, ct, cr, cb);
            for (int i = 0; i < pager.getChildCount(); i++) {
                View page = pager.getChildAt(i);
                if (page.getVisibility() != View.VISIBLE || containsNavigation(pager, page)) {
                    continue;
                }
                float pl = page.getLeft() + page.getTranslationX();
                float pt = page.getTop() + page.getTranslationY();
                if (pl >= cr || pt >= cb
                        || pl + page.getWidth() <= cl || pt + page.getHeight() <= ct) {
                    continue; // nowhere near the pill
                }
                if (page.getAnimation() != null) {
                    // Do not step ROM legacy animations twice in one frame.
                    continue;
                } else {
                    drawProtected(c, pager, page, drawChild, protectedViews.get(pager), 0);
                    sawPage = true;
                }
            }
        } finally {
            c.restoreToCount(save);
            // Held statically; must not keep the canvas or a page alive.
            args[0] = null;
            args[1] = null;
            args[2] = null;
        }
        return sawPage;
    }

    /** Never replay a native action button into our clipped backdrop canvas.
     * Descend only along its ancestor path; reuse ordinary sibling display lists.
     * No visibility, drawable, tint, alpha or material writes touch the action. */
    private static void drawProtected(Canvas canvas, ViewGroup parent, View branch, Method drawChild,
                                      ProtectedViews protectedState, int depth) throws ReflectiveOperationException {
        if (branch.getVisibility() != View.VISIBLE || depth > 32) return;
        boolean contains = false;
        if (protectedState != null) for (java.lang.ref.WeakReference<View> ref : protectedState.views) {
            View current = ref.get();
            if (current == branch) { protectedState.skipped++; return; }
            while (current != null) {
                if (current == branch) { contains = true; break; }
                current = current.getParent() instanceof View ? (View) current.getParent() : null;
            }
        }
        if (protectedState != null) for (java.lang.ref.WeakReference<View> ref : protectedState.dynamic) {
            View current = ref.get();
            if (current == branch) { protectedState.skipped++; return; }
            while (current != null) {
                if (current == branch) { contains = true; break; }
                current = current.getParent() instanceof View ? (View) current.getParent() : null;
            }
        }
        if (!contains) {
            sArgs[1] = branch;
            drawChild.invoke(parent, sArgs);
            return;
        }
        if (!(branch instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) branch;
        int save = canvas.save();
        try {
            canvas.translate(branch.getLeft(), branch.getTop());
            canvas.concat(branch.getMatrix());
            canvas.translate(-branch.getScrollX(), -branch.getScrollY());
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child.getAnimation() == null)
                    drawProtected(canvas, group, child, drawChild, protectedState, depth + 1);
            }
        } finally { canvas.restoreToCount(save); }
    }

    private static Method drawChild() {
        if (!sDrawChildResolved) {
            sDrawChildResolved = true;
            try {
                Method m = ViewGroup.class.getDeclaredMethod("drawChild",
                        Canvas.class, View.class, long.class);
                m.setAccessible(true);
                sDrawChild = m;
            } catch (Throwable t) {
                GalleryGlassLog.error(
                        "ViewGroup.drawChild unavailable; retaining material", t);
            }
        }
        return sDrawChild;
    }
}
