package com.zenmanage.sdk.flags;

import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.rules.RuleEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A rules file the SDK doesn't fully understand: the odd part is skipped and everything else is served. */
class FlagManagerTolerantRulesTest {
    private static final String GOOD =
        "{\"version\":\"1\",\"type\":\"string\",\"key\":\"good\",\"name\":\"Good\","
            + "\"target\":{\"value\":{\"version\":\"1\",\"value\":{\"string\":\"served\"}}},\"rules\":[]}";

    @ParameterizedTest
    @ValueSource(strings = {
        // No target, or the empty array the API sends for a flag with no published value.
        "{\"type\":\"string\",\"key\":\"odd\",\"rules\":[]}",
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":[],\"rules\":[]}",
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":{},\"rules\":[]}",
        // No type, or a type and value from a newer API.
        "{\"key\":\"odd\",\"target\":{\"value\":{\"value\":{\"string\":\"x\"}}}}",
        "{\"type\":\"duration\",\"key\":\"odd\",\"target\":{\"value\":{\"value\":{\"duration\":\"PT5S\"}}}}",
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":{\"value\":{\"value\":{\"duration\":\"PT5S\"}}}}",
        // A value of another type, or the empty array the API writes for a deleted value.
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":{\"value\":{\"value\":{\"boolean\":true}}}}",
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":{\"value\":[]}}",
        // A shape that can't be read at all.
        "{\"type\":\"string\",\"key\":\"odd\",\"target\":{\"value\":{\"value\":{\"string\":\"x\"}}},\"rules\":{}}"
    })
    void anUnreadableFlagIsMissingAndTheOthersAreServed(String odd) {
        FlagManager manager = fromCache("{\"version\":\"1\",\"flags\":[" + odd + "," + GOOD + ",null]}");

        assertEquals("unset", manager.single("odd", "unset").asString());
        assertEquals("served", manager.single("good", "unset").asString());
        assertEquals(List.of("good"), manager.all().stream().map(Flag::getKey).toList());
    }

    @Test
    void unknownFieldsInACachedFileAreIgnored() {
        FlagManager manager = fromCache("{\"version\":\"1\",\"new\":1,\"flags\":[{\"new\":{},\"type\":\"string\","
            + "\"key\":\"good\",\"target\":{\"new\":1,\"value\":{\"new\":1,\"value\":{\"string\":\"served\",\"new\":1}}}}]}");

        assertEquals("served", manager.single("good", "unset").asString());
    }

    @Test
    void aRolloutPercentageAbove100IncludesEveryoneWithAnIdentifier() {
        FlagManager manager = fromCache(rollout("\"target\":{\"value\":{\"value\":{\"string\":\"base\"}}}", 150));

        assertEquals("new", manager.withContext(user("u1")).single("flag").asString());
        assertEquals("base", manager.single("flag").asString());
    }

    @Test
    void aFlagWithOnlyARolloutValueServesTheContextsInsideTheRollout() {
        FlagManager manager = fromCache(rollout("\"target\":[]", 100));

        assertEquals("new", manager.withContext(user("u1")).single("flag", "unset").asString());
        assertEquals("unset", manager.single("flag", "unset").asString());
        assertEquals(List.of(), manager.all());
    }

    @Test
    void aRolloutWithNoValueIsIgnored() {
        FlagManager manager = fromCache("{\"version\":\"1\",\"flags\":[{\"type\":\"string\",\"key\":\"flag\","
            + "\"target\":{\"value\":{\"value\":{\"string\":\"base\"}}},"
            + "\"rollout\":{\"target\":[],\"rules\":[],\"percentage\":100,\"salt\":\"s\"}}]}");

        assertEquals("base", manager.withContext(user("u1")).single("flag", "unset").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{\"value\":{\"duration\":\"PT5S\"}}", "{\"value\":{\"boolean\":true}}"})
    void aRuleWithNoUsableValueIsSkipped(String unusable) {
        String odd = "{\"value\":" + unusable + "}";
        String next = "{\"value\":{\"value\":{\"string\":\"next\"}}}";

        assertEquals("next", ruled(odd + "," + next).single("flag", "unset").asString());
        assertEquals("base", ruled(odd).single("flag", "unset").asString());
    }

    @Test
    void aRolloutWithAValueOfAnotherTypeIsIgnored() {
        FlagManager manager = fromCache("{\"version\":\"1\",\"flags\":[{\"type\":\"string\",\"key\":\"flag\","
            + "\"target\":{\"value\":{\"value\":{\"string\":\"base\"}}},"
            + "\"rollout\":{\"target\":{\"value\":{\"value\":{\"number\":1}}},\"percentage\":100,\"salt\":\"s\"}}]}");

        assertEquals("base", manager.withContext(user("u1")).single("flag", "unset").asString());
    }

    private static FlagManager ruled(String rules) {
        return fromCache("{\"version\":\"1\",\"flags\":[{\"type\":\"string\",\"key\":\"flag\","
            + "\"target\":{\"value\":{\"value\":{\"string\":\"base\"}}},\"rules\":[" + rules + "]}]}");
    }

    private static String rollout(String base, int percentage) {
        return "{\"version\":\"1\",\"flags\":[{\"type\":\"string\",\"key\":\"flag\"," + base + ","
            + "\"rollout\":{\"target\":{\"value\":{\"value\":{\"string\":\"new\"}}},\"rules\":[],"
            + "\"percentage\":" + percentage + ",\"salt\":\"s\"}}]}";
    }

    private static Context user(String identifier) {
        return new Context("user", null, identifier, List.of());
    }

    private static FlagManager fromCache(String json) {
        InMemoryCache cache = new InMemoryCache();
        cache.set("zenmanage_rules", json, 60);
        ApiClient unreachable = new ApiClient("srv_test", "https://example.com", new NullLogger(), false, "0", "test") {
            @Override
            public RulesResponse getRules() {
                throw new FetchRulesException("The cached file was thrown away", 500);
            }
        };
        return new FlagManager(unreachable, cache, new RuleEngine(), 60, new NullLogger());
    }
}
