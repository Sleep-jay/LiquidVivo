package com.LiquidVivo.glass;

import com.LiquidVivo.xposed.hooks.systemui.ClassicQsSurfaceScope;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClassicQsSurfaceScopeTest {
    @Test public void classicEditorAndLiveTilesShareTheSameBackgroundRoute() {
        assertTrue(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.systemui.qs.customize.VivoCustomizeTileViewImpl"));
        assertTrue(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoQSTileViewImpl"));
        assertTrue(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.android.systemui.qs.paneltile.VivoPanelTileViewImpl"));
        assertTrue(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.android.systemui.qs.paneltile.VivoAnimPanelTileViewImpl"));
    }

    @Test public void editorContainersIconsAndDragThumbnailsAreNotTileBackgroundOwners() {
        for (String name : new String[] {null, "", "com.vivo.systemuiplugin.systemui.qs.customize.VivoQSCustomizer",
                "com.vivo.systemuiplugin.systemui.qs.customize.CustomizerRecyclerView", "android.widget.ImageView",
                "com.vivo.systemuiplugin.systemui.qs.ui.VivoEffectImageView"}) {
            assertFalse(ClassicQsSurfaceScope.isTileOwner(name));
        }
    }

    @Test public void separateCenterAndOtherApplicationsKeepTheirExistingRoutes() {
        assertFalse(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.systemui.qs.tileimpl.VivoSuperQSTileViewImpl"));
        assertFalse(ClassicQsSurfaceScope.isTileOwner("com.vivo.systemuiplugin.systemui.vivoqscenter.tileimpl.VivoSuperCustomizeTileViewImpl"));
        assertFalse(ClassicQsSurfaceScope.isTileOwner("com.example.qs.customize.VivoCustomizeTileViewImpl"));
    }
}
