package com.zenmanage.sdk.cache;

import java.time.Clock;

final class Expiry {
    /** Far enough away to mean never, and near enough to be added to the time without an overflow. */
    private static final long LONGEST_TTL_SECONDS = Long.MAX_VALUE / 2000;

    private Expiry() {
    }

    /** When an entry that is written now expires, in Unix milliseconds. */
    static long after(long ttlSeconds, Clock clock) {
        long ttl = Math.max(-LONGEST_TTL_SECONDS, Math.min(ttlSeconds, LONGEST_TTL_SECONDS));
        return clock.millis() + ttl * 1000L;
    }
}
