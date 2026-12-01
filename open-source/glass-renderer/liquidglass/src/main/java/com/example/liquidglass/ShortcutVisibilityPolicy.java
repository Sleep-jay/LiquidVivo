package com.example.liquidglass;

/** A still-attached shortcut is not evidence that the normal lock screen remains visible. */
public final class ShortcutVisibilityPolicy {
    private ShortcutVisibilityPolicy() {}
    public static String hiddenReason(boolean attached, boolean shown, boolean locked,
                                      boolean bouncer, boolean goingAway, boolean fadingAway) {
        return hiddenReason(attached, shown, locked, bouncer, goingAway, fadingAway, false);
    }
    public static String hiddenReason(boolean attached, boolean shown, boolean locked,
                                      boolean bouncer, boolean goingAway, boolean fadingAway, boolean panelOpen) {
        if (!attached || !shown) return "native-hidden";
        if (!locked) return "unlocked";
        if (bouncer) return "password-entry";
        if (panelOpen) return "panel-open";
        if (goingAway) return "unlock-started";
        if (fadingAway) return "lockscreen-fading";
        return "normal-lockscreen";
    }
}
