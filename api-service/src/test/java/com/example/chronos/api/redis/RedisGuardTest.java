package com.example.chronos.api.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.chronos.api.TestClock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RedisGuardTest {

    private final TestClock clock = new TestClock();
    private final RedisGuard guard = new RedisGuard(clock, 10);

    @Test
    void passesResultsThroughWhileHealthy() {
        assertEquals(Optional.of("x"), guard.call(() -> "x"));
        assertFalse(guard.isOpen());
    }

    @Test
    void nullResultIsEmptyButIsNotAFailure() {
        assertTrue(guard.call(() -> null).isEmpty());
        assertFalse(guard.isOpen());
    }

    @Test
    void failureIsSwallowedAndOpensTheGuard() {
        Optional<Object> result = guard.call(() -> {
            throw new IllegalStateException("redis down");
        });
        assertTrue(result.isEmpty());
        assertTrue(guard.isOpen());
    }

    @Test
    void skipsRedisDuringCooldownThenTriesAgain() {
        AtomicInteger calls = new AtomicInteger();
        guard.call(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("redis down");
        });
        assertEquals(1, calls.get());

        // During the cooldown the operation must not even be attempted: that is what saves every request
        // from waiting out the connect/command timeout while Redis is down.
        guard.call(() -> {
            calls.incrementAndGet();
            return "x";
        });
        assertEquals(1, calls.get());

        clock.advance(Duration.ofSeconds(11));
        assertEquals(Optional.of("x"), guard.call(() -> {
            calls.incrementAndGet();
            return "x";
        }));
        assertEquals(2, calls.get());
        assertFalse(guard.isOpen());
    }
}
