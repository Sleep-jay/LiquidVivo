// Adapted from liuran001/WeChat-LiquidGlass, MIT; copyright (c) 2026 liuran001.
// Upstream revision f2d40f4e40172aa6728cbc70485ca8cf727b930c; see assets/gallery-glass-LICENSE.txt.
package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.LinearGradient;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;

/** A clear selection lens. The input is the page plus grey/accent glyphs,
 * with accent clipped to physical coverage BEFORE optical displacement.
 * Only the shader fallback paints flat accent glyphs above the surface. */
final class DropletPanel extends View {
    private final com.example.liquidglass.DirectionalRimOverlay mDirectionalRim =
            new com.example.liquidglass.DirectionalRimOverlay();

    /** KernelSU: refractionHeight = 10.dp * progress, on a 56dp-tall droplet. */
    private static final float REFRACTION_DP = 10f;
    /** KernelSU: refractionAmount = 14.dp * progress, on a 56dp-tall droplet. */
    private static final float AMOUNT_DP = 14f;
    /** KernelSU: chromaticAberration = 0.5f. */
    private static final float ABERRATION = 0.5f;
    /** Slightly wider than the previous ~15% rim, without reaching the centre. */
    private static final float REFRACTION_FRACTION = 0.28f;
    private float mBlurDp = 1f;
    private float mOpacity = 0.18f;
    private static final float BACKDROP_SATURATION = 1.5f;
    /**
     * KernelSU: {@code LocalFloatingBottomBarTabScale = lerp(1f, 1.2f, progress)}.
     *
     * <p>Halved here. KernelSU's droplet is 56dp tall around a ~42dp icon-plus-
     * label stack; WeChat's bar is a third shorter (46dp of droplet) while its
     * tabs are just as big, so there is far less room to grow into and a full
     * 1.2× pushes the icon straight through the rim.
     */
    private static final float TAB_ZOOM = 0.1f;

    private static final String LENS_SHADER = ""
            + "uniform shader content;\n"
            + "uniform float2 size;\n"
            + "uniform float2 offset;\n"
            + "uniform float4 cornerRadii;\n"
            + "uniform float refractionHeight;\n"
            + "uniform float refractionAmount;\n"
            + "uniform float depthEffect;\n"
            + "uniform float chromaticAberration;\n"
            + LiquidGlassPanel.SDF_SOURCE
            + "float circleMap(float x) { return 1.0 - sqrt(max(0.0, 1.0 - clamp(x, 0.0, 1.0) * clamp(x, 0.0, 1.0))); }\n"
            + "half4 main(float2 coord) {\n"
            + "    float2 halfSize = size * 0.5;\n"
            + "    float2 centeredCoord = (coord + offset) - halfSize;\n"
            + "    float radius = radiusAt(coord, cornerRadii);\n"
            + "    float sd = sdRoundedRect(centeredCoord, halfSize, radius);\n"
            + "    if (-sd >= refractionHeight) { return content.eval(coord); }\n"
            + "    sd = min(sd, 0.0);\n"
            + "    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;\n"
            + "    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));\n"
            + "    float2 radial = centeredCoord / max(length(centeredCoord), 0.001);\n"
            + "    float2 gradient = gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * radial;\n"
            + "    float2 grad = gradient / max(length(gradient), 0.001);\n"
            + "    float2 refractedCoord = coord + d * grad;\n"
            + "    float dispersionIntensity = chromaticAberration"
            + "            * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));\n"
            + "    float2 dispersedCoord = d * grad * dispersionIntensity;\n"
            + "    half4 color = half4(0.0);\n"
            + "    half4 red = content.eval(refractedCoord + dispersedCoord);\n"
            + "    color.r += red.r / 3.5; color.a += red.a / 7.0;\n"
            + "    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));\n"
            + "    color.r += orange.r / 3.5; color.g += orange.g / 7.0; color.a += orange.a / 7.0;\n"
            + "    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));\n"
            + "    color.r += yellow.r / 3.5; color.g += yellow.g / 3.5; color.a += yellow.a / 7.0;\n"
            + "    half4 green = content.eval(refractedCoord);\n"
            + "    color.g += green.g / 3.5; color.a += green.a / 7.0;\n"
            + "    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));\n"
            + "    color.g += cyan.g / 3.5; color.b += cyan.b / 3.0; color.a += cyan.a / 7.0;\n"
            + "    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));\n"
            + "    color.b += blue.b / 3.0; color.a += blue.a / 7.0;\n"
            + "    half4 purple = content.eval(refractedCoord - dispersedCoord);\n"
            + "    color.r += purple.r / 7.0; color.b += purple.b / 3.0; color.a += purple.a / 7.0;\n"
            + "    return color;\n"
            + "}\n";

