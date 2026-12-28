package com.zenmanage.sdk.flags;

import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.flags.RulesFixtures.Call;
import com.zenmanage.sdk.flags.RulesFixtures.FakeApi;
import com.zenmanage.sdk.flags.RulesFixtures.FakeTime;
import com.zenmanage.sdk.flags.RulesFixtures.Gate;
import com.zenmanage.sdk.flags.RulesFixtures.Recorder;
import com.zenmanage.sdk.flags.RulesFixtures.RecordingCache;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.zenmanage.sdk.flags.RulesFixtures.DEFAULT;
import static com.zenmanage.sdk.flags.RulesFixtures.awaitWaiting;
import static com.zenmanage.sdk.flags.RulesFixtures.copiesOf;
import static com.zenmanage.sdk.flags.RulesFixtures.manager;
import static com.zenmanage.sdk.flags.RulesFixtures.serve;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Threads that share a load, and what an interrupt, an error or a call from inside a load does to it. */
class FlagManagerThreadsTest {
    private static final int TTL = 60;

    private final FakeApi api = new FakeApi();
    private final FakeTime time = new FakeTime();
    private final Recorder logger = new Recorder();
    private final RecordingCache cache = new RecordingCache();
    private final FlagManager manager = manager(api, cache, TTL, logger, time);

