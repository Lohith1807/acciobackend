package com.tomato.delivery.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Bounded token-bucket rate limiter per client IP.
 * Caps total tracked IP buckets to prevent memory exhaustion during IP-flood events.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    static final int MAX_TRACKED_BUCKETS = 10_000;
    private static final long STALE_BUCKET_NANOS = TimeUnit.MINUTES.toNanos(5);

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(AppProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.rateLimit().enabled()) {
            return true;
        }
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || path.startsWith("/docs") || path.startsWith("/v3/api-docs");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String key = resolveClientKey(request);
        if (buckets.size() >= MAX_TRACKED_BUCKETS && !buckets.containsKey(key)) {
            evictStaleBuckets();
        }
        TokenBucket bucket = buckets.computeIfAbsent(key, ignored -> new TokenBucket(
                properties.rateLimit().burstCapacity(),
                properties.rateLimit().requestsPerSecond()
        ));

        if (!bucket.tryConsume()) {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Rate limit exceeded; please retry shortly"
            );
            pd.setTitle("Too Many Requests");
            pd.setProperty("code", "RATE_LIMIT_EXCEEDED");
            pd.setProperty("timestamp", Instant.now().toString());
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            objectMapper.writeValue(response.getWriter(), pd);
            return;
        }

        filterChain.doFilter(request, response);
    }

    int bucketCount() {
        return buckets.size();
    }

    private void evictStaleBuckets() {
        long cutoff = System.nanoTime() - STALE_BUCKET_NANOS;
        buckets.entrySet().removeIf(e -> e.getValue().lastAccessNano() < cutoff);
        if (buckets.size() >= MAX_TRACKED_BUCKETS) {
            int targetRemove = buckets.size() / 4;
            var it = buckets.keySet().iterator();
            while (it.hasNext() && targetRemove-- > 0) {
                it.next();
                it.remove();
            }
        }
    }

    private String resolveClientKey(HttpServletRequest request) {
        if (properties.rateLimit().trustForwardedHeaders()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] parts = forwarded.split(",");
                for (int i = parts.length - 1; i >= 0; i--) {
                    String candidate = parts[i].trim();
                    if (!candidate.isEmpty()) {
                        return candidate;
                    }
                }
            }
        }
        String remote = request.getRemoteAddr();
        return remote != null ? remote : "unknown";
    }

    private static final class TokenBucket {
        private final double capacity;
        private final double refillPerNano;
        private double tokens;
        private volatile long lastRefillNano;

        private TokenBucket(double capacity, double requestsPerSecond) {
            this.capacity = Math.max(1.0, capacity);
            this.refillPerNano = Math.max(1.0, requestsPerSecond) / 1_000_000_000.0;
            this.tokens = this.capacity;
            this.lastRefillNano = System.nanoTime();
        }

        synchronized boolean tryConsume() {
            long now = System.nanoTime();
            long elapsed = Math.max(0L, now - lastRefillNano);
            tokens = Math.min(capacity, tokens + elapsed * refillPerNano);
            lastRefillNano = now;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        long lastAccessNano() {
            return lastRefillNano;
        }
    }
}
