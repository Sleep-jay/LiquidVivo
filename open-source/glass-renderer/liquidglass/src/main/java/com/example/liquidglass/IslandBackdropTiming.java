package com.example.liquidglass;

/** Timing only; no new capture API, queue or trusted frame source. */
public final class IslandBackdropTiming {
    public static final long EMPTY_RETRY_MS = 64L;
    private IslandBackdropTiming() {}
    public static long intervalMs(boolean croppedIsland) {
        return croppedIsland ? 16L : 32L;
    }
    public static int targetHz(int requested, float displayHz) {
        int panelHz = Float.isFinite(displayHz) && displayHz >= 30f
                ? Math.min(144, Math.round(displayHz)) : 60;
        return requested < 30 ? panelHz : Math.min(requested, panelHz);
    }
    public static long intervalMs(boolean croppedIsland, int targetHz) {
        return croppedIsland && targetHz > 0 ? 1000L / targetHz : intervalMs(croppedIsland);
    }
    public static long maximumAgeMs(long requested, boolean inFlight, boolean allowStale) {
        long bounded = Math.max(50L, Math.min(1500L, requested));
        return allowStale && inFlight ? Math.max(bounded, 1500L) : bounded;
    }
    public static long frameAgeMs(long now, long publishedAt, long sampledAt, boolean allowStale) {
        long origin = !allowStale && sampledAt > 0L ? sampledAt : publishedAt;
        return Math.max(0L, now - origin);
    }
}
