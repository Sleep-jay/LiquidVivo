package com.example.liquidglass;

/** Card classification must follow the current lock scene even when the host has an explicit type. */
public final class SamplingScenePolicy {
    private SamplingScenePolicy() {}
    public static boolean lockCardOverride(boolean locked, String scene) {
        return locked && ("notifications".equals(scene) || "popup_notifications".equals(scene) || "music".equals(scene));
    }
}