    private List<Call<String>> waitingEvaluations(int count) {
        List<FlagManager> copies = copiesOf(manager);
        List<Call<String>> calls = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Call<String> call = Call.serving(copies.get(i % copies.size()));
            awaitWaiting(call.thread);
            calls.add(call);
        }
        return calls;
    }

    private static void assertResults(String expected, List<Call<String>> calls) {
        assertEquals(Collections.nCopies(calls.size(), expected), calls.stream().map(Call::result).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void evaluationsShareTheFirstLoad(boolean works) {
        if (!works) {
            api.isDown();
        }
        Gate gate = api.holdRequest(1);
        Call<String> first = Call.serving(manager);
        gate.awaitReached();
        List<Call<String>> others = waitingEvaluations(11);
        gate.open();

        String expected = works ? "v1" : DEFAULT;
        assertEquals(expected, first.result());
        assertResults(expected, others);
        assertEquals(1, api.requests.get());
        assertEquals(works ? 0 : 1, logger.warnings.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void duringAReloadOtherEvaluationsGetTheOldRulesAtOnce(boolean works) {
        serve(manager);
        time.seconds(TTL + 1);
        if (!works) {
            api.isDown();
        }
        Gate gate = api.holdRequest(2);
        Call<String> reload = Call.serving(manager);
        gate.awaitReached();

        for (int i = 0; i < 12; i++) {
            assertEquals("v1", Call.serving(copiesOf(manager).get(i % 3)).result());
        }
        gate.open();
        assertEquals(works ? "v2" : "v1", reload.result());
        assertEquals(2, api.requests.get());
        assertEquals(works ? 0 : 1, logger.warnings.size());
    }

    @Test
    void evaluationsDoNotWaitUntilTheRulesAreSaved() {
        Gate saving = new Gate();
        RecordingCache slow = new RecordingCache() {
            @Override
            public void set(String key, String value, long ttlSeconds) {
                saving.pass();
            }
        };
        FlagManager slowly = manager(api, slow, TTL, logger, time);
        Gate request = api.holdRequest(1);
        Call<String> first = Call.serving(slowly);
        request.awaitReached();
        Call<String> waiting = Call.serving(slowly);
        awaitWaiting(waiting.thread);
        request.open();
        saving.awaitReached();

        assertEquals("v1", waiting.result());
        assertEquals("v1", Call.serving(slowly).result());
        saving.open();
        assertEquals("v1", first.result());
        assertEquals(1, api.requests.get());
    }

    @Test
    void aRefreshDuringTheFirstLoadMakesItsOwnRequest() {
        Gate first = api.holdRequest(1);
        Gate second = api.holdRequest(2);
        Call<String> load = Call.serving(manager);
        first.awaitReached();
        Call<Void> refresh = Call.refreshing(manager);
        awaitWaiting(refresh.thread);
        List<Call<String>> evaluations = waitingEvaluations(3);
        assertEquals(1, api.requests.get());

        first.open();
        second.awaitReached();
        // The refresh has its request now, and nobody else waits for that.
        assertEquals("v1", load.result());
        assertResults("v1", evaluations);
        second.open();
        assertNull(refresh.thrown());
        assertEquals("v2", serve(manager));
    }

    @Test
    void aFailedFirstLoadReleasesEvaluationsWhenARefreshFollows() {
        api.isDown();
        Gate first = api.holdRequest(1);
        Gate second = api.holdRequest(2);
        Call<String> load = Call.serving(manager);
        first.awaitReached();
        Call<Void> refresh = Call.refreshing(manager);
        awaitWaiting(refresh.thread);
        List<Call<String>> evaluations = waitingEvaluations(3);

        first.open();
        second.awaitReached();
        assertEquals(DEFAULT, load.result());
        assertResults(DEFAULT, evaluations);
        second.open();
        assertInstanceOf(FetchRulesException.class, refresh.thrown());
    }

    @Test
    void aRefreshDuringAReloadMakesItsOwnRequest() {
        serve(manager);
        time.seconds(TTL + 1);
        Gate gate = api.holdRequest(2);
        Call<String> reload = Call.serving(manager);
        gate.awaitReached();
        Call<Void> refresh = Call.refreshing(copiesOf(manager).get(0));
        awaitWaiting(refresh.thread);
        assertEquals("v1", serve(manager));

        gate.open();
        assertNull(refresh.thrown());
        assertEquals("v2", reload.result().replace("v3", "v2"));
        assertEquals("v3", serve(manager));
        assertEquals(3, api.requests.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refreshesThatWaitForAnotherShareTheNextRequest(boolean works) {
        if (!works) {
            api.isDown();
        }
        Gate first = api.holdRequest(1);
        Gate second = api.holdRequest(2);
        Call<Void> running = Call.refreshing(manager);
        first.awaitReached();
        List<Call<Void>> waiting = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            waiting.add(Call.refreshing(copiesOf(manager).get(i % 3)));
            awaitWaiting(waiting.get(i).thread);
        }

        first.open();
        second.awaitReached();
        second.open();
        assertEquals(works, running.thrown() == null);
        for (Call<Void> refresh : waiting) {
            assertEquals(works ? null : "the API is down (2)", works ? refresh.thrown() : refresh.thrown().getMessage());
        }
        assertEquals(2, api.requests.get());
        assertEquals(works ? 0 : 2, logger.warnings.size());
    }

    @Test
    void anInterruptedEvaluationStopsWaitingAndTheLoadGoesOn() {
        Gate gate = api.holdRequest(1);
        Call<String> load = Call.serving(manager);
        gate.awaitReached();
        Call<String> waiting = waitingEvaluations(1).get(0);

        waiting.thread.interrupt();
        assertEquals(DEFAULT, waiting.result());
        assertTrue(waiting.isInterrupted());
        gate.open();
        assertEquals("v1", load.result());
        assertFalse(load.isInterrupted());
        assertEquals(List.of(), logger.warnings);
    }

    @Test
    void anInterruptedRefreshStopsWaitingAndThrows() {
        Gate gate = api.holdRequest(1);
        Call<String> load = Call.serving(manager);
        gate.awaitReached();
        Call<Void> refresh = Call.refreshing(manager);
        awaitWaiting(refresh.thread);

        refresh.thread.interrupt();
        assertInstanceOf(InterruptedException.class, assertInstanceOf(FetchRulesException.class, refresh.thrown()).getCause());
        assertTrue(refresh.isInterrupted());
        gate.open();
        assertEquals("v1", load.result());
        assertEquals(1, api.requests.get());
    }

    @Test
    void whenTheLoadingThreadIsInterruptedAnotherOneLoads() {
        Gate gate = api.holdRequest(1);
        Call<String> load = Call.serving(manager);
        gate.awaitReached();
        List<Call<String>> others = waitingEvaluations(5);

        load.thread.interrupt();
        assertEquals(DEFAULT, load.result());
        assertTrue(load.isInterrupted());
        assertResults("v2", others);
        assertEquals(2, api.requests.get());
        assertEquals(List.of(), logger.warnings);
    }

    @Test
    void anInterruptedReloadStartsNoWait() {
        serve(manager);
        time.seconds(TTL + 1);
        Gate gate = api.holdRequest(2);
        Call<String> reload = Call.serving(manager);
        gate.awaitReached();
        reload.thread.interrupt();

        assertEquals("v1", reload.result());
        assertEquals("v3", serve(manager));
    }

    @Test
    void anInterruptedRefreshIsNotSharedAndStartsNoWait() {
        Gate gate = api.holdRequest(1);
        Call<Void> refresh = Call.refreshing(manager);
        gate.awaitReached();
        Call<Void> waiting = Call.refreshing(manager);
        awaitWaiting(waiting.thread);
        refresh.thread.interrupt();

        assertInstanceOf(FetchRulesException.class, refresh.thrown());
        assertTrue(refresh.isInterrupted());
        assertNull(waiting.thrown());
        assertEquals("v2", serve(manager));
        assertEquals(List.of(), logger.warnings);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OutOfMemoryError", "StackOverflowError"})
    void afterAnErrorNobodyWaitsAndTheNextCallLoads(String kind) {
        api.answer = number -> {
            if (number > 1) {
                return RulesFixtures.rules("v" + number);
            }
            if (kind.equals("OutOfMemoryError")) {
                throw new OutOfMemoryError("a test");
            }
            return RulesFixtures.rules("v" + overflow(1));
        };
        Gate gate = api.holdRequest(1);
        Call<String> load = Call.serving(manager);
        gate.awaitReached();
        List<Call<String>> others = waitingEvaluations(3);
        gate.open();

        assertEquals(kind, load.thrown().getClass().getSimpleName());
        assertResults("v2", others);
        assertEquals("v2", serve(manager));
    }

    private static int overflow(int depth) {
        return overflow(depth + 1) + 1;
    }

    @Test
    void anErrorWhileSavingCostsNoRules() {
        RecordingCache broken = new RecordingCache() {
            @Override
            public void set(String key, String value, long ttlSeconds) {
                throw new NoClassDefFoundError("a test");
            }
        };
        FlagManager client = manager(api, broken, TTL, logger, time);

        assertThrows(NoClassDefFoundError.class, () -> serve(client));
        assertEquals("v1", serve(client));
        assertEquals(1, api.requests.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLoggerThatThrowsDoesNotGetInTheWay(boolean works) {
        Recorder broken = new Recorder() {
            @Override
            public void info(String message) {
                throw new IllegalStateException("no disk");
            }

            @Override
            public void warn(String message) {
                throw new IllegalStateException("no disk");
            }
        };
        FlagManager client = manager(api, cache, TTL, broken, time);
        if (works) {
            client.refreshRules();
            assertEquals("v1", serve(client));
        } else {
            api.isDown();
            assertEquals(DEFAULT, serve(client));
            assertEquals("the API is down (2)", assertThrows(FetchRulesException.class, client::refreshRules).getMessage());
            assertEquals(DEFAULT, serve(client));
            assertEquals(2, api.requests.get());
        }
    }

    @Test
    void aCacheThatEvaluatesOrRefreshesDuringALoadGetsWhatThereIs() {
        List<Object> inside = new ArrayList<>();
        FlagManager[] client = new FlagManager[1];
        RecordingCache reentrant = new RecordingCache() {
            private void call() {
                inside.add(serve(client[0].withDefaults(new DefaultsCollection())));
                inside.add(assertThrows(FetchRulesException.class, client[0]::refreshRules).getMessage().contains("can't be called"));
            }

            @Override
            public Optional<String> get(String key) {
                call();
                return super.get(key);
            }

            @Override
            public void set(String key, String value, long ttlSeconds) {
                call();
                super.set(key, value, ttlSeconds);
            }
        };
        client[0] = manager(api, reentrant, TTL, logger, time);

        assertEquals("v1", Call.serving(client[0]).result());
        assertEquals(List.of(DEFAULT, true, "v1", true, "v1", true), inside);
        inside.clear();
        time.seconds(TTL + 1);
        assertEquals("v2", Call.serving(client[0]).result());
        assertEquals(List.of("v1", true, "v2", true, "v2", true), inside);
        assertEquals(2, api.requests.get());
    }

    @Test
    void aLoggerThatEvaluatesOrRefreshesDuringALoadGetsWhatThereIs() {
        List<String> inside = new ArrayList<>();
        FlagManager[] client = new FlagManager[1];
        Recorder reentrant = new Recorder() {
            @Override
            public void warn(String message) {
                super.warn(message);
                inside.add(serve(client[0]));
                client[0].refreshRules();
            }
        };
        client[0] = manager(api, cache, TTL, reentrant, time);
        api.isDown();

        assertEquals(DEFAULT, Call.serving(client[0]).result());
        assertEquals(List.of(DEFAULT), inside);
        assertEquals(1, reentrant.warnings.size());
        assertEquals(1, api.requests.get());
    }
}
