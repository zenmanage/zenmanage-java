package com.zenmanage.sdk.flags;

import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.cache.NullCache;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.errors.EvaluationException;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.flags.RulesFixtures.FakeApi;
import com.zenmanage.sdk.flags.RulesFixtures.FakeTime;
import com.zenmanage.sdk.flags.RulesFixtures.Recorder;
import com.zenmanage.sdk.rules.RuleEngine;
import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.zenmanage.sdk.flags.RulesFixtures.DEFAULT;
import static com.zenmanage.sdk.flags.RulesFixtures.copiesOf;
import static com.zenmanage.sdk.flags.RulesFixtures.manager;
import static com.zenmanage.sdk.flags.RulesFixtures.serve;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a manager and its copies load the rules, and what they serve when that fails. */
class FlagManagerLoadTest {
    private final FakeApi api = new FakeApi();
    private final FakeTime time = new FakeTime();
    private final Recorder logger = new Recorder();

    private FlagManager managerWithTtl(int ttl) {
        return manager(api, new InMemoryCache(), ttl, logger, time);
    }

    /** The manager, copies made before anything was loaded, and new ones. */
    private static void assertAllServe(String expected, FlagManager manager, List<FlagManager> early) {
        List<FlagManager> all = new ArrayList<>(early);
        all.add(manager);
        all.addAll(copiesOf(manager));
        assertEquals(Collections.nCopies(all.size(), expected), all.stream().map(RulesFixtures::serve).toList());
    }

    @Test
    void copiesShareTheRulesWhicheverLoadsThem() {
        FlagManager manager = managerWithTtl(3600);
        List<FlagManager> early = copiesOf(manager);

        assertEquals("v1", serve(early.get(2)));
        assertAllServe("v1", manager, early);
        assertEquals(1, api.requests.get());

        early.get(0).refreshRules();
        assertAllServe("v2", manager, early);
        assertEquals(2, api.requests.get());
    }

    @Test
    void theRulesAreLoadedAgainAfterTheTtl() {
        FlagManager manager = managerWithTtl(60);
        List<FlagManager> early = copiesOf(manager);
        assertAllServe("v1", manager, early);

        time.seconds(59);
        assertAllServe("v1", manager, early);
        time.seconds(2);
        assertAllServe("v2", manager, early);
        assertEquals(2, api.requests.get());
    }

    @Test
    void theOldRulesStayWhenTheReloadFails() {
        FlagManager manager = managerWithTtl(60);
        List<FlagManager> early = copiesOf(manager);
        assertEquals("v1", serve(manager));

        api.isDown();
        time.seconds(61);
        assertAllServe("v1", manager, early);
        assertEquals(1, manager.all().size());
        assertEquals(2, api.requests.get());

        api.isUp();
        time.seconds(31);
        assertAllServe("v3", manager, early);
    }

    @ParameterizedTest
    @CsvSource({"3600, 30", "10, 10", "0, 30", "-5, 30", "2147483647, 30"})
    void afterAFailedLoadNoEvaluationAsksUntilTheWaitIsOver(int ttl, int wait) {
        FlagManager manager = managerWithTtl(ttl);
        List<FlagManager> early = copiesOf(manager);
        api.isDown();

        assertAllServe(DEFAULT, manager, early);
        assertEquals(1, api.requests.get());
        time.seconds(wait - 1);
        assertAllServe(DEFAULT, manager, early);
        assertTrue(manager.all().isEmpty());
        assertEquals(1, api.requests.get());
        time.seconds(2);
        assertAllServe(DEFAULT, manager, early);
        assertEquals(2, api.requests.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -5})
    void withoutATtlRulesInMemoryNeverExpire(int ttl) {
        FlagManager manager = managerWithTtl(ttl);
        assertEquals("v1", serve(manager));

        time.pass(Duration.ofDays(3650));
        assertEquals("v1", serve(manager));
        manager.refreshRules();
        assertEquals("v2", serve(manager));
        assertEquals(2, api.requests.get());
    }