    private final WeakReference<ViewGroup> mPagerRef;
    private WeakReference<ViewGroup> mTabRowRef;
    private final float mDensity;
    private final int mPad;
    private boolean mNight;

    private final RenderNode mNode = new RenderNode("wxDroplet");
    /** Page-only layer, blurred before the clear tab copy is composited over it. */
    private final RenderNode mBackdropNode = new RenderNode("wxDropletBackdrop");
    private RenderEffect mBackdropEffect;
    /**
     * AGSL, so Android 13; null below it, or once a shader has been rejected,
     * and the droplet then stays the plain tinted capsule it is at rest.
     */
    private RuntimeShader mLens;
    private RenderEffect mLensEffect;
    private int mEffectW = -1, mEffectH = -1;
    private float mEffectBand = -1f, mEffectProgress = -1f;
    private long mEffectBuilds;

    private final Paint mPressTint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHighlight = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mClip = new Path();
    private final Paint mPillSurface = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Reused across draws rather than allocated per frame.
    private final int[] mSelf = new int[2];
    private WeakReference<View> mPillRef = new WeakReference<>(null);

    /** The glass pill, redrawn into the droplet's backdrop as KernelSU does. */
    void setPill(View pill) {
        mPillRef = new WeakReference<>(pill);
    }

    /**
     * Half-height of a tab's content stack, measured from the tab's centre.
     *
     * <p>WeChat wraps the icon and the label in one container, so its bounds
     * are what has to clear the lens.
     */
    private static float contentHalfHeight(ViewGroup tabRow) {
        if (tabRow == null || tabRow.getChildCount() == 0) {
            return 0f;
        }
        View tab = TabBarBridge.tabAt(tabRow, 0);
        if (tab == null || tab.getHeight() <= 0) {
            return 0f;
        }
        float centre = tab.getHeight() * 0.5f;
        if (!(tab instanceof ViewGroup) || ((ViewGroup) tab).getChildCount() == 0) {
            return centre;
        }
        View content = ((ViewGroup) tab).getChildAt(0);
        // QQ's Material TabView exposes a full-column RelativeLayout here, not
        // the tight icon+label stack WeChat exposes. Treating 0..tabHeight as
        // content leaves no room for a rim and clamps the lens to almost zero.
        if (content.getVisibility() != VISIBLE || content.getHeight() <= 0
                || (content.getTop() <= 1
                && content.getBottom() >= tab.getHeight() - 1)) {
            return -1f;
        }
        return Math.max(centre - content.getTop(),
                content.getTop() + content.getHeight() - centre);
    }

    private GalleryTabInk mInk;
    void setInk(GalleryTabInk ink) { mInk = ink; }
    private float mProgress;
    private long mLensDraws, mFallbackDraws, mInkSourceDraws, mLensFailures;
    private String mLastState = "not-drawn";
    private String mLastFailure = "none";
    String diagnosticState() {
        return "policy=covered-ink-before-lens-v1 shaderReady=" + (mLens != null)
                + " night=" + mNight + " opacity=" + mOpacity + " blurDp=" + mBlurDp
                + " surfaceOpacity=" + (mOpacity * mOpacity) + " progress=" + mProgress + " lensRecorded=" + mLensDraws
                + " inkSourceRecorded=" + mInkSourceDraws + " flatFallbacks=" + mFallbackDraws
                + " effectBuilds=" + mEffectBuilds + " failures=" + mLensFailures + " failureType=" + mLastFailure + " state=" + mLastState + " renderVerified=false";
    }

