package com.LiquidVivo.xposed.hooks.systemui;

/** Exact ASCII resource-name predicates used by live panel/keyguard ancestry walks. */
public final class PanelResourcePolicy {
    private PanelResourcePolicy() {}

    /** Equivalent to a full match of password[1-6](bg)?. No Pattern/Matcher allocation. */
    public static boolean isPasswordSlot(String name) {
        int length = name.length();
        return (length == 9 || length == 11) && name.startsWith("password")
                && name.charAt(8) >= '1' && name.charAt(8) <= '6'
                && (length == 9 || (name.charAt(9) == 'b' && name.charAt(10) == 'g'));
    }

    /** Equivalent to a full match of ^VivoPinkey[0-9]$. */
    public static boolean isPinKey(String name) {
        return name.length() == 11 && name.startsWith("VivoPinkey")
                && name.charAt(10) >= '0' && name.charAt(10) <= '9';
    }
}
