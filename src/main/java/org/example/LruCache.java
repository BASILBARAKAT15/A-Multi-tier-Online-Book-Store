package org.example;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Small thread-safe LRU cache (String key -> String value) used by the
 * front-end to remember the answers of recent catalog lookups.
 *
 * - Capacity limit with least-recently-used replacement: a LinkedHashMap in
 *   access order drops the oldest entry when the cache is full.
 * - A "generation" counter makes invalidation race-free. A reader notes the
 *   generation BEFORE asking the catalog and may only store its answer if no
 *   invalidation happened meanwhile; otherwise a slow read that started
 *   before a write could re-insert the old value after the invalidate.
 */
public class LruCache {

    private final int capacity;
    private final Map<String, String> map;

    private long generation = 0;
    private long hits = 0;
    private long misses = 0;
    private long invalidations = 0;

    public LruCache(int capacity) {
        this.capacity = capacity;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                return size() > LruCache.this.capacity;
            }
        };
    }

    /** Returns the cached value or null; counts a hit or a miss. */
    public synchronized String get(String key) {
        String value = map.get(key);
        if (value == null) {
            misses++;
        } else {
            hits++;
        }
        return value;
    }

    /** Current generation; read it before fetching from the back-end. */
    public synchronized long generation() {
        return generation;
    }

    /** Stores the value unless an invalidation happened since "gen". */
    public synchronized boolean putIfUnchanged(String key, String value, long gen) {
        if (gen != generation) {
            return false;
        }
        map.put(key, value);
        return true;
    }

    /** Removes one entry (server-push invalidation from a catalog replica). */
    public synchronized boolean invalidate(String key) {
        generation++;
        invalidations++;
        return map.remove(key) != null;
    }

    public synchronized void clear() {
        generation++;
        map.clear();
        hits = 0;
        misses = 0;
        invalidations = 0;
    }

    public synchronized String stats() {
        return String.format(
                "{\"size\":%d,\"capacity\":%d,\"hits\":%d,\"misses\":%d,"
                        + "\"invalidations\":%d}",
                map.size(), capacity, hits, misses, invalidations);
    }
}
