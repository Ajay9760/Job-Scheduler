package com.example.chronos.api.ratelimit;

import com.example.chronos.api.redis.RedisGuard;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fixed-window counter limiter: at most {@code limit} hits per key per minute.
 * <p>
 * Trade-off, stated plainly: a fixed window allows a burst of up to 2x the limit across a window boundary
 * (the end of one minute plus the start of the next). That is fine for abuse protection; if you needed strict
 * smoothing you would use a sliding window or token bucket instead.
 */
@Component
public class RateLimiter {

    public enum Scope { LOGIN, REGISTER, TRIGGER, WRITE, READ }

    /**
     * @param degraded true when Redis could not be consulted, so the numbers are placeholders
     */
    public record Decision(boolean allowed, int limit, long remaining, long retryAfterSeconds, boolean degraded) {}

    static final Duration WINDOW = Duration.ofMinutes(1);

    private final CounterStore store;
    private final RedisGuard guard;
    private final MeterRegistry meters;
    private final boolean failOpen;

    public RateLimiter(CounterStore store, RedisGuard guard, MeterRegistry meters,
                       @Value("${chronos.ratelimit.fail-open:true}") boolean failOpen) {
        this.store = store;
        this.guard = guard;
        this.meters = meters;
        this.failOpen = failOpen;
    }

    /** Counts one hit for {@code id} (a user name or client IP) in {@code scope} and says whether it may proceed. */
    public Decision check(Scope scope, String id, int limit) {
        String key = "chronos:rl:" + scope.name().toLowerCase(Locale.ROOT) + ":" + id;

        Optional<Long> count = guard.call(() -> store.increment(key, WINDOW));
        if (count.isEmpty()) {
            // Redis is down or being bypassed. Default is fail-open: a cache outage must not become an API outage.
            countOutcome(scope, failOpen ? "bypassed" : "denied");
            return failOpen
                    ? new Decision(true, limit, limit, 0, true)
                    : new Decision(false, limit, 0, guard.cooldownSeconds(), true);
        }

        long used = count.get();
        if (used <= limit) {
            countOutcome(scope, "allowed");
            return new Decision(true, limit, limit - used, 0, false);
        }

        long ttlMillis = guard.call(() -> store.ttlMillis(key)).orElse(-1L);
        long window = ttlMillis > 0 ? ttlMillis : WINDOW.toMillis();
        countOutcome(scope, "rejected");
        return new Decision(false, limit, 0, Math.max(1, (window + 999) / 1000), false);
    }

    private void countOutcome(Scope scope, String outcome) {
        meters.counter("chronos.ratelimit", "scope", scope.name().toLowerCase(Locale.ROOT), "outcome", outcome).increment();
    }
}
