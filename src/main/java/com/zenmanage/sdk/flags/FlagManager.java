package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.JsonNode;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.EvaluationException;
import com.zenmanage.sdk.flags.RuleStore.LoadedRules;
import com.zenmanage.sdk.rollout.RolloutBucketer;
import com.zenmanage.sdk.rules.RuleEngine;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Loads, caches, and evaluates flags against context/default values.
 */
public final class FlagManager {
    private final ApiClient apiClient;
    private final RuleEngine ruleEngine;
    private final Logger logger;
    private final RuleStore ruleStore;
    private final Context context;
    private final DefaultsCollection defaults;

    /**
     * @param cacheTtlSeconds how long the rules are used before they are loaded again. With 0 or less they
     *     never expire, and only {@link #refreshRules()} replaces them.
     */
    public FlagManager(
        ApiClient apiClient,
        Cache cache,
        RuleEngine ruleEngine,
        int cacheTtlSeconds,
        Logger logger
    ) {
        this(apiClient, cache, ruleEngine, cacheTtlSeconds, logger, System::nanoTime, Clock.systemUTC());
    }

    /** With other clocks, for tests. */
    FlagManager(
        ApiClient apiClient,
        Cache cache,
        RuleEngine ruleEngine,
        int cacheTtlSeconds,
        Logger logger,
        LongSupplier nanoTime,
        Clock clock
    ) {
        this(apiClient, ruleEngine, logger,
            new RuleStore(apiClient, cache, cacheTtlSeconds, logger, nanoTime, clock),
            new Context("anonymous"), new DefaultsCollection());
    }

    private FlagManager(
        ApiClient apiClient,
        RuleEngine ruleEngine,
        Logger logger,
        RuleStore ruleStore,
        Context context,
        DefaultsCollection defaults
    ) {
        this.apiClient = apiClient;
        this.ruleEngine = ruleEngine;
        this.logger = logger;
        this.ruleStore = ruleStore;
        this.context = context;
        this.defaults = defaults;
    }

    /**
     * Evaluates every flag in the rules.
     *
     * <p>If the rules can't be loaded and there are no old ones, this returns the entries of the defaults
     * collection, or an empty list without one. With rules, it never adds defaults for flags they don't have.
     */
    public List<Flag> all() {
        LoadedRules rules = ruleStore.current().rules();
        if (rules == null) {
            return defaults.keys().stream()
                .map(key -> createFlagFromDefault(key, defaults.get(key)))
                // A list the caller can change, as it is with rules
                .collect(Collectors.toCollection(ArrayList::new));
        }

        List<Flag> results = new ArrayList<>();
        for (Flag flag : rules.flags()) {
            Flag evaluated = evaluateFlag(flag, rules.identifierHash());
            if (evaluated != null) {
                results.add(evaluated);
            }
        }
        return results;
    }

    /**
     * Evaluates one flag. A flag that is missing is served its default from the defaults collection.
     *
     * @throws EvaluationException when the flag is missing and has no default. If the last load of the rules
     *     failed, the message says why, and the cause is the error of that load.
     */
    public Flag single(String key) {
        return single(key, null);
    }

    /**
     * Evaluates one flag. A flag that is missing is served {@code defaultValue}, or its default from the
     * defaults collection if that is null.
     *
     * <p>Rules that can't be loaded never make this throw. It goes on with the old rules, or without any.
     *
     * @throws EvaluationException when the flag is missing and has no default. If the last load of the rules
     *     failed, the message says why, and the cause is the error of that load.
     */
    public Flag single(String key, Object defaultValue) {
        RuleStore.State state = ruleStore.current();
        LoadedRules rules = state.rules() == null ? LoadedRules.NONE : state.rules();

        for (Flag flag : rules.flags()) {
            if (flag.getKey().equals(key)) {
                Flag evaluated = evaluateFlag(flag, rules.identifierHash());
                if (evaluated != null) {
                    reportUsage(key, usageContext(), resolveEffectiveDefault(key, defaultValue));
                    return evaluated;
                }
            }
        }

        if (defaultValue != null) {
            reportUsage(key, usageContext(), defaultValue);
            return createFlagFromDefault(key, defaultValue);
        }

        if (defaults.has(key)) {
            Object fallbackDefault = defaults.get(key);
            reportUsage(key, usageContext(), fallbackDefault);
            return createFlagFromDefault(key, fallbackDefault);
        }

        if (state.error() == null) {
            throw new EvaluationException("Flag not found: " + key);
        }

        EvaluationException exception = new EvaluationException(
            "Flag not found: " + key + " (rules failed to load: " + RuleStore.reason(state.error()) + ")");
        exception.initCause(state.error());
        throw exception;
    }

    /** A copy that evaluates for another context. It shares the rules with this manager. */
    public FlagManager withContext(Context newContext) {
        return new FlagManager(apiClient, ruleEngine, logger, ruleStore, newContext, defaults);
    }

    /** A copy with other defaults. It shares the rules with this manager. */
    public FlagManager withDefaults(DefaultsCollection newDefaults) {
        return new FlagManager(apiClient, ruleEngine, logger, ruleStore, context, newDefaults);
    }

    public void reportUsage(String key, Context usageContext) {
        apiClient.reportUsage(key, usageContext);
    }

