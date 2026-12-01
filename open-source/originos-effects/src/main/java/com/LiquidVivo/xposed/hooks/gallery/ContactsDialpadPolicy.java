package com.LiquidVivo.xposed.hooks.gallery;

/** Decisions only: never reads digits, accounts, call history or SIM identity. */
public final class ContactsDialpadPolicy {
    private ContactsDialpadPolicy() { }
    public static boolean shouldCollapse(boolean launcher, boolean restored, boolean consumed,
                                         int page, String mode, boolean hasInput) {
        return launcher && !restored && !consumed && page == 0 && !hasInput && "NORMAL".equals(mode);
    }
    public static boolean useLiquidBar(int page, String mode) {
        if (page == 1 || page == 2) return true;
        return page == 0 && "NOPAD".equals(mode);
    }
}
