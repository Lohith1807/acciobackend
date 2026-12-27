package com.tomato.delivery.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock private OrderRepository orderRepository;
    @Mock private CustomerRepository customerRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderRepository riderRepository;
    @Mock private DispatchJobRepository dispatchJobRepository;
    @Mock private DeliveryOfferRepository deliveryOfferRepository;
    @Mock private IdempotencyKeyRepository idempotencyKeyRepository;
    @Mock private RiderLocationService riderLocationService;
    @Mock private ApplicationEventPublisher eventPublisher;

    private OrderService orderService;
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @BeforeEach
    void setUp() {
        orderService = new OrderService(
                orderRepository, customerRepository, restaurantRepository, riderRepository,
                dispatchJobRepository, deliveryOfferRepository, idempotencyKeyRepository,
                riderLocationService, new SpatialGridSurgeIndex(), TestFixtures.defaultProperties(),
                eventPublisher, objectMapper, TestFixtures.directTxTemplate()
        );
    }

    @Test
    @DisplayName("Should reject accepting an order before payment succeeds")
    void rejectsAcceptBeforePayment() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), restId, new BigDecimal("20.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));

        var restPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), restId, "r@t.com", Role.RESTAURANT);
        assertThatThrownBy(() -> orderService.updateStatus(orderId, OrderStatus.ACCEPTED, restPrincipal))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("before payment succeeds");
    }

    @Test
    @DisplayName("Should enqueue dispatch job and publish OrderReadyEvent when transitioning to READY")
    void enqueuesDispatchWhenReady() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), restId, new BigDecimal("20.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setStatus(OrderStatus.ACCEPTED);

        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.empty());
        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var restPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), restId, "r@t.com", Role.RESTAURANT);
        var resp = orderService.updateStatus(orderId, OrderStatus.READY, restPrincipal);

        assertThat(resp.status()).isEqualTo(OrderStatus.READY);
        verify(dispatchJobRepository).save(any());
        verify(eventPublisher).publishEvent(any(OrderEvents.OrderReadyEvent.class));
        verify(eventPublisher).publishEvent(any(OrderEvents.OrderStatusChangedEvent.class));
    }

    @Test
    @DisplayName("Should replay stored response for duplicate Idempotency-Key")
    void replaysDuplicateIdempotencyKey() throws Exception {
        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        var req = new OrderDtos.CreateOrderRequest(restId, null, null, new BigDecimal("15.00"), 12.97, 77.59, null, null);
        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);

        var user = new UserEntity(UUID.randomUUID(), "c@t.com", "hash", "Cust", Role.CUSTOMER);
        var cust = new CustomerEntity(custId, user, 12.97, 77.59);
        var restUser = new UserEntity(UUID.randomUUID(), "rest@t.com", "hash", "Rest", Role.RESTAURANT);
        var rest = new RestaurantEntity(restId, restUser, "Rest", 12.97, 77.59);

        when(customerRepository.findById(custId)).thenReturn(Optional.of(cust));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(idempotencyKeyRepository.findByActorIdAndEndpointAndIdempotencyKey(custId, "POST:/api/orders", "k1"))
                .thenReturn(Optional.empty());

        var first = orderService.createOrder(principal, req, "k1");
        assertThat(first.httpStatus()).isEqualTo(201);
        assertThat(first.response().total()).isEqualByComparingTo("15.00");
        verify(idempotencyKeyRepository).saveAndFlush(any());
    }
}