    public void reportUsage(String key, Context usageContext, Object defaultValue) {
        apiClient.reportUsage(key, usageContext, defaultValue);
    }

    /**
     * Loads the rules from the API now, for this manager and every copy that shares its rules.
     *
     * <p>The request is always made after this was called, so if a load is in progress, this waits for it
     * first. Calls that wait at the same time share one request.
     *
     * @throws com.zenmanage.sdk.errors.FetchRulesException when the rules can't be loaded, or the thread is
     *     interrupted. Flags keep the values they had. After a failed load, evaluations wait before they ask
     *     the API again.
     */
    public void refreshRules() {
        ruleStore.refresh();
    }

    private Object resolveEffectiveDefault(String key, Object defaultValue) {
        if (defaultValue != null) {
            return defaultValue;
        }

        return defaults.has(key) ? defaults.get(key) : null;
    }

    private Context usageContext() {
        if ("anonymous".equals(context.getType())
            && context.getName() == null
            && context.getIdentifier() == null
            && context.getAttributes().isEmpty()) {
            return null;
        }
        return context;
    }

    static boolean hasContent(FlagTarget target) {
        return target != null && target.getValue() != null && hasContent(target.getValue().getValue());
    }

    private static boolean hasContent(RawFlagValue value) {
        return value != null && value.hasContent();
    }

    private static boolean hasValue(FlagTarget target, FlagType type) {
        return target != null && target.getValue() != null && hasValue(target.getValue().getValue(), type);
    }

    private static boolean hasValue(RawFlagValue value, FlagType type) {
        return value != null && value.hasValueFor(type);
    }

    // Null when the value that applies can't be served, which makes the flag missing for this context:
    // the target that applies has no value, or the value the rollout and the rules chose is one this
    // release can't read. The value is checked after they have chosen it, so a context served such a
    // value is not served the rule after it or the flag's own value, and every other context is served
    // as before.
    private Flag evaluateFlag(Flag flag, IdentifierHash identifierHash) {
        Flag evaluated = chooseValue(flag, identifierHash);
        if (evaluated == null) {
            return null;
        }

        if (!hasValue(evaluated.getTarget(), flag.getType())) {
            logger.debug("Flag \"" + flag.getKey() + "\" has a value this SDK release can't read for this"
                + " context and is treated as missing.");
            return null;
        }

        return evaluated;
    }

    private Flag chooseValue(Flag flag, IdentifierHash identifierHash) {
        RolloutData rollout = flag.getRollout();
        FlagTarget target = flag.getTarget();
        List<Rule> rules = flag.getRules();

        // A rollout with no value of its own is ignored, rules and all.
        if (rollout != null && hasContent(rollout.getTarget())) {
            boolean inBucket = RolloutBucketer.isInBucket(
                rollout.getSalt(),
                context.getIdentifier(),
                rollout.getPercentage()
            );

            if (inBucket) {
                target = rollout.getTarget();
                rules = rollout.getRules() == null ? List.of() : rollout.getRules();
            }
        }

        if (!hasContent(target)) {
            return null;
        }

        if (rules.isEmpty()) {
            return new Flag(flag.getVersion(), flag.getType(), flag.getKey(), flag.getName(), target, rules, flag.getRollout());
        }

        // A rule with nothing in its value is skipped, so a later rule can still match. A rule whose value
        // this release can't read is not: when it matches, the flag is missing for this context.
        List<Rule> servable = rules.stream()
            .filter(rule -> rule.getValue() != null && hasContent(rule.getValue().getValue()))
            .toList();
        Rule matchedRule = ruleEngine.evaluate(servable, context, identifierHash);
        if (matchedRule != null) {
            FlagTarget mappedTarget = mapRuleValueOntoTarget(target, matchedRule.getValue());
            return new Flag(flag.getVersion(), flag.getType(), flag.getKey(), flag.getName(), mappedTarget, rules, flag.getRollout());
        }

        return new Flag(flag.getVersion(), flag.getType(), flag.getKey(), flag.getName(), target, rules, flag.getRollout());
    }

    private FlagTarget mapRuleValueOntoTarget(FlagTarget target, RuleValue ruleValue) {
        FlagTarget remapped = new FlagTarget();
        remapped.setVersion(target.getVersion());
        remapped.setExpiredAt(target.getExpiredAt());
        remapped.setPublishedAt(target.getPublishedAt());
        remapped.setScheduledAt(target.getScheduledAt());

        TargetValue value = new TargetValue();
        value.setVersion(ruleValue.getVersion());
        value.setValue(ruleValue.getValue());
        remapped.setValue(value);
        return remapped;
    }

    private Flag createFlagFromDefault(String key, Object defaultValue) {
        FlagType type;
        if (defaultValue instanceof Boolean) {
            type = FlagType.BOOLEAN;
        } else if (defaultValue instanceof Number) {
            type = FlagType.NUMBER;
        } else if (defaultValue instanceof Map || defaultValue instanceof List || defaultValue instanceof JsonNode) {
            type = FlagType.JSON;
        } else {
            type = FlagType.STRING;
        }

        RawFlagValue rawValue = RawFlagValue.fromJavaValue(defaultValue);
        TargetValue targetValue = new TargetValue();
        targetValue.setValue(rawValue);
        FlagTarget target = new FlagTarget();
        target.setValue(targetValue);

        return new Flag("1", type, key, key, target, List.of(), null);
    }
}
