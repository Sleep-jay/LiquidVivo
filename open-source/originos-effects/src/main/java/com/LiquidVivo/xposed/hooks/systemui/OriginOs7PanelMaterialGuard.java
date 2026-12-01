package com.LiquidVivo.xposed.hooks.systemui;

import java.util.concurrent.atomic.AtomicLong;

/** Keep OS7's window background transaction intact, including nested geometry resolution.
 * OS5/6 never enter this scope. This does not hook or repair the system renderer. */
final class OriginOs7PanelMaterialGuard {
    interface NativeCall { Object run() throws Throwable; }
    private final ThreadLocal<Boolean> nativeScope = new ThreadLocal<>();
    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong returns = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private volatile String last = "not-hit";

    boolean preserves(boolean os7, boolean panelHost) {
        return os7 && (panelHost || inNativeScope());
    }

    boolean inNativeScope() { return Boolean.TRUE.equals(nativeScope.get()); }

    Object proceed(String site, NativeCall original) throws Throwable {
        Boolean previous = nativeScope.get();
        nativeScope.set(true);
        calls.incrementAndGet();
        last = site;
        try {
            Object result = original.run(); // Once, original arguments and return value.
            returns.incrementAndGet();
            return result;
        } catch (Throwable error) {
            failures.incrementAndGet();
            throw error; // Never retry an original setter after partial native work.
        } finally {
            if (previous == null) nativeScope.remove();
            else nativeScope.set(previous);
        }
    }

    String diagnosticState() {
        return "policy=os7-native-panel-transaction-v1 calls=" + calls.get()
            + " returns=" + returns.get() + " failures=" + failures.get()
            + " last=" + last + " renderVerified=false";
    }
}
