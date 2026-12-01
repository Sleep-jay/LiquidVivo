package com.example.liquidglass;

/** Bounded spatial backoff. A quality preference is never overwritten by recovery. */
public final class SamplingRecovery {
    private float ceiling = 1f;
    private long retryAt;
    private final long cooldownMs;
    private long promoteAt;
    private int successes;
    public SamplingRecovery() { this(1000L); }
    public SamplingRecovery(long cooldownMs) { this.cooldownMs = Math.max(16L, cooldownMs); }

    public synchronized float scale(float requested) {
        float valid = Float.isFinite(requested) ? Math.max(0.1f, Math.min(1f, requested)) : 0.25f;
        return Math.min(valid, ceiling);
    }

    public synchronized void failed(float attemptedScale, long now) {
        ceiling = Math.max(0.1f, Math.min(ceiling, scale(attemptedScale)) * 0.5f);
        retryAt = now + cooldownMs;
        promoteAt = now + 8000L;
        successes = 0;
    }

    /** An empty capture gives no evidence that a smaller allocation would succeed. */
    public void retryAtSameScale(long now) {
        retryAtSameScale(now, cooldownMs);
    }

    /** A transient empty frame can be retried sooner without reducing quality. */
    public synchronized void retryAtSameScale(long now, long retryDelayMs) {
        retryAt = Math.max(retryAt, now + retryDelayMs);
    }

    /** Only successful rendering/capture advances recovery; failure never overwrites preferences. */
    public synchronized void succeeded(long now) {
        if (ceiling >= 1f) return;
        successes = Math.min(60, successes + 1);
        if (successes >= 30 && now >= promoteAt) {
            ceiling = Math.min(1f, ceiling * 1.25f);
            successes = 0;
            promoteAt = now + 8000L;
        }
    }
    public synchronized String diagnosticState() {
        return "ceiling=" + ceiling + ",retryAt=" + retryAt + ",promoteAt=" + promoteAt + ",successes=" + successes;
    }

    public synchronized boolean ready(long now) { return now >= retryAt; }

    /** Explicit quality changes allow a new attempt at the requested resolution. */
    public synchronized void reset() { ceiling = 1f; retryAt = 0L; promoteAt = 0L; successes = 0; }
}
