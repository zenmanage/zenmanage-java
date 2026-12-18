package com.zenmanage.sdk.rules;

import com.zenmanage.sdk.context.Attribute;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.flags.IdentifierHash;
import com.zenmanage.sdk.flags.Rule;
import com.zenmanage.sdk.flags.RuleCondition;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Evaluates targeting rules against a context.
 */
public final class RuleEngine {
    public Rule evaluate(List<Rule> rules, Context context) {
        return evaluate(rules, context, null);
    }

    /**
     * Evaluates the rules of a file whose context and segment rules list digests, when it has an
     * {@code identifier_hash} marker: the context's identifier is hashed the same way before it is
     * compared with them. Without a marker, {@code identifierHash} is null and identifiers are
     * compared as they are. A marker this release can't use makes every context and segment rule
     * not match, whatever its comparer; attribute rules still work.
     */
    public Rule evaluate(List<Rule> rules, Context context, IdentifierHash identifierHash) {
        for (Rule rule : rules) {
            if (evaluateRule(rule, context, identifierHash)) {
                return rule;
            }
        }
        return null;
    }

    private boolean evaluateRule(Rule rule, Context context, IdentifierHash identifierHash) {
        if (rule.getClauses() != null && !rule.getClauses().isEmpty()) {
            for (RuleCondition clause : rule.getClauses()) {
                if (!evaluateClause(clause, context, identifierHash)) {
                    return false;
                }
            }
            return true;
        }

        if (rule.getCriteria() != null) {
            return evaluateClause(rule.getCriteria(), context, identifierHash);
        }

        return true;
    }

    private boolean evaluateClause(RuleCondition clause, Context context, IdentifierHash identifierHash) {
        // A condition built in code can lack an operator. It compares nothing, so it matches nothing.
        if (clause.getOperator() == null) {
            return false;
        }

        if ("context".equals(clause.getAttribute()) || "segment".equals(clause.getAttribute())) {
            return evaluateContextClause(clause, context, identifierHash);
        }

        // A missing attribute compares like one without values: only isnull and negated operators match.
        Attribute attribute = context.getAttribute(clause.getAttribute());
        List<String> attributeValues = attribute == null ? List.of() : attribute.getValues();
        String operator = clause.getOperator();
        if ("isnull".equals(operator)) {
            return attributeValues.stream().allMatch(String::isEmpty);
        }
        if ("notnull".equals(operator)) {
            return attributeValues.stream().anyMatch(v -> !v.isEmpty());
        }
        List<String> clauseValues = toStringList(clause.getValue());
        if (attribute == null && clauseValues.isEmpty()) {
            // Without a rule value there is nothing to compare a missing attribute against.
            return false;
        }
        return evaluateByOperator(operator, attributeValues, clauseValues);
    }

    @SuppressWarnings("unchecked")
    private boolean evaluateContextClause(RuleCondition clause, Context context, IdentifierHash identifierHash) {
        String identifier = context.getIdentifier();
        // Whether there is an identifier is decided on the raw value, before it is hashed.
        if (identifier == null || identifier.isBlank()) {
            return false;
        }

        if (identifierHash != null) {
            // The file lists digests. If this release can't make them, or the comparer is one that
            // doesn't compare identifiers whole, there is nothing to compare: guessing at raw
            // comparison would serve the wrong values, so nothing matches (notequal and notin included).
            if (!identifierHash.usable() || !isMembershipOperator(clause.getOperator())) {
                return false;
            }
            identifier = identifierHash.digest(identifier);
        }

        List<String> matchingIdentifiers = new ArrayList<>();
        Object value = clause.getValue();

        if (value instanceof String) {
            matchingIdentifiers.add((String) value);
        } else if (value instanceof List) {
            for (Object item : (List<Object>) value) {
                if (item instanceof String) {
                    matchingIdentifiers.add((String) item);
                } else if (item instanceof Map) {
                    Map<String, Object> map = (Map<String, Object>) item;
                    Object targetId = map.get("identifier");
                    Object targetType = map.get("type");

                    if (targetId != null) {
                        if (targetType == null || String.valueOf(targetType).equals(context.getType())) {
                            matchingIdentifiers.add(String.valueOf(targetId));
                        }
                    }
                }
            }
        } else if (value instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) value;
            Object targetId = map.get("identifier");
            Object targetType = map.get("type");
            if (targetId != null && (targetType == null || String.valueOf(targetType).equals(context.getType()))) {
                matchingIdentifiers.add(String.valueOf(targetId));
            }
        }

        if ("segment".equals(clause.getAttribute()) && isMembershipOperator(clause.getOperator())) {
            // A segment's values are its member list, so every one of them counts. An empty
            // list is an empty segment, which leaves everyone outside it.
            // A missing or unreadable member list isn't an empty segment: nothing matches it.
            return isMemberList(value)
                    && evaluateSegmentMembership(clause.getOperator(), identifier, matchingIdentifiers);
        }

        if (matchingIdentifiers.isEmpty()) {
            // No target applies to this context's type, so notequal and notin, the opposites of
            // equal and in, match. A rule that lists no target at all matches nothing.
            return isNegatedMembershipOperator(clause.getOperator()) && hasTarget(value);
        }

