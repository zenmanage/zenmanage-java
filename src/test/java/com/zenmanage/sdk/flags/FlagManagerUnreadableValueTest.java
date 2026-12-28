package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.EvaluationException;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.rules.RuleEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flag of a known type whose chosen value the SDK can't read is missing. The value is checked after the
 * rollout and the rules have chosen it: {@code single()} serves the default and {@code all()} leaves the flag
 * out for a context that is served such a value, and every other context is served as before.
 */
class FlagManagerUnreadableValueTest {
    /** What a value can hold that a string flag can't read. */
    private static final String[] UNREADABLE = {
        "{\"duration\":\"PT5S\"}",
        "{\"boolean\":true}",
        "{\"number\":1}",
    };

    private static final String GOOD =
        "{\"version\":\"1\",\"type\":\"string\",\"key\":\"good\",\"name\":\"Good\","
            + "\"target\":" + target("{\"string\":\"live\"}") + ",\"rules\":[]}";

    private static String target(String wrapper) {
        return "{\"value\":{\"version\":\"1\",\"value\":" + wrapper + "}}";
    }

    private static String rule(String wrapper, String who) {
        return "{\"version\":\"1\",\"criteria\":{\"attribute\":\"context\",\"operator\":\"equal\",\"value\":\""
            + who + "\"},\"value\":{\"version\":\"1\",\"value\":" + wrapper + "}}";
    }

    private static String rollout(String wrapper, int percentage, String rules) {
        return "{\"target\":" + target(wrapper) + ",\"rules\":[" + rules + "],\"percentage\":" + percentage
            + ",\"salt\":\"s\",\"status\":\"active\"}";
    }

    private static String flag(String targetJson, String rules, String rollout) {
        return "{\"version\":\"1\",\"type\":\"string\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":" + targetJson
            + ",\"rules\":[" + rules + "]" + (rollout == null ? "" : ",\"rollout\":" + rollout) + "}";
    }

    private static String ofBase(String wrapper) {
        return flag(target(wrapper), "", null);
    }

