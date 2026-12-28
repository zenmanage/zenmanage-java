package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.cache.TestCaches;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.flags.RulesFixtures.Call;
import com.zenmanage.sdk.flags.RulesFixtures.FakeApi;
import com.zenmanage.sdk.flags.RulesFixtures.FakeTime;
import com.zenmanage.sdk.flags.RulesFixtures.Gate;
import com.zenmanage.sdk.flags.RulesFixtures.Recorder;
import com.zenmanage.sdk.flags.RulesFixtures.RecordingCache;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.zenmanage.sdk.flags.RulesFixtures.DEFAULT;
import static com.zenmanage.sdk.flags.RulesFixtures.KEY;
import static com.zenmanage.sdk.flags.RulesFixtures.file;
import static com.zenmanage.sdk.flags.RulesFixtures.manager;
import static com.zenmanage.sdk.flags.RulesFixtures.rules;
import static com.zenmanage.sdk.flags.RulesFixtures.serve;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the SDK keeps in its cache, and what another process or a restart makes of it. */
class FlagManagerSavedRulesTest {
    private static final int TTL = 3600;
    private static final long THIRTY_DAYS = 30L * 24 * 3600;

    private final FakeApi api = new FakeApi();
    private final FakeTime time = new FakeTime();
    private final Recorder logger = new Recorder();
    private final RecordingCache cache = new RecordingCache();

    @TempDir
    private Path directory;

    /** An app that starts now, with whatever the cache has. */
    private FlagManager start(Cache with) {
        return manager(api, with, TTL, logger, time);
    }

    private Cache sdkCache(String backend) {
        return backend.equals("memory") ? TestCaches.inMemory(time) : TestCaches.fileSystem(directory, time);
    }

