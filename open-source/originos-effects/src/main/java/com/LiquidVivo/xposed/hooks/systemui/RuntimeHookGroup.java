package com.LiquidVivo.xposed.hooks.systemui;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Executable;
import java.util.ArrayList;

/** Owns public API handles. Disabled groups retain recipes, never installed hooks.
 * Reusing recipes preserves late-resolved classes and avoids reinstalling listeners.
 */
final class RuntimeHookGroup {
    private final ArrayList<Registration> registrations = new ArrayList<>();
    private volatile boolean enabled;
    private long failures;
    private volatile long interceptions;
    private String last = "not-registered";

    RuntimeHookGroup(boolean enabled) { this.enabled = enabled; }

    synchronized void setEnabled(boolean next) {
        enabled = next;
        for (Registration registration : new ArrayList<>(registrations)) reconcile(registration);
    }

    synchronized String diagnosticState() {
        int installed = 0;
        for (Registration registration : registrations) if (registration.handle != null) installed++;
        return "enabled=" + enabled + " recipes=" + registrations.size() + " installed=" + installed
            + " observedCalls=" + interceptions + " failures=" + failures + " last=" + last;
    }

    private void reconcile(Registration registration) {
        try {
            if (enabled && registration.handle == null) {
                registration.handle = registration.builder.intercept(registration.hooker);
                last = "mounted";
            } else if (!enabled && registration.handle != null) {
                // Keep a failed handle for the next retry; never mount a duplicate.
                registration.handle.unhook();
                registration.handle = null;
                last = "unhooked";
            }
        } catch (Throwable error) {
            failures++;
            last = (enabled ? "mount-failed:" : "unhook-failed:") + error.getClass().getSimpleName();
        }
    }

    XposedInterface.HookBuilder hook(XposedInterface module, Executable target) {
        // A fresh builder on every mount: framework builders need not be reusable.
        return new XposedInterface.HookBuilder() {
            private Integer priority;
            private String id;
            private XposedInterface.ExceptionMode exceptionMode;
            public XposedInterface.HookBuilder setPriority(int value) { priority = value; return this; }
            public XposedInterface.HookBuilder setId(String value) { id = value; return this; }
            public XposedInterface.HookBuilder setExceptionMode(XposedInterface.ExceptionMode value) { exceptionMode = value; return this; }
            public XposedInterface.HookHandle intercept(XposedInterface.Hooker hooker) {
                Registration registration = new Registration();
                registration.builder = callback -> {
                    XposedInterface.HookBuilder builder = module.hook(target);
                    if (priority != null) builder = builder.setPriority(priority);
                    if (id != null) builder = builder.setId(id);
                    if (exceptionMode != null) builder = builder.setExceptionMode(exceptionMode);
                    return builder.intercept(chain -> {
                        // A failed unhook or an already running call must fall back natively.
                        if (!enabled) return chain.proceed();
                        interceptions++;
                        return registration.hooker.intercept(chain);
                    });
                };
                registration.hooker = hooker;
                synchronized (RuntimeHookGroup.this) {
                    registrations.add(registration);
                    reconcile(registration);
                    if (!enabled) last = "registered-disabled";
                }
                return new XposedInterface.HookHandle() {
                    public Executable getExecutable() { return target; }
                    public String getId() { return id; }
                    public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker replacement) {
                        synchronized (RuntimeHookGroup.this) {
                            registration.hooker = replacement;
                        }
                        return this;
                    }
                    public void unhook() {
                        synchronized (RuntimeHookGroup.this) {
                            if (registration.handle != null) registration.handle.unhook();
                            registration.handle = null;
                            registrations.remove(registration);
                        }
                    }
                };
            }
        };
    }

    private interface Builder { XposedInterface.HookHandle intercept(XposedInterface.Hooker hooker); }
    private static final class Registration {
        Builder builder;
        volatile XposedInterface.Hooker hooker;
        XposedInterface.HookHandle handle;
    }
}
