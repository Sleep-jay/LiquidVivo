package com.LiquidVivo.xposed.hooks.systemui;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

/** Verified 16.0.7.252 picker ABI. Cache metadata, and share only within one display frame. */
public final class LiveConnectionRadius {
    private static final ConcurrentHashMap<ClassLoader, Binding> bindings = new ConcurrentHashMap<>();
    private static long reads, frameHits, resolutions, failures;
    private static float lastRadius = Float.NaN;
    private static String state = "not-read";
    private static final class Binding {
        final Class<?> picker;
        final Method dependency, radius;
        long frame = Long.MIN_VALUE;
        Float value;
        Binding(ClassLoader loader) throws ReflectiveOperationException {
            picker=loader.loadClass("com.vivo.systemuiplugin.systemui.qs.external.VivoColorAndCornerPicker");
            dependency=loader.loadClass("com.vivo.systemuiplugin.LocalDependency").getMethod("get",Class.class);
            radius=picker.getMethod("getTileClipRadiusValue");
            if(!Modifier.isStatic(dependency.getModifiers()) || radius.getReturnType()!=int.class)
                throw new NoSuchMethodException("picker ABI mismatch");
        }
    }
    private LiveConnectionRadius() {}
    public static Float read(ClassLoader loader,long frame) {
        if(loader==null) { state="native-fallback-no-loader";return null; }
        try {
            Binding binding=bindings.get(loader);
            if(binding==null) {
                binding=new Binding(loader);resolutions++;
                // Plugin reloads must not retain an unbounded set of old loaders.
                if(bindings.size()>=4)bindings.clear();
                Binding prior=bindings.putIfAbsent(loader,binding);
                if(prior!=null)binding=prior;
            }
            synchronized(binding) {
                if(frame>0 && binding.frame==frame) { frameHits++;return binding.value; }
                // Get the CURRENT picker each new frame: never freeze its instance or setting.
                Object picker=binding.dependency.invoke(null,binding.picker);
                if(!binding.picker.isInstance(picker))throw new IllegalStateException("picker unavailable");
                float value=((Number)binding.radius.invoke(picker)).floatValue();reads++;
                if(!Float.isFinite(value)||value<0)throw new IllegalArgumentException("invalid radius");
                binding.value=value;binding.frame=frame;lastRadius=value;state="system-picker-read";
                return value;
            }
        } catch(Throwable error) {
            failures++;state="native-fallback-"+error.getClass().getSimpleName();return null;
        }
    }
    public static String diagnosticState() {
        return "policy=connection-live-picker-v2 bindings="+bindings.size()+" reads="+reads+
            " frameHits="+frameHits+" resolutions="+resolutions+" failures="+failures+
            " radius="+lastRadius+" state="+state+" renderVerified=false";
    }
}
