package com.tomato.delivery.tracking;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TrackingServiceTest {

    @Mock private OrderRepository orderRepository;
    @Mock private OrderService orderService;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderLocationService riderLocationService;

    private TrackingService trackingService;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("secret", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        trackingService = new TrackingService(orderRepository, orderService, restaurantRepository, riderLocationService, props);
    }

    @Test
    @DisplayName("Should forbid unauthorized customer from subscribing to SSE tracking")
    void forbidsUnauthorizedSubscription() {
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        var otherCustomer = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "other@t.com", Role.CUSTOMER);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN_ORDER_ACCESS", "Denied"))
                .when(orderService).assertOrderViewAuthorized(order, otherCustomer);

        assertThatThrownBy(() -> trackingService.subscribe(orderId, otherCustomer))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Denied");
    }

    @Test
    @DisplayName("Should compute dynamic ETA for picked up order from rider coordinates")
    void computesLiveEta() {
        OrderEntity order = new OrderEntity(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.9816, 77.6046, null, BigDecimal.ONE, 600
        );
        order.setStatus(OrderStatus.PICKED_UP);

        int eta = trackingService.computeLiveEta(order, 12.9716, 77.5946);
        assertThat(eta).isBetween(180, 300);
    }
}
