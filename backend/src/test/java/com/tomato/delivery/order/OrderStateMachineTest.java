package com.tomato.delivery.order;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderStateMachineTest {

    @Test
    @DisplayName("Should allow legal forward lifecycle transitions")
    void allowsHappyPathTransitions() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.ACCEPTED)).isTrue();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.READY)).isTrue();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.PICKED_UP)).isTrue();
        assertThat(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.DELIVERED)).isTrue();
    }

    @Test
    @DisplayName("Should allow cancellation before pickup and reject after pickup or terminal states")
    void cancellationRules() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.CANCELLED)).isTrue();
        assertThat(OrderStatus.PICKED_UP.canTransitionTo(OrderStatus.CANCELLED)).isFalse();
        assertThat(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.CANCELLED)).isFalse();
        assertThat(OrderStatus.CANCELLED.canTransitionTo(OrderStatus.PLACED)).isFalse();
    }

    @Test
    @DisplayName("Should reject skipping or reversing states")
    void rejectsIllegalTransitions() {
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.READY)).isFalse();
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.PICKED_UP)).isFalse();
        assertThat(OrderStatus.PLACED.canTransitionTo(OrderStatus.DELIVERED)).isFalse();
        assertThat(OrderStatus.ACCEPTED.canTransitionTo(OrderStatus.DELIVERED)).isFalse();
        assertThat(OrderStatus.READY.canTransitionTo(OrderStatus.ACCEPTED)).isFalse();
        assertThat(OrderStatus.DELIVERED.canTransitionTo(OrderStatus.PICKED_UP)).isFalse();
    }
}