    DropletPanel(Context ctx, ViewGroup pager, ViewGroup tabRow,
                 float density, boolean night) {
        super(ctx);
        GlassColorSpace.configure(this);
        GlassColorSpace.configure(mNode);
        GlassColorSpace.configure(mBackdropNode);
        mPagerRef = new WeakReference<>(pager);
        mTabRowRef = new WeakReference<>(tabRow);
        mDensity = density;
        mPad = Math.round(AMOUNT_DP * density) + Math.round(density * 4f);

        if (Build.VERSION.SDK_INT >= LiquidGlassPanel.LENS_MIN_SDK) {
            try {
                mLens = new RuntimeShader(LENS_SHADER);
                ColorMatrix saturation = new ColorMatrix();
                saturation.setSaturation(BACKDROP_SATURATION);
                RenderEffect saturate = RenderEffect.createColorFilterEffect(
                        new ColorMatrixColorFilter(saturation));
                float blur = mBlurDp * density;
                mBackdropEffect = RenderEffect.createBlurEffect(
                        blur, blur, saturate, Shader.TileMode.CLAMP);
            } catch (Throwable t) {
                mLens = null;
                mLensFailures++;
                mLastFailure = t.getClass().getSimpleName();
                GalleryGlassLog.error("droplet shader rejected", t);
            }
        }
        setTheme(night);

        mHighlight.setStyle(Paint.Style.STROKE);
        mHighlight.setStrokeWidth(density);
        mHighlight.setColor(0x1FFFFFFF);
        setWillNotDraw(false);
    }

    /** Updates the resting wash and lens fallback without stacking a background. */
    void setTheme(boolean night) {
        GlassColorSpace.configure(this);
        mNight = night;
        // Keep transparency endpoints, but use a clearer lens than its base pill.
        // E.g. 82% transparency gives a 3.24% lens fill rather than another 18%.
        mPillSurface.setColor(night ? 0xFF2C2C2E : 0xFFF2F2F7);
        mPillSurface.setAlpha(Math.round(255 * mOpacity * mOpacity));
        mPressTint.setColor(0x03FFFFFF);
        updateRim();
        invalidate();
    }

