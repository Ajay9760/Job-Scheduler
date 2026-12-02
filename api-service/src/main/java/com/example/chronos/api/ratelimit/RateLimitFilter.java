package com.example.chronos.api.ratelimit;

import com.example.chronos.api.dto.Dtos.ErrorResponse;
import com.example.chronos.api.ratelimit.RateLimiter.Decision;
import com.example.chronos.api.ratelimit.RateLimiter.Scope;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-minute request limits backed by Redis, so the limit holds across all API replicas.
 * <ul>
 *   <li>Login and register are limited per client IP (they run before anyone is authenticated). Login is the
 *       brute-force target and every attempt costs a bcrypt hash, so it is also a cheap way to burn CPU.</li>
 *   <li>Everything else under /api is limited per authenticated user: a tight bucket for run-triggering calls
 *       (each one writes rows and causes an outbound HTTP call), a medium one for other writes, a loose one for reads.</li>
 * </ul>
 * Must run AFTER the JWT filter (see SecurityConfig) so the authenticated user is known.
 * <p>
 * The client IP is {@code getRemoteAddr()} on purpose. Parsing X-Forwarded-For here would let any caller pick their
 * own bucket by sending the header. Behind a trusted proxy or load balancer, set
 * {@code server.forward-headers-strategy=framework} so the container resolves the real address.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Pattern TRIGGER_PATH =
            Pattern.compile("^/api/jobs/(?:[^/]+/trigger|instances/[^/]+/retry)$");

    private final RateLimiter limiter;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final Map<Scope, Integer> limits = new EnumMap<>(Scope.class);

    public RateLimitFilter(RateLimiter limiter, ObjectMapper mapper,
                           @Value("${chronos.ratelimit.enabled:true}") boolean enabled,
                           @Value("${chronos.ratelimit.login-per-minute:10}") int login,
                           @Value("${chronos.ratelimit.register-per-minute:5}") int register,
                           @Value("${chronos.ratelimit.trigger-per-minute:30}") int trigger,
                           @Value("${chronos.ratelimit.write-per-minute:120}") int write,
                           @Value("${chronos.ratelimit.read-per-minute:600}") int read) {
        this.limiter = limiter;
        this.mapper = mapper;
        this.enabled = enabled;
        limits.put(Scope.LOGIN, login);
        limits.put(Scope.REGISTER, register);
        limits.put(Scope.TRIGGER, trigger);
        limits.put(Scope.WRITE, write);
        limits.put(Scope.READ, read);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Actuator (health probes, Prometheus) and CORS preflights are never limited.
        return !enabled || !request.getRequestURI().startsWith("/api/") || "OPTIONS".equals(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String method = req.getMethod();
        String path = req.getRequestURI();

        Scope scope;
        String id;
        if ("POST".equals(method) && path.equals("/api/auth/login")) {
            scope = Scope.LOGIN;
            id = req.getRemoteAddr();
        } else if ("POST".equals(method) && path.equals("/api/auth/register")) {
            scope = Scope.REGISTER;
            id = req.getRemoteAddr();
        } else {
            String user = authenticatedUser();
            if (user == null) {
                chain.doFilter(req, res); // unauthenticated: the security chain answers 401, nothing to protect per user
                return;
            }
            id = user;
            if ("POST".equals(method) && TRIGGER_PATH.matcher(path).matches()) {
                scope = Scope.TRIGGER;
            } else if ("POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method)) {
                scope = Scope.WRITE;
            } else {
                scope = Scope.READ;
            }
        }

        Decision d = limiter.check(scope, id, limits.get(scope));
        if (d.allowed()) {
            if (!d.degraded()) {
                res.setHeader("X-RateLimit-Limit", String.valueOf(d.limit()));
                res.setHeader("X-RateLimit-Remaining", String.valueOf(d.remaining()));
            }
            chain.doFilter(req, res);
            return;
        }
        reject(res, d);
    }

    private static String authenticatedUser() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated() || a instanceof AnonymousAuthenticationToken) {
            return null;
        }
        return a.getName();
    }

    private void reject(HttpServletResponse res, Decision d) throws IOException {
        res.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        res.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(d.retryAfterSeconds()));
        res.setHeader("X-RateLimit-Limit", String.valueOf(d.limit()));
        res.setHeader("X-RateLimit-Remaining", "0");
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        // Same JSON shape as every other error from this API (see GlobalExceptionHandler).
        mapper.writeValue(res.getOutputStream(), new ErrorResponse(Instant.now(), HttpStatus.TOO_MANY_REQUESTS.value(),
                HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase(),
                "Too many requests; retry in " + d.retryAfterSeconds() + "s", null));
    }
}
