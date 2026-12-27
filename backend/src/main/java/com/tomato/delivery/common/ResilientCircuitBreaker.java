package com.tomato.delivery.common;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Lightweight atomic circuit breaker (CLOSED -> OPEN -> HALF_OPEN) so transient
 * Redis outages fail fast, route to PostgreSQL fallback, and automatically recover.
 */
public class ResilientCircuitBreaker {

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int failureThreshold;
    private final long openCooldownMs;
    private final LongSupplier clockMs;
    private final AtomicReference<State> state = new AtomicReference<>(State.CLOSED);
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong openedAtMs = new AtomicLong(0L);

    public ResilientCircuitBreaker(int failureThreshold, long openCooldownMs) {
        this(failureThreshold, openCooldownMs, System::currentTimeMillis);
    }

    public ResilientCircuitBreaker(int failureThreshold, long openCooldownMs, LongSupplier clockMs) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openCooldownMs = Math.max(500L, openCooldownMs);
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    public boolean allowRequest() {
        State current = state.get();
        if (current == State.CLOSED) {
            return true;
        }
        if (current == State.OPEN) {
            long elapsed = clockMs.getAsLong() - openedAtMs.get();
            if (elapsed >= openCooldownMs) {
                return state.compareAndSet(State.OPEN, State.HALF_OPEN);
            }
            return false;
        }
        // HALF_OPEN allows probe traffic
        return true;
    }

    /**
     * Records success. Returns true if the breaker transitioned from non-CLOSED back to CLOSED (recovery event).
     */
    public boolean recordSuccess() {
        consecutiveFailures.set(0);
        State prev = state.getAndSet(State.CLOSED);
        return prev != State.CLOSED;
    }

    public void recordFailure() {
        int failures = consecutiveFailures.incrementAndGet();
        if (state.get() == State.HALF_OPEN || failures >= failureThreshold) {
            openedAtMs.set(clockMs.getAsLong());
            state.set(State.OPEN);
        }
    }

    public State getState() {
        return state.get();
    }
}
