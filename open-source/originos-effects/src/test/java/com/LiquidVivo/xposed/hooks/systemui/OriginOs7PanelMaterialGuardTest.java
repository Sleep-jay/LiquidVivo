package com.LiquidVivo.xposed.hooks.systemui;

import org.junit.Test;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.Assert.*;

public class OriginOs7PanelMaterialGuardTest {
    @Test public void admissionSeparatesOs7PanelFromOldSystemsAndCards() {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        assertTrue(guard.preserves(true, true));
        assertFalse(guard.preserves(false, true)); // OS5/6 and unknown keep the old route.
        assertFalse(guard.preserves(true, false)); // A card is not the window backdrop.
    }

    @Test public void passesOriginalArgumentsAndBooleanReturnExactlyOnce() throws Throwable {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        Object[] nativeArgs = {0f, -0f, Float.NaN, 1f, true};
        int[] bits = {Float.floatToRawIntBits((Float) nativeArgs[0]),
            Float.floatToRawIntBits((Float) nativeArgs[1]), Float.floatToRawIntBits((Float) nativeArgs[2])};
        AtomicInteger calls = new AtomicInteger();
        Object result = guard.proceed("customized", () -> {
            calls.incrementAndGet();
            assertTrue(guard.inNativeScope());
            for (int i = 0; i < bits.length; i++)
                assertEquals(bits[i], Float.floatToRawIntBits((Float) nativeArgs[i]));
            return Boolean.FALSE;
        });
        assertSame(Boolean.FALSE, result);
        assertEquals(1, calls.get());
        assertFalse(guard.inNativeScope());
    }

    @Test public void nestedGeometryAndSettersStayNativeUntilOuterCallReturns() throws Throwable {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        Object token = new Object();
        assertSame(token, guard.proceed("setMaterial", () -> {
            assertTrue(guard.preserves(true, false)); // Geometry has no View receiver.
            assertFalse(guard.preserves(false, true));
            assertNull(guard.proceed("nested", () -> null));
            assertTrue(guard.inNativeScope());
            return token;
        }));
        assertFalse(guard.preserves(true, false));
    }

    @Test public void failedOriginalIsNotRetriedAndDoesNotLeakScope() throws Throwable {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        AtomicInteger calls = new AtomicInteger();
        IllegalArgumentException failure = new IllegalArgumentException("native failure");
        try {
            guard.proceed("radius", () -> { calls.incrementAndGet(); throw failure; });
            fail("native exception must propagate");
        } catch (IllegalArgumentException actual) { assertSame(failure, actual); }
        assertEquals(1, calls.get());
        assertFalse(guard.inNativeScope());
        assertTrue(guard.diagnosticState().contains("returns=0 failures=1"));
    }

    @Test public void failedNestedCallRestoresOuterScope() throws Throwable {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        guard.proceed("outer", () -> {
            try { guard.proceed("inner", () -> { throw new LinkageError("test"); }); }
            catch (LinkageError expected) { assertTrue(guard.inNativeScope()); }
            return null;
        });
        assertFalse(guard.inNativeScope());
    }

    @Test public void nativeScopeDoesNotSpreadToOtherThreads() throws Throwable {
        OriginOs7PanelMaterialGuard guard = new OriginOs7PanelMaterialGuard();
        AtomicBoolean childPreserved = new AtomicBoolean(true);
        guard.proceed("parent", () -> {
            Thread child = new Thread(() -> childPreserved.set(guard.preserves(true, false)));
            child.start(); child.join();
            assertTrue(guard.inNativeScope());
            return null;
        });
        assertFalse(childPreserved.get());
    }
}
