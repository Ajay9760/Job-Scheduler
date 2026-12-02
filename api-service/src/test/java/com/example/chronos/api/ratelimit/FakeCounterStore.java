package com.example.chronos.api.ratelimit;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** In-memory stand-in for Redis. Does not simulate window expiry; tests that need real expiry use Redis itself. */
class FakeCounterStore implements CounterStore {

    final Map<String, Long> counts = new HashMap<>();
    boolean failing;

    @Override
    public long increment(String key, Duration window) {
        if (failing) {
            throw new IllegalStateException("redis down");
        }
        return counts.merge(key, 1L, Long::sum);
    }

    @Override
    public long ttlMillis(String key) {
        return 42_000;
    }
}
