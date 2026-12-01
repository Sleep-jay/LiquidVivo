package com.LiquidVivo.xposed.hooks.systemui;

final class Os7PanelBlurRadius {
    // The native radius is normalized to 0..1. A positive radius must not be
    // changed into zero while the full-panel blur surface remains active.
    private static final float ZERO_EFFECT_RADIUS = 0.0001f;

    private Os7PanelBlurRadius() {}

    static float apply(float nativeRadius, float multiplier) {
        if (!Float.isFinite(nativeRadius) || nativeRadius <= 0f || multiplier == 1f) {
            return nativeRadius;
        }
        float minimum = Math.min(nativeRadius, ZERO_EFFECT_RADIUS);
        return Math.max(minimum, Math.min(1f, nativeRadius * multiplier));
    }

    static boolean canReplay(float nativeRadius) {
        return Float.isFinite(nativeRadius) && nativeRadius > 0f;
    }
}
