package com.example.chronos.api.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.chronos.api.TestClock;
import com.example.chronos.api.redis.RedisGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitFilterTest {

    private record Result(MockHttpServletResponse response, boolean passedThrough) {
        int status() {
            return response.getStatus();
        }
    }

    private final FakeCounterStore store = new FakeCounterStore();
    private final RedisGuard guard = new RedisGuard(new TestClock(), 10);
    private final RateLimiter limiter = new RateLimiter(store, guard, new SimpleMeterRegistry(), true);
    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();

    // Small limits so each test stays short: login 2, register 1, trigger 2, write 3, read 4 (per minute).
    private final RateLimitFilter filter = new RateLimitFilter(limiter, mapper, true, 2, 1, 2, 3, 4);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    private static void loginAs(String user) {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }

    private Result call(String method, String uri) throws Exception {
        return call(method, uri, "10.0.0.1");
    }

    private Result call(String method, String uri, String remoteAddr) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr(remoteAddr);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        return new Result(res, chain.getRequest() != null);
    }

    @Test
    void loginIsLimitedPerClientIpAndRejectedInTheApiErrorShape() throws Exception {
        assertTrue(call("POST", "/api/auth/login").passedThrough());
        assertTrue(call("POST", "/api/auth/login").passedThrough());

        Result blocked = call("POST", "/api/auth/login");
        assertEquals(429, blocked.status());
        assertFalse(blocked.passedThrough());
        assertEquals("42", blocked.response().getHeader("Retry-After"));
        assertTrue(blocked.response().getContentType().startsWith("application/json"));
        String body = blocked.response().getContentAsString();
        assertTrue(body.contains("\"status\":429"), body);
        assertTrue(body.contains("Too many requests"), body);

        assertTrue(call("POST", "/api/auth/login", "10.0.0.2").passedThrough(), "a different client is unaffected");
    }

    @Test
    void forgedForwardedForHeaderCannotPickAnotherBucket() throws Exception {
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("10.0.0.1");
            req.addHeader("X-Forwarded-For", "203.0.113." + i);
            filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
        }
        MockHttpServletRequest third = new MockHttpServletRequest("POST", "/api/auth/login");
        third.setRemoteAddr("10.0.0.1");
        third.addHeader("X-Forwarded-For", "203.0.113.99");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(third, res, new MockFilterChain());
        assertEquals(429, res.getStatus());
    }

    @Test
    void registerHasItsOwnTighterLimit() throws Exception {
        assertTrue(call("POST", "/api/auth/register").passedThrough());
        assertEquals(429, call("POST", "/api/auth/register").status());
    }

    @Test
    void authenticatedReadsAreLimitedPerUser() throws Exception {
        loginAs("alice");
        for (int i = 0; i < 4; i++) {
            assertTrue(call("GET", "/api/jobs").passedThrough());
        }
        assertEquals(429, call("GET", "/api/jobs").status());

        loginAs("bob");
        assertTrue(call("GET", "/api/jobs").passedThrough(), "bob has his own bucket");
    }

    @Test
    void allowedResponsesCarryRateLimitHeaders() throws Exception {
        loginAs("alice");
        Result first = call("GET", "/api/jobs");
        assertEquals("4", first.response().getHeader("X-RateLimit-Limit"));
        assertEquals("3", first.response().getHeader("X-RateLimit-Remaining"));
    }

    @Test
    void runTriggeringCallsHaveATighterBucketThanOtherWrites() throws Exception {
        loginAs("alice");
        assertTrue(call("POST", "/api/jobs/5/trigger").passedThrough());
        assertTrue(call("POST", "/api/jobs/instances/9/retry").passedThrough(), "retry shares the trigger bucket");
        assertEquals(429, call("POST", "/api/jobs/5/trigger").status());

        // Plain writes are a separate, looser bucket, so creating jobs still works.
        assertTrue(call("POST", "/api/jobs").passedThrough());
        assertTrue(call("PUT", "/api/jobs/5").passedThrough());
        assertTrue(call("DELETE", "/api/jobs/5").passedThrough());
        assertEquals(429, call("POST", "/api/jobs").status());
    }

    @Test
    void unauthenticatedRequestsToProtectedPathsPassThroughForTheSecurityChainToReject() throws Exception {
        for (int i = 0; i < 10; i++) {
            assertTrue(call("GET", "/api/jobs").passedThrough());
        }
        assertTrue(store.counts.isEmpty(), "no counter is created for anonymous callers");
    }

    @Test
    void actuatorAndCorsPreflightAreNeverLimited() throws Exception {
        loginAs("alice");
        for (int i = 0; i < 10; i++) {
            assertTrue(call("GET", "/actuator/health").passedThrough());
            assertTrue(call("OPTIONS", "/api/jobs").passedThrough());
        }
        assertTrue(store.counts.isEmpty());
    }

    @Test
    void redisOutageLetsRequestsThroughWithoutLimitHeaders() throws Exception {
        store.failing = true;
        for (int i = 0; i < 5; i++) {
            Result r = call("POST", "/api/auth/login");
            assertTrue(r.passedThrough());
            assertNull(r.response().getHeader("X-RateLimit-Limit"));
        }
    }

    @Test
    void canBeSwitchedOff() throws Exception {
        RateLimitFilter off = new RateLimitFilter(limiter, mapper, false, 1, 1, 1, 1, 1);
        for (int i = 0; i < 5; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            MockFilterChain chain = new MockFilterChain();
            off.doFilter(req, new MockHttpServletResponse(), chain);
            assertNotNull(chain.getRequest());
        }
        assertTrue(store.counts.isEmpty());
    }
}