    private String savedValue() throws Exception {
        return new ObjectMapper().readTree(cache.entries.get(KEY)).at("/flags/0/target/value/value/string").asText();
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "filesystem"})
    void aRestartWithinTheTtlUsesTheSavedRulesForTheRestOfIt(String backend) {
        Cache saved = sdkCache(backend);
        serve(start(saved));
        time.seconds(TTL - 10);

        FlagManager restarted = start(saved);
        assertEquals("v1", serve(restarted));
        assertEquals(1, api.requests.get());
        time.seconds(11);
        assertEquals("v2", serve(restarted));
    }

    @ParameterizedTest
    @CsvSource({
        "memory, 1, v1", "filesystem, 1, v1",
        "memory, 2591990, v1", "filesystem, 2591990, v1",
        "memory, 2592001, default", "filesystem, 2592001, default",
    })
    void aRestartPastTheTtlAsksTheApiAndKeepsTheSavedRulesWhenThatFails(String backend, long pastTtl, String expected) {
        Cache saved = sdkCache(backend);
        serve(start(saved));
        time.seconds(TTL + pastTtl);

        api.isDown();
        FlagManager restarted = start(saved);
        assertEquals(expected, serve(restarted));
        assertEquals(2, api.requests.get());
        assertEquals(List.of("Failed to load rules, " + (expected.equals("v1")
            ? "keeping the old rules" : "falling back to the configured defaults") + ": the API is down (2)"), logger.warnings);
        time.seconds(29);
        assertEquals(expected, serve(restarted));
        assertEquals(2, api.requests.get());

        api.isUp();
        assertEquals("v3", serve(start(saved)));
    }

    @Test
    void anEntrySaysWhenTheApiWasAskedAndOutlivesTheTtl() throws Exception {
        api.answer = number -> {
            time.seconds(7);
            return rules("v1");
        };
        Instant asked = time.instant();
        serve(start(cache));

        assertEquals(List.of("get " + KEY, "get " + KEY, "set " + KEY + " " + (TTL + THIRTY_DAYS)), cache.calls);
        JsonNode entry = new ObjectMapper().readTree(cache.entries.get(KEY));
        assertEquals(asked.toEpochMilli() / 1000.0, entry.get("zenmanage_asked_at").asDouble());
        assertEquals("v1", savedValue());
    }

    @ParameterizedTest
    @CsvSource({"0, 2592000", "-5, 2592000", "2147483647, 2150075647"})
    void theLifetimeOfAnEntryForUnusualTtls(int ttl, long lifetime) {
        serve(manager(api, cache, ttl, logger, time));

        assertEquals("set " + KEY + " " + lifetime, cache.calls.get(2));
    }

    @Test
    void theEntriesOfOlderReleasesAreNeitherReadNorWritten() {
        cache.entries.put("zenmanage_rules_v2", file("old"));
        cache.entries.put("zenmanage_rules", file("older"));

        FlagManager manager = start(cache);
        assertEquals("v1", serve(manager));
        manager.refreshRules();

        assertTrue(cache.calls.stream().allMatch(call -> call.split(" ")[1].equals(KEY)), cache.calls.toString());
        assertEquals(file("old"), cache.entries.get("zenmanage_rules_v2"));
        assertEquals(file("older"), cache.entries.get("zenmanage_rules"));
    }

    @Test
    void anEntryWithoutATimeCountsAsNew() {
        cache.entries.put(KEY, file("mine"));
        FlagManager manager = start(cache);

        assertEquals("mine", serve(manager));
        time.seconds(TTL - 1);
        assertEquals("mine", serve(manager));
        assertEquals(0, api.requests.get());

        // After that it is as old as any other rules.
        time.seconds(2);
        assertEquals("v1", serve(manager));
    }

    @Test
    void withoutATtlSavedRulesOnlyServeAnOutage() {
        serve(manager(api, cache, 0, logger, time));

        assertEquals("v2", serve(manager(api, cache, 0, logger, time)));
        api.isDown();
        assertEquals("v2", serve(manager(api, cache, 0, logger, time)));
        assertEquals(3, api.requests.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"yesterday\"", "true", "-3", "{}", "1e999", "99999999999"})
    void anEntryWithATimeThatMakesNoSenseIsOld(String askedAt) {
        cache.entries.put(KEY, file("odd", ",\"zenmanage_asked_at\":" + askedAt));
        api.isDown();
        assertEquals("odd", serve(start(cache)));
        assertEquals(1, api.requests.get());

        api.isUp();
        assertEquals("v2", serve(start(cache)));
        assertTrue(cache.entries.get(KEY).contains("v2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"text\"", "{}", "{\"flags\":null}", "{\"flags\":", "{\"flags\":{}}"})
    void anEntryThatCannotBeReadIsReplaced(String entry) throws Exception {
        cache.entries.put(KEY, entry);

        assertEquals("v1", serve(start(cache)));
        assertEquals("v1", savedValue());
        assertTrue(logger.warnings.size() <= 1 && logger.warnings.stream().allMatch(w -> w.contains("rules")));
    }

    @Test
    void aReloadUsesNewerRulesThatAnotherProcessSaved() {
        FlagManager manager = start(cache);
        assertEquals("v1", serve(manager));
        time.seconds(TTL - 10);
        start(cache).refreshRules();
        time.seconds(11);

        assertEquals("v2", serve(manager));
        assertEquals(2, api.requests.get());
        time.seconds(TTL - 10);
        assertEquals("v3", serve(manager));
    }

    @Test
    void aFailedReloadUsesNewerRulesThatAnotherProcessSaved() {
        FlagManager manager = start(cache);
        assertEquals("v1", serve(manager));
        time.seconds(1);
        start(cache).refreshRules();
        time.seconds(TTL + 1);

        api.isDown();
        assertEquals("v2", serve(manager));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSlowLoadDoesNotPutOlderRulesBack(boolean isRefresh) throws Exception {
        FlagManager slow = start(cache);
        Gate gate = api.holdRequest(1);
        Call<?> load = isRefresh ? Call.refreshing(slow) : Call.serving(slow);
        gate.awaitReached();

        time.seconds(40);
        start(cache).refreshRules();
        gate.open();
        load.result();

        assertEquals("v2", savedValue());
        assertEquals("v2", serve(slow));
        assertEquals(2, api.requests.get());
        assertEquals(List.of(), logger.warnings);
    }

    @ParameterizedTest
    @CsvSource({"3600, 3, v3", "0, 2, v2"})
    void newerRulesOfAnotherProcessAreUsedForTheRestOfTheirTtl(int ttl, int requests, String expected) {
        FlagManager slow = manager(api, cache, ttl, logger, time);
        Gate gate = api.holdRequest(1);
        Call<Void> load = Call.refreshing(slow);
        gate.awaitReached();
        time.seconds(1);
        manager(api, cache, ttl, logger, time).refreshRules();
        time.seconds(50);
        gate.open();
        load.result();

        time.seconds(TTL - 51);
        assertEquals("v2", serve(slow));
        time.seconds(2);
        assertEquals(expected, serve(slow));
        assertEquals(requests, api.requests.get());
    }

    @ParameterizedTest
    @CsvSource({"30, theirs", "31, v1"})
    void aTimeInTheFutureOnlyCountsWhenTwoClocksCanDifferByIt(int ahead, String expected) throws Exception {
        api.answer = number -> {
            cache.entries.put(KEY, file("theirs", time.instant().plusSeconds(ahead)));
            return rules("v1");
        };

        start(cache).refreshRules();
        assertEquals(expected, savedValue());
    }

    @Test
    void aClockThatWasSetBackDoesNotBringTheReplacedRulesBack() throws Exception {
        FlagManager manager = start(cache);
        assertEquals("v1", serve(manager));

        time.moveWallClock(Duration.ofSeconds(-20));
        manager.refreshRules();
        assertEquals("v2", serve(manager));
        assertEquals("v2", savedValue());

        time.moveWallClock(Duration.ofDays(-400));
        manager.refreshRules();
        assertEquals("v3", serve(manager));
        assertEquals("v3", savedValue());
    }

    @Test
    void aFailedFirstRefreshUsesSavedRulesAndTheNextLoadStillAsks() {
        serve(start(cache));
        FlagManager restarted = start(cache);
        api.isDown();

        assertThrows(FetchRulesException.class, restarted::refreshRules);
        assertEquals("v1", serve(restarted));
        assertEquals(2, api.requests.get());
        time.seconds(31);
        assertEquals("v1", serve(restarted));
        assertEquals(3, api.requests.get());
    }

    @Test
    void afterAFailedRefreshSavedRulesFromBeforeItAreNotUsedUntilTheApiAnswers() {
        FlagManager manager = start(cache);
        assertEquals("v1", serve(manager));
        time.seconds(1);
        start(cache).refreshRules();
        api.isDown();
        assertThrows(FetchRulesException.class, manager::refreshRules);

        // The cache has v2, which is newer than v1 and within its TTL, but older than the refresh.
        time.seconds(31);
        assertEquals("v1", serve(manager));
        assertEquals(4, api.requests.get());
        time.seconds(31);
        assertEquals("v1", serve(manager));
        assertEquals(5, api.requests.get());
        api.isUp();
        time.seconds(31);
        assertEquals("v6", serve(manager));
    }

    static Stream<Cache> brokenCaches() {
        return Stream.of(
            new RecordingCache() {
                @Override
                public Optional<String> get(String key) {
                    throw new IllegalStateException("no connection");
                }

                @Override
                public void set(String key, String value, long ttlSeconds) {
                    throw new IllegalStateException("no connection");
                }
            },
            new RecordingCache() {
                @Override
                public Optional<String> get(String key) {
                    return null;
                }
            },
            new RecordingCache() {
                @Override
                public void set(String key, String value, long ttlSeconds) {
                    throw new IllegalStateException("no connection");
                }
            }
        );
    }

    @ParameterizedTest
    @MethodSource("brokenCaches")
    void aBrokenCacheCostsNoRulesAndIsLoggedOnceForEachLoad(Cache broken) {
        FlagManager manager = start(broken);

        assertEquals("v1", serve(manager));
        assertEquals("v1", serve(manager));
        assertEquals(1, logger.warnings.size(), logger.warnings.toString());
        assertTrue(logger.warnings.get(0).contains("rules from the cache") || logger.warnings.get(0).contains("rules to the cache"));

        manager.refreshRules();
        assertEquals("v2", serve(manager));
        assertEquals(2, logger.warnings.size());

        api.isDown();
        time.seconds(TTL + 1);
        assertEquals("v2", serve(manager));
        assertFalse(manager.all().isEmpty());
        assertEquals(3, api.requests.get());
    }

    @Test
    void aBrokenCacheInAnOutageServesTheDefaults() {
        api.isDown();
        assertEquals(DEFAULT, serve(start(brokenCaches().findFirst().orElseThrow())));
        assertEquals(2, logger.warnings.size());
    }
}
