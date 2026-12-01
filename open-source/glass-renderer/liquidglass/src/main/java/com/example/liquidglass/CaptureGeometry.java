package com.example.liquidglass;

/** Validation is bound to the display geometry observed for this request. */
public final class CaptureGeometry {
    private CaptureGeometry() {}

    public static boolean accepts(int width, int height, int expectedWidth, int expectedHeight) {
        if (width <= 0 || height <= 0 || expectedWidth <= 0 || expectedHeight <= 0) return false;
        return width <= expectedWidth && height <= expectedHeight
                || width <= expectedHeight && height <= expectedWidth;
    }
}
