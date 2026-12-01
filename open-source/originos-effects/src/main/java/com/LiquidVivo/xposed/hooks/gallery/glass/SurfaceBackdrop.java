package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

/** SurfaceView pixels are absent from View display lists. Copy only the strip under
 * the pill, asynchronously; never read back the window that contains the pill itself.
 */
final class SurfaceBackdrop {
    private static final WeakHashMap<ViewGroup, Frame> frames = new WeakHashMap<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final class Frame {
        Bitmap bitmap;
        Rect screen;
        boolean busy;
        long requested;
        long nextProbe;
        boolean demand = true;
        boolean queued;
        long searches, cacheHits, requests, successes, failures;
        long snapshotReuses;
        int lastResult = -1;
        final Rect crop = new Rect();
        WeakReference<SurfaceView> surface = new WeakReference<>(null);
        WeakReference<View> observer = new WeakReference<>(null);
        WeakReference<View> droplet = new WeakReference<>(null);
    }
    static void watch(ViewGroup page, View glass, View droplet) {
        Frame frame = frames.get(page);
        if (frame == null) { frame = new Frame(); frames.put(page, frame); }
        frame.observer = new WeakReference<>(glass);
        frame.droplet = new WeakReference<>(droplet);
    }
    static void requestRefresh(ViewGroup page) {
        Frame frame = frames.get(page);
        if (frame != null) frame.demand = true;
    }
    static void resetSource(ViewGroup page) {
        Frame frame = frames.get(page);
        if (frame == null) return;
        // Replace the frame so queued and in-flight copies from the previous
        // tab cannot publish, even if both tabs share the same SurfaceView.
        watchNewFrame(page, frame);
    }
    private static void watchNewFrame(ViewGroup page, Frame previous) {
        Frame frame = new Frame();
        frame.observer = previous.observer;
        frame.droplet = previous.droplet;
        frames.put(page, frame);
    }
    static String diagnosticState(ViewGroup page) {
        Frame f = frames.get(page);
        if (f == null) return "surface=unregistered";
        return "surfacePolicy=input-demand-v2 surfaceBound=" + (f.surface.get() != null)
                + " searches=" + f.searches + " cacheHits=" + f.cacheHits
                + " requests=" + f.requests + " successes=" + f.successes
                + " failures=" + f.failures + " lastResult=" + f.lastResult
                + " snapshotReuses=" + f.snapshotReuses
                + " queued=" + f.queued + " busy=" + f.busy + " demand=" + f.demand
                + " renderVerified=false";
    }
    static void release(ViewGroup page) { frames.remove(page); }
    static boolean hasSnapshot(ViewGroup page) {
        Frame frame = frames.get(page);
        SurfaceView surface = frame == null ? null : frame.surface.get();
        boolean available = frame != null && frame.bitmap != null && !frame.bitmap.isRecycled()
                && surface != null && surface.isShown();
        if (available) frame.snapshotReuses++;
        return available;
    }