        return evaluateByOperator(clause.getOperator(), List.of(identifier), matchingIdentifiers);
    }

    private boolean isMembershipOperator(String operator) {
        switch (operator) {
            case "equal":
            case "in":
            case "notequal":
            case "notin":
                return true;
            default:
                return false;
        }
    }

    private boolean isNegatedMembershipOperator(String operator) {
        return "notequal".equals(operator) || "notin".equals(operator);
    }

    private boolean hasTarget(Object value) {
        if (value instanceof List) {
            return ((List<?>) value).stream().anyMatch(this::isMember);
        }
        return isMember(value);
    }

    private boolean isMemberList(Object value) {
        if (value instanceof List) {
            return ((List<?>) value).stream().allMatch(this::isMember);
        }
        return isMember(value);
    }

    private boolean isMember(Object item) {
        return item instanceof String || (item instanceof Map && ((Map<?, ?>) item).get("identifier") != null);
    }

    private boolean evaluateSegmentMembership(String operator, String identifier, List<String> members) {
        boolean matchesMembers = "equal".equals(operator) || "in".equals(operator);
        return members.contains(identifier) == matchesMembers;
    }

    private boolean evaluateByOperator(String operator, List<String> values, List<String> clauseValues) {
        switch (operator) {
            case "equal":
                return evaluateEquals(values, clauseValues);
            case "notequal":
                return !evaluateEquals(values, clauseValues);
            case "contains":
                return evaluateContains(values, clauseValues);
            case "notcontains":
                return !evaluateContains(values, clauseValues);
            case "in":
                return evaluateIn(values, clauseValues);
            case "notin":
                return !evaluateIn(values, clauseValues);
            case "startswith":
                return evaluateStartsWith(values, clauseValues);
            case "notstartswith":
                return !evaluateStartsWith(values, clauseValues);
            case "endswith":
                return evaluateEndsWith(values, clauseValues);
            case "notendswith":
                return !evaluateEndsWith(values, clauseValues);
            case "gt":
                return evaluateGreaterThan(values, clauseValues);
            case "gte":
                return evaluateGreaterThanOrEqual(values, clauseValues);
            case "lt":
                return evaluateLessThan(values, clauseValues);
            case "lte":
                return evaluateLessThanOrEqual(values, clauseValues);
            default:
                return false;
        }
    }

    private List<String> toStringList(Object value) {
        if (value == null) {
            return Collections.emptyList();
        }

        if (value instanceof String) {
            return List.of((String) value);
        }

        if (value instanceof List) {
            List<String> result = new ArrayList<>();
            for (Object item : (List<?>) value) {
                if (item instanceof String) {
                    result.add((String) item);
                }
            }
            return result;
        }

        return Collections.emptyList();
    }

    private boolean evaluateEquals(List<String> values, List<String> targets) {
        if (targets.isEmpty()) {
            return false;
        }

        String target = targets.get(0);
        for (String value : values) {
            if (value.equals(target)) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateContains(List<String> values, List<String> targets) {
        if (targets.isEmpty()) {
            return false;
        }

        String target = targets.get(0);
        for (String value : values) {
            if (value.contains(target)) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateIn(List<String> values, List<String> targets) {
        for (String value : values) {
            if (targets.contains(value)) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateStartsWith(List<String> values, List<String> targets) {
        if (targets.isEmpty()) {
            return false;
        }

        String target = targets.get(0);
        for (String value : values) {
            if (value.startsWith(target)) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateEndsWith(List<String> values, List<String> targets) {
        if (targets.isEmpty()) {
            return false;
        }

        String target = targets.get(0);
        for (String value : values) {
            if (value.endsWith(target)) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateGreaterThan(List<String> values, List<String> targets) {
        Double target = parseDouble(targets);
        if (target == null) {
            return false;
        }

        for (String value : values) {
            Double parsed = safeParseDouble(value);
            if (parsed != null && parsed > target) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateGreaterThanOrEqual(List<String> values, List<String> targets) {
        Double target = parseDouble(targets);
        if (target == null) {
            return false;
        }

        for (String value : values) {
            Double parsed = safeParseDouble(value);
            if (parsed != null && parsed >= target) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateLessThan(List<String> values, List<String> targets) {
        Double target = parseDouble(targets);
        if (target == null) {
            return false;
        }

        for (String value : values) {
            Double parsed = safeParseDouble(value);
            if (parsed != null && parsed < target) {
                return true;
            }
        }
        return false;
    }

    private boolean evaluateLessThanOrEqual(List<String> values, List<String> targets) {
        Double target = parseDouble(targets);
        if (target == null) {
            return false;
        }

        for (String value : values) {
            Double parsed = safeParseDouble(value);
            if (parsed != null && parsed <= target) {
                return true;
            }
        }
        return false;
    }

    private Double parseDouble(List<String> values) {
        if (values.isEmpty()) {
            return null;
        }
        return safeParseDouble(values.get(0));
    }

    private Double safeParseDouble(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException exception) {
            return null;
        }
    }
}
