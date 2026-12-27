package com.tomato.delivery.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.PessimisticLockingFailureException;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetrySupportTest {

    @Test
    @DisplayName("Should recover automatically when transient DB lock failure clears before max attempts")
    void retriesTransientLockFailures() {
        AtomicInteger attempts = new AtomicInteger();
        String result = RetrySupport.executeWithRetry(3, 5L, () -> {
            if (attempts.incrementAndGet() < 3) {
                throw new PessimisticLockingFailureException("transient lock timeout");
            }
            return "recovered";
        });
        assertThat(result).isEqualTo("recovered");
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("Should not retry non-transient domain exceptions")
    void doesNotRetryDomainException() {
        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> RetrySupport.executeWithRetry(3, 5L, () -> {
            attempts.incrementAndGet();
            throw DomainExceptions.conflict("OFFER_EXPIRED", "Expired");
        })).isInstanceOf(ApiException.class);
        assertThat(attempts.get()).isEqualTo(1);
    }
}
