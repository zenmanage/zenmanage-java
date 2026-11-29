package com.zenmanage.sdk.rules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.flags.Rule;
import com.zenmanage.sdk.flags.RuleCondition;
import com.zenmanage.sdk.flags.RuleValue;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RuleEngineSegmentTest {
    /** The flag JSON lists every segment member as a value. */
    private static final String MEMBERS = """
        [
          {"identifier": "a", "type": "user"},
          {"identifier": "b", "type": "user"},
          {"identifier": "c", "type": null}
        ]""";

    private final RuleEngine engine = new RuleEngine();

    @ParameterizedTest
    @CsvSource({
        "equal, a, true", "equal, b, true", "equal, c, true", "equal, z, false",
        "in, a, true", "in, b, true", "in, c, true", "in, z, false",
        "notequal, a, false", "notequal, b, false", "notequal, c, false", "notequal, z, true",
        "notin, a, false", "notin, b, false", "notin, c, false", "notin, z, true",
    })
    void countsEveryMemberOfASegment(String comparer, String identifier, boolean expected) throws Exception {
        assertEquals(expected, matches(comparer, MEMBERS, Context.single("user", identifier)));
    }

    @ParameterizedTest
    @CsvSource({"equal, false", "in, false", "notequal, true", "notin, true"})
    void treatsAnEmptySegmentAsContainingNobody(String comparer, boolean expected) throws Exception {
        assertEquals(expected, matches(comparer, "[]", Context.single("user", "a")));
    }

    @ParameterizedTest
    @CsvSource({"equal, false", "in, false", "notequal, true", "notin, true"})
    void ignoresAMemberOfAnotherContextType(String comparer, boolean expected) throws Exception {
        String members = "[{\"identifier\": \"a\", \"type\": \"user\"}]";

        assertEquals(expected, matches(comparer, members, Context.single("organization", "a")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"equal", "in", "notequal", "notin"})
    void neverMatchesAContextWithoutAnIdentifier(String comparer) throws Exception {
        assertFalse(matches(comparer, MEMBERS, new Context("user")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        ", \"values\": null",
        ", \"values\": 7",
        ", \"values\": [7]",
        ", \"values\": [null]",
        ", \"values\": [{\"id\": \"a\"}]",
        ", \"values\": [{\"identifier\": \"z\", \"type\": \"user\"}, {}]",
    })
    void neverMatchesWithoutAReadableMemberList(String values) throws Exception {
        for (String comparer : List.of("equal", "in", "notequal", "notin")) {
            String json = "{\"selector\": \"segment\", \"comparer\": \"" + comparer + "\"" + values + "}";

            assertFalse(matchesCondition(json, Context.single("user", "a")), comparer);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"equal", "in", "notequal", "notin"})
    void leavesAContextRuleWithAnEmptyValueListUnmatched(String comparer) throws Exception {
        String json = "{\"selector\": \"context\", \"comparer\": \"" + comparer + "\", \"values\": []}";

        assertFalse(matchesCondition(json, Context.single("user", "a")));
    }

    private boolean matches(String comparer, String values, Context context) throws Exception {
        String json = "{\"selector\": \"segment\", \"comparer\": \"" + comparer + "\", \"values\": " + values + "}";

        return matchesCondition(json, context);
    }

    private boolean matchesCondition(String json, Context context) throws Exception {
        Rule rule = new Rule();
        rule.setCriteria(new ObjectMapper().readValue(json, RuleCondition.class));
        rule.setValue(new RuleValue());

        return engine.evaluate(List.of(rule), context) != null;
    }
}
