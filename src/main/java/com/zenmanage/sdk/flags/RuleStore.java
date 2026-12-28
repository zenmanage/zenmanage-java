package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.errors.FetchRulesException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Holds the rules for a flag manager and all its copies, and loads them when they are due.
 *
 * <ul>
 * <li>One load runs at a time, on the thread of the caller that needs it.</li>
 * <li>Without rules, evaluations wait for the load in progress. With rules, only the evaluation that
 * starts a reload waits for it. The others use the old rules.</li>
 * <li>After a failed load, evaluations use the old rules, or the defaults, and don't ask again until a
 * wait is over.</li>
 * <li>A refresh always asks the API after it was called, so it waits for the load in progress to end.
 * Refreshes that wait at the same time share the next load.</li>
 * <li>A load that is cut off, by an interrupt or an {@link Error}, is not a failed load. The next caller, or
 * one that waits, starts another.</li>
 * </ul>
 *
 * <p>Time within the process goes by {@link System#nanoTime()}. The time in the cache is a Unix time, because
 * other processes read it.
 */
final class RuleStore {
    /**
     * Older releases have keys of their own, because an app that goes back to one must not get what this
     * release saves. 1.2.1 ({@code zenmanage_rules_v2}) uses an entry however old it is, and never loads the
     * rules again. Those before 1.2.0 ({@code zenmanage_rules}) compare digests of identifiers with raw ones.
     * This release doesn't read their keys either, so the first load after an upgrade asks the API.
     */
    static final String CACHE_KEY = "zenmanage_rules_v3";

    /** The field of a cache entry with the time the API was asked for the rules, in Unix seconds. */
    static final String ASKED_AT_FIELD = "zenmanage_asked_at";

    /** How long no evaluation asks for the rules after a load failed, or the TTL if that is shorter. */
    private static final long FAILED_LOAD_WAIT_SECONDS = 30;

    /** How long past the TTL the cache keeps the rules, for an app that restarts while the API is down. */
    private static final long KEEP_EXPIRED_SECONDS = TimeUnit.DAYS.toSeconds(30);

    private static final long FOREVER = Long.MAX_VALUE;

    private final ApiClient apiClient;
    private final Cache cache;
    private final int cacheTtlSeconds;
    private final Logger logger;
    private final LongSupplier nanoTime;
    private final Clock clock;
    // Reads the cache as leniently as ApiClient reads a download.
    private final ObjectMapper objectMapper =
        new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** How long loaded rules are good for, in nanoseconds. With a TTL of 0 or less they never expire. */
    private final long lifetime;
    private final long failedLoadWait;

    // Only the load in progress replaces the state.
    private volatile State state;
    private final AtomicReference<Load> lastLoad;
    private boolean warnedUnusableIdentifierHash;

    RuleStore(ApiClient apiClient, Cache cache, int cacheTtlSeconds, Logger logger, LongSupplier nanoTime, Clock clock) {
        this.apiClient = apiClient;
        this.cache = cache;
        this.cacheTtlSeconds = cacheTtlSeconds;
        this.logger = logger;
        this.nanoTime = nanoTime;
        this.clock = clock;
        this.lifetime = cacheTtlSeconds > 0 ? TimeUnit.SECONDS.toNanos(cacheTtlSeconds) : FOREVER;
        this.failedLoadWait = Math.min(TimeUnit.SECONDS.toNanos(FAILED_LOAD_WAIT_SECONDS), lifetime);
        this.state = new State(null, nanoTime.getAsLong(), 0, null, false);
        Load none = new Load(0, false);
        none.end();
        this.lastLoad = new AtomicReference<>(none);
    }

    /** The rules to evaluate with, loaded first when they are due. */
    State current() {
        State now = state;
        return isDue(now) ? loadIfDue() : now;
    }

    private State loadIfDue() {
        while (true) {
            // Read before the state: if this load has ended and is still the last one further down, the state
            // can't have changed in between.
            Load last = lastLoad.get();
            boolean isSettled = last.isSettled();
            State now = state;
            if (!isDue(now)) {
                return now;
            }

            if (last.isRunning()) {
                // The cache or the logger can evaluate a flag during a load, on the same thread. It gets what
                // there is, since the load can't go on until it has returned.
                if (now.rules != null || isSettled || last.isOurs()) {
                    return now;
                }
                try {
                    last.settled.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return state;
                }
            } else {
                Load load = new Load(last.number + 1, false);
                if (lastLoad.compareAndSet(last, load)) {
                    run(load);
                    return state;
                }
            }
        }
    }

    /**
     * Loads the rules from the API, with a request made after this was called.
     *
     * @throws RuntimeException when that fails. The old rules then stay.
     */
    void refresh() {
        long lastWhenCalled = lastLoad.get().number;
        while (true) {
            Load last = lastLoad.get();
            if (last.isRunning()) {
                if (last.isOurs()) {
                    throw new FetchRulesException(
                        "refreshRules() can't be called by the cache or the logger while the rules are being loaded");
                }
                try {
                    last.ended.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new FetchRulesException("Interrupted while waiting for the rules", exception);
                }
            } else if (last.number > lastWhenCalled && last.answersRefresh()) {
                last.throwError();
                return;
            } else {
                Load load = new Load(last.number + 1, true);
                if (lastLoad.compareAndSet(last, load)) {
                    log(logger::info, "Refreshing rules from API");
                    run(load);
                    load.throwError();
                    return;
                }
            }
        }
    }

    private boolean isDue(State now) {
        return nanoTime.getAsLong() - now.since >= now.goodFor;
    }

    private void run(Load load) {
        try {
            if (load.isRefresh || state.askApi || !useSavedRules(load)) {
                askApi(load);
            }
        } finally {
            load.end();
        }
    }

    /** Uses the rules in the cache, if they are newer than those in memory and still good. */
    private boolean useSavedRules(Load load) {
        SavedRules saved = readCache(load);
        if (saved == null || !isNewer(saved.askedAt, state.rules)) {
            return false;
        }
        long timeLeft = timeLeft(saved.askedAt);
        if (timeLeft <= 0) {
            return false;
        }
        use(load, toRules(saved.response, saved.askedAt), timeLeft);
        return true;
    }

    private void askApi(Load load) {
        long askedAt = clock.millis();
        RulesResponse response;
        LoadedRules rules;
        try {
            response = apiClient.getRules();
            rules = toRules(response, askedAt);
        } catch (RuntimeException exception) {
            fail(load, exception);
            return;
        } catch (Exception exception) {
            // Other languages on the JVM can throw one that getRules() doesn't declare.
            fail(load, new FetchRulesException("Failed to fetch rules", exception));
            return;
        }

        LoadedRules oldRules = state.rules;
        use(load, rules, lifetime);
        load.isFromApi = true;
        save(load, response, rules, oldRules);
    }

    private void fail(Load load, RuntimeException error) {
        load.error = error;
        // An interrupt is meant for this caller, and says nothing about the API.
        load.isCutOff = error.getCause() instanceof InterruptedException;
        if (!load.isCutOff) {
            keepOldRules(load);
        }
    }

    /**
     * Starts the wait after a load that failed, and logs it.
     *
     * <p>The old rules can be the ones in the cache, even if they are past the TTL: when an app starts in an
     * outage, or when another process saved newer ones than this one has. When a refresh failed, an app that
     * has rules keeps those.
     */
    private void keepOldRules(Load load) {
        LoadedRules rules = state.rules;
        boolean askApi = state.askApi || load.isRefresh;
        if (rules == null || !askApi) {
            SavedRules saved = readCache(load);
            if (saved != null && isNewer(saved.askedAt, rules)) {
                rules = toRules(saved.response, saved.askedAt);
            }
        }

        settle(load, new State(rules, nanoTime.getAsLong(), failedLoadWait, load.error, askApi));
        log(logger::warn, "Failed to load rules, "
            + (rules == null ? "falling back to the configured defaults: " : "keeping the old rules: ")
            + reason(load.error));
    }

    private void use(Load load, LoadedRules rules, long goodFor) {
        settle(load, new State(rules, nanoTime.getAsLong(), goodFor, null, false));
    }

    private void settle(Load load, State next) {
        state = next;
        load.settled.countDown();
    }

    private void save(Load load, RulesResponse response, LoadedRules rules, LoadedRules oldRules) {
        // Another process can have asked later and saved its rules already. Those stay, and are used here too.
        // The rules this load replaces are not such rules, even if the clock was set back since.
        SavedRules saved = readCache(load);
        if (saved != null && isNewer(saved.askedAt, rules)
            && !(oldRules != null && saved.askedAt.equals(oldRules.askedAt))) {
            long goodFor = cacheTtlSeconds > 0 ? timeLeft(saved.askedAt) : lifetime;
            use(load, toRules(saved.response, saved.askedAt), goodFor);
            return;
        }

        try {
            ObjectNode entry = objectMapper.valueToTree(response);
            entry.put(ASKED_AT_FIELD, rules.askedAt / 1000.0);
            cache.set(CACHE_KEY, objectMapper.writeValueAsString(entry), Math.max(cacheTtlSeconds, 0) + KEEP_EXPIRED_SECONDS);
        } catch (Exception exception) {
            reportCacheFailure(load, "Failed to save the rules to the cache: ", exception);
        }
    }

    /** The rules in the cache, or null when it has none that can be read. */
    private SavedRules readCache(Load load) {
        if (load.cacheFailed) {
            return null;
        }
        try {
            Optional<String> cached = Objects.requireNonNull(cache.get(CACHE_KEY), "get() returned null");
            JsonNode entry = cached.isPresent() ? objectMapper.readTree(cached.get()) : null;
            if (entry == null || !entry.path("flags").isArray()) {
                return null;
            }
            return new SavedRules(
                objectMapper.treeToValue(entry, RulesResponse.class), readTime(entry.path(ASKED_AT_FIELD)));
        } catch (JsonProcessingException exception) {
            reportCacheFailure(load, "Failed to parse cached rules: ", exception);
        } catch (Exception exception) {
            reportCacheFailure(load, "Failed to read the rules from the cache: ", exception);
        }
        return null;
    }

    /**
     * When a cache entry says the API was asked, in milliseconds, or null when it doesn't say.
     *
     * <p>A time that makes no sense counts as long ago. Two servers can differ by a little, but a time further
     * ahead means that a clock was set back, and the rules could seem new for years.
     */
    private Long readTime(JsonNode stored) {
        if (stored.isMissingNode() || stored.isNull()) {
            return null;
        }
        long askedAt = stored.isNumber() ? Math.round(stored.doubleValue() * 1000) : 0;
        long latest = clock.millis() + TimeUnit.SECONDS.toMillis(FAILED_LOAD_WAIT_SECONDS);
        return askedAt >= 0 && askedAt <= latest ? askedAt : 0;
    }

    private static boolean isNewer(Long askedAt, LoadedRules others) {
        if (others == null) {
            return true;
        }
        return askedAt != null && (others.askedAt == null || askedAt > others.askedAt);
    }

    /**
     * What is left of the lifetime of rules from the cache, in nanoseconds.
     *
     * <p>An entry that doesn't say how old it is counts as new: an app may have put it there. With a TTL of 0
     * or less, one that does say has nothing left. It only serves an outage.
     */
    private long timeLeft(Long askedAt) {
        if (askedAt == null) {
            return lifetime;
        }
        long age = Math.max(0, clock.millis() - askedAt);
        return TimeUnit.MILLISECONDS.toNanos(TimeUnit.SECONDS.toMillis(cacheTtlSeconds) - age);
    }

    // The flags and the marker replace the previous ones together: a file with no marker clears it, and the
    // salt of one file is never kept with the flags of another.
    private LoadedRules toRules(RulesResponse response, Long askedAt) {
        warnIfIdentifiersCannotBeMatched(response.getIdentifierHash());
        return new LoadedRules(toFlags(response.getFlags()), response.getIdentifierHash(), askedAt);
    }

    // The rules list their identifiers as digests this release can't make, so context and segment rules
    // match nothing; attribute rules, rollouts and the flags' own values still work. Said once.
    private void warnIfIdentifiersCannotBeMatched(IdentifierHash identifierHash) {
        if (identifierHash != null && !identifierHash.usable() && !warnedUnusableIdentifierHash) {
            warnedUnusableIdentifierHash = true;
            log(logger::warn, "The rules hash their identifiers in a way this release can't read (algorithm \""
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
                log(logger::warn, "Flag \"" + data.getKey() + "\" has an unrecognized type and will be"
                    + " treated as missing; upgrade this SDK to evaluate it. Lookups will fall back"
                    + " to the caller-provided default.");
                continue;
            }

            if (data.getKey() == null || data.getType() == null || !hasAnyContent(data)) {
                log(logger::warn, "Flag \"" + data.getKey() + "\" can't be read or has no value and will be"
                    + " treated as missing. Lookups will fall back to the caller-provided default.");
                continue;
            }

            result.add(Flag.fromData(data));
        }
        return result;
    }

    // A flag whose only published value is in a rollout still serves the contexts inside it. A value
    // this release can't read counts as content: whether it is served is decided per context, after
    // the rollout and the rules have chosen it (see FlagManager.evaluateFlag).
    private static boolean hasAnyContent(FlagData data) {
        return FlagManager.hasContent(data.getTarget())
            || (data.getRollout() != null && FlagManager.hasContent(data.getRollout().getTarget()));
    }

    /** Logs trouble with the cache, once for each load. */
    private void reportCacheFailure(Load load, String message, Exception exception) {
        if (!load.cacheFailed) {
            load.cacheFailed = true;
            log(logger::warn, message + reason(exception));
        }
    }

    /** Logs, without letting a logger that throws get in the way of a load. */
    private static void log(Consumer<String> level, String message) {
        try {
            level.accept(message);
        } catch (Exception exception) {
            // Nowhere left to report it.
        }
    }

    /** What went wrong, with the cause if the message doesn't have it already. */
    static String reason(Throwable error) {
        String message = messageOf(error);
        if (error.getCause() == null) {
            return message;
        }
        String cause = messageOf(error.getCause());
        return message.contains(cause) ? message : message + ": " + cause;
    }

    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /**
     * What evaluations go by. It is replaced as a whole, so they read it without a lock.
     *
     * @param rules null when there are none
     * @param since when the rules were loaded, or the last load failed, by {@link System#nanoTime()}
     * @param goodFor for how many nanoseconds after that evaluations don't load the rules
     * @param error why the last load failed, or null if it didn't
     * @param askApi keeps the next load away from the cache. A failed refresh sets it, since the cache still
     *     has the rules that the refresh was to replace, and a load from the API clears it.
     */
    record State(LoadedRules rules, long since, long goodFor, RuntimeException error, boolean askApi) {
    }

    /**
     * The flags and the marker of the rules file they are from: one unit, so no flag is ever evaluated with the
     * salt of another file.
     *
     * @param askedAt when the API was asked for them, in Unix milliseconds. Null for a cache entry that doesn't
     *     say, which the SDK didn't write.
     */
    record LoadedRules(List<Flag> flags, IdentifierHash identifierHash, Long askedAt) {
        static final LoadedRules NONE = new LoadedRules(List.of(), null, null);
    }

    private record SavedRules(RulesResponse response, Long askedAt) {
    }

    /** One load. The thread that runs it writes the fields, and others read them after it has ended. */
    private static final class Load {
        private final long number;
        private final boolean isRefresh;
        private Thread thread = Thread.currentThread();

        /** Reached when the load has replaced the state. Evaluations don't wait until the rules are saved. */
        private final CountDownLatch settled = new CountDownLatch(1);
        private final CountDownLatch ended = new CountDownLatch(1);

        private boolean isFromApi;
        private boolean isCutOff;
        private RuntimeException error;
        private boolean cacheFailed;

        private Load(long number, boolean isRefresh) {
            this.number = number;
            this.isRefresh = isRefresh;
        }

        private boolean isSettled() {
            return settled.getCount() == 0;
        }

        private boolean isRunning() {
            return ended.getCount() > 0;
        }

        private boolean isOurs() {
            return Thread.currentThread().equals(thread);
        }

        /** Whether a refresh that waited for this load has its result. */
        private boolean answersRefresh() {
            return isFromApi || (isRefresh && error != null && !isCutOff);
        }

        private void throwError() {
            if (error != null) {
                throw error;
            }
        }

        private void end() {
            thread = null;
            // In this order: a load that is settled and still running has replaced the state.
            ended.countDown();
            settled.countDown();
        }
    }
}
