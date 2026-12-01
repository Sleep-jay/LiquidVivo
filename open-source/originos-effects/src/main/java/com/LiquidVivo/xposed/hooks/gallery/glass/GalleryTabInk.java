package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import java.util.Arrays;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

/** A colour-free glyph mask shared by the resting and covered passes. Neither
 * pass depends on which native tab is selected or on a RenderNode layer filter. */
final class GalleryTabInk extends View {
    private static final WeakHashMap<Class<?>, Method[]> lottieGetters = new WeakHashMap<>();
    private final ViewGroup row;
    private final boolean clock;
    private final boolean nativeAccent;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix transform = new Matrix();
    private final RectF iconRect = new RectF();
    private final java.util.HashMap<String, Drawable> notesGlyphs = new java.util.HashMap<>();
    private long notesStableDraws, notesMissingGlyphs;
    private Bitmap mask;
    private Bitmap scratch;
    private Bitmap fabSample;
    private long signature = Long.MIN_VALUE;
    private int grey;
    private int accent;
    private int icons;
    private int populatedIcons;
    private boolean ready;
    private long lastMaskCapture;
    private long lastProbe;
    private long probes, probeSkips;
    String diagnosticState() { return "inkPolicy=stable-glyphs-v4 probes=" + probes + " skips=" + probeSkips
            + " notesStableDraws=" + notesStableDraws + " notesMissingGlyphs=" + notesMissingGlyphs; }
    void requestSync() { lastProbe = 0L; signature = Long.MIN_VALUE; }
    private long nextFabAttempt;
    private int fabAttemptSelection = -1;
    private int fabAttempts;
    private View sampledFab;
    private int sampledSelection = -1;

