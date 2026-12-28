package com.zenmanage.sdk.flags;

import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.config.NullLogger;
import com.zenmanage.sdk.errors.FetchRulesException;
import com.zenmanage.sdk.flags.RulesFixtures.FakeApi;
import com.zenmanage.sdk.rules.RuleEngine;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Many threads evaluate, refresh and are interrupted at random, while the API fails at random. */
class FlagManagerStressTest {
    private static final int THREADS = 24;
    private static final long DURATION = TimeUnit.SECONDS.toNanos(3);

    /** The time runs a thousand times as fast, so the TTL and the wait of ten seconds take ten milliseconds. */
    private static final int SPEED = 1000;
    private static final int TTL = 10;

    private final Queue<String> problems = new ConcurrentLinkedQueue<>();
    private final AtomicInteger loading = new AtomicInteger();
    /** The newest version that some evaluation has served. */
    private final AtomicInteger served = new AtomicInteger();
    private final AtomicInteger refreshed = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private final AtomicInteger interrupted = new AtomicInteger();

    @Test
    void loadsTakeTurnsAndRulesNeverGoBack() throws InterruptedException {
        FakeApi api = new FakeApi();
        api.answer = number -> {
            if (loading.incrementAndGet() > 1) {
                problems.add("two loads at a time");
            }
            try {
                Thread.sleep(0, ThreadLocalRandom.current().nextInt(500_000));
                if (ThreadLocalRandom.current().nextInt(3) == 0) {
                    throw new FetchRulesException("the API is down", 503);
                }
                if (ThreadLocalRandom.current().nextInt(50) == 0) {
                    throw new StackOverflowError("a test");
                }
                return RulesFixtures.rules(String.valueOf(number));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                interrupted.incrementAndGet();
                throw new FetchRulesException("Interrupted while fetching rules", exception);
            } finally {
                loading.decrementAndGet();
            }
        };
        long start = System.nanoTime();
        AtomicLong wall = new AtomicLong(System.currentTimeMillis());
        Clock clock = new RulesFixtures.FakeTime() {
            @Override
            public Instant instant() {
                // Never the same twice, so that a request is never as old as the one before it.
                return Instant.ofEpochMilli(wall.incrementAndGet());
            }
        };
        FlagManager manager = new FlagManager(api, new InMemoryCache(), new RuleEngine(), TTL, new NullLogger(),
            () -> start + (System.nanoTime() - start) * SPEED, clock);

        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            Thread thread = new Thread(() -> work(manager, api, stop));
            thread.setDaemon(true);
            thread.start();
            threads.add(thread);
        }
        while (System.nanoTime() - start < DURATION) {
            Thread.sleep(1);
            threads.get(ThreadLocalRandom.current().nextInt(THREADS)).interrupt();
        }
        stop.set(true);
        for (Thread thread : threads) {
            thread.join(5000);
            assertFalse(thread.isAlive(), () -> "a thread hangs at " + List.of(thread.getStackTrace()));
        }

        assertEquals(List.of(), problems.stream().distinct().limit(10).toList());
        assertTrue(refreshed.get() > 20 && failed.get() > 20 && interrupted.get() > 5 && api.requests.get() > 100,
            "too little happened: " + refreshed + " " + failed + " " + interrupted + " " + api.requests);
    }

    private void work(FlagManager manager, FakeApi api, AtomicBoolean stop) {
        while (!stop.get()) {
            try {
                if (ThreadLocalRandom.current().nextInt(200) == 0) {
                    refresh(manager, api);
                } else {
                    evaluate(manager);
                }
            } catch (StackOverflowError expected) {
                failed.incrementAndGet();
            } catch (RuntimeException | Error unexpected) {
                problems.add(unexpected.toString());
            }
            if (ThreadLocalRandom.current().nextInt(4) == 0) {
                Thread.interrupted();
            }
        }
    }

    private void evaluate(FlagManager manager) {
        int before = served.get();
        int version = Integer.parseInt(manager.single("flag", "0").asString());
        if (version < before) {
            problems.add("rules went back");
        }
        served.accumulateAndGet(version, Math::max);
    }

    private void refresh(FlagManager manager, FakeApi api) {
        int before = api.requests.get();
        try {
            manager.refreshRules();
        } catch (FetchRulesException exception) {
            failed.incrementAndGet();
            return;
        }
        refreshed.incrementAndGet();
        int version = Integer.parseInt(manager.single("flag", "0").asString());
        if (version <= before) {
            problems.add("a refresh succeeded with rules from before it");
        }
        served.accumulateAndGet(version, Math::max);
    }
}
