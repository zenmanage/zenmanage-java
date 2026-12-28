package com.zenmanage.sdk.cache;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-process cache backend.
 */
public final class InMemoryCache implements Cache {
    private final Map<String, CacheItem> storage = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryCache() {
        this(Clock.systemUTC());
    }

    /** With another clock, for tests. */
    InMemoryCache(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<String> get(String key) {
        CacheItem item = storage.get(key);
        if (item == null) {
            return Optional.empty();
        }

        if (item.expiresAtEpochMillis < clock.millis()) {
            storage.remove(key, item);
            return Optional.empty();
        }

        return Optional.of(item.value);
    }

    @Override
    public void set(String key, String value, long ttlSeconds) {
        storage.put(key, new CacheItem(value, Expiry.after(ttlSeconds, clock)));
    }

    @Override
    public boolean has(String key) {
        return get(key).isPresent();
    }

    @Override
    public void delete(String key) {
        storage.remove(key);
    }

    @Override
    public void clear() {
        storage.clear();
    }

    private static final class CacheItem {
        private final String value;
        private final long expiresAtEpochMillis;

        private CacheItem(String value, long expiresAtEpochMillis) {
            this.value = value;
            this.expiresAtEpochMillis = expiresAtEpochMillis;
        }
    }
}
