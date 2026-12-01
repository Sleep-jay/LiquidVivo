package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.graphics.Canvas;
import android.graphics.RenderNode;
import android.view.View;
import java.lang.reflect.Method;

/** These views already render explicit day/night palettes. OriginOS additionally
 * writes its night transform into Canvas from View.draw, independent of ForceDark.
 * Keep that transform out of our shader/mask commands, then restore the caller. */
final class GlassColorSpace {
    private static final Method nodeDark = find(RenderNode.class, "setForceDarkAllowed", boolean.class);
    private static final Method viewNight = find(View.class, "setNightMode", int.class);
    private static final Method canvasNight = find(Canvas.class, "setNightMode", int.class);
    private static final Method canvasRead = find(Canvas.class, "getNightMode");

    private static Method find(Class<?> type, String name, Class<?>... args) {
        try { return type.getMethod(name, args); }
        catch (ReflectiveOperationException | SecurityException ignored) { return null; }
    }

    static void configure(View view) {
        view.setForceDarkAllowed(false);
        try { if (viewNight != null) viewNight.invoke(view, 0); }
        catch (ReflectiveOperationException ignored) { }
    }

    static void configure(RenderNode node) {
        try { if (nodeDark != null) nodeDark.invoke(node, false); }
        catch (ReflectiveOperationException ignored) { }
    }

    static Integer begin(Canvas canvas) {
        if (canvasNight == null || canvasRead == null) return null;
        try {
            int previous = ((Number) canvasRead.invoke(canvas)).intValue();
            canvasNight.invoke(canvas, 0);
            return previous;
        } catch (ReflectiveOperationException | SecurityException ignored) { return null; }
    }

    static void end(Canvas canvas, Integer previous) {
        if (previous == null) return;
        try { canvasNight.invoke(canvas, previous); }
        catch (ReflectiveOperationException ignored) { }
    }
}
