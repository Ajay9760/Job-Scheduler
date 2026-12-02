package com.example.chronos.api.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.chronos.api.TestClock;
import com.example.chronos.api.ratelimit.RateLimiter.Scope;
import com.example.chronos.api.redis.RedisGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real Lua script against a real Redis. The point is the property a mock cannot show: the limit holds
 * exactly when many threads hit it at once. Skipped automatically when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisCounterStoreIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;
    private static RedisCounterStore store;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        store = new RedisCounterStore(template);
    }

    @AfterAll
    static void disconnect() {
        if (factory != null) {
            factory.destroy();
        }
    }

    private static String uniqueKey() {
        return "test:" + UUID.randomUUID();
    }

    @Test
    void incrementIsAtomicAcrossThreads() throws Exception {
        String key = uniqueKey();
        int threads = 32;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Set<Long> seen = ConcurrentHashMap.newKeySet();
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        seen.add(store.increment(key, Duration.ofSeconds(30)));
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            // Every increment must have observed a distinct value: no lost or duplicated updates.
            assertEquals(threads * perThread, seen.size());
            assertEquals(String.valueOf(threads * perThread), template.opsForValue().get(key));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void firstIncrementStartsTheWindow() {
        String key = uniqueKey();
        assertEquals(1, store.increment(key, Duration.ofSeconds(5)));
        long ttl = store.ttlMillis(key);
        assertTrue(ttl > 0 && ttl <= 5000, "ttl was " + ttl);
        assertEquals(2, store.increment(key, Duration.ofSeconds(5)));
    }

    @Test
    void countingStartsOverAfterTheWindowEnds() throws Exception {
        String key = uniqueKey();
        assertEquals(1, store.increment(key, Duration.ofSeconds(1)));
        assertEquals(2, store.increment(key, Duration.ofSeconds(1)));
        Thread.sleep(1500);
        assertEquals(1, store.increment(key, Duration.ofSeconds(1)));
    }

    @Test
    void aCounterThatLostItsExpiryIsRepairedInsteadOfBlockingForever() {
        String key = uniqueKey();
        template.opsForValue().set(key, "5"); // a key with no TTL, e.g. left by a crash between INCR and EXPIRE
        assertEquals(6, store.increment(key, Duration.ofSeconds(5)));
        assertTrue(store.ttlMillis(key) > 0);
    }

    @Test
    void limiterAllowsExactlyTheLimitUnderConcurrency() throws Exception {
        RateLimiter limiter = new RateLimiter(store, new RedisGuard(new TestClock(), 10),
                new SimpleMeterRegistry(), true);
        String client = "client-" + UUID.randomUUID();
        int limit = 20;
        int attempts = 100;

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                tasks.add(() -> limiter.check(Scope.LOGIN, client, limit).allowed());
            }
            int allowed = 0;
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                if (f.get()) {
                    allowed++;
                }
            }
            assertEquals(limit, allowed);
        } finally {
            pool.shutdownNow();
        }
    }
}
