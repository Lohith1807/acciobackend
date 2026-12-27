package com.tomato.delivery.common;

import org.springframework.dao.TransientDataAccessException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Bounded retry with exponential backoff + jitter for transient database lock or deadlock failures.
 */
public final class RetrySupport {

    private RetrySupport() {}

    public static <T> T executeWithRetry(int maxAttempts, long initialBackoffMs, Supplier<T> action) {
        int attempts = Math.max(1, maxAttempts);
        long backoffMs = Math.max(5L, initialBackoffMs);
        TransientDataAccessException lastEx = null;

        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                return action.get();
            } catch (TransientDataAccessException ex) {
                lastEx = ex;
                if (attempt == attempts) {
                    break;
                }
                long jitter = ThreadLocalRandom.current().nextLong(backoffMs);
                try {
                    Thread.sleep(backoffMs + jitter);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
                backoffMs = Math.min(backoffMs * 2, 250L);
            }
        }
        throw lastEx;
    }
}
