package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.context.Attribute;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.rollout.RolloutBucketer;
import com.zenmanage.sdk.rules.RuleEngine;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A rules file whose context and segment rules list digests ({@code identifier_hash}): the SDK hashes the
 * evaluating context's identifier the same way, keeps the marker with the flags through its cache, and
 * leaves rollout bucketing on the raw identifier.
 */
class FlagManagerHashedIdentifiersTest {
    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private static final IdentifierHash MARKER = new IdentifierHash("sha256", SALT);
    private static final String MARKER_JSON = "{\"algorithm\":\"sha256\",\"salt\":\"" + SALT + "\"}";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void servesAContextRuleThatListsDigests() {
        FlagManager manager = fromCache(hashedFile());

        assertEquals("vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("bob@example.com")).single("flag", "unset").asString());
        assertEquals("base", manager.single("flag", "unset").asString());
    }

    @Test
    void servesASegmentRuleThatListsDigests() {
        String segment = "{\"selector\":\"segment\",\"comparer\":\"in\",\"values\":["
            + "{\"identifier\":\"" + MARKER.digest("alice@example.com") + "\",\"type\":\"user\"},"
            + "{\"identifier\":\"" + MARKER.digest("a-lookup-value") + "\",\"type\":null}]}";
        FlagManager manager = fromCache(file(MARKER_JSON, flag(rule(segment, "member"), null)));

        assertEquals("member", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("member", manager.withContext(user("a-lookup-value")).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("bob@example.com")).single("flag", "unset").asString());
    }

    @Test
    void aFileWithoutAMarkerIsComparedRawAsBefore() {
        String raw = "{\"selector\":\"context\",\"comparer\":\"equal\",\"values\":[{\"identifier\":\"alice@example.com\",\"type\":\"user\"}]}";
        FlagManager manager = fromCache(file(null, flag(rule(raw, "vip"), null)));

        assertEquals("vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("bob@example.com")).single("flag", "unset").asString());
    }

    @Test
    void aContextWithNoIdentifierMatchesNoContextRuleEvenWhenTheFileListsTheDigestOfNothing() {
        String rule = "{\"selector\":\"context\",\"comparer\":\"notequal\",\"values\":["
            + "{\"identifier\":\"" + MARKER.digest("") + "\",\"type\":null}]}";
        FlagManager manager = fromCache(file(MARKER_JSON, flag(rule(rule, "vip"), null)));

        assertEquals("base", manager.single("flag", "unset").asString());
        assertEquals("base", manager.withContext(new Context("user")).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("")).single("flag", "unset").asString());
        assertEquals("vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
    }

    @Test
    void aPercentageRolloutBucketsTheRawIdentifierNotItsDigest() {
        // One identifier only its raw form puts in the rollout, and one only its digest does.
        String rawOnly = identifier(raw -> RolloutBucketer.isInBucket("s", raw, 50)
            && !RolloutBucketer.isInBucket("s", MARKER.digest(raw), 50));
        String digestOnly = identifier(raw -> !RolloutBucketer.isInBucket("s", raw, 50)
            && RolloutBucketer.isInBucket("s", MARKER.digest(raw), 50));
        String rollout = "{\"target\":" + target("{\"string\":\"new\"}") + ",\"rules\":[],\"percentage\":50,\"salt\":\"s\"}";
        FlagManager manager = fromCache(file(MARKER_JSON, flag("", rollout)));

        assertEquals("new", manager.withContext(user(rawOnly)).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user(digestOnly)).single("flag", "unset").asString());
    }

    @Test
    void aRuleInsideAHashedRolloutIsMatchedOnDigests() {
        String rollout = "{\"target\":" + target("{\"string\":\"new\"}") + ",\"rules\":[" + rule(contextRule("alice@example.com"), "new-vip")
            + "],\"percentage\":100,\"salt\":\"s\"}";
        FlagManager manager = fromCache(file(MARKER_JSON, flag("", rollout)));

        assertEquals("new-vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("new", manager.withContext(user("bob@example.com")).single("flag", "unset").asString());
    }

    @Test
    void theMarkerIsWrittenToTheCacheWithTheFlagsAndReadBackByAnotherClient() throws Exception {
        InMemoryCache cache = new InMemoryCache();
        RulesResponse response = MAPPER.readValue(hashedFile(), RulesResponse.class);

        FlagManager first = new FlagManager(serving(response), cache, new RuleEngine(), 60, new NullLogger());
        assertEquals("vip", first.withContext(user("alice@example.com")).single("flag", "unset").asString());

        // The entry the SDK wrote carries the marker next to the flags, under the key of this release.
        JsonNode written = MAPPER.readTree(cache.get("zenmanage_rules_v2").orElseThrow());
        assertEquals("sha256", written.get("identifier_hash").get("algorithm").asText());
        assertEquals(SALT, written.get("identifier_hash").get("salt").asText());
        assertEquals(1, written.get("flags").size());

        // A second client reads that entry and never reaches the API.
        CountingApiClient refusing = new CountingApiClient(null);
        FlagManager second = new FlagManager(refusing, cache, new RuleEngine(), 60, new NullLogger());
        assertEquals("vip", second.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("base", second.withContext(user("bob@example.com")).single("flag", "unset").asString());
        assertEquals(0, refusing.calls);
    }

    @Test
    void aFileWithNoMarkerIsWrittenWithoutOne() throws Exception {
        InMemoryCache cache = new InMemoryCache();
        RulesResponse response = MAPPER.readValue(file(null, flag("", null)), RulesResponse.class);

        new FlagManager(serving(response), cache, new RuleEngine(), 60, new NullLogger()).all();

        assertFalse(cache.get("zenmanage_rules_v2").orElseThrow().contains("identifier_hash"));
    }

    @Test
    void anEntryFromAReleaseThatDidNotMatchHashedIdentifiersIsNotRead() throws Exception {
        InMemoryCache cache = new InMemoryCache();
        // A raw file under the key older releases use: this release neither reads nor changes it.
        cache.set("zenmanage_rules", file(null, flag("", null)), 60);
        CountingApiClient api = new CountingApiClient(MAPPER.readValue(hashedFile(), RulesResponse.class));

        FlagManager manager = new FlagManager(api, cache, new RuleEngine(), 60, new NullLogger());

        assertEquals("vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals(1, api.calls);
        assertNotNull(cache.get("zenmanage_rules_v2").orElse(null));
        assertEquals(file(null, flag("", null)), cache.get("zenmanage_rules").orElseThrow());
    }

    @Test
    void aRefreshReplacesTheMarkerWithTheFlagsAndAFileWithNoneClearsIt() throws Exception {
        RulesResponse hashed = MAPPER.readValue(hashedFile(), RulesResponse.class);
        String rawRule = "{\"selector\":\"context\",\"comparer\":\"equal\",\"values\":[{\"identifier\":\"alice@example.com\",\"type\":\"user\"}]}";
        RulesResponse raw = MAPPER.readValue(file(null, flag(rule(rawRule, "vip"), null)), RulesResponse.class);
        SwitchingApiClient api = new SwitchingApiClient(hashed);
        FlagManager manager = new FlagManager(api, new InMemoryCache(), new RuleEngine(), 60, new NullLogger());
        FlagManager alice = manager.withContext(user("alice@example.com"));

        assertEquals("vip", alice.single("flag", "unset").asString());

        api.response = raw;
        alice.refreshRules();

        // The salt of the first file is not kept: the raw identifier is compared with the raw rule.
        assertEquals("vip", alice.single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("bob@example.com")).single("flag", "unset").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"algorithm\":\"sha512\",\"salt\":\"0123456789abcdef0123456789abcdef\"}",
        "{\"algorithm\":\"sha256\"}",
        "{\"algorithm\":\"sha256\",\"salt\":\"\"}",
        "{\"algorithm\":\"sha256\",\"salt\":12345}",
        "{\"algorithm\":\"sha256\",\"salt\":null}",
        "[]",
        "\"sha256\"",
    })
    void aMarkerThisReleaseCannotUseFailsEveryContextRuleButAttributeRulesStillWork(String marker) {
        String negated = "{\"selector\":\"context\",\"comparer\":\"notequal\",\"values\":[{\"identifier\":\"x\",\"type\":null}]}";
        String attribute = "{\"selector\":\"attribute\",\"selector_subtype\":\"country\",\"comparer\":\"equal\",\"values\":[\"US\"]}";
        List<String> warnings = new ArrayList<>();
        FlagManager manager = fromCache(file(marker, flag(
            rule(contextRule("alice@example.com"), "vip") + "," + rule(negated, "negated") + "," + rule(attribute, "american"), null)),
            warnings);

        Context alice = new Context("user", null, "alice@example.com", List.of(new Attribute("country", List.of("US"))));

        assertEquals("american", manager.withContext(alice).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
        assertEquals("base", manager.withContext(user("bob")).single("flag", "unset").asString());
        assertEquals(1, warnings.size(), warnings.toString());
    }

    @Test
    void anUnusableMarkerIsWarnedAboutOncePerClientNotOnEveryCall() {
        List<String> warnings = new ArrayList<>();
        FlagManager manager = fromCache(file("{\"algorithm\":\"sha512\",\"salt\":\"" + SALT + "\"}", flag(rule(contextRule("alice@example.com"), "vip"), null)), warnings);

        for (int i = 0; i < 5; i++) {
            manager.withContext(user("alice@example.com")).single("flag", "unset");
        }

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("sha512"), warnings.get(0));
    }

    @Test
    void aUsableMarkerIsNotWarnedAbout() {
        List<String> warnings = new ArrayList<>();

        fromCache(hashedFile(), warnings).withContext(user("alice@example.com")).single("flag", "unset");

        assertEquals(List.of(), warnings);
    }

    @Test
    void unknownFieldsInTheMarkerAreIgnored() {
        FlagManager manager = fromCache(file("{\"algorithm\":\"sha256\",\"salt\":\"" + SALT + "\",\"rounds\":1,\"future\":{}}",
            flag(rule(contextRule("alice@example.com"), "vip"), null)));

        assertEquals("vip", manager.withContext(user("alice@example.com")).single("flag", "unset").asString());
    }

    // --- helpers

    private static String hashedFile() {
        return file(MARKER_JSON, flag(rule(contextRule("alice@example.com"), "vip"), null));
    }

    /** A context rule listing the digest of the identifier, as the API writes it. */
    private static String contextRule(String identifier) {
        return "{\"selector\":\"context\",\"comparer\":\"equal\",\"values\":[{\"identifier\":\""
            + MARKER.digest(identifier) + "\",\"type\":\"user\"}]}";
    }

    private static String rule(String criteria, String value) {
        return "{\"version\":\"1\",\"criteria\":" + criteria + ",\"value\":{\"version\":\"1\",\"value\":{\"string\":\"" + value + "\"}}}";
    }

    private static String target(String wrapper) {
        return "{\"value\":{\"version\":\"1\",\"value\":" + wrapper + "}}";
    }

    /** One string flag, {@code base} unless a rule or the rollout chooses another value. */
    private static String flag(String rules, String rollout) {
        return "{\"version\":\"1\",\"type\":\"string\",\"key\":\"flag\",\"name\":\"Flag\",\"target\":"
            + target("{\"string\":\"base\"}") + ",\"rules\":[" + rules + "]"
            + (rollout == null ? "" : ",\"rollout\":" + rollout) + "}";
    }

    private static String file(String marker, String... flags) {
        return "{\"version\":\"1\"" + (marker == null ? "" : ",\"identifier_hash\":" + marker)
            + ",\"flags\":[" + String.join(",", flags) + "]}";
    }

    private static String identifier(java.util.function.Predicate<String> wanted) {
        for (int i = 0; i < 10_000; i++) {
            String candidate = "user-" + i;
            if (wanted.test(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("no identifier found");
    }

    private static Context user(String identifier) {
        return new Context("user", null, identifier, List.of());
    }

    private static ApiClient serving(RulesResponse response) {
        return new CountingApiClient(response);
    }

    private static FlagManager fromCache(String json) {
        return fromCache(json, new ArrayList<>());
    }

    private static FlagManager fromCache(String json, List<String> warnings) {
        InMemoryCache cache = new InMemoryCache();
        cache.set("zenmanage_rules_v2", json, 60);
        return new FlagManager(new CountingApiClient(null), cache, new RuleEngine(), 60, new RecordingLogger(warnings));
    }

    private static class CountingApiClient extends ApiClient {
        private final RulesResponse response;
        private int calls;

        CountingApiClient(RulesResponse response) {
            super("srv_test", "https://example.com", new NullLogger(), false, "0", "test");
            this.response = response;
        }

        @Override
        public RulesResponse getRules() {
            calls++;
            if (response == null) {
                throw new FetchRulesException("The cached file was thrown away", 500);
            }
            return response;
        }
    }

    private static final class SwitchingApiClient extends ApiClient {
        private RulesResponse response;

        SwitchingApiClient(RulesResponse response) {
            super("srv_test", "https://example.com", new NullLogger(), false, "0", "test");
            this.response = response;
        }

        @Override
        public RulesResponse getRules() {
            return response;
        }
    }

    private static final class RecordingLogger implements Logger {
        private final List<String> warnings;

        RecordingLogger(List<String> warnings) {
            this.warnings = warnings;
        }

        @Override
        public void debug(String message) {
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
            warnings.add(message);
        }

        @Override
        public void error(String message, Throwable throwable) {
        }
    }
}
