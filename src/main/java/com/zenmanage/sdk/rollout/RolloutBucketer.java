package com.zenmanage.sdk.rollout;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Deterministic bucket assignment for percentage rollouts.
 */
public final class RolloutBucketer {
    private RolloutBucketer() {
    }

    public static long crc32b(String input) {
        CRC32 crc32 = new CRC32();
        crc32.update(input.getBytes(StandardCharsets.UTF_8));
        return crc32.getValue();
    }

    /**
     * Whether the identifier is in the rollout. A percentage outside 0 to 100 counts as the nearest
     * end: buckets run from 0 to 99, so below 0 includes nobody and above 100 includes everyone with
     * an identifier.
     */
    public static boolean isInBucket(String salt, String contextIdentifier, double percentage) {
        if (contextIdentifier == null) {
            return false;
        }

        long hash = crc32b(salt + ":" + contextIdentifier);
        long bucket = hash % 100;
        return bucket < percentage;
    }
}
