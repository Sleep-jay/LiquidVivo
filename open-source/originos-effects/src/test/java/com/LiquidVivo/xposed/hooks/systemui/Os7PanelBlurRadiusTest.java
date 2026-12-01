package com.LiquidVivo.xposed.hooks.systemui;

import org.junit.Test;
import static org.junit.Assert.*;

public class Os7PanelBlurRadiusTest {
    @Test public void zeroMultiplierDoesNotCollapseAnActiveNativeRadius() {
        assertTrue(Os7PanelBlurRadius.apply(0.5f, 0f) > 0f);
        assertTrue(Os7PanelBlurRadius.apply(0.5f, 0f) < 0.001f);
        assertTrue(Os7PanelBlurRadius.apply(Float.MIN_VALUE, 0f) > 0f);
    }

    @Test public void stockUpdatesArePreservedAndAnInactiveRadiusIsNotReplayed() {
        assertEquals(0f, Os7PanelBlurRadius.apply(0f, 0f), 0f);
        assertEquals(0.4f, Os7PanelBlurRadius.apply(0.4f, 1f), 0f);
        assertEquals(0.2f, Os7PanelBlurRadius.apply(0.4f, 0.5f), 0f);
        assertEquals(1f, Os7PanelBlurRadius.apply(0.4f, 3f), 0f);
        assertFalse(Os7PanelBlurRadius.canReplay(0f));
        assertFalse(Os7PanelBlurRadius.canReplay(Float.NaN));
        assertTrue(Os7PanelBlurRadius.canReplay(0.4f));
    }
}
