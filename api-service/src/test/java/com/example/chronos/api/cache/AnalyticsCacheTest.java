package com.example.chronos.api.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.chronos.api.TestClock;
import com.example.chronos.api.redis.RedisGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@SuppressWarnings("unchecked")
class AnalyticsCacheTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final RedisGuard guard = new RedisGuard(new TestClock(), 10);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AnalyticsCache cache = new AnalyticsCache(redis, new ObjectMapper(), guard, meters, 10);
    private final AtomicInteger loads = new AtomicInteger();

    @BeforeEach
    void stubOps() {
        when(redis.opsForValue()).thenReturn(ops);
    }

    private Map<String, Long> load(Map<String, Long> value) {
        loads.incrementAndGet();
        return value;
    }

    @Test
    void missRunsTheLoaderAndStoresTheResultWithTheTtl() {
        when(ops.get("k")).thenReturn(null);

        Map<String, Long> result = cache.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of("PENDING", 2L)));

        assertEquals(Map.of("PENDING", 2L), result);
        assertEquals(1, loads.get());
        verify(ops).set("k", "{\"PENDING\":2}", Duration.ofSeconds(10));
        assertEquals(1.0, meters.get("chronos.cache").tag("outcome", "miss").counter().count());
    }

    @Test
    void hitSkipsTheLoader() {
        when(ops.get("k")).thenReturn("{\"SUCCESS\":7}");

        Map<String, Long> result = cache.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of()));

        assertEquals(Map.of("SUCCESS", 7L), result);
        assertEquals(0, loads.get());
        verify(ops, never()).set(anyString(), anyString(), any(Duration.class));
        assertEquals(1.0, meters.get("chronos.cache").tag("outcome", "hit").counter().count());
    }

    @Test
    void corruptEntryIsTreatedAsAMissAndOverwritten() {
        when(ops.get("k")).thenReturn("not json{");

        Map<String, Long> result = cache.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of("FAILED", 1L)));

        assertEquals(Map.of("FAILED", 1L), result);
        assertEquals(1, loads.get());
        verify(ops).set("k", "{\"FAILED\":1}", Duration.ofSeconds(10));
    }

    @Test
    void redisFailureFallsBackToTheLoaderAndThenStopsTouchingRedis() {
        when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        Map<String, Long> first = cache.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of("A", 1L)));
        Map<String, Long> second = cache.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of("A", 2L)));

        assertEquals(Map.of("A", 1L), first);
        assertEquals(Map.of("A", 2L), second);
        assertEquals(2, loads.get(), "every call still gets an answer from the database");
        verify(ops, times(1)).get(anyString()); // second call hit the guard's cooldown, not Redis
        verify(ops, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void ttlOfZeroDisablesTheCacheEntirely() {
        StringRedisTemplate untouched = mock(StringRedisTemplate.class);
        AnalyticsCache disabled = new AnalyticsCache(untouched, new ObjectMapper(), guard, meters, 0);

        Map<String, Long> result = disabled.get("k", AnalyticsCache.STATUS_COUNTS, () -> load(Map.of("A", 1L)));

        assertEquals(Map.of("A", 1L), result);
        verifyNoInteractions(untouched);
    }

    @Test
    void evictDeletesTheGivenKeys() {
        cache.evict("a", "b");
        verify(redis).delete(List.of("a", "b"));
    }

    @Test
    void keysAreScopedSoUsersNeverShareEntries() {
        String alice = AnalyticsCache.jobCountsKey(AnalyticsCache.scopeOf("alice", false));
        String bob = AnalyticsCache.jobCountsKey(AnalyticsCache.scopeOf("bob", false));
        String admin = AnalyticsCache.jobCountsKey(AnalyticsCache.scopeOf("alice", true));
        String userNamedAll = AnalyticsCache.jobCountsKey(AnalyticsCache.scopeOf("all", false));

        assertNotEquals(alice, bob);
        assertNotEquals(alice, admin);
        assertNotEquals(admin, userNamedAll, "a user who happens to be called 'all' must not read the admin view");
        assertNotEquals(AnalyticsCache.jobCountsKey("all"), AnalyticsCache.instanceCountsKey("all"));
    }
}
