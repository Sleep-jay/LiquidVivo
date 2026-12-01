package com.example.liquidglass;

/** Exact Euclidean distance to a thresholded glyph. No Android/GPU/host dependency. */
public final class GlyphDistanceField {
    public static final int MAX_PIXELS = 262144;
    private static final double FAR = 1e12;
    private GlyphDistanceField() {}

    /** Opaque data pixels: RG = signed distance * 32 + 32768, B = original coverage.
     * Bind with RuntimeShader.setInputBuffer, so color management cannot alter data. */
    public static int[] encode(int[] mask, int width, int height) {
        if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS ||
                mask == null || mask.length != width * height) throw new IllegalArgumentException("glyph-budget");
        boolean inside = false, outside = false;
        for (int pixel : mask) { if ((pixel >>> 24) >= 128) inside = true; else outside = true; }
        if (!inside) throw new IllegalArgumentException("empty-glyph");
        double[] toInside = transform(mask, width, height, true);
        double[] toOutside = outside ? transform(mask, width, height, false) : null;
        int[] output = new int[mask.length];
        for (int i = 0; i < mask.length; i++) {
            int alpha = mask[i] >>> 24;
            double distance = alpha >= 128 ?
                    -(toOutside == null ? 1023 : Math.sqrt(toOutside[i]) - .5) : Math.sqrt(toInside[i]) - .5;
            // Preserve fractional coverage at the contour; deep pixels use the EDT.
            if (alpha > 0 && alpha < 255) distance = .5 - alpha / 255.0;
            int encoded = (int) Math.max(0, Math.min(65535, Math.round(distance * 32 + 32768)));
            output[i] = 0xff000000 | (encoded << 8) | alpha;
        }
        return output;
    }

    private static double[] transform(int[] mask, int w, int h, boolean featureInside) {
        double[] data = new double[mask.length];
        for (int i = 0; i < data.length; i++) data[i] = ((mask[i] >>> 24) >= 128) == featureInside ? 0 : FAR;
        int n = Math.max(w, h);
        double[] f = new double[n], d = new double[n], z = new double[n + 1];
        int[] v = new int[n];
        for (int y = 0; y < h; y++) {
            System.arraycopy(data, y * w, f, 0, w);
            line(f, d, v, z, w);
            System.arraycopy(d, 0, data, y * w, w);
        }
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) f[y] = data[y * w + x];
            line(f, d, v, z, h);
            for (int y = 0; y < h; y++) data[y * w + x] = d[y];
        }
        return data;
    }

    private static void line(double[] f, double[] d, int[] v, double[] z, int n) {
        int k = 0; v[0] = 0; z[0] = Double.NEGATIVE_INFINITY; z[1] = Double.POSITIVE_INFINITY;
        for (int q = 1; q < n; q++) {
            double s;
            do {
                int p = v[k];
                s = ((f[q] + (double) q * q) - (f[p] + (double) p * p)) / (2.0 * (q - p));
                if (s > z[k]) break;
                k--;
            } while (k >= 0);
            k++; v[k] = q; z[k] = s; z[k + 1] = Double.POSITIVE_INFINITY;
        }
        k = 0;
        for (int q = 0; q < n; q++) {
            while (z[k + 1] < q) k++;
            double delta = q - v[k]; d[q] = delta * delta + f[v[k]];
        }
    }
}
