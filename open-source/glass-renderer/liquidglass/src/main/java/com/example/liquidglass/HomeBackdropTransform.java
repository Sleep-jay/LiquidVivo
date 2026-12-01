package com.example.liquidglass;

/** Screen-to-widget mapping for Android's row-major affine Matrix values.
 * Pure arithmetic so nested scale/translation behavior can be checked off device.
 */
public final class HomeBackdropTransform {
    private HomeBackdropTransform() {}

    public static boolean invert(float[] global, float[] inverse) {
        if (global == null || inverse == null || global.length != 9 || inverse.length != 9) return false;
        for (float v : global) if (!Float.isFinite(v)) return false;
        // Perspective/degenerate transition frames retain the caller's native fallback.
        if (global[6] != 0f || global[7] != 0f || global[8] != 1f) return false;
        double det = (double) global[0] * global[4] - (double) global[1] * global[3];
        if (!Double.isFinite(det) || Math.abs(det) < 1e-6) return false;
        double a = global[4] / det, b = -global[1] / det;
        double c = -global[3] / det, d = global[0] / det;
        double tx = -(a * global[2] + b * global[5]);
        double ty = -(c * global[2] + d * global[5]);
        if (!Float.isFinite((float) a) || !Float.isFinite((float) b) ||
            !Float.isFinite((float) c) || !Float.isFinite((float) d) ||
            !Float.isFinite((float) tx) || !Float.isFinite((float) ty)) return false;
        inverse[0]=(float)a; inverse[1]=(float)b; inverse[2]=(float)tx;
        inverse[3]=(float)c; inverse[4]=(float)d; inverse[5]=(float)ty;
        inverse[6]=0f; inverse[7]=0f; inverse[8]=1f;
        return true;
    }
}
