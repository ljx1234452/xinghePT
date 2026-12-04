package com.commerceai.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

public final class PublicOrderLimit extends OncePerRequestFilter {
    public static final String LOOKUP_PATH = "/api/public/orders/lookup";
    private static final PathPatternRequestMatcher LOOKUP =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, LOOKUP_PATH);
    private static final int MAX_BUCKETS = 12_000;
    private final Clock clock;
    private final MinuteBuckets orders = new MinuteBuckets();
    private final MinuteBuckets lookupIps = new MinuteBuckets();

    PublicOrderLimit() { this(Clock.systemUTC()); }

    PublicOrderLimit(Clock clock) { this.clock = clock; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        boolean read = "GET".equals(request.getMethod());
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        // Use the servlet container's client address, as login limiting does.
        // Never resolve client-supplied Forwarded or X-Forwarded-For headers here.
        String address = request.getRemoteAddr();
        if (LOOKUP.matches(request)) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            if (!lookupIps.take(clock.millis() / 60_000, address, 10)) {
                reject(response);
                return;
            }
        } else if (path.startsWith("/api/public/orders") && !allow(address, read, path)) {
            reject(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private synchronized boolean allow(String address, boolean read, String path) {
        long minute = clock.millis() / 60_000;
        String ip = address + (read ? ":read" : ":write");
        if (!orders.take(minute, ip, read ? 120 : 24)) return false;
        return path.equals("/api/public/orders") || orders.take(minute, ip + ":" + path, read ? 25 : 8);
    }

    private static void reject(HttpServletResponse response) {
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, "60");
    }

    /** Reserve before querying so parallel guesses cannot bypass the per-order budget. */
    public static final class LookupFailures {
        private final Clock clock;
        private final MinuteBuckets buckets = new MinuteBuckets();

        public LookupFailures() { this(Clock.systemUTC()); }

        LookupFailures(Clock clock) { this.clock = clock; }

        public long reserve(String orderNumber) {
            long minute = clock.millis() / 60_000;
            return buckets.take(minute, orderNumber, 5) ? minute : -1;
        }

        public void releaseSuccessful(String orderNumber, long minute) {
            buckets.release(minute, orderNumber);
        }
    }

    private static final class MinuteBuckets {
        private final Map<String, Integer> counts = new HashMap<>();
        private long window = -1;

        synchronized boolean take(long minute, String key, int limit) {
            if (minute > window) {
                window = minute;
                counts.clear();
            }
            int used = counts.getOrDefault(key, 0);
            if (minute < window || used >= limit || used == 0 && counts.size() >= MAX_BUCKETS) return false;
            counts.put(key, used + 1);
            return true;
        }

        synchronized void release(long minute, String key) {
            if (minute == window) counts.computeIfPresent(key, (ignored, used) -> used == 1 ? null : used - 1);
        }
    }
}
