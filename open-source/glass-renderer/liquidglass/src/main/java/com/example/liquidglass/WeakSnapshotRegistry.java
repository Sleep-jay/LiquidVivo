package com.example.liquidglass;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Copy entries under the lock; never call host code while traversing live entries. */
final class WeakSnapshotRegistry<K, V> {
    private final WeakHashMap<K, V> entries = new WeakHashMap<>();

    synchronized V get(K key) { return entries.get(key); }
    synchronized V put(K key, V value) { return entries.put(key, value); }
    synchronized boolean containsKey(K key) { return entries.containsKey(key); }

    synchronized List<Map.Entry<K, V>> snapshot() {
        List<Map.Entry<K, V>> result = new ArrayList<>(entries.size());
        for (Map.Entry<K, V> entry : entries.entrySet()) {
            K key = entry.getKey();
            if (key != null) result.add(new AbstractMap.SimpleImmutableEntry<>(key, entry.getValue()));
        }
        return result;
    }
}
