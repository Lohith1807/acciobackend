package com.tomato.delivery.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResilientCircuitBreakerTest {

    @Test
    @DisplayName("Should transition CLOSED -> OPEN -> HALF_OPEN -> CLOSED across failure and recovery")
    void transitionsThroughLifecycle() throws Exception {
        ResilientCircuitBreaker breaker = new ResilientCircuitBreaker(2, 500L);
        assertThat(breaker.getState()).isEqualTo(ResilientCircuitBreaker.State.CLOSED);
        assertThat(breaker.allowRequest()).isTrue();

        breaker.recordFailure();
        assertThat(breaker.getState()).isEqualTo(ResilientCircuitBreaker.State.CLOSED);

        breaker.recordFailure();
        assertThat(breaker.getState()).isEqualTo(ResilientCircuitBreaker.State.OPEN);
        assertThat(breaker.allowRequest()).isFalse();

        Thread.sleep(550L);
        assertThat(breaker.allowRequest()).isTrue();
        assertThat(breaker.getState()).isEqualTo(ResilientCircuitBreaker.State.HALF_OPEN);

        boolean recovered = breaker.recordSuccess();
        assertThat(recovered).isTrue();
        assertThat(breaker.getState()).isEqualTo(ResilientCircuitBreaker.State.CLOSED);
    }
}
