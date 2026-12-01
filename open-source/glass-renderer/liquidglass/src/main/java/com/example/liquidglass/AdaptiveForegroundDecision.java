package com.example.liquidglass;

import java.util.Arrays;

/** Shared robust area decision; independent of Android for deterministic tests. */
public final class AdaptiveForegroundDecision {
    public static final int BLACK = 0xff000000;
    public static final int WHITE = 0xffffffff;
    private static volatile int brightBackgroundColor = BLACK;
    private static volatile int darkBackgroundColor = WHITE;
    public static void setColors(int bright, int dark) {
        brightBackgroundColor = bright | 0xff000000;
        darkBackgroundColor = dark | 0xff000000;
    }
    private static int resolve(int decision) {
        return decision == BLACK ? brightBackgroundColor : darkBackgroundColor;
    }
    private int bias = 50;
    private double lastScore = Double.NaN;
    private double lastThreshold = Double.NaN;
    private long observations;
    /** 0 favors white, 50 preserves the original threshold, 100 favors black. */
    public void setBias(int value) {
        int next = Math.max(0, Math.min(100, value));
        if (bias == next) return;
        bias = next;
        pending = null;

    }
    public String diagnosticState() {
        return "bias=" + bias + " score=" + lastScore + " threshold=" + lastThreshold +
                " observations=" + observations + " tone=" + current + " policy=fast-confidence-v2 fastSwitches=" + fastSwitches;
    }
    private Integer current;
    private Integer pending;
    private long pendingSince;
    private long switchedAt = Long.MIN_VALUE;
    private long fastSwitches;
    private double[] values = new double[0];

    public int currentColor() { return resolve(current == null ? WHITE : current); }

    public int observe(double[] samples, long now) { return resolve(observeTone(samples, now)); }
    public int observeTone(double[] samples, long now) {
        if (values.length < samples.length) values = new double[samples.length];
        int count = 0;
        for (double sample : samples) {
            if (Double.isFinite(sample)) values[count++] = Math.max(0, Math.min(1, sample));
        }
        if (count < 16) return current == null ? WHITE : current;
        Arrays.sort(values, 0, count);
        // Compare contrast in linear light, using the median and lower quartile
        // so dark patches cannot conceal a predominantly overexposed background.
        double median = (values[(count - 1) / 2] + values[count / 2]) / 2;
        double lower = values[count / 4];
        double score = median * 0.75 + lower * 0.25;
        // Shift the existing hysteresis band together. No extra samples or capture.
        double shift = (50 - bias) * 0.003;
        double threshold = (current != null && current == BLACK ? 0.16 : 0.21) + shift;
        lastScore = score;
        lastThreshold = threshold;
        observations++;
        int candidate = score >= threshold ? BLACK : WHITE;
        if (current == null) {
            current = candidate;
            return current;
        }
        if (candidate == current) {
            pending = null;
            return current;
        }
        // Clear contrast changes take the first fresh sample. A short reverse
        // guard rejects one-frame flashes, and near-threshold changes still
        // need a later observation outside the hysteresis band.
        boolean confident = Math.abs(score - threshold) >= 0.10;
        boolean canReverse = switchedAt == Long.MIN_VALUE || now - switchedAt >= 120;
        if (pending == null || pending != candidate) {
            pending = candidate;
            pendingSince = now;
        }
        if (canReverse && (confident || now - pendingSince >= 32)) {
            if (canReverse && confident) fastSwitches++;
            current = candidate;
            switchedAt = now;
            pending = null;
        }
        return current;
    }
}
