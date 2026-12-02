package com.example.chronos.api.cache;

import com.example.chronos.api.redis.RedisGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Short-TTL cache for the dashboard's status-count queries.
 * <p>
 * Those are GROUP BY scans over {@code job_instances}, which only ever grows, and the UI polls them every few
 * seconds from every open tab. A few seconds of staleness is invisible on a dashboard; the DB load is not.
 * <p>
 * Rules that keep it safe:
 * <ul>
 *   <li>It is never the source of truth: a miss, a Redis error or a corrupt entry all fall back to the loader.</li>
 *   <li>Keys are scoped to the caller (a user, or "all" for admins) so one user can never read another's numbers.
 *       Per-job entries are keyed by job id, so callers must check ownership BEFORE reading them.</li>
 *   <li>Mutations evict the affected keys after commit, so "create a job, then look at the counts" is not stale.
 *       Changes made by the scheduler and workers are not evicted; the TTL bounds how long they take to show.</li>
 * </ul>
 */
@Component
public class AnalyticsCache {

    public static final TypeReference<Map<String, Long>> STATUS_COUNTS = new TypeReference<>() {};

    private static final String PREFIX = "chronos:cache:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final RedisGuard guard;
    private final MeterRegistry meters;
    private final Duration ttl;

    public AnalyticsCache(StringRedisTemplate redis, ObjectMapper mapper, RedisGuard guard, MeterRegistry meters,
                          @Value("${chronos.cache.analytics-ttl-seconds:10}") long ttlSeconds) {
        this.redis = redis;
        this.mapper = mapper;
        this.guard = guard;
        this.meters = meters;
        this.ttl = Duration.ofSeconds(Math.max(0, ttlSeconds));
    }

    /** "all" for admins, otherwise one scope per user. */
    public static String scopeOf(String username, boolean admin) {
        return admin ? "all" : "u:" + username;
    }

    public static String jobCountsKey(String scope) {
        return PREFIX + "job-status:" + scope;
    }

    public static String instanceCountsKey(String scope) {
        return PREFIX + "instance-status:" + scope;
    }

    public static String jobInstanceCountsKey(long jobId) {
        return PREFIX + "job-instance-status:" + jobId;
    }

    /** Returns the cached value for {@code key}, or runs {@code loader} and caches its result for the TTL. */
    public <T> T get(String key, TypeReference<T> type, Supplier<T> loader) {
        if (ttl.isZero()) {
            return loader.get();
        }

        Optional<String> cached = guard.call(() -> redis.opsForValue().get(key));
        if (cached.isPresent()) {
            try {
                T value = mapper.readValue(cached.get(), type);
                countOutcome("hit");
                return value;
            } catch (JsonProcessingException e) {
                // A corrupt or old-format entry is just a miss; it gets overwritten below.
            }
        }

        countOutcome("miss");
        T value = loader.get();
        String json = toJson(value);
        if (json != null) {
            guard.call(() -> {
                redis.opsForValue().set(key, json, ttl);
                return Boolean.TRUE;
            });
        }
        return value;
    }

    public void evict(String... keys) {
        if (keys.length == 0) {
            return;
        }
        guard.call(() -> redis.delete(List.of(keys)));
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null; // serialization problem is ours, not Redis's: skip caching, don't trip the guard
        }
    }

    private void countOutcome(String outcome) {
        meters.counter("chronos.cache", "name", "analytics", "outcome", outcome).increment();
    }
}
