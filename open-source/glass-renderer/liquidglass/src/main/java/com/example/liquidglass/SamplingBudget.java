package com.example.liquidglass;
/** Spatial allocation guard shared by screen captures and local recording nodes. */
public final class SamplingBudget {
    private SamplingBudget() {}
    public static float scale(int width, int height, float requested) {
        if (width <= 0 || height <= 0) return 0.1f;
        double desired = Float.isFinite(requested) ? Math.max(0.1, Math.min(1, requested)) : 0.25;
        double pixels = (double) width * height;
        // Leave room for simultaneous old/new captures, GPU inputs and readback.
        double limit = Math.min(2048.0 / Math.max(width, height), Math.sqrt(2000000.0 / pixels));
        return (float) Math.min(desired, limit);
    }
}
