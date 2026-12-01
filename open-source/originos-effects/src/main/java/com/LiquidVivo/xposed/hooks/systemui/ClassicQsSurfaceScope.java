package com.LiquidVivo.xposed.hooks.systemui;

/** Classic live/editor tile owners. Callers must also verify owner.mBg identity. */
public final class ClassicQsSurfaceScope {
    private ClassicQsSurfaceScope() {}

    public static boolean isTileOwner(String name) {
        if (name == null) return false;
        return name.equals("com.vivo.systemuiplugin.android.systemui.qs.paneltile.VivoPanelTileViewImpl")
            || name.equals("com.vivo.systemuiplugin.android.systemui.qs.paneltile.VivoAnimPanelTileViewImpl")
            || name.equals("com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoQSTileBaseViewImpl")
            || name.equals("com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoQSTileViewImpl")
            || name.equals("com.vivo.systemuiplugin.systemui.qs.customize.VivoCustomizeTileViewImpl");
    }
}