    void setAppearance(float transparency, float blurDp) {
        float opacity = 1f - Math.max(0f, Math.min(1f, transparency));
        float blur = Math.max(0f, Math.min(12f, blurDp));
        if (mOpacity == opacity && mBlurDp == blur) return;
        mOpacity = opacity;
        mBlurDp = blur;
        ColorMatrix saturation = new ColorMatrix();
        saturation.setSaturation(BACKDROP_SATURATION);
        RenderEffect saturate = RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(saturation));
        mBackdropEffect = blur > 0f ? RenderEffect.createBlurEffect(blur * mDensity, blur * mDensity,
                saturate, Shader.TileMode.CLAMP) : saturate;
        setTheme(mNight);
    }

    /** Rebinds the tab row when the host app rebuilds its dynamic bottom bar. */
    void setTabRow(ViewGroup tabRow) {
        mTabRowRef = new WeakReference<>(tabRow);
        invalidate();
    }

    /** Press progress, 0..1, driven by the drag controller's spring. */
    void setProgress(float p) {
        if (mProgress != p) {
            mProgress = p;
            invalidate();
        }
    }

    /**
     * Re-captures the backdrop. translationX moves the view on the render thread
     * without redrawing it, so without this the refracted content freezes at
     * whatever was underneath when the press began.
     */
    void refresh() {
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        mClip.reset();
        float r = h * 0.5f;
        mClip.addRoundRect(0, 0, w, h, r, r, Path.Direction.CW);
        updateRim();
    }

    private void updateRim() {
        if (getWidth() <= 0 || getHeight() <= 0) return;
        // A narrow directional specular edge, never a filled shadow disk.
        mHighlight.setShader(new LinearGradient(0f, 0f, getWidth(), getHeight(),
                mNight ? new int[]{0xAFFFFFFF, 0x20FFFFFF, 0x05FFFFFF, 0x60FFFFFF}
                       : new int[]{0xDFFFFFFF, 0x38FFFFFF, 0x08FFFFFF, 0x8FFFFFFF},
                new float[]{0f, .28f, .68f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        com.example.liquidglass.GlassRimSettings.INSTANCE.track(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        com.example.liquidglass.GlassRimSettings.INSTANCE.untrack(this);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Integer night = GlassColorSpace.begin(canvas);
        try { drawOwnContent(canvas); } finally { GlassColorSpace.end(canvas, night); }
    }

    private void drawOwnContent(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float radius = h * 0.5f;
        // Keep a visible resting lens: the indicator must stay visible between tabs,
        // even when the press spring has returned to zero.
        float p = Math.max(0.65f, Math.min(1f, mProgress));

        boolean drewLens = false;
        if (mLens != null && p > 0.01f && canvas.isHardwareAccelerated()) {
            try {
                drewLens = drawLens(canvas, w, h, radius, p);
            } catch (Throwable t) {
                mLens = null;
                mLensFailures++;
                mLastFailure = t.getClass().getSimpleName();
                GalleryGlassLog.error("droplet lens failed", t);
            }
        }

        // Surface and covered ink are in the lens input. A flat copy is fallback-only.
        if (!drewLens) {
            mFallbackDraws++;
            mLastState = mLens == null ? "flat-no-shader" : "flat-no-hardware-or-source";
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, mPillSurface);
            drawSurfaceTints(canvas, 0f, 0f, w, h, radius, p);

        }
        if (p > 0f && !mDirectionalRim.draw(canvas, w, h, radius, !mNight, .65f + .35f * p)) {
            mHighlight.setAlpha(Math.round(255 * (.65f + .35f * p)));
            float half = mHighlight.getStrokeWidth() * 0.5f;
            canvas.drawRoundRect(half, half, w - half, h - half,
                    radius - half, radius - half, mHighlight);

        }
        if (!drewLens && mInk != null) {
            int save = canvas.save();
            canvas.clipPath(mClip);
            mInk.drawCovered(canvas, this);
            canvas.restoreToCount(save);
        }
    }

    /** Draws the resting wash and press tint below tab content. */
    private void drawSurfaceTints(Canvas canvas, float left, float top,
                                  float right, float bottom, float radius, float p) {
        // No grey/black veil. The single transparent surface and thin rim
        // define the bead; coloured glyphs remain crisp before refraction.
        int pressAlpha = Math.round(0x03 * p);
        if (pressAlpha > 0) {
            mPressTint.setAlpha(pressAlpha);
            canvas.drawRoundRect(left, top, right, bottom,
                    radius, radius, mPressTint);
        }
    }

    /** Records the whole droplet-sized page capture before any tabs are added. */
    private void recordBlurredBackdrop(int nw, int nh, int[] self) {
        ViewGroup pager = mPagerRef.get();
        if (pager == null) {
            return;
        }
        mBackdropNode.setPosition(0, 0, nw, nh);
        RecordingCanvas c = mBackdropNode.beginRecording(nw, nh);
        Integer backdropNight = GlassColorSpace.begin(c);
        try {
            View pill = mPillRef.get();
            if (pill instanceof LiquidGlassPanel) ((LiquidGlassPanel) pill).drawCachedBackdrop(c, self[0] - mPad, self[1] - mPad);
        } finally {
            GlassColorSpace.end(c, backdropNight);
            mBackdropNode.endRecording();
        }
        mBackdropNode.setRenderEffect(mBackdropEffect);
    }

    /**
     * Builds the lens input from the already-blurred page, the glass surface,
     * and clear grey/accent glyphs before the single optical pass.
     */
    private void paintBackdrop(Canvas c, int nw, int nh, int[] self,
                               float p, float viewScale) {
        // Apply the scale compensation while compositing the effected node, not
        // while recording its source. This keeps the 4dp blur at 4dp after the
        // outer droplet scale is applied instead of enlarging the blur radius.
        int pageSave = c.save();
        if (Math.abs(viewScale - 1f) > 0.001f) {
            c.scale(1f / viewScale, 1f / viewScale,
                    nw * 0.5f, nh * 0.5f);
        }
        c.drawRenderNode(mBackdropNode);
        c.restoreToCount(pageSave);

        // The glass wash belongs to the growing droplet itself, so it is not
        // inverse-scaled with the screen-space page and tabs.
        float radius = (nh - mPad * 2) * 0.5f;
        c.drawRoundRect(mPad, mPad, nw - mPad, nh - mPad,
                radius, radius, mPillSurface);

        // Use the raw page once, with one blur and one user-controlled wash.
        // Embedding the full pill here applied its lens/material a second time.

        // These tints belong to the surface, not to the icon/text. Keeping them
        // below the tab copy removes the press-dark / release-light colour jump.
        drawSurfaceTints(c, mPad, mPad, nw - mPad, nh - mPad, radius, p);
        if (mInk != null) {
            int inkSave = c.save();
            try {
                // Recording node has a padded origin; the full inverse view
                // matrix in drawLensSource compensates drag stretch and RTL.
                c.translate(mPad, mPad);
                if (mInk.drawLensSource(c, this, mClip)) mInkSourceDraws++;
            } finally { c.restoreToCount(inkSave); }
        }

    }

    private boolean drawLens(Canvas canvas, int w, int h, float radius, float p) {
        ViewGroup pager = mPagerRef.get();
        ViewGroup tabRow = mTabRowRef.get();
        if (pager == null) {
            return false;
        }

        int nw = w + mPad * 2;
        int nh = h + mPad * 2;
        mNode.setPosition(0, 0, nw, nh);

        // getLocationOnScreen() reports the *scaled* position — the droplet is
        // blown up to 78/56 while held — but this canvas is in unscaled local
        // coordinates. Derive the unscaled screen position from an ancestor that
        // never scales, otherwise every sample lands somewhere else entirely.
        int[] self = mSelf;
        if (!ViewGeom.unscaledScreenPos(this, self)) {
            return false;
        }

        float viewScale = ViewGeom.cumulativeScale(this);
        recordBlurredBackdrop(nw, nh, self);

        RecordingCanvas rc = mNode.beginRecording(nw, nh);
        Integer lensNight = GlassColorSpace.begin(rc);
        try {
            paintBackdrop(rc, nw, nh, self, p, viewScale);
        } finally {
            GlassColorSpace.end(rc, lensNight);
            mNode.endRecording();
        }

        // KernelSU's 10dp band sits just outside its tab content. WeChat's is
        // the same size inside a shorter droplet, so a fixed 10dp swallows the
        // top of the icon while the label — whose glyphs sit well inside their
        // box — stays clear, and the droplet reads as lopsided. Take the band
        // from the room the content actually leaves instead, never more than
        // KernelSU asks for.
        float band = REFRACTION_DP * mDensity;
        float half = contentHalfHeight(tabRow);
        if (half > 0f) {
            float scale = ViewGeom.cumulativeScale(this);
            float contentSafe = Math.max(0f,
                    h * 0.5f - half * (1f + TAB_ZOOM * p) / scale);
            // Let a small part of the wider rim overlap the content bounds. The
            // old strict clamp reduced WeChat back to roughly 14–15% and made the
            // edge deformation look too thin even though the centre stayed clear.
            float preferred = Math.min(band, h * REFRACTION_FRACTION);
            band = Math.min(band, Math.max(contentSafe, preferred));
        } else if (true) {
            // QQ's first child is layout chrome rather than measurable content.
            // Use the same slightly widened fraction as WeChat while keeping the
            // full 10dp shader value as a hard upper bound.
            band = Math.min(band, h * REFRACTION_FRACTION);
        }
        // RuntimeShader effects snapshot uniforms: reuse only when every
        // geometric uniform is identical. Content-only scroll frames need no
        // new native effect; actual droplet motion still updates each frame.
        if (mLensEffect == null || mEffectW != w || mEffectH != h || mEffectBand != band || mEffectProgress != p) {
            mLens.setFloatUniform("size", w, h);
            mLens.setFloatUniform("offset", -mPad, -mPad);
            mLens.setFloatUniform("cornerRadii", radius, radius, radius, radius);
            mLens.setFloatUniform("refractionHeight", band * p);
            mLens.setFloatUniform("refractionAmount", -band * (AMOUNT_DP / REFRACTION_DP) * p);
            mLens.setFloatUniform("depthEffect", 0f);
            mLens.setFloatUniform("chromaticAberration", ABERRATION);
            mLensEffect = RenderEffect.createRuntimeShaderEffect(mLens, "content");
            mEffectW = w; mEffectH = h; mEffectBand = band; mEffectProgress = p;
            mEffectBuilds++;
            mNode.setRenderEffect(mLensEffect);
        }

        canvas.save();
        canvas.clipPath(mClip);
        canvas.translate(-mPad, -mPad);
        canvas.drawRenderNode(mNode);
        canvas.restore();
        mLensDraws++;
        mLastState = "lens-recorded";
        return true;
    }
}