    @Test
    void theLongestTtlDoesNotOverflow() {
        FlagManager manager = managerWithTtl(Integer.MAX_VALUE);
        assertEquals("v1", serve(manager));

        time.pass(Duration.ofDays(3650));
        assertEquals("v1", serve(manager));
        assertEquals(1, api.requests.get());
    }

    @Test
    void refreshIgnoresTheWait() {
        FlagManager manager = managerWithTtl(3600);
        api.isDown();
        assertEquals(DEFAULT, serve(manager));

        api.isUp();
        copiesOf(manager).get(0).refreshRules();
        assertEquals("v2", serve(manager));
    }

    @Test
    void aFailedRefreshThrowsKeepsTheOldRulesAndStartsTheWaitAgain() {
        FlagManager manager = managerWithTtl(3600);
        List<FlagManager> early = copiesOf(manager);
        assertEquals("v1", serve(manager));
        api.isDown();

        FetchRulesException error = assertThrows(FetchRulesException.class, manager::refreshRules);
        assertEquals("the API is down (2)", error.getMessage());
        time.seconds(20);
        assertThrows(FetchRulesException.class, early.get(0)::refreshRules);
        assertEquals(3, api.requests.get());

        time.seconds(29);
        assertAllServe("v1", manager, early);
        assertEquals(3, api.requests.get());

        // The cache still has v1, well within its TTL. The refresh was to replace it, so it must not be used.
        time.seconds(2);
        assertAllServe("v1", manager, early);
        assertEquals(4, api.requests.get());
        api.isUp();
        time.seconds(31);
        assertAllServe("v5", manager, early);
    }

    @Test
    void aFailedFirstRefreshStartsTheWait() {
        FlagManager manager = managerWithTtl(3600);
        api.isDown();

        assertThrows(FetchRulesException.class, manager::refreshRules);
        assertEquals(DEFAULT, serve(manager));
        assertEquals(1, api.requests.get());
    }

    @Test
    void anUnexpectedExceptionIsAFailedLoadToo() {
        FlagManager manager = managerWithTtl(3600);
        api.answer = number -> null;

        assertEquals(DEFAULT, serve(manager));
        assertEquals(DEFAULT, serve(manager));
        assertEquals(1, api.requests.get());
        assertThrows(NullPointerException.class, manager::refreshRules);
    }