    static void draw(Canvas canvas, ViewGroup page, int left, int top, int width, int height) {
        Frame frame = frames.get(page);
        if (frame == null) return;
        Rect crop = new Rect(left, top, left + width, top + height);
        // Both optical layers share one full-pill strip, so a small moving
        // droplet can never replace the pill's cache with a tab-sized capture.
        View glass = frame.observer.get();
        if (glass != null && glass.getWidth() > 0 && glass.getHeight() > 0) {
            int[] anchor = new int[2];
            glass.getLocationOnScreen(anchor);
            int margin = Math.round(32 * glass.getResources().getDisplayMetrics().density);
            crop.union(anchor[0] - margin, anchor[1] - margin,
                    anchor[0] + glass.getWidth() + margin, anchor[1] + glass.getHeight() + margin);
        }
        long now = SystemClock.uptimeMillis();
        SurfaceView surface = frame.surface.get();
        if (surface == null || !surface.isShown() || now >= frame.nextProbe) {
            if (now >= frame.nextProbe) {
                frame.searches++;
                surface = find(page, crop, 0, new int[]{256});
                frame.nextProbe = now + 500L;
            } else surface = null;
        } else frame.cacheHits++;
        if (surface == null) return;
        if (frame.surface.get() != surface) {
            frame.bitmap = null;
            frame.screen = null;
            frame.surface = new WeakReference<>(surface);
            frame.demand = true;
        }
        if (frame.bitmap != null && frame.screen != null && !frame.bitmap.isRecycled()) {
            Rect dst = new Rect(frame.screen);
            dst.offset(-left, -top);
            canvas.drawBitmap(frame.bitmap, null, dst, paint);
        }
        frame.crop.set(crop);
        if (!frame.demand || frame.busy || frame.queued) return;
        frame.queued = true;
        WeakReference<ViewGroup> owner = new WeakReference<>(page);
        WeakReference<SurfaceView> selected = new WeakReference<>(surface);
        // Submit outside RecordingCanvas recording. Copy completion only
        // publishes that result; it must never request another copy itself.
        main.postDelayed(() -> {
            frame.queued = false;
            ViewGroup current = owner.get();
            SurfaceView source = selected.get();
            if (current == null || frames.get(current) != frame || source == null
                    || frame.surface.get() != source || !source.isShown()) return;
            View observer = frame.observer.get();
            if (observer == null || !observer.isShown()) return;
            copy(current, frame, source, new Rect(frame.crop));
        }, Math.max(0L, 150L - (now - frame.requested)));
    }

    private static void copy(ViewGroup page, Frame frame, SurfaceView surface, Rect crop) {
        if (!frame.demand || frame.busy || !surface.getHolder().getSurface().isValid()) return;
        int[] pos = new int[2];
        surface.getLocationOnScreen(pos);
        if (!crop.intersect(pos[0], pos[1], pos[0] + surface.getWidth(), pos[1] + surface.getHeight())) return;
        Rect local = new Rect(crop);
        local.offset(-pos[0], -pos[1]);
        float scale = Math.min(1f, Math.min(512f / crop.width(), 192f / crop.height()));
        Bitmap target = Bitmap.createBitmap(Math.max(1, Math.round(crop.width() * scale)),
                Math.max(1, Math.round(crop.height() * scale)), Bitmap.Config.ARGB_8888);
        frame.busy = true;
        frame.requested = SystemClock.uptimeMillis();
        frame.demand = false;
        frame.requests++;
        WeakReference<ViewGroup> source = new WeakReference<>(page);
        try {
            PixelCopy.request(surface, local, target, result -> {
                frame.busy = false;
                ViewGroup owner = source.get();
                if (owner == null || frames.get(owner) != frame || frame.surface.get() != surface) return;
                frame.lastResult = result;
                if (result == PixelCopy.SUCCESS) {
                    frame.successes++;
                    frame.bitmap = target;
                    frame.screen = crop;
                    View observer = frame.observer.get();
                    if (observer instanceof LiquidGlassPanel && observer.isAttachedToWindow()) ((LiquidGlassPanel) observer).requestBackdropRefresh();
                    View droplet = frame.droplet.get();
                    if (droplet != null && droplet.isAttachedToWindow()) droplet.invalidate();
                } else frame.failures++;
            }, main);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            frame.busy = false;
            frame.failures++;
            GalleryGlassLog.error("gallery surface snapshot unavailable", failure);
        }
    }
    private static SurfaceView find(View view, Rect crop, int depth, int[] budget) {
        if (depth > 16 || --budget[0] < 0) return null;
        if (!view.isShown() || view.getAlpha() <= 0f) return null;
        if (view instanceof SurfaceView) {
            Rect visible = new Rect();
            return view.getGlobalVisibleRect(visible) && Rect.intersects(visible, crop) ? (SurfaceView) view : null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                SurfaceView match = find(group.getChildAt(i), crop, depth + 1, budget);
                if (match != null) return match;
            }
        }
        return null;
    }
}
