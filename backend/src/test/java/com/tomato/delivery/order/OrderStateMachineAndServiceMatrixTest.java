package com.tomato.delivery.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderStateMachineAndServiceMatrixTest {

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

    @TestFactory
    @DisplayName("Exhaustive 36-cell OrderStatus transition matrix")
    Stream<DynamicTest> exhaustiveTransitionMatrix() {
        Set<String> legalPairs = Set.of(
                "PLACED->ACCEPTED",
                "PLACED->CANCELLED",
                "ACCEPTED->READY",
                "ACCEPTED->CANCELLED",
                "READY->PICKED_UP",
                "READY->CANCELLED",
                "PICKED_UP->DELIVERED"
        );
        List<DynamicTest> tests = new ArrayList<>();
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                boolean expected = legalPairs.contains(from.name() + "->" + to.name());
                tests.add(DynamicTest.dynamicTest(from + " -> " + to + " expected=" + expected, () ->
                        assertThat(from.canTransitionTo(to)).isEqualTo(expected)
                ));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("Exhaustive 144-case (fromStatus x targetStatus x role) updateStatus RBAC & state machine matrix")
    Stream<DynamicTest> exhaustiveRoleAndStatusUpdateMatrix() {
        List<DynamicTest> tests = new ArrayList<>();
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                for (Role role : Role.values()) {
                    tests.add(DynamicTest.dynamicTest(from + " -> " + to + " as " + role, () -> {
                        UUID orderId = UUID.randomUUID();
                        UUID custId = UUID.randomUUID();
                        UUID restId = UUID.randomUUID();
                        UUID riderId = UUID.randomUUID();

                        OrderEntity order = new OrderEntity(
                                orderId, custId, restId, new BigDecimal("40.00"),
                                12.98, 77.60, null, BigDecimal.ONE, 600
                        );
                        order.setStatus(from);
                        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
                        order.setRiderId(riderId);

                        UUID actorId = switch (role) {
                            case CUSTOMER -> custId;
                            case RESTAURANT -> restId;
                            case RIDER -> riderId;
                            case ADMIN -> UUID.randomUUID();
                        };
                        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), actorId, "u@t.com", role);

                        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
                        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
                        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.empty());
                        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(
                                new RiderEntity(riderId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RIDER), 2)
                        ));

                        boolean roleAllowed = switch (to) {
                            case ACCEPTED, READY -> role == Role.ADMIN || role == Role.RESTAURANT;
                            case PICKED_UP, DELIVERED -> role == Role.ADMIN || role == Role.RIDER;
                            case CANCELLED -> role == Role.ADMIN
                                    || (role == Role.CUSTOMER && (from == OrderStatus.PLACED || from == OrderStatus.ACCEPTED))
                                    || (role == Role.RESTAURANT && from != OrderStatus.PICKED_UP);
                            case PLACED -> role == Role.ADMIN;
                        };
                        boolean shouldSucceed = roleAllowed && from.canTransitionTo(to);

                        if (shouldSucceed) {
                            var resp = orderService.updateStatus(orderId, to, principal);
                            assertThat(resp.status()).isEqualTo(to);
                        } else {
                            assertThatThrownBy(() -> orderService.updateStatus(orderId, to, principal))
                                    .isInstanceOf(ApiException.class);
                        }
                    }));
                }
            }
        }
        return tests.stream();
    }

    @Test
    @DisplayName("Defect Fix: Rejects order creation when provided total mismatches items sum")
    void rejectsTotalMismatch() {
        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        var user = new UserEntity(UUID.randomUUID(), "c@t.com", "h", "C", Role.CUSTOMER);
        var cust = new CustomerEntity(custId, user, 12.97, 77.59);
        var rest = new RestaurantEntity(restId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RESTAURANT), "R", 12.97, 77.59);

        when(customerRepository.findById(custId)).thenReturn(Optional.of(cust));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));

        var req = new OrderDtos.CreateOrderRequest(
                restId, null,
                List.of(new OrderDtos.OrderItemRequest("Pizza", 2, new BigDecimal("10.00"))),
                new BigDecimal("5.00"), null, null, null, null
        );
        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);

        assertThatThrownBy(() -> orderService.createOrder(principal, req, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    @DisplayName("Defect Fix: Recovers cleanly in fresh transaction when Idempotency-Key insert hits concurrent race")
    void recoversFromConcurrentIdempotencyRace() throws Exception {
        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var user = new UserEntity(UUID.randomUUID(), "c@t.com", "h", "C", Role.CUSTOMER);
        var cust = new CustomerEntity(custId, user, 12.97, 77.59);
        var rest = new RestaurantEntity(restId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RESTAURANT), "R", 12.97, 77.59);

        var req = new OrderDtos.CreateOrderRequest(restId, null, null, new BigDecimal("25.00"), 12.97, 77.59, null, null);
        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);

        var winnerDto = new OrderDtos.OrderResponse(
                orderId, custId, restId, null, OrderStatus.PLACED, PaymentStatus.PENDING,
                new BigDecimal("25.00"), "USD", 12.97, 77.59, null, BigDecimal.ONE, 600,
                null, null, null, null, null, null, null, List.of()
        );
        String winnerJson = objectMapper.writeValueAsString(winnerDto);
        // Compute exact hash by letting first lookup be empty, then throwing DataIntegrityViolationException on saveAndFlush
        when(customerRepository.findById(custId)).thenReturn(Optional.of(cust));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(idempotencyKeyRepository.saveAndFlush(any())).thenAnswer(inv -> {
            IdempotencyKeyEntity attempted = inv.getArgument(0);
            when(idempotencyKeyRepository.findByActorIdAndEndpointAndIdempotencyKey(custId, "POST:/api/orders", "race-key"))
                    .thenReturn(Optional.of(new IdempotencyKeyEntity(
                            UUID.randomUUID(), custId, "POST:/api/orders", "race-key",
                            attempted.getRequestHash(), 201, winnerJson
                    )));
            throw new DataIntegrityViolationException("duplicate key");
        });

        var result = orderService.createOrder(principal, req, "race-key");
        assertThat(result.httpStatus()).isEqualTo(201);
        assertThat(result.response().id()).isEqualTo(orderId);
    }

    @Test
    @DisplayName("Cancelling assigned READY order decrements rider activeOrderCount and cancels dispatch job/offers")
    void cancellingAssignedOrderReleasesRider() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, new BigDecimal("20.00"), 12.97, 77.59, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);
        order.setRiderId(riderId);

        RiderEntity rider = new RiderEntity(riderId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RIDER), 2);
        rider.setActiveOrderCount(2);

        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(orderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var restPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), restId, "rest@t.com", Role.RESTAURANT);
        var resp = orderService.updateStatus(orderId, OrderStatus.CANCELLED, restPrincipal);

        assertThat(resp.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(rider.getActiveOrderCount()).isEqualTo(1);
        verify(dispatchJobRepository).cancelByOrderId(any(), any());
        verify(deliveryOfferRepository).cancelAllPendingOffersForOrder(any(), any());
    }
}
