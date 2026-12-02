package com.example.chronos.api.ratelimit;

import java.time.Duration;

/** Shared counters with a time window. The only implementation is Redis; the interface keeps the limiter unit-testable. */
public interface CounterStore {

    /**
     * Atomically adds one to the counter for {@code key}. The first increment starts a window of the given
     * length, after which the key disappears and counting starts over.
     *
     * @return the counter value after the increment
     */
    long increment(String key, Duration window);

    /** Milliseconds until the key's window ends, or a value &lt;= 0 if unknown. */
    long ttlMillis(String key);
}