    private static List<String> keys(FlagManager manager) {
        return manager.all().stream().map(Flag::getKey).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"duration\":\"PT5S\"}", "{\"boolean\":true}", "{\"number\":1}"})
    void anUnreadableBaseValueIsMissing(String wrapper) {
        FlagManager manager = fromCache(file(ofBase(wrapper), GOOD)).withContext(user("bob"));

        assertEquals("fallback", manager.single("odd", "fallback").asString());
        assertEquals("live", manager.single("good").asString());
        assertEquals(List.of("good"), keys(manager));
        assertThrows(EvaluationException.class, () -> manager.single("odd"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"duration\":\"PT5S\"}", "{\"boolean\":true}", "{\"number\":1}"})
    void anUnreadableValueOfAMatchingRuleIsMissingWithoutFallingThrough(String wrapper) {
        FlagManager manager = fromCache(file(
            flag(target("{\"string\":\"base\"}"), rule(wrapper, "alice") + "," + rule("{\"string\":\"second\"}", "alice"), null)));

        // The context that matches the rule is served neither the rule after it nor the base value.
        FlagManager alice = manager.withContext(user("alice"));
        assertEquals("fallback", alice.single("odd", "fallback").asString());
        assertEquals(List.of(), keys(alice));
        // Another context is served as before.
        FlagManager bob = manager.withContext(user("bob"));
        assertEquals("base", bob.single("odd", "fallback").asString());
        assertEquals(List.of("odd"), keys(bob));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"duration\":\"PT5S\"}", "{\"boolean\":true}", "{\"number\":1}"})
    void anUnreadableRolloutValueIsMissingInsideTheRolloutOnly(String wrapper) {
        FlagManager inside = fromCache(file(flag(target("{\"string\":\"base\"}"), "", rollout(wrapper, 100, ""))))
            .withContext(user("alice"));
        assertEquals("fallback", inside.single("odd", "fallback").asString());
        assertEquals(List.of(), keys(inside));

        FlagManager outside = fromCache(file(flag(target("{\"string\":\"base\"}"), "", rollout(wrapper, 0, ""))))
            .withContext(user("alice"));
        assertEquals("base", outside.single("odd", "fallback").asString());
        assertEquals(List.of("odd"), keys(outside));
    }

    @Test
    void anUnreadableValueOfARolloutRuleIsMissing() {
        String json = file(flag(target("{\"string\":\"base\"}"), "",
            rollout("{\"string\":\"rolled\"}", 100, rule("{\"duration\":\"PT5S\"}", "alice"))));

        assertEquals("fallback", fromCache(json).withContext(user("alice")).single("odd", "fallback").asString());
        assertEquals("rolled", fromCache(json).withContext(user("bob")).single("odd", "fallback").asString());
    }

    @Test
    void aReadableRuleIsServedOverAnUnreadableBaseValue() {
        String json = file(flag(target("{\"duration\":\"PT5S\"}"), rule("{\"string\":\"ruled\"}", "alice"), null));

        assertEquals("ruled", fromCache(json).withContext(user("alice")).single("odd", "fallback").asString());
        assertEquals("fallback", fromCache(json).withContext(user("bob")).single("odd", "fallback").asString());
    }

    @Test
    void aReadableRolloutIsServedOverAnUnreadableBaseValue() {
        String json = file(flag(target("{\"duration\":\"PT5S\"}"), "", rollout("{\"string\":\"rolled\"}", 100, "")));

        assertEquals("rolled", fromCache(json).withContext(user("alice")).single("odd", "fallback").asString());
        // Without an identifier a context is never inside the rollout.
        assertEquals("fallback", fromCache(json).single("odd", "fallback").asString());
    }

    @Test
    void aRuleWithNothingInItsValueIsStillSkipped() {
        String json = file(flag(target("{\"string\":\"base\"}"),
            "{\"value\":{\"value\":{}}}," + rule("{\"string\":\"second\"}", "alice"), null));

        assertEquals("second", fromCache(json).withContext(user("alice")).single("odd", "fallback").asString());
    }

    @Test
    void theUnknownWrapperIsKeptWhenTheFileGoesToTheCache() throws Exception {
        String json = file(flag(target("{\"string\":\"base\"}"), rule("{\"duration\":\"PT5S\"}", "alice"), null));

        String cached = throughTheCache(json);

        assertTrue(cached.contains("PT5S"), "The wrapper this release can't read is written to the cache as it arrived");
        assertEquals("fallback", fromCache(cached).withContext(user("alice")).single("odd", "fallback").asString());
        assertEquals("base", fromCache(cached).withContext(user("bob")).single("odd", "fallback").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"string\":{\"a\":1}}",
        "{\"string\":[\"a\"]}",
        "{\"boolean\":\"maybe\"}",
        "{\"boolean\":{\"a\":1}}",
        "{\"number\":\"abc\"}",
        "{\"number\":[1]}",
        "{\"number\":{\"a\":1}}",
    })
    void aPayloadOfTheWrongShapeUnderAKnownKeyIsUnreadableAndDoesNotStopTheFileFromLoading(String wrapper) throws Exception {
        String base = file(ofBase(wrapper), GOOD);
        String rule = file(flag(target("{\"string\":\"base\"}"), rule(wrapper, "alice"), null), GOOD);

        for (String json : List.of(base, rule, throughTheCache(base), throughTheCache(rule))) {
            FlagManager alice = fromCache(json).withContext(user("alice"));

            assertEquals("live", alice.single("good").asString());
            assertEquals("fallback", alice.single("odd", "fallback").asString());
            assertTrue(keys(alice).contains("good"));
            assertTrue(!keys(alice).contains("odd"));
        }
        assertEquals("base", fromCache(rule).withContext(user("bob")).single("odd", "fallback").asString());
    }

    @Test
    void aWrapperThatHoldsNothingIsStillEmptyAfterTheFileGoesToTheCache() throws Exception {
        // A key that is not set must not be written as null: a missing json would read back as a JSON null.
        String json = file(flag(target("{\"string\":\"base\"}"),
            "{\"value\":{\"value\":{}}}," + rule("{\"string\":\"second\"}", "alice"), null));

        String cached = throughTheCache(json);

        assertEquals("second", fromCache(cached).withContext(user("alice")).single("odd", "fallback").asString());
        assertEquals("second", fromCache(throughTheCache(cached)).withContext(user("alice")).single("odd", "fallback").asString());
    }

    @Test
    void anExplicitNullIsKeptAndAnAbsentKeyIsNotInventedWhenTheFileGoesToTheCache() throws Exception {
        String jsonNull = "{\"version\":\"1\",\"type\":\"json\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"json\":null}") + "}";
        RawFlagValue explicit = new ObjectMapper().readValue("{\"json\":null}", RawFlagValue.class);
        RawFlagValue absent = new ObjectMapper().readValue("{}", RawFlagValue.class);
        ObjectMapper mapper = new ObjectMapper();

        assertTrue(mapper.readValue(mapper.writeValueAsString(explicit), RawFlagValue.class).hasContent());
        assertTrue(!mapper.readValue(mapper.writeValueAsString(absent), RawFlagValue.class).hasContent());
        assertEquals(List.of("odd"), keys(fromCache(throughTheCache(file(jsonNull))).withContext(user("bob"))));
    }

    @Test
    void aValueIsCheckedAgainstTheTypeOfTheFlag() {
        String booleanFlag = "{\"version\":\"1\",\"type\":\"boolean\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"string\":\"yes\"}") + "}";
        String numberFlag = "{\"version\":\"1\",\"type\":\"number\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"string\":\"1\"}") + "}";
        String jsonFlag = "{\"version\":\"1\",\"type\":\"json\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"string\":\"x\"}") + "}";

        for (String odd : List.of(booleanFlag, numberFlag, jsonFlag)) {
            FlagManager manager = fromCache(file(odd, GOOD)).withContext(user("bob"));

            assertEquals(List.of("good"), keys(manager));
            assertEquals("fallback", manager.single("odd", "fallback").asString());
        }
    }

    @Test
    void aFalsyValueOfTheRightTypeIsStillServed() {
        String falseFlag = "{\"version\":\"1\",\"type\":\"boolean\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"boolean\":false}") + "}";
        String zeroFlag = "{\"version\":\"1\",\"type\":\"number\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"number\":0}") + "}";
        String emptyString = "{\"version\":\"1\",\"type\":\"string\",\"key\":\"odd\",\"name\":\"Odd\",\"target\":"
            + target("{\"string\":\"\"}") + "}";

        for (String served : List.of(falseFlag, zeroFlag, emptyString)) {
            assertEquals(List.of("odd"), keys(fromCache(file(served)).withContext(user("bob"))));
        }
    }

    @Test
    void anUnreadableValueIsLoggedAtDebugLevelWithTheFlagKey() {
        List<String> debug = new ArrayList<>();
        Logger logger = new Logger() {
            @Override
            public void debug(String message) {
                debug.add(message);
            }

            @Override
            public void info(String message) {
            }

            @Override
            public void warn(String message) {
            }

            @Override
            public void error(String message, Throwable throwable) {
            }
        };
        FlagManager manager = fromCache(file(ofBase("{\"duration\":\"PT5S\"}"), GOOD), logger).withContext(user("bob"));

        manager.single("odd", "fallback");

        assertEquals(1, debug.size());
        assertTrue(debug.get(0).contains("\"odd\""), debug.get(0));
    }

    /** What the cache holds after the SDK has downloaded this file and written it back. */
    private static String throughTheCache(String json) throws Exception {
        InMemoryCache cache = new InMemoryCache();
        RulesResponse response = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false).readValue(json, RulesResponse.class);
        ApiClient serving = new ApiClient("srv_test", "https://example.com", new NullLogger(), false, "0", "test") {
            @Override
            public RulesResponse getRules() {
                return response;
            }
        };
        new FlagManager(serving, cache, new RuleEngine(), 60, new NullLogger()).withContext(user("alice")).all();
        return cache.get("zenmanage_rules_v3").orElseThrow();
    }

    private static String file(String... flags) {
        return "{\"version\":\"1\",\"flags\":[" + String.join(",", flags) + "]}";
    }

    private static Context user(String identifier) {
        return new Context("user", null, identifier, List.of());
    }

    private static FlagManager fromCache(String json) {
        return fromCache(json, new NullLogger());
    }

    private static FlagManager fromCache(String json, Logger logger) {
        InMemoryCache cache = new InMemoryCache();
        cache.set("zenmanage_rules_v3", json, 60);
        ApiClient unreachable = new ApiClient("srv_test", "https://example.com", new NullLogger(), false, "0", "test") {
            @Override
            public RulesResponse getRules() {
                throw new FetchRulesException("The cached file was thrown away", 500);
            }
        };
        return new FlagManager(unreachable, cache, new RuleEngine(), 60, logger);
    }
}
