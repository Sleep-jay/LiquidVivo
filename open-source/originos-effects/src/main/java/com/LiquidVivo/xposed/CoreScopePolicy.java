package com.LiquidVivo.xposed;

/** Modern API: system is the virtual framework scope; android owns chooser/UI
 * processes. Never substitute android or a UID-wide match for this grant.
 * https://docs.lsposed.org/release/api_changes
 */
public final class CoreScopePolicy {
    public static final String SCOPE = "system";
    public static final String INFO_PACKAGE = "android";
    private CoreScopePolicy() { }
    public static boolean isCoreProcess(int uid, String process) {
        return uid == 1000 && ("system".equals(process) || "system_server".equals(process));
    }
    public static String diagnosticPackage(String process) {
        // Broadcast delivery uses Android's real package, not the virtual scope.
        return "system".equals(process) || "system_server".equals(process) ? INFO_PACKAGE
                : process == null ? "" : process.split(":", 2)[0];
    }
}
