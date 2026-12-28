package com.zenmanage.sdk.flags;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenmanage.sdk.api.ApiClient;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.rules.RuleEngine;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the tests of loading the rules share: an API, a clock and a cache that do as they are told. */
final class RulesFixtures {
    static final String KEY = "zenmanage_rules_v3";
    static final String DEFAULT = "default";

    private RulesFixtures() {
    }

    /** A rules file with one flag, "flag", that has this value. */
    static String file(String value) {
        return file(value, "");
    }

    /** The same, asked for at this time. */
    static String file(String value, Instant askedAt) {
        return file(value, ",\"zenmanage_asked_at\":" + askedAt.toEpochMilli() / 1000.0);
    }

    static String file(String value, String moreFields) {
        return "{\"version\":\"1\",\"flags\":[{\"version\":\"1\",\"type\":\"string\",\"key\":\"flag\",\"name\":\"flag\","
            + "\"target\":{\"value\":{\"value\":{\"string\":\"" + value + "\"}}},\"rules\":[]}]" + moreFields + "}";
    }

    static RulesResponse rules(String value) {
        try {
            return new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .readValue(file(value), RulesResponse.class);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /** What an evaluation of the flag serves. */
    static String serve(FlagManager manager) {
        return manager.single("flag", DEFAULT).asString();
    }

    static List<FlagManager> copiesOf(FlagManager manager) {
        FlagManager scoped = manager.withContext(Context.single("user", "u-1"));
        DefaultsCollection defaults = new DefaultsCollection().set("other", "x");
        return List.of(scoped, manager.withDefaults(defaults), scoped.withDefaults(defaults));
    }

    static FlagManager manager(ApiClient api, Cache cache, int ttl, Logger logger, FakeTime time) {
        return new FlagManager(api, cache, new RuleEngine(), ttl, logger, time::nanos, time);
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "nobody opened the latch");
        } catch (InterruptedException exception) {
            throw new AssertionError(exception);
        }
    }

    /** Waits until a thread waits for something. */
    static void awaitWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, "the thread is " + thread.getState());
            Thread.onSpinWait();
        }
    }

    /** Runs something on a thread of its own, and keeps what it returned or threw. */
    static final class Call<T> {
        final Thread thread;
        private T result;
        private Throwable thrown;
        private boolean interrupted;

        Call(Callable<T> body) {
            thread = new Thread(() -> {
                try {
                    result = body.call();
                } catch (Throwable throwable) {
                    thrown = throwable;
                }
                interrupted = Thread.currentThread().isInterrupted();
            });
            thread.setDaemon(true);
            thread.start();
        }

        static Call<String> serving(FlagManager manager) {
            return new Call<>(() -> serve(manager));
        }

        static Call<Void> refreshing(FlagManager manager) {
            return new Call<>(() -> {
                manager.refreshRules();
                return null;
            });
        }

        private void join() {
            try {
                thread.join(10_000);
            } catch (InterruptedException exception) {
                throw new AssertionError(exception);
            }
            assertTrue(!thread.isAlive(), () -> "the call hangs at " + List.of(thread.getStackTrace()));
        }

        T result() {
            join();
            if (thrown != null) {
                throw new AssertionError("the call threw", thrown);
            }
            return result;
        }

        Throwable thrown() {
            join();
            return thrown;
        }

        boolean isInterrupted() {
            join();
            return interrupted;
        }
    }

    /** The time by both clocks, which only a test moves. */
    static class FakeTime extends Clock {
        // Close to the end of the range, so that the tests cross the overflow of nanoTime().
        private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(5));
        private final AtomicLong millis = new AtomicLong(Instant.parse("2026-12-28T12:00:00.123Z").toEpochMilli());

        long nanos() {
            return nanos.get();
        }

        void pass(Duration duration) {
            nanos.addAndGet(duration.toNanos());
            millis.addAndGet(duration.toMillis());
        }

        void seconds(long seconds) {
            pass(Duration.ofSeconds(seconds));
        }

        void moveWallClock(Duration duration) {
            millis.addAndGet(duration.toMillis());
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** An API that serves "v1" for the first request, "v2" for the second and so on, unless told otherwise. */
    static final class FakeApi extends ApiClient {
        final AtomicInteger requests = new AtomicInteger();
        volatile IntFunction<RulesResponse> answer = number -> rules("v" + number);

        FakeApi() {
            super("srv_test", "https://example.com", new NullLogger(), false, "0", "test");
        }

        @Override
        public RulesResponse getRules() {
            return answer.apply(requests.incrementAndGet());
        }

        void isDown() {
            answer = number -> {
                throw new FetchRulesException("the API is down (" + number + ")", 503);
            };
        }

        void isUp() {
            answer = number -> rules("v" + number);
        }

        /** Holds one request, by its number, until the test lets it go on. */
        Gate holdRequest(int held) {
            Gate gate = new Gate();
            IntFunction<RulesResponse> answered = answer;
            answer = number -> {
                if (number == held) {
                    gate.pass();
                }
                return answered.apply(number);
            };
            return gate;
        }
    }

    /** Where a thread is held. An interrupt ends that as it ends a request of the ApiClient. */
    static final class Gate {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch open = new CountDownLatch(1);

        void pass() {
            reached.countDown();
            try {
                assertTrue(open.await(10, TimeUnit.SECONDS), "nobody opened the gate");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new FetchRulesException("Interrupted while fetching rules", exception);
            }
        }

        void awaitReached() {
            await(reached);
        }

        void open() {
            open.countDown();
        }
    }

    /** Keeps the lifetime that set() gets, and what it was asked for. */
    static class RecordingCache implements Cache {
        final ConcurrentHashMap<String, String> entries = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public Optional<String> get(String key) {
            calls.add("get " + key);
            return Optional.ofNullable(entries.get(key));
        }

        @Override
        public void set(String key, String value, long ttlSeconds) {
            calls.add("set " + key + " " + ttlSeconds);
            entries.put(key, value);
        }

        @Override
        public boolean has(String key) {
            return entries.containsKey(key);
        }

        @Override
        public void delete(String key) {
            entries.remove(key);
        }

        @Override
        public void clear() {
            entries.clear();
        }
    }

    static class Recorder implements Logger {
        final List<String> warnings = new CopyOnWriteArrayList<>();

        @Override
        public void debug(String message) {
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
            warnings.add(message);
        }

        @Override
        public void error(String message, Throwable throwable) {
            warnings.add(message);
        }
    }
}
