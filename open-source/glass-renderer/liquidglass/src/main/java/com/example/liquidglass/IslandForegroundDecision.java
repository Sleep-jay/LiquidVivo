package com.example.liquidglass;

/** Apply the shared contrast policy once per captured island frame. */
public final class IslandForegroundDecision {
    private final AdaptiveForegroundDecision exposure = new AdaptiveForegroundDecision();
    private int current = AdaptiveForegroundDecision.WHITE;
    private long lastFrame = Long.MIN_VALUE;
    private int lastBias = 50;

    public int observeTone(double[] samples, long frame, long now, int bias) {
        if (frame == lastFrame && bias == lastBias) return current;
        lastFrame = frame;
        lastBias = bias;
        exposure.setBias(bias);
        current = exposure.observeTone(samples, now);
        return current;
    }

    public int observeTone(double[] samples, long frame, long now) {
        return observeTone(samples, frame, now, 50);
    }
}