    GalleryTabInk(Context context, ViewGroup row, boolean night, boolean clock, boolean nativeAccent) {
        super(context);
        GlassColorSpace.configure(this);
        this.row = row;
        this.clock = clock;
        this.nativeAccent = nativeAccent;
        setTheme(night);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setTheme(boolean night) {
        GlassColorSpace.configure(this);
        grey = night ? 0xFFAAAAAF : 0xFF9D9DA3;
        accent = nativeAccent ? grey : clock ? (night ? 0xFFEF5F5A : 0xFFED4D47) : 0xFFFFC400;
        int id = getResources().getIdentifier(clock ? "theme_color" : "gallery_primary_color_yellow",
                "color", getContext().getPackageName());
        if (!nativeAccent && id != 0) try { accent = getContext().getColor(id); } catch (RuntimeException ignored) { }
        if (nativeAccent) {
            android.util.TypedValue value = new android.util.TypedValue();
            if (getContext().getTheme().resolveAttribute(android.R.attr.colorAccent, value, true)) {
                try { accent = value.resourceId != 0 ? getContext().getColor(value.resourceId) : value.data; }
                catch (RuntimeException ignored) { }
            }
        }
        signature = Long.MIN_VALUE;
        sampledFab = null;
        sampledSelection = -1;
        lastMaskCapture = 0L;
        lastProbe = 0L;
        nextFabAttempt = 0L;
        fabAttempts = 0;
        fabAttemptSelection = -1;
        invalidate();
    }

    private long fingerprint(View v, int depth) {
        long hash = v.getWidth() * 31L + v.getHeight() + v.getLeft() * 97L + v.getTop() * 193L;
        hash = hash * 31 + v.getVisibility();
        hash = hash * 31 + Float.floatToIntBits(v.getTranslationX());
        hash = hash * 31 + Float.floatToIntBits(v.getTranslationY());
        hash = hash * 31 + Float.floatToIntBits(v.getScaleX());
        hash = hash * 31 + Float.floatToIntBits(v.getScaleY());
        if (v instanceof TextView) hash = hash * 31 + ((TextView) v).getText().hashCode();
        if (v instanceof ImageView) {
            Drawable d = ((ImageView) v).getDrawable();
            hash = hash * 31 + System.identityHashCode(d);
            if (d != null) {
                hash = hash * 31 + Arrays.hashCode(d.getState());
                hash = hash * 31 + d.getBounds().hashCode();
                hash = hash * 31 + d.getLevel();
                // Gallery loads Lottie composition asynchronously into the SAME
                // drawable; state/bounds/identity alone cannot observe readiness.
                if (d.getClass().getName().equals("com.airbnb.lottie.LottieDrawable")) {
                    Method[] getters = lottieGetters.get(d.getClass());
                    if (getters == null) {
                        getters = new Method[2];
                        try { getters[0] = d.getClass().getMethod("getComposition"); } catch (NoSuchMethodException ignored) { }
                        try { getters[1] = d.getClass().getMethod("getProgress"); } catch (NoSuchMethodException ignored) { }
                        lottieGetters.put(d.getClass(), getters);
                    }
                    try {
                        if (getters[0] != null) hash = hash * 31 + System.identityHashCode(getters[0].invoke(d));
                        // Once a complete mask exists, Lottie progress alone
                        // must not trigger bitmap raster/readback during photo scrolling.
                        if (!ready && getters[1] != null) hash = hash * 31 + Float.floatToIntBits(((Number) getters[1].invoke(d)).floatValue());
                    } catch (ReflectiveOperationException | RuntimeException ignored) { }
                }
            }
        }
        if (v instanceof ViewGroup && depth < 6) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) hash = hash * 31 + fingerprint(group.getChildAt(i), depth + 1);
        }
        return hash;
    }

    boolean sync() {
        if (row.getWidth() <= 0 || getWidth() <= 0 || getHeight() <= 0) return false;
        long probeNow = android.os.SystemClock.uptimeMillis();
        // Throttle BEFORE recursive fingerprint/reflection, rather than after.
        if (mask != null && probeNow - lastProbe < (ready ? 120L : 32L)) { probeSkips++; return false; }
        lastProbe = probeNow;
        probes++;
        int previousAccent = accent;
        updateClockAccent();
        long next = ((fingerprint(row, 0) * 31 + getWidth()) * 31 + getHeight()) * 31
                + TabBarBridge.selectedIndex(row);
        if (signature == next) return previousAccent != accent;
        if (nativeAccent) {
            Integer colour = selectedThemeColour(row, 0);
            if (colour != null) accent = colour;
        }
        long now = android.os.SystemClock.uptimeMillis();
        // Once visible, keep the existing mask while native vector animations
        // advance. Raster work is capped at 30Hz; droplet motion remains per-frame.
        if (mask != null && now - lastMaskCapture < 32L) {
            postInvalidateDelayed(32L - (now - lastMaskCapture));
            return previousAccent != accent;
        }
        Bitmap previous = mask;
        if (scratch == null || scratch.getWidth() != getWidth() || scratch.getHeight() != getHeight()) {
            scratch = Bitmap.createBitmap(getWidth(), getHeight(), Bitmap.Config.ALPHA_8);
        }
        mask = scratch;
        mask.eraseColor(Color.TRANSPARENT);
        icons = 0;
        populatedIcons = 0;
        recordLeaves(new Canvas(mask), row, 0);
        ready = flexibleReadiness ? tabsPopulated() : icons == TabBarBridge.count(row) && populatedIcons == icons;
        boolean publish = ready || previous == null;
        if (publish) {
            scratch = previous;
            signature = next;
        } else {
            // Never replace a complete visible mask with a partially initialized frame.
            scratch = mask;
            mask = previous;
            signature = next;
        }
        lastMaskCapture = now;
        invalidate();
        return publish || previousAccent != accent;
    }

    // Read the selected state colour even while another tab is covered by the
    // droplet. Its clipped yellow/red/accent pass never depends on selection.
    private Integer selectedThemeColour(View view, int depth) {
        if (view.getVisibility() != VISIBLE || depth > 6) return null;
        android.content.res.ColorStateList colours = null;
        if (view instanceof TextView) colours = ((TextView) view).getTextColors();
        else if (view instanceof ImageView) colours = ((ImageView) view).getImageTintList();
        if (colours != null) {
            int[][] states = {{android.R.attr.state_enabled, android.R.attr.state_selected},
                    {android.R.attr.state_enabled, android.R.attr.state_checked}, view.getDrawableState()};
            for (int[] state : states) {
                int colour = colours.getColorForState(state, colours.getDefaultColor());
                int max = Math.max(Color.red(colour), Math.max(Color.green(colour), Color.blue(colour)));
                int min = Math.min(Color.red(colour), Math.min(Color.green(colour), Color.blue(colour)));
                if (Color.alpha(colour) > 200 && max - min > 40) return colour;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Integer colour = selectedThemeColour(group.getChildAt(i), depth + 1);
                if (colour != null) return colour;
            }
        }
        return null;
    }

    private void recordLeaves(Canvas canvas, View view, int depth) {
        if (view.getVisibility() != VISIBLE || depth > 6 || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        if (drawNotesGlyph(canvas, view)) return;
        if (view instanceof TextView || view instanceof ImageView) {
            transform.reset();
            view.transformMatrixToGlobal(transform);
            transformMatrixToLocal(transform);
            int save = canvas.save();
            canvas.concat(transform);
            if (view instanceof ImageView) {
                icons++;
                ImageView image = (ImageView) view;
                Drawable source = image.getDrawable();
                if (source != null) {
                    // Finish only our clone's state transition; never mutate the ROM drawable.
                    Drawable.ConstantState state = source.getConstantState();
                    Drawable copy = state != null ? state.newDrawable(getResources()).mutate() : null;
                    if (copy != null) {
                        copy.setState(image.getDrawableState());
                        copy.setLevel(source.getLevel());
                        copy.jumpToCurrentState();
                        Rect bounds = source.getBounds();
                        if (bounds.isEmpty()) copy.setBounds(0, 0,
                                Math.max(1, copy.getIntrinsicWidth()), Math.max(1, copy.getIntrinsicHeight()));
                        else copy.setBounds(bounds);
                        canvas.translate(image.getPaddingLeft(), image.getPaddingTop());
                        canvas.concat(image.getImageMatrix());
                        copy.draw(canvas);
                    } else image.draw(canvas);
                }
            } else {
                TextView text = (TextView) view;
                if (text.getLayout() != null) {
                    // getBaseline includes TextView's gravity offset. Music's
                    // Home label fills its tab vertically, unlike its siblings.
                    android.text.Layout layout = text.getLayout();
                    int baseline = text.getBaseline();
                    int top = baseline >= 0 && layout.getLineCount() > 0
                            ? baseline - layout.getLineBaseline(0) : text.getExtendedPaddingTop();
                    canvas.translate(text.getTotalPaddingLeft(), top);
                    text.getLayout().draw(canvas);
                }
            }
            canvas.restoreToCount(save);
            if (view instanceof ImageView) {
                iconRect.set(0, 0, view.getWidth(), view.getHeight());
                transform.mapRect(iconRect);
                if (!hasPixels(iconRect)) {
                    // Some animated-vector ConstantStates start with an empty
                    // path. Reuse the live drawable's initialized state read-only.
                    int fallback = canvas.save();
                    canvas.concat(transform);
                    view.draw(canvas);
                    canvas.restoreToCount(fallback);
                }
                if (hasPixels(iconRect)) populatedIcons++;
            }
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) recordLeaves(canvas, group.getChildAt(i), depth + 1);
        }
    }

    /** Notes switches between symbol/Lottie/static drawables with different
     * internal scale. Use the ROM's verified normal vector for the optical mask,
     * at one fixed icon size. Never alter its live animation or drawable. */
    private boolean drawNotesGlyph(Canvas canvas, View view) {
        if (!(view instanceof ImageView) || !getContext().getPackageName().equals("com.android.notes")) return false;
        int iconId = getResources().getIdentifier("icon", "id", "com.android.notes");
        if (view.getId() != iconId) return false;
        View tab = view;
        while (tab.getParent() instanceof View && tab.getParent() != row) tab = (View) tab.getParent();
        if (tab.getParent() != row) return false;
        String entry;
        try { entry = getResources().getResourceEntryName(tab.getId()); }
        catch (android.content.res.Resources.NotFoundException failure) { return false; }
        String name;
        switch (entry) {
            case "note": name = view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL
                    ? "vd_navigation_icon_notes_rtl_normal" : "vd_navigation_icon_notes_normal"; break;
            case "tab_todo": name = "vd_navigation_icon_todo_normal"; break;
            case "tab_word": name = "vd_navigation_icon_word_normal"; break;
            case "folder": name = "vd_navigation_icon_my_normal"; break;
            default: return false;
        }
        Drawable glyph = notesGlyphs.get(name);
        if (glyph == null) {
            int id = getResources().getIdentifier(name, "drawable", "com.android.notes");
            if (id == 0) { notesMissingGlyphs++; return false; }
            try { glyph = getContext().getDrawable(id).mutate(); }
            catch (RuntimeException failure) { notesMissingGlyphs++; return false; }
            notesGlyphs.put(name, glyph);
        }
        transform.reset();
        view.transformMatrixToGlobal(transform);
        transformMatrixToLocal(transform);
        float[] centre = {view.getWidth() * .5f, view.getHeight() * .5f};
        transform.mapPoints(centre);
        int size = Math.round(28f * getResources().getDisplayMetrics().density);
        int left = Math.round(centre[0] - size * .5f), top = Math.round(centre[1] - size * .5f);
        glyph.setBounds(left, top, left + size, top + size);
        glyph.draw(canvas);
        icons++; populatedIcons++; notesStableDraws++;
        return true;
    }

    private boolean flexibleReadiness;
    public void setFlexibleReadiness(boolean flexible) { flexibleReadiness = flexible; }

    // Music may use text glyphs instead of ImageViews, and badges add images.
    // Check each visible native tab rather than requiring exactly one image.
    private boolean tabsPopulated() {
        for (int i = 0; i < TabBarBridge.count(row); i++) {
            View tab = TabBarBridge.tabAt(row, i);
            transform.reset();
            tab.transformMatrixToGlobal(transform);
            transformMatrixToLocal(transform);
            iconRect.set(0, 0, tab.getWidth(), tab.getHeight());
            transform.mapRect(iconRect);
            if (!hasPixels(iconRect)) return false;
        }
        return TabBarBridge.count(row) > 0;
    }

    private boolean hasPixels(RectF bounds) {
        int l = Math.max(0, (int) bounds.left), t = Math.max(0, (int) bounds.top);
        int r = Math.min(mask.getWidth(), (int) Math.ceil(bounds.right));
        int b = Math.min(mask.getHeight(), (int) Math.ceil(bounds.bottom));
        for (int y = t; y < b; y += 3) for (int x = l; x < r; x += 3)
            if (Color.alpha(mask.getPixel(x, y)) > 8) return true;
        return false;
    }

    private void drawTinted(Canvas canvas, int color) {
        if (mask == null) return;
        Integer night = GlassColorSpace.begin(canvas);
        try {
            paint.setColor(color);
            canvas.drawBitmap(mask, 0f, 0f, paint);
        } finally { GlassColorSpace.end(canvas, night); }
    }

    @Override protected void onDraw(Canvas canvas) {
        Integer night = GlassColorSpace.begin(canvas);
        try { drawTinted(canvas, grey); } finally { GlassColorSpace.end(canvas, night); }
    }

    /** The caller clips in the droplet's coordinates. The full transform keeps
     * this mask aligned with the grey copy during stretch, overflow and motion. */
    boolean drawLensSource(Canvas canvas, View droplet, Path coverage) {
        if (mask == null) return false;
        // Compose the SAME mask twice before refraction: permanent grey glyphs,
        // then accent only at the geometric droplet intersection. No ROM redraw.
        drawMapped(canvas, droplet, grey);
        int save = canvas.save();
        try {
            canvas.clipPath(coverage);
            drawMapped(canvas, droplet, accent);
        } finally { canvas.restoreToCount(save); }
        return true;
    }

    void drawCovered(Canvas canvas, View droplet) {
        drawMapped(canvas, droplet, accent);
    }

    private void drawMapped(Canvas canvas, View droplet, int colour) {
        transform.reset();
        transformMatrixToGlobal(transform);
        droplet.transformMatrixToLocal(transform);
        int save = canvas.save();
        canvas.concat(transform);
        try { drawTinted(canvas, colour); } finally { canvas.restoreToCount(save); }
    }

    private void updateClockAccent() {
        // Do not rasterize the floating action button on the first content frame.
        if (!clock || mask == null) return;
        int selected = TabBarBridge.selectedIndex(row);
        if (sampledFab != null && sampledFab.isAttachedToWindow() && sampledFab.isShown()
                && selected == sampledSelection) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (fabAttemptSelection != selected) {
            fabAttemptSelection = selected;
            fabAttempts = 0;
            nextFabAttempt = 0L;
        }
        // Missing/transparent FABs must not trigger repeated software draws.
        if (fabAttempts >= 2 || now < nextFabAttempt) return;
        fabAttempts++;
        nextFabAttempt = now + 250L;
        View fab = null;
        for (String name : new String[]{"bt_add_time", "bt_add_alarm", "bt_start"}) {
            int id = getResources().getIdentifier(name, "id", getContext().getPackageName());
            View candidate = id == 0 ? null : getRootView().findViewById(id);
            if (candidate != null && candidate.isShown() && candidate.getWidth() > 0 && candidate.getHeight() > 0
                    && candidate.getClass().getName().equals("com.originui.widget.button.fab.VFabButton")) {
                fab = candidate;
                break;
            }
        }
        if (fab == null) return;
        // Sample this small known button, once per page/theme, rather than the
        // window or private obfuscated fields. Avoid the white plus in its centre.
        if (fabSample == null) fabSample = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        fabSample.eraseColor(Color.TRANSPARENT);
        Canvas sample = new Canvas(fabSample);
        sample.scale(32f / fab.getWidth(), 32f / fab.getHeight());
        try {
            fab.draw(sample);
            int color = fabSample.getPixel(9, 16);
            int max = Math.max(Color.red(color), Math.max(Color.green(color), Color.blue(color)));
            int min = Math.min(Color.red(color), Math.min(Color.green(color), Color.blue(color)));
            if (Color.alpha(color) > 200 && max - min > 40) {
                accent = color | 0xFF000000;
                sampledFab = fab;
                sampledSelection = selected;
            }
        } catch (RuntimeException ignored) { /* The host's theme_color remains the fallback. */ }
    }
}
