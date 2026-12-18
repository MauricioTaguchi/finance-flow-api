package com.financeflow.security;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.LongSupplier;

import static org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern;

final class AccountRequestLimitFilter extends OncePerRequestFilter {
    private static final RequestMatcher MANAGEMENT = pathPattern("/actuator/**");

    @ConfigurationProperties("app.limits")
    record Limits(@DefaultValue("300") int requests, @DefaultValue("60") int seconds,
                  @DefaultValue("10000") int accounts) {
        Limits {
            if (requests < 1 || seconds < 1 || accounts < 1) {
                throw new IllegalArgumentException("Request limits must be positive.");
            }
        }
    }

    private static final class Window {
        final long start;
        int requests;

        Window(long start) { this.start = start; }
    }

    record Rejection(String limit, long seconds) {}

    private final LinkedHashMap<UUID, Window> windows = new LinkedHashMap<>();
    private final Limits limits;
    private final long duration;
    private final MeterRegistry metrics;
    private final LongSupplier clock;

    AccountRequestLimitFilter(Limits limits, MeterRegistry metrics, LongSupplier clock) {
        this.limits = limits;
        this.duration = Duration.ofSeconds(limits.seconds()).toNanos();
        this.metrics = metrics;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return MANAGEMENT.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedPrincipal principal) {
            var rejection = acquire(principal.id());
            if (rejection != null) {
                metrics.counter("api.requests.rejected", "limit", rejection.limit()).increment();
                response.setStatus(429);
                response.setHeader("Retry-After", Long.toString(rejection.seconds()));
                response.setHeader("Cache-Control", "no-store");
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"error\":\"Limite de requisições atingido. Tente novamente mais tarde.\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    // Each account's window starts at its first admitted request. Insertion order
    // is also expiry order. Never evict an active account to make room for another.
    synchronized Rejection acquire(UUID account) {
        long now = clock.getAsLong();
        var oldest = windows.values().iterator();
        while (oldest.hasNext()) {
            var window = oldest.next();
            if (now - window.start < duration) break;
            oldest.remove();
        }

        var window = windows.get(account);
        if (window == null) {
            if (windows.size() >= limits.accounts()) {
                return reject("capacity", windows.values().iterator().next(), now);
            }
            window = new Window(now);
            windows.put(account, window);
        }
        if (window.requests >= limits.requests()) return reject("account", window, now);
        window.requests++;
        return null;
    }

    private Rejection reject(String limit, Window window, long now) {
        long remaining = duration - (now - window.start);
        return new Rejection(limit, 1 + (remaining - 1) / 1_000_000_000L);
    }
}
