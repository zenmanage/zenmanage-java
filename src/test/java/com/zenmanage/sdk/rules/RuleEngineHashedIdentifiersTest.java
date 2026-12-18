package com.zenmanage.sdk.rules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.context.Attribute;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.flags.IdentifierHash;
import com.zenmanage.sdk.flags.Rule;
import com.zenmanage.sdk.flags.RuleCondition;
import com.zenmanage.sdk.flags.RuleValue;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A rules file with an {@code identifier_hash} marker lists the identifiers of context and segment rules as digests. */
class RuleEngineHashedIdentifiersTest {
    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private static final IdentifierHash MARKER = new IdentifierHash("sha256", SALT);
    private static final String USER_123 = MARKER.digest("user-123");
    private static final String OTHER = MARKER.digest("other");

    private final RuleEngine engine = new RuleEngine();
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({
        "equal, user-123, true", "equal, other, false", "equal, User-123, false", "equal, ' user-123', false",
        "in, user-123, true", "in, other, false",
        "notequal, user-123, false", "notequal, other, true",
        "notin, user-123, false", "notin, other, true",
    })
    void comparesTheDigestOfTheContextIdentifier(String comparer, String identifier, boolean expected) throws Exception {
        String values = "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"}]";

        assertEquals(expected, matches("context", comparer, values, Context.single("user", identifier), MARKER));
    }

    @ParameterizedTest
    @CsvSource({
        "equal, user-123, true", "equal, a-lookup-value, true", "equal, other, false",
        "in, user-123, true", "in, a-lookup-value, true", "in, other, false",
        "notequal, user-123, false", "notequal, a-lookup-value, false", "notequal, other, true",
        "notin, user-123, false", "notin, a-lookup-value, false", "notin, other, true",
    })
    void countsEveryHashedMemberOfASegment(String comparer, String identifier, boolean expected) throws Exception {
        String members = "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"},"
            + "{\"identifier\": \"" + MARKER.digest("a-lookup-value") + "\", \"type\": null}]";

        assertEquals(expected, matches("segment", comparer, members, Context.single("user", identifier), MARKER));
    }

    @Test
    void theTypeOfAnEntryIsNotHashedAndStillFilters() throws Exception {
        String values = "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"}]";

        assertTrue(matches("context", "equal", values, Context.single("user", "user-123"), MARKER));
        assertFalse(matches("context", "equal", values, Context.single("team", "user-123"), MARKER));
        assertTrue(matches("context", "notequal", values, Context.single("team", "user-123"), MARKER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"user-123", "alice@example.com", "Alice@example.com", "jürgen-😀", " user-123", "user-123 "})
    void matchesOnTheExactIdentifierWithNoNormalization(String identifier) throws Exception {
        String values = "[{\"identifier\": \"" + MARKER.digest(identifier) + "\", \"type\": null}]";

        assertTrue(matches("context", "equal", values, Context.single("user", identifier), MARKER));
        assertFalse(matches("context", "equal", values, Context.single("user", identifier + "x"), MARKER));
    }

    @Test
    void caseIsNotFolded() throws Exception {
        String values = "[{\"identifier\": \"" + MARKER.digest("Alice@example.com") + "\", \"type\": null}]";

        assertTrue(matches("context", "equal", values, Context.single("user", "Alice@example.com"), MARKER));
        assertFalse(matches("context", "equal", values, Context.single("user", "alice@example.com"), MARKER));
    }

    @Test
    void aRawIdentifierInAHashedFileDoesNotMatch() throws Exception {
        String values = "[{\"identifier\": \"user-123\", \"type\": \"user\"}]";

        assertFalse(matches("context", "equal", values, Context.single("user", "user-123"), MARKER));
    }

    @Test
    void withoutAMarkerIdentifiersAreComparedAsTheyAre() throws Exception {
        String raw = "[{\"identifier\": \"user-123\", \"type\": \"user\"}]";
        String digests = "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"}]";

        assertTrue(matches("context", "equal", raw, Context.single("user", "user-123"), null));
        assertFalse(matches("context", "equal", digests, Context.single("user", "user-123"), null));
        assertTrue(matches("segment", "in", raw, Context.single("user", "user-123"), null));
        assertTrue(engine.evaluate(List.of(rule("context", "equal", raw)), Context.single("user", "user-123")) != null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"equal", "in", "notequal", "notin"})
    void aContextWithNoIdentifierMatchesNothingEvenAgainstTheDigestOfNothing(String comparer) throws Exception {
        // The file lists the digest of the empty string: an empty identifier is never hashed.
        String values = "[{\"identifier\": \"" + MARKER.digest("") + "\", \"type\": null}]";

        assertFalse(matches("context", comparer, values, new Context("user"), MARKER));
        assertFalse(matches("context", comparer, values, Context.single("user", ""), MARKER));
        assertFalse(matches("segment", comparer, values, new Context("user"), MARKER));
        assertFalse(matches("segment", comparer, values, Context.single("user", ""), MARKER));
    }

    @Test
    void aMarkerThisReleaseCannotUseMakesEveryContextAndSegmentRuleFail() throws Exception {
        String values = "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"}]";
        List<IdentifierHash> unusable = List.of(
            new IdentifierHash("sha512", SALT),
            new IdentifierHash("sha256", ""),
            new IdentifierHash("sha256", null),
            new IdentifierHash(null, SALT));

        for (IdentifierHash marker : unusable) {
            for (String comparer : List.of("equal", "in", "notequal", "notin")) {
                for (String selector : List.of("context", "segment")) {
                    String label = marker.getAlgorithm() + "/" + marker.getSalt() + " " + selector + " " + comparer;

                    assertFalse(matches(selector, comparer, values, Context.single("user", "user-123"), marker), label);
                    assertFalse(matches(selector, comparer, values, Context.single("user", "other"), marker), label);
                }
            }
        }
    }

    @Test
    void aMarkerThisReleaseCannotUseLeavesAttributeRulesWorking() throws Exception {
        IdentifierHash unusable = new IdentifierHash("sha512", SALT);
        Context context = new Context("user", null, "user-123", List.of(attribute("country", "US")));

        assertTrue(engine.evaluate(List.of(attributeRule("country", "equal", "US")), context, unusable) != null);
        assertTrue(engine.evaluate(List.of(attributeRule("country", "notequal", "CA")), context, unusable) != null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"contains", "notcontains", "startswith", "notstartswith", "endswith", "notendswith", "isnull", "notnull", "gt", "lte"})
    void aComparerThatDoesNotCompareWholeIdentifiersNeverMatchesDigests(String comparer) throws Exception {
        String values = "[{\"identifier\": \"" + USER_123 + "\", \"type\": null}]";

        assertFalse(matches("context", comparer, values, Context.single("user", "user-123"), MARKER), comparer);
        assertFalse(matches("segment", comparer, values, Context.single("user", "other"), MARKER), comparer);
    }

    @Test
    void ruleClausesAreAllChecked() throws Exception {
        Rule rule = new Rule();
        rule.setClauses(List.of(
            mapper.readValue(condition("context", "equal", "[{\"identifier\": \"" + USER_123 + "\", \"type\": \"user\"}]"), RuleCondition.class),
            mapper.readValue(condition("context", "notin", "[{\"identifier\": \"" + OTHER + "\", \"type\": \"user\"}]"), RuleCondition.class)));
        rule.setValue(new RuleValue());

        assertTrue(engine.evaluate(List.of(rule), Context.single("user", "user-123"), MARKER) != null);
        assertTrue(engine.evaluate(List.of(rule), Context.single("user", "other"), MARKER) == null);
    }

    private boolean matches(String selector, String comparer, String values, Context context, IdentifierHash marker)
        throws Exception {
        return engine.evaluate(List.of(rule(selector, comparer, values)), context, marker) != null;
    }

    private Rule rule(String selector, String comparer, String values) throws Exception {
        Rule rule = new Rule();
        rule.setCriteria(mapper.readValue(condition(selector, comparer, values), RuleCondition.class));
        rule.setValue(new RuleValue());
        return rule;
    }

    private Rule attributeRule(String attribute, String comparer, String value) throws Exception {
        Rule rule = new Rule();
        rule.setCriteria(mapper.readValue(
            "{\"selector\": \"attribute\", \"selector_subtype\": \"" + attribute + "\", \"comparer\": \""
                + comparer + "\", \"values\": [\"" + value + "\"]}",
            RuleCondition.class));
        rule.setValue(new RuleValue());
        return rule;
    }

    private static String condition(String selector, String comparer, String values) {
        return "{\"selector\": \"" + selector + "\", \"comparer\": \"" + comparer + "\", \"values\": " + values + "}";
    }

    private static Attribute attribute(String key, String value) {
        return new Attribute(key, List.of(value));
    }
}
