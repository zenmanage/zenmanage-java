package com.zenmanage.sdk.rollout;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolloutBucketerTest {
    @Test
    void crc32IsDeterministic() {
        long a = RolloutBucketer.crc32b("abc");
        long b = RolloutBucketer.crc32b("abc");
        assertEquals(a, b);
    }

    @Test
    void nullIdentifierIsNeverInBucket() {
        assertFalse(RolloutBucketer.isInBucket("salt", null, 10));
    }

    @Test
    void percentageAbove100IncludesEveryoneWithAnIdentifier() {
        for (int i = 0; i < 200; i++) {
            assertTrue(RolloutBucketer.isInBucket("s", "user-" + i, 150));
        }
        assertFalse(RolloutBucketer.isInBucket("s", null, 150));
    }

    @Test
    void percentageBelow0IncludesNobody() {
        for (int i = 0; i < 200; i++) {
            assertFalse(RolloutBucketer.isInBucket("s", "user-" + i, -50));
        }
    }
}
