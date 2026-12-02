package com.commerceai.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;

final class PublicOrderLimit extends OncePerRequestFilter {
    private static final int MAX_BUCKETS = 12_000;
    private final Clock clock;
    private final Map<String, Integer> counts = new HashMap<>();
    private long window = -1;

    PublicOrderLimit() { this(Clock.systemUTC()); }

    PublicOrderLimit(Clock clock) { this.clock = clock; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        boolean read = "GET".equals(request.getMethod());
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/api/public/orders") && !allow(request.getRemoteAddr(), read, path)) {
            response.setStatus(429);
            response.setHeader("Retry-After", "60");
            return;
        }
        chain.doFilter(request, response);
    }

    private synchronized boolean allow(String address, boolean read, String path) {
        long minute = clock.millis() / 60_000;
        if (minute != window) {
            window = minute;
            counts.clear();
        }
        String ip = address + (read ? ":read" : ":write");
        if (!take(ip, read ? 120 : 24)) return false;
        return path.equals("/api/public/orders") || take(ip + ":" + path, read ? 25 : 8);
    }

    private boolean take(String key, int limit) {
        int used = counts.getOrDefault(key, 0);
        if (used >= limit || used == 0 && counts.size() >= MAX_BUCKETS) return false;
        counts.put(key, used + 1);
        return true;
    }
}
