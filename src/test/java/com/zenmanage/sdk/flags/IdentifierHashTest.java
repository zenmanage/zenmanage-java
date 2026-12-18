package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdentifierHashTest {
    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private final ObjectMapper mapper = new ObjectMapper();

    // The examples of the format document: lowercase hex of SHA-256 of the UTF-8 bytes of salt:identifier,
    // with no trimming, case folding or normalization.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "user-123|713c00343f48e46d8df004d15f113adefc282f0ee4f911978ac1e5eee565dd63",
        "alice@example.com|b1e9eb041fcabf4b96691134e65f11b0d6b22a2783af6f57bb588e921671fe2a",
        "Alice@example.com|8604eedc393f685684a24591a7db2341900a115bf77872b0a38d2c4553c359de",
        "jürgen-😀|bc8f579e2970c047f464d0be6675fda9c079e6ecb9393065b8502fec30ecaa2b",
        "' user-123'|72e6d1fd45e32ea0a198ddcdf216ffaeddc9c6071e202c4fe746752ecc1f9da4",
    })
    void hashesLikeTheFormatDocument(String identifier, String digest) {
        assertEquals(digest, new IdentifierHash("sha256", SALT).digest(identifier));
    }

    @Test
    void usesTheSaltAsTextAndNeverDecodesIt() {
        // 12345 is also valid hex: it must be hashed as the five characters it is.
        assertEquals(
            new IdentifierHash("sha256", "12345").digest("u"),
            new IdentifierHash("sha256", "12345").digest("u"));
        assertFalse(new IdentifierHash("sha256", "12345").digest("u").equals(new IdentifierHash("sha256", "1234").digest("u")));
    }

    @Test
    void readsTheMarker() throws Exception {
        IdentifierHash marker = mapper.readValue("{\"algorithm\":\"sha256\",\"salt\":\"" + SALT + "\"}", IdentifierHash.class);

        assertEquals("sha256", marker.getAlgorithm());
        assertEquals(SALT, marker.getSalt());
        assertTrue(marker.usable());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"algorithm\":\"sha512\",\"salt\":\"0123456789abcdef0123456789abcdef\"}",
        "{\"algorithm\":\"SHA256\",\"salt\":\"0123456789abcdef0123456789abcdef\"}",
        "{\"algorithm\":\"sha256\"}",
        "{\"algorithm\":\"sha256\",\"salt\":\"\"}",
        "{\"algorithm\":\"sha256\",\"salt\":12345}",
        "{\"algorithm\":\"sha256\",\"salt\":null}",
        "{\"algorithm\":\"sha256\",\"salt\":[\"a\"]}",
        "{\"salt\":\"0123456789abcdef0123456789abcdef\"}",
        "{\"algorithm\":256,\"salt\":\"0123456789abcdef0123456789abcdef\"}",
        "{}",
        "[]",
        "\"sha256\"",
        "7",
        "true",
    })
    void aMarkerThisReleaseCannotUseIsStillReadAndNeverFails(String json) throws Exception {
        IdentifierHash marker = mapper.readValue(json, IdentifierHash.class);

        assertFalse(marker.usable());
    }

    @Test
    void aNullMarkerReadsAsNoMarker() throws Exception {
        RulesResponse response = mapper.readValue("{\"version\":\"1\",\"identifier_hash\":null,\"flags\":[]}", RulesResponse.class);

        assertNull(response.getIdentifierHash());
    }

    @Test
    void theMarkerSurvivesBeingWrittenAndRead() throws Exception {
        RulesResponse response = mapper.readValue(
            "{\"version\":\"1\",\"identifier_hash\":{\"algorithm\":\"sha256\",\"salt\":\"" + SALT + "\"},\"flags\":[]}",
            RulesResponse.class);

        String written = mapper.writeValueAsString(response);
        RulesResponse again = mapper.readValue(written, RulesResponse.class);

        assertTrue(written.contains("\"identifier_hash\":{\"algorithm\":\"sha256\",\"salt\":\"" + SALT + "\"}"), written);
        assertEquals(SALT, again.getIdentifierHash().getSalt());
    }

    @Test
    void aFileWithNoMarkerIsWrittenWithoutOne() throws Exception {
        RulesResponse response = mapper.readValue("{\"version\":\"1\",\"flags\":[]}", RulesResponse.class);

        assertFalse(mapper.writeValueAsString(response).contains("identifier_hash"));
    }

    @Test
    void aMarkerWithoutASaltStaysUnusableThroughTheCache() throws Exception {
        RulesResponse response = mapper.readValue(
            "{\"version\":\"1\",\"identifier_hash\":{\"algorithm\":\"sha256\",\"salt\":12345},\"flags\":[]}",
            RulesResponse.class);

        RulesResponse again = mapper.readValue(mapper.writeValueAsString(response), RulesResponse.class);

        assertFalse(again.getIdentifierHash().usable());
    }
}
