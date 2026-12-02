package com.example.chronos.api.redis;

import java.time.Clock;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Wraps every Redis call so that Redis being down can never take the API down with it.
 * <p>
 * Redis here only holds rate-limit counters and a short-lived cache, never a source of truth, so the right
 * failure mode is "carry on without it". Two things make that work:
 * <ul>
 *   <li>any runtime failure is swallowed and reported as {@link Optional#empty()};</li>
 *   <li>after a failure the guard stays <em>open</em> for a cooldown, so the next requests skip Redis
 *       immediately instead of each paying the connect/command timeout.</li>
 * </ul>
 * An empty result means "no answer" (error, cooldown or a null value); callers must treat all three alike.
 */
@Component
@Slf4j
public class RedisGuard {

    private final Clock clock;
    private final long cooldownMillis;
    private volatile long openUntilMillis;

    public RedisGuard(Clock clock, @Value("${chronos.redis.cooldown-seconds:10}") long cooldownSeconds) {
        this.clock = clock;
        this.cooldownMillis = Math.max(1, cooldownSeconds) * 1000;
    }

    /** True while Redis is being bypassed after a recent failure. */
    public boolean isOpen() {
        return clock.millis() < openUntilMillis;
    }

    public long cooldownSeconds() {
        return cooldownMillis / 1000;
    }

    public <T> Optional<T> call(Supplier<T> operation) {
        if (isOpen()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(operation.get());
        } catch (RuntimeException e) {
            long now = clock.millis();
            boolean firstFailure = now >= openUntilMillis;
            openUntilMillis = now + cooldownMillis;
            if (firstFailure) {
                log.warn("Redis call failed; bypassing Redis for {}s: {}", cooldownSeconds(), e.toString());
            }
            return Optional.empty();
        }
    }
}
