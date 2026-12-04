package com.zenmanage.sdk.rules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.context.Attribute;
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
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A negated rule is the exact opposite of its positive form whenever there is something to compare.
 */
class RuleEngineNegationTest {
    private static final String ALICE = "[{\"identifier\": \"alice\", \"type\": \"user\"}]";

    private final RuleEngine engine = new RuleEngine();

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "in; [\"staff\"]; true",
        "notin; [\"staff\"]; false",
        "notin; [\"ops\"]; true",
        "notin; [\"ops\", \"beta\"]; false",
        "equal; [\"staff\"]; true",
        "equal; [\"beta\"]; true",
        "notequal; [\"beta\"]; false",
        "notequal; [\"ops\"]; true",
        "contains; [\"bet\"]; true",
        "notcontains; [\"bet\"]; false",
        "notcontains; [\"ops\"]; true",
        "startswith; [\"bet\"]; true",
        "notstartswith; [\"bet\"]; false",
        "notstartswith; [\"ops\"]; true",
        "endswith; [\"eta\"]; true",
        "notendswith; [\"eta\"]; false",
        "notendswith; [\"ops\"]; true",
    })
    void comparesEveryValueOfAnAttribute(String comparer, String values, boolean expected) throws Exception {
        Context context = Context.single("user", "u-1").addAttribute(new Attribute("groups", List.of("staff", "beta")));

        assertEquals(expected, matchesAttribute(comparer, values, context));
    }

    @ParameterizedTest
    @CsvSource({
        "equal, false", "in, false", "contains, false", "startswith, false", "endswith, false",
        "gt, false", "gte, false", "lt, false", "lte, false",
        "notequal, true", "notin, true", "notcontains, true", "notstartswith, true", "notendswith, true",
        "isnull, true", "notnull, false",
    })
    void matchesOnlyNegatedComparersWhenThereIsNoAttributeValue(String comparer, boolean expected) throws Exception {
        Context missing = Context.single("user", "u-1");
        Context empty = Context.single("user", "u-1").addAttribute(new Attribute("groups", List.of()));

        assertEquals(expected, matchesAttribute(comparer, "[\"1\"]", missing), "missing attribute");
        assertEquals(expected, matchesAttribute(comparer, "[\"1\"]", empty), "attribute without values");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "equal", "in", "contains", "startswith", "endswith",
        "notequal", "notin", "notcontains", "notstartswith", "notendswith",
    })
    void leavesAMissingAttributeUnmatchedWhenTheRuleHasNoValues(String comparer) throws Exception {
        assertFalse(matchesAttribute(comparer, "[]", Context.single("user", "u-1")));
    }

    @ParameterizedTest
    @CsvSource({
        "user, alice, true",
        "user, bob, false",
        "organization, acme, false",
        "organization, alice, false",
    })
    void negatesAContextRuleExactly(String type, String identifier, boolean listed) throws Exception {
        Context context = Context.single(type, identifier);

        assertEquals(listed, matchesContext("equal", ALICE, context), "equal");
        assertEquals(listed, matchesContext("in", ALICE, context), "in");
        assertEquals(!listed, matchesContext("notequal", ALICE, context), "notequal");
        assertEquals(!listed, matchesContext("notin", ALICE, context), "notin");
    }

    @ParameterizedTest
    @CsvSource(value = {"NIL", "''", "'   '"}, nullValues = "NIL")
    void neverMatchesAContextRuleWithoutAnIdentifier(String identifier) throws Exception {
        Context context = new Context("user", null, identifier, List.of());

        for (String comparer : List.of("equal", "in", "notequal", "notin")) {
            assertFalse(matchesContext(comparer, ALICE, context), "context " + comparer);
            assertFalse(matchesContext(comparer, "[{\"identifier\": \"acme\", \"type\": \"organization\"}]", context),
                "context without an applicable target " + comparer);
            assertFalse(matches("segment", null, comparer, ALICE, context), "segment " + comparer);
            assertFalse(matches("segment", null, comparer, "[]", context), "empty segment " + comparer);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        ", \"values\": null",
        ", \"values\": []",
        ", \"values\": 7",
        ", \"values\": [7]",
        ", \"values\": [null]",
        ", \"values\": [{}]",
        ", \"values\": [{\"type\": \"organization\"}]",
    })
    void neverMatchesAContextRuleWithoutTargets(String values) throws Exception {
        for (String comparer : List.of("equal", "in", "notequal", "notin")) {
            String json = "{\"selector\": \"context\", \"comparer\": \"" + comparer + "\"" + values + "}";

            assertFalse(matchesCondition(json, Context.single("user", "alice")), comparer);
        }
    }

    @ParameterizedTest
    @CsvSource({"alice, true", "bob, true", "carol, false"})
    void neverMatchesNotInForAListedContext(String identifier, boolean listed) throws Exception {
        String targets = "[{\"identifier\": \"alice\", \"type\": \"user\"}, {\"identifier\": \"bob\", \"type\": \"user\"}]";
        Context context = Context.single("user", identifier);

        assertEquals(listed, matchesContext("in", targets, context), "in");
        assertEquals(!listed, matchesContext("notin", targets, context), "notin");
    }

    @ParameterizedTest
    @CsvSource({"alice, true", "bob, false", "carol, false"})
    void negatesEqualOverSeveralTargets(String identifier, boolean equal) throws Exception {
        String targets = "[{\"identifier\": \"acme\", \"type\": \"organization\"}, "
            + "{\"identifier\": \"alice\", \"type\": \"user\"}, {\"identifier\": \"bob\", \"type\": \"user\"}]";
        Context context = Context.single("user", identifier);

        assertEquals(equal, matchesContext("equal", targets, context), "equal");
        assertEquals(!equal, matchesContext("notequal", targets, context), "notequal");
    }

    @ParameterizedTest
    @ValueSource(strings = {"equal", "in", "notequal", "notin"})
    void appliesAnUntypedTargetToEveryContextType(String comparer) throws Exception {
        boolean negated = comparer.startsWith("not");

        for (String targets : List.of("[\"alice\"]", "[{\"identifier\": \"alice\"}]",
                "[{\"identifier\": \"alice\", \"type\": null}]")) {
            assertEquals(!negated, matchesContext(comparer, targets, Context.single("organization", "alice")), targets);
            assertEquals(negated, matchesContext(comparer, targets, Context.single("organization", "acme")), targets);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "contains", "notcontains", "startswith", "notstartswith", "endswith", "notendswith", "gt", "unknown",
    })
    void leavesOtherComparersUnmatchedWhenNoTargetApplies(String comparer) throws Exception {
        assertFalse(matchesContext(comparer, ALICE, Context.single("organization", "acme")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"groups", "context", "segment"})
    void skipsAConditionWithoutAnOperator(String attribute) {
        RuleCondition condition = new RuleCondition();
        condition.setAttribute(attribute);
        condition.setValue(List.of("alice"));
        Rule incomplete = new Rule();
        incomplete.setCriteria(condition);
        incomplete.setValue(new RuleValue());
        Rule fallback = new Rule();
        fallback.setValue(new RuleValue());

        assertSame(fallback, engine.evaluate(List.of(incomplete, fallback), Context.single("user", "alice")));
    }

    private boolean matchesAttribute(String comparer, String values, Context context) throws Exception {
        return matches("attribute", "groups", comparer, values, context);
    }

    private boolean matchesContext(String comparer, String values, Context context) throws Exception {
        return matches("context", null, comparer, values, context);
    }

    private boolean matches(String selector, String subtype, String comparer, String values, Context context)
            throws Exception {
        String selectorSubtype = subtype == null ? "null" : "\"" + subtype + "\"";
        String json = "{\"selector\": \"" + selector + "\", \"selector_subtype\": " + selectorSubtype
            + ", \"comparer\": \"" + comparer + "\", \"values\": " + values + "}";

        return matchesCondition(json, context);
    }

    private boolean matchesCondition(String json, Context context) throws Exception {
        Rule rule = new Rule();
        rule.setCriteria(new ObjectMapper().readValue(json, RuleCondition.class));
        rule.setValue(new RuleValue());

        return engine.evaluate(List.of(rule), context) != null;
    }
}