    @Test
    void aCheckedExceptionThatIsNotDeclaredIsAFailedLoadToo() {
        FlagManager manager = managerWithTtl(3600);
        api.answer = number -> {
            throw FlagManagerLoadTest.<RuntimeException>undeclared(new IOException("no route"));
        };

        assertEquals(DEFAULT, serve(manager));
        assertInstanceOf(IOException.class, assertThrows(FetchRulesException.class, manager::refreshRules).getCause());
        assertEquals("Failed to load rules, falling back to the configured defaults: Failed to fetch rules: no route",
            logger.warnings.get(0));
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> E undeclared(Exception exception) throws E {
        throw (E) exception;
    }

    @Test
    void allServesTheDefaultsCollectionWithoutRules() {
        FlagManager manager = managerWithTtl(3600);
        api.isDown();
        assertEquals(List.of(), manager.all());

        DefaultsCollection defaults = new DefaultsCollection()
            .set("text", "a").set("on", true).set("count", 3).set("theme", Map.of("mode", "dark")).set("nothing", null);
        FlagManager copy = manager.withDefaults(defaults);
        List<Flag> all = copy.all();

        assertEquals(List.of("text", "on", "count", "theme", "nothing"), all.stream().map(Flag::getKey).toList());
        assertEquals(List.of(FlagType.STRING, FlagType.BOOLEAN, FlagType.NUMBER, FlagType.JSON, FlagType.STRING),
            all.stream().map(Flag::getType).toList());
        assertEquals("dark", all.get(3).asJson().get("mode").asText());
        for (Flag flag : all) {
            Flag single = copy.single(flag.getKey());
            assertEquals(single.getType(), flag.getType());
            assertEquals(single.getValue(), flag.getValue());
        }
        assertEquals(1, api.requests.get());
    }

    @Test
    void allReturnsAListTheCallerCanChangeWithAndWithoutRules() {
        FlagManager manager = managerWithTtl(3600);
        manager.all().clear();

        api.isDown();
        FlagManager withoutRules = managerWithTtl(3600).withDefaults(new DefaultsCollection().set("a", 1).set("b", 2));
        List<Flag> all = withoutRules.all();
        all.remove(0);
        assertEquals(List.of("b"), all.stream().map(Flag::getKey).toList());
        assertEquals(2, withoutRules.all().size());
    }

    @Test
    void allNeverAddsDefaultsToRules() {
        FlagManager manager = managerWithTtl(60).withDefaults(new DefaultsCollection().set("missing", "x"));
        assertEquals(List.of("flag"), manager.all().stream().map(Flag::getKey).toList());

        api.isDown();
        time.seconds(61);
        assertEquals(List.of("flag"), manager.all().stream().map(Flag::getKey).toList());

        api.answer = number -> {
            RulesResponse empty = RulesFixtures.rules("x");
            empty.setFlags(List.of());
            return empty;
        };
        manager.refreshRules();
        assertEquals(List.of(), manager.all());
    }

    @Test
    void aFlagWithoutAnyDefaultThrowsAndNamesTheLoadError() {
        FlagManager manager = managerWithTtl(3600);
        FetchRulesException cause = new FetchRulesException("Failed to fetch rules after retries", 503,
            new FetchRulesException("API metadata request failed with status 503", 503));
        api.answer = number -> {
            throw cause;
        };

        // The second one is during the wait.
        for (int call = 0; call < 2; call++) {
            EvaluationException error = assertThrows(EvaluationException.class, () -> manager.single("flag"));
            assertEquals("Flag not found: flag (rules failed to load: Failed to fetch rules after retries: "
                + "API metadata request failed with status 503)", error.getMessage());
            assertSame(cause, error.getCause());
        }
        assertEquals(1, api.requests.get());

        api.isUp();
        manager.refreshRules();
        EvaluationException error = assertThrows(EvaluationException.class, () -> manager.single("missing"));
        assertEquals("Flag not found: missing", error.getMessage());
        assertNull(error.getCause());
    }

    @Test
    void aFailedLoadIsLoggedOnce() {
        FlagManager manager = managerWithTtl(60);
        api.isDown();
        for (int call = 0; call < 3; call++) {
            serve(manager);
        }
        assertEquals(
            List.of("Failed to load rules, falling back to the configured defaults: the API is down (1)"), logger.warnings);

        api.isUp();
        manager.refreshRules();
        logger.warnings.clear();
        api.isDown();
        time.seconds(61);
        for (int call = 0; call < 3; call++) {
            serve(manager);
        }
        assertEquals(List.of("Failed to load rules, keeping the old rules: the API is down (3)"), logger.warnings);

        assertThrows(FetchRulesException.class, manager::refreshRules);
        assertEquals("Failed to load rules, keeping the old rules: the API is down (4)", logger.warnings.get(1));
        assertEquals(2, logger.warnings.size());
    }

    @Test
    void theWarningSaysMoreThanAnExceptionWithoutAMessage() {
        api.answer = number -> {
            throw new FetchRulesException("Failed to fetch rules after retries", new ConnectException());
        };
        serve(managerWithTtl(60));

        assertEquals(List.of("Failed to load rules, falling back to the configured defaults: "
            + "Failed to fetch rules after retries: ConnectException"), logger.warnings);
    }

    @Test
    void withoutACacheTheRulesStayInMemory() {
        FlagManager manager = manager(api, new NullCache(), 60, new NullLogger(), time);
        assertEquals("v1", serve(manager));
        assertEquals("v1", serve(manager));

        time.seconds(61);
        api.isDown();
        assertEquals("v1", serve(manager));
        assertFalse(manager.all().isEmpty());
        assertEquals(2, api.requests.get());
    }

    @Test
    void theRealClocksWork() {
        FlagManager manager = new FlagManager(
            api, new InMemoryCache(), new RuleEngine(), 3600, logger);
        assertEquals("v1", serve(manager));
        assertEquals("v1", serve(manager));
        assertEquals(1, api.requests.get());
    }
}
