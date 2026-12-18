package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.EvaluationException;
import com.zenmanage.sdk.rollout.RolloutBucketer;
import com.zenmanage.sdk.rules.RuleEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loads, caches, and evaluates flags against context/default values.
 */
public final class FlagManager {
    // A cache written by a release that matches hashed identifiers holds digests. An older release
    // that read it would compare raw identifiers with them, so this release stores its rules under a
    // key of its own, and an older one never sees them. A rules file cached under the old key is not
    // read: the cost is one extra fetch after the upgrade.
    private static final String CACHE_KEY = "zenmanage_rules_v2";

    private final ApiClient apiClient;
    private final Cache cache;
    private final RuleEngine ruleEngine;
    private final int cacheTtlSeconds;
    private final Logger logger;
    private final SharedState sharedState;
    private final Context context;
    private final DefaultsCollection defaults;
    private final ObjectMapper objectMapper;

    public FlagManager(
        ApiClient apiClient,
        Cache cache,
        RuleEngine ruleEngine,
        int cacheTtlSeconds,
        Logger logger
    ) {
        this(apiClient, cache, ruleEngine, cacheTtlSeconds, logger,
            new SharedState(), new Context("anonymous"), new DefaultsCollection(),
            // Reads the cache as leniently as ApiClient reads a download.
            new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false));
    }

    private FlagManager(
        ApiClient apiClient,
        Cache cache,
        RuleEngine ruleEngine,
        int cacheTtlSeconds,
        Logger logger,
        SharedState sharedState,
        Context context,
        DefaultsCollection defaults,
        ObjectMapper objectMapper
    ) {
        this.apiClient = apiClient;
        this.cache = cache;
        this.ruleEngine = ruleEngine;
        this.cacheTtlSeconds = cacheTtlSeconds;
        this.logger = logger;
        this.sharedState = sharedState;
        this.context = context;
        this.defaults = defaults;
        this.objectMapper = objectMapper;
    }

    public List<Flag> all() {
        LoadedRules rules = ensureRulesLoaded();

        List<Flag> results = new ArrayList<>();
        for (Flag flag : rules.flags) {
            Flag evaluated = evaluateFlag(flag, rules.identifierHash);
            if (evaluated != null) {
                results.add(evaluated);
            }
        }
        return results;
    }

    public Flag single(String key) {
        return single(key, null);
    }

    public Flag single(String key, Object defaultValue) {
        LoadedRules rules = loadRulesOrFallBackToDefaults();

        for (Flag flag : rules.flags) {
            if (flag.getKey().equals(key)) {
                Flag evaluated = evaluateFlag(flag, rules.identifierHash);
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

        throw new EvaluationException("Flag not found: " + key);
    }

    /**
     * Load the current flag set, falling back to an empty list (so callers fall
     * through to their own default handling) if rule-loading fails outright — e.g.
     * an unreachable API, an invalid/unauthorized environment key, or an unexpected
     * bug in the loading/parsing path. Deliberately catches every {@link Exception},
     * not just the SDK's own {@code ZenmanageException} hierarchy: this SDK's core
     * value proposition is that a broken or unreachable API never crashes the host
     * application, so any failure here — expected or not — degrades to configured
     * defaults rather than propagating.
     */
    private LoadedRules loadRulesOrFallBackToDefaults() {
        try {
            return ensureRulesLoaded();
        } catch (Exception exception) {
            logger.warn("Failed to load rules, falling back to configured defaults: " + exception.getMessage());
            return LoadedRules.NONE;
        }
    }

    public FlagManager withContext(Context newContext) {
        return new FlagManager(apiClient, cache, ruleEngine, cacheTtlSeconds, logger, sharedState, newContext, defaults, objectMapper);
    }

    public FlagManager withDefaults(DefaultsCollection newDefaults) {
        return new FlagManager(apiClient, cache, ruleEngine, cacheTtlSeconds, logger, sharedState, context, newDefaults, objectMapper);
    }

    public void reportUsage(String key, Context usageContext) {
        apiClient.reportUsage(key, usageContext);
    }

    public void reportUsage(String key, Context usageContext, Object defaultValue) {
        apiClient.reportUsage(key, usageContext, defaultValue);
    }

    public void refreshRules() {
        logger.info("Refreshing rules from API");
        loadRulesFromApi();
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

    // sharedState.rules is volatile, so this fast path (the common case once rules are
    // loaded) never touches the lock at all — cheap for every flag lookup. withContext()/
    // withDefaults() hand out sibling FlagManager instances that all share the same
    // SharedState, so synchronized blocks below lock on sharedState itself, not the
    // FlagManager instance monitor ("this") — otherwise two sibling instances could race
    // on sharedState.rules with no real mutual exclusion between them.
    //
    // Neither this method nor loadRulesFromApi() holds the lock during the cache read or
    // the network call: a slow/unresponsive API must never block concurrent flag lookups
    // (on this thread or any other FlagManager instance sharing this SharedState) for as
    // long as that call takes. The lock only ever guards the final assignment. The
    // tradeoff is that concurrent first-loads on a cold cache may each fetch once (a
    // bounded, self-resolving "thundering herd") rather than serializing behind one
    // caller's round-trip.
    private LoadedRules ensureRulesLoaded() {
        LoadedRules loaded = sharedState.rules;
        if (loaded != null) {
            return loaded;
        }

        Optional<String> cached = cache.get(CACHE_KEY);
        if (cached.isPresent()) {
            try {
                RulesResponse cachedResponse = objectMapper.readValue(cached.get(), RulesResponse.class);
                if (cachedResponse != null && cachedResponse.getFlags() != null) {
                    // The marker is read from the same entry as the flags, never from another one.
                    return setRulesIfAbsent(toRules(cachedResponse));
                }
            } catch (JsonProcessingException exception) {
                logger.warn("Failed to parse cached rules");
            }
        }

        loaded = sharedState.rules;
        return loaded != null ? loaded : loadRulesFromApi();
    }

    // apiClient.getRules() guarantees a non-null response with a non-null getFlags()
    // list on every normal return — it throws InvalidRulesException itself otherwise —
    // so no redundant null-check is needed here.
    private LoadedRules loadRulesFromApi() {
        RulesResponse response = apiClient.getRules();
        // The flags and the marker replace the previous ones together: a response with no marker
        // clears it, and the salt of one response is never kept with the flags of another.
        LoadedRules loaded = toRules(response);
        warnIfIdentifiersCannotBeMatched(loaded.identifierHash);

        synchronized (sharedState) {
            sharedState.rules = loaded;
        }

        try {
            cache.set(CACHE_KEY, objectMapper.writeValueAsString(response), cacheTtlSeconds);
        } catch (JsonProcessingException exception) {
            logger.warn("Failed to serialize rules for cache");
        }
        return loaded;
    }

    private LoadedRules setRulesIfAbsent(LoadedRules loaded) {
        warnIfIdentifiersCannotBeMatched(loaded.identifierHash);
        synchronized (sharedState) {
            if (sharedState.rules == null) {
                sharedState.rules = loaded;
            }
            return sharedState.rules;
        }
    }

    private LoadedRules toRules(RulesResponse response) {
        return new LoadedRules(toFlags(response.getFlags()), response.getIdentifierHash());
    }

    // The rules list their identifiers as digests this release can't make, so context and segment rules
    // match nothing; attribute rules, rollouts and the flags' own values still work. Said once.
    private void warnIfIdentifiersCannotBeMatched(IdentifierHash identifierHash) {
        if (identifierHash != null && !identifierHash.usable()
            && sharedState.warnedUnusableIdentifierHash.compareAndSet(false, true)) {
            logger.warn("The rules hash their identifiers in a way this release can't read (algorithm \""
                + identifierHash.getAlgorithm() + "\"); context and segment rules will not match."
                + " Upgrade this SDK.");
        }
    }

    private List<Flag> toFlags(List<FlagData> flagDataList) {
        List<Flag> result = new ArrayList<>();
        for (FlagData data : flagDataList) {
            if (data == null) {
                continue;
            }

            if (data.getType() == FlagType.UNKNOWN) {
                logger.warn("Flag \"" + data.getKey() + "\" has an unrecognized type and will be"
                    + " treated as missing; upgrade this SDK to evaluate it. Lookups will fall back"
                    + " to the caller-provided default.");
                continue;
            }

            if (data.getKey() == null || data.getType() == null || !hasAnyContent(data)) {
                logger.warn("Flag \"" + data.getKey() + "\" can't be read or has no value and will be"
                    + " treated as missing. Lookups will fall back to the caller-provided default.");
                continue;
            }

            result.add(Flag.fromData(data));
        }
        return result;
    }

    // A flag whose only published value is in a rollout still serves the contexts inside it. A value
    // this release can't read counts as content: whether it is served is decided per context, after
    // the rollout and the rules have chosen it (see evaluateFlag).
    private static boolean hasAnyContent(FlagData data) {
        return hasContent(data.getTarget())
            || (data.getRollout() != null && hasContent(data.getRollout().getTarget()));
    }

    private static boolean hasContent(FlagTarget target) {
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

    // The flags and the marker of the rules file they are from: one unit, so no flag is ever
    // evaluated with the salt of another file.
    private static final class LoadedRules {
        private static final LoadedRules NONE = new LoadedRules(List.of(), null);

        private final List<Flag> flags;
        private final IdentifierHash identifierHash;

        private LoadedRules(List<Flag> flags, IdentifierHash identifierHash) {
            this.flags = flags;
            this.identifierHash = identifierHash;
        }
    }

    private static final class SharedState {
        private volatile LoadedRules rules;
        private final AtomicBoolean warnedUnusableIdentifierHash = new AtomicBoolean();
    }
}
