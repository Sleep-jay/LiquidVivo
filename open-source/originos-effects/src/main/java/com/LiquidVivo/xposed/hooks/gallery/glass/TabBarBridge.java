package com.LiquidVivo.xposed.hooks.gallery.glass;

import android.view.View;
import android.view.ViewGroup;

/** The renderer sees the ROM's existing menu items; it never builds replacement tabs. */
final class TabBarBridge {
    static int count(ViewGroup row) {
        if (row == null) return 0;
        int count = 0;
        for (int i = 0; i < row.getChildCount(); i++) if (row.getChildAt(i).getVisibility() == View.VISIBLE) count++;
        return count;
    }
    /** Visible menu order, never the raw child slot of a hidden Recommended tab. */
    static View tabAt(ViewGroup row, int index) {
        if (row == null || index < 0) return null;
        int visible = 0;
        for (int i = 0; i < row.getChildCount(); i++) {
            View tab = row.getChildAt(i);
            if (tab.getVisibility() != View.VISIBLE) continue;
            if (visible++ == index) return tab;
        }
        return null;
    }
    static int selectedIndex(ViewGroup row) {
        if (row == null) return 0;
        int visible = 0;
        for (int i = 0; i < row.getChildCount(); i++) {
            View tab = row.getChildAt(i);
            if (tab.getVisibility() != View.VISIBLE) continue;
            if (selected(tab)) return visible;
            visible++;
        }
        return 0;
    }
    private static boolean selected(View view) {
        if (view.isSelected() || view.isActivated()) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (selected(group.getChildAt(i))) return true;
        }
        return false;
    }
}
