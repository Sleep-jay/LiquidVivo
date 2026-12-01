package com.LiquidVivo.xposed.hooks.systemui;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Cache immutable field discovery (including misses), never slider values or owners. */
public final class SliderFieldMetadata {
    private static final AtomicLong builds = new AtomicLong();
    private static final AtomicLong searches = new AtomicLong();
    private static final ConcurrentHashMap<Class<?>, Metadata> classes = new ConcurrentHashMap<>();
    private static final class Candidate {
        final Field field;
        final String lowerName;
        Candidate(Field field) { this.field = field; lowerName = field.getName().toLowerCase(Locale.ROOT); }
    }
    private static final class Metadata {
        final HashMap<String, Field> named = new HashMap<>();
        final Class<?> source;
        private ArrayList<Candidate> matching;
        Metadata(Class<?> source) { this.source = source; builds.incrementAndGet(); }
        synchronized Field named(String name) {
            if (named.containsKey(name)) return named.get(name);
            searches.incrementAndGet();
            Class<?> current = source;
            for (int depth = 0; current != null && depth < 6; depth++, current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    try { field.setAccessible(true); } catch (RuntimeException ignored) { }
                    named.put(name, field);
                    return field;
                } catch (NoSuchFieldException ignored) { }
            }
            named.put(name, null);
            return null;
        }
        synchronized ArrayList<Candidate> matching() {
            if (matching != null) return matching;
            searches.incrementAndGet();
            ArrayList<Candidate> result = new ArrayList<>();
            Class<?> current = source;
            for (int depth = 0; current != null && depth < 6; depth++, current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    if (field.getType() != int.class && field.getType() != float.class) continue;
                    try { field.setAccessible(true); } catch (RuntimeException ignored) { }
                    result.add(new Candidate(field));
                }
            }
            matching = result;
            return matching;
        }
    }
    private static Float value(Object target, Field field) {
        if (field == null) return null;
        try {
            Object value = field.get(target);
            return value instanceof Number ? ((Number) value).floatValue() : null;
        } catch (IllegalAccessException | RuntimeException ignored) { return null; }
    }
    public static Float readNamed(Object target, String name) {
        return value(target, classes.computeIfAbsent(target.getClass(), Metadata::new).named(name));
    }
    public static Float readMatching(Object target, String... keys) {
        for (Candidate candidate : classes.computeIfAbsent(target.getClass(), Metadata::new).matching()) {
            for (String key : keys) {
                if (candidate.lowerName.contains(key)) {
                    Float value = value(target, candidate.field);
                    if (value != null) return value;
                    break;
                }
            }
        }
        return null;
    }
    public static String diagnosticState() {
        return "policy=class-fields-live-values-v1 classes=" + classes.size() + " builds=" + builds.get() + " searches=" + searches.get() + " valueCache=false";
    }
}
