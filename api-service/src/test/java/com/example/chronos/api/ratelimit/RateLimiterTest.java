package com.example.chronos.api.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.chronos.api.TestClock;
import com.example.chronos.api.ratelimit.RateLimiter.Decision;
import com.example.chronos.api.ratelimit.RateLimiter.Scope;
import com.example.chronos.api.redis.RedisGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    private final FakeCounterStore store = new FakeCounterStore();
    private final RedisGuard guard = new RedisGuard(new TestClock(), 10);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RateLimiter limiter = new RateLimiter(store, guard, meters, true);

    @Test
    void allowsUpToTheLimitThenRejectsWithRetryAfter() {
        for (int used = 1; used <= 3; used++) {
            Decision d = limiter.check(Scope.READ, "alice", 3);
            assertTrue(d.allowed());
            assertEquals(3 - used, d.remaining());
            assertFalse(d.degraded());
        }
        Decision rejected = limiter.check(Scope.READ, "alice", 3);
        assertFalse(rejected.allowed());
        assertEquals(0, rejected.remaining());
        assertEquals(42, rejected.retryAfterSeconds()); // taken from the key's remaining TTL, rounded up
        assertEquals(1.0, meters.get("chronos.ratelimit").tag("outcome", "rejected").counter().count());
    }

    @Test
    void scopesAndIdsHaveSeparateBuckets() {
        assertTrue(limiter.check(Scope.LOGIN, "10.0.0.1", 1).allowed());
        assertFalse(limiter.check(Scope.LOGIN, "10.0.0.1", 1).allowed());

        assertTrue(limiter.check(Scope.LOGIN, "10.0.0.2", 1).allowed(), "another client has its own bucket");
        assertTrue(limiter.check(Scope.REGISTER, "10.0.0.1", 1).allowed(), "another scope has its own bucket");
    }

    @Test
    void failsOpenWhenRedisIsDown() {
        store.failing = true;
        Decision d = limiter.check(Scope.LOGIN, "10.0.0.1", 1);
        assertTrue(d.allowed());
        assertTrue(d.degraded());
        assertEquals(1.0, meters.get("chronos.ratelimit").tag("outcome", "bypassed").counter().count());
    }

    @Test
    void canFailClosedInstead() {
        RateLimiter strict = new RateLimiter(store, guard, meters, false);
        store.failing = true;
        Decision d = strict.check(Scope.LOGIN, "10.0.0.1", 1);
        assertFalse(d.allowed());
        assertTrue(d.degraded());
        assertEquals(guard.cooldownSeconds(), d.retryAfterSeconds());
    }

    @Test
    void recoversOnceRedisIsBack() {
        TestClock clock = new TestClock();
        RedisGuard g = new RedisGuard(clock, 10);
        RateLimiter l = new RateLimiter(store, g, meters, true);

        store.failing = true;
        assertTrue(l.check(Scope.READ, "alice", 1).degraded());

        store.failing = false;
        assertTrue(l.check(Scope.READ, "alice", 1).degraded(), "still bypassing during the cooldown");

        clock.advance(java.time.Duration.ofSeconds(11));
        Decision d = l.check(Scope.READ, "alice", 1);
        assertFalse(d.degraded());
        assertTrue(d.allowed());
    }
}
