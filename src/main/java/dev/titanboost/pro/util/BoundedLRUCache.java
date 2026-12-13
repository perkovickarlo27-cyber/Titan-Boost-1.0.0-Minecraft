package dev.titanboost.pro.util;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Thread-safe bounded LRU cache used by all TitanBoost-owned caches (chunk mesh metadata,
 * task deduplication tables, reusable buffer pools). Weight-based eviction with a removal
 * callback so owners can release temporary resources safely.
 *
 * <p>Weights are tracked exactly: each entry stores its own weight; replacing a key removes
 * the old weight first. {@link #setBudgetFraction(double)} lets Adaptive Flow / memory
 * pressure shrink the effective budget at runtime without losing configured maximums.
 *
 * <p>Eviction callbacks run while holding the instance lock; callbacks MUST NOT call back
 * into this cache (documented restriction for every owner).
 */
public final class BoundedLRUCache<K, V> {

    private final LinkedHashMap<K, Entry<V>> map;
    private final long maxWeight;
    private final Consumer<V> onEvict;
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private long currentWeight;
    private long effectiveMax;

    private record Entry<V>(V value, long weight) {
    }

    public BoundedLRUCache(long maxWeight, Consumer<V> onEvict) {
        if (maxWeight <= 0) {
            throw new IllegalArgumentException("maxWeight must be positive");
        }
        this.maxWeight = maxWeight;
        this.effectiveMax = maxWeight;
        this.onEvict = onEvict;
        // accessOrder=true => least-recently-used ordering
        this.map = new LinkedHashMap<>(64, 0.75f, true);
    }

    public synchronized void put(K key, V value, long weight) {
        if (key == null || value == null || weight <= 0) {
            throw new IllegalArgumentException("null key/value or non-positive weight");
        }
        Entry<V> old = map.put(key, new Entry<>(value, weight));
        if (old != null) {
            currentWeight -= old.weight();
            // replaced value is handed to the eviction callback so owners can free it
            fire(List.of(old.value()));
        }
        currentWeight += weight;
        evictIfNeeded();
    }

    public synchronized V get(K key) {
        Entry<V> e = map.get(key);
        if (e == null) {
            misses.incrementAndGet();
            return null;
        }
        hits.incrementAndGet();
        return e.value();
    }

    public synchronized V remove(K key) {
        Entry<V> e = map.remove(key);
        if (e == null) {
            return null;
        }
        currentWeight -= e.weight();
        return e.value();
    }

    public synchronized void clear() {
        List<V> values = new ArrayList<>(map.size());
        for (Entry<V> e : map.values()) {
            values.add(e.value());
        }
        map.clear();
        currentWeight = 0;
        fire(values);
    }

    /** Shrinks (or restores, at fraction 1.0) the effective budget at runtime. */
    public synchronized void setBudgetFraction(double fraction) {
        double f = Math.max(0.05, Math.min(1.0, Double.isFinite(fraction) ? fraction : 1.0));
        this.effectiveMax = Math.max(1L, (long) (maxWeight * f));
        evictIfNeeded();
    }

    private void evictIfNeeded() {
        while (currentWeight > effectiveMax && !map.isEmpty()) {
            Iterator<Map.Entry<K, Entry<V>>> it = map.entrySet().iterator();
            Map.Entry<K, Entry<V>> eldest = it.next();
            it.remove();
            Entry<V> removed = eldest.getValue();
            currentWeight -= removed.weight();
            fire(List.of(removed.value()));
            evictions.incrementAndGet();
        }
    }

    private void fire(List<V> values) {
        if (onEvict == null || values.isEmpty()) {
            return;
        }
        for (V v : values) {
            try {
                onEvict.accept(v);
            } catch (Throwable t) {
                TitanLog.error("cache", "Eviction callback failed for " + v.getClass().getSimpleName(), t);
            }
        }
    }

    public synchronized int size() {
        return map.size();
    }

    public synchronized long weight() {
        return currentWeight;
    }

    public long maxWeight() {
        return maxWeight;
    }

    public long evictions() {
        return evictions.get();
    }

    public long hits() {
        return hits.get();
    }

    public long misses() {
        return misses.get();
    }

    public String statsLine() {
        return "size=" + size() + " hits=" + hits.get() + " miss=" + misses.get() + " evict=" + evictions.get();
    }
}
