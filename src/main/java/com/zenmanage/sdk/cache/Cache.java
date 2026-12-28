package com.zenmanage.sdk.cache;

import java.util.Optional;

/**
 * Generic cache contract used to store rules payloads.
 *
 * <p>The SDK keeps the rules for 30 days longer than the configured cache TTL, for an app that restarts while the
 * API can't be reached, and {@link #set} gets that longer time. A cache doesn't have to check how old the rules
 * are, because the entry says when they were requested.
 *
 * <p>If a cache throws, the SDK logs a warning and goes on without it.
 */
public interface Cache {
    Optional<String> get(String key);

    void set(String key, String value, long ttlSeconds);

    boolean has(String key);

    void delete(String key);

    void clear();
}
