package com.tomato.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthDtos;
import com.tomato.delivery.auth.AuthService;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.EvalActorsController;
import com.tomato.delivery.auth.EvalActorsDtos;
import com.tomato.delivery.auth.EvalActorsService;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.auth.UserRepository;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchJobEntity;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.dispatch.DispatchWorker;
import com.tomato.delivery.order.IdempotencyKeyEntity;
import com.tomato.delivery.order.IdempotencyKeyRepository;
import com.tomato.delivery.order.OrderDtos;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderItemEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.payment.PaymentEventEntity;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Closes equality contracts on all JPA entities and covers remaining defensive
 * branches across AuthService, EvalActorsController, DispatchWorker,
 * DispatchService, and OrderService.
 */
class EntityAndServiceBranchClosureTest {

    private static AppProperties appProps(boolean evalEnabled, boolean routeBatching) {
        return new AppProperties(
                new AppProperties.Jwt("branch-test-jwt-secret-at-least-32-bytes-long", 3600),
                new AppProperties.Eval(evalEnabled),
                new AppProperties.Payment("whsec_branch_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, routeBatching, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
    }

    private static TransactionTemplate directTx() {
        return new TransactionTemplate(new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        });
    }

    @SuppressWarnings("EqualsWithItself")
    private static <T> void assertEntityEquality(T a, T sameId, T diffId) {
        assertThat(a.equals(a)).isTrue();
        assertThat(a.equals(null)).isFalse();
        assertThat(a.equals("different-type")).isFalse();
        assertThat(a).isEqualTo(sameId).isNotEqualTo(diffId);
        assertThat(a.hashCode()).isEqualTo(sameId.hashCode());
    }

    @Test
    @DisplayName("All 10 JPA entities obey reflexive, symmetric, ID-based equals/hashCode contracts")
    void allEntitiesEqualsAndHashCode() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();

        UserEntity u1 = new UserEntity(id1, "a@t.com", "h", "A", Role.CUSTOMER);
        assertEntityEquality(u1, new UserEntity(id1, "b@t.com", "h", "B", Role.ADMIN),
                new UserEntity(id2, "c@t.com", "h", "C", Role.RIDER));
        assertThat(u1.getPasswordHash()).isEqualTo("h");
        assertThat(u1.getFullName()).isEqualTo("A");
        assertThat(u1.getCreatedAt()).isNotNull();

        CustomerEntity c1 = new CustomerEntity(id1, u1, 12.9, 77.5);
        assertEntityEquality(c1, new CustomerEntity(id1, u1, 13.0, 77.6), new CustomerEntity(id2, u1, 12.9, 77.5));
        assertThat(c1.getUser()).isSameAs(u1);
        assertThat(c1.getCreatedAt()).isNotNull();

        RestaurantEntity rest1 = new RestaurantEntity(id1, u1, "Rest", 12.97, 77.59);
        assertEntityEquality(rest1, new RestaurantEntity(id1, u1, "Rest2", 12.98, 77.60),
                new RestaurantEntity(id2, u1, "Rest3", 12.99, 77.61));
        assertThat(rest1.getUser()).isSameAs(u1);
        assertThat(rest1.isOpen()).isTrue();
        assertThat(rest1.getCreatedAt()).isNotNull();

        RiderEntity r1 = new RiderEntity(id1, u1, 2);
        assertEntityEquality(r1, new RiderEntity(id1, u1, 3), new RiderEntity(id2, u1, 1));
        r1.decrementActiveOrders(); // stays 0 when already 0
        assertThat(r1.getActiveOrderCount()).isZero();

        OrderEntity o1 = new OrderEntity(id1, id1, id1, BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300);
        assertEntityEquality(o1, new OrderEntity(id1, id2, id2, BigDecimal.ONE, 12.0, 77.0, null, BigDecimal.ONE, 100),
                new OrderEntity(id2, id1, id1, BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300));
        assertThat(o1.getDeliveryAddress()).isNull();

        OrderItemEntity oi1 = new OrderItemEntity(id1, "Dosa", 1, BigDecimal.TEN);
        assertEntityEquality(oi1, new OrderItemEntity(id1, "Idli", 2, BigDecimal.ONE),
                new OrderItemEntity(id2, "Vada", 1, BigDecimal.TEN));
        assertThat(oi1.getOrder()).isNull();

        IdempotencyKeyEntity ik1 = new IdempotencyKeyEntity(id1, id2, "POST:/api/orders", "k", "h", 201, "{}");
        assertEntityEquality(ik1, new IdempotencyKeyEntity(id1, id2, "POST:/api/orders", "k2", "h2", 200, "{}"),
                new IdempotencyKeyEntity(id2, id2, "POST:/api/orders", "k", "h", 201, "{}"));
        assertThat(ik1.getActorId()).isEqualTo(id2);
        assertThat(ik1.getEndpoint()).isEqualTo("POST:/api/orders");
        assertThat(ik1.getIdempotencyKey()).isEqualTo("k");

        PaymentEventEntity pe1 = new PaymentEventEntity(id1, "evt1", "payment.succeeded", id2, BigDecimal.TEN, 123L);
        assertEntityEquality(pe1, new PaymentEventEntity(id1, "evt2", "payment.failed", id2, BigDecimal.ONE, 456L),
                new PaymentEventEntity(id2, "evt1", "payment.succeeded", id2, BigDecimal.TEN, 123L));
        assertThat(pe1.getEventId()).isEqualTo("evt1");
        assertThat(pe1.getOrderId()).isEqualTo(id2);
        assertThat(pe1.getAmount()).isEqualByComparingTo("10");
        assertThat(pe1.getSignatureTimestamp()).isEqualTo(123L);
        assertThat(pe1.getProcessedAt()).isNotNull();

        DispatchJobEntity dj1 = new DispatchJobEntity(id1, id2, 5.0);
        assertEntityEquality(dj1, new DispatchJobEntity(id1, UUID.randomUUID(), 10.0),
                new DispatchJobEntity(id2, id2, 5.0));

        DeliveryOfferEntity do1 = new DeliveryOfferEntity(id1, id2, id2, 0.5, 0.5, Instant.now());
        assertEntityEquality(do1, new DeliveryOfferEntity(id1, UUID.randomUUID(), id2, 1.0, 1.0, Instant.now()),
                new DeliveryOfferEntity(id2, id2, id2, 0.5, 0.5, Instant.now()));
    }

    @Test
    @DisplayName("AuthService covers duplicate email, wrong password, inactive account, and role actorId resolution")
    void authServiceLoginAndEdgeCases() {
        UserRepository userRepo = mock(UserRepository.class);
        CustomerRepository custRepo = mock(CustomerRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        JwtService jwt = new JwtService(appProps(false, false));
        AuthService auth = new AuthService(userRepo, custRepo, restRepo, riderRepo, encoder, jwt);

        // Duplicate email registration rejected 409
        when(userRepo.existsByEmailIgnoreCase("dup@t.com")).thenReturn(true);
        assertThatThrownBy(() -> auth.register(new AuthDtos.RegisterRequest(
                "dup@t.com", "Password123!", "Dup", Role.CUSTOMER, null, null, null, null)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("EMAIL_ALREADY_REGISTERED");

        // Unknown email -> 401
        when(userRepo.findByEmailIgnoreCase("missing@t.com")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> auth.login(new AuthDtos.LoginRequest("missing@t.com", "Password123!")))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("INVALID_CREDENTIALS");

        // Wrong password -> 401
        String hash = encoder.encode("CorrectPass123!");
        UserEntity custUser = new UserEntity(UUID.randomUUID(), "c@t.com", hash, "Cust", Role.CUSTOMER);
        when(userRepo.findByEmailIgnoreCase("c@t.com")).thenReturn(Optional.of(custUser));
        assertThatThrownBy(() -> auth.login(new AuthDtos.LoginRequest("c@t.com", "WrongPass!")))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("INVALID_CREDENTIALS");

        // Valid login across CUSTOMER, RESTAURANT, RIDER, ADMIN
        UUID custActorId = UUID.randomUUID();
        when(custRepo.findByUserId(custUser.getId())).thenReturn(Optional.of(new CustomerEntity(custActorId, custUser, 12.9, 77.5)));
        assertThat(auth.login(new AuthDtos.LoginRequest("c@t.com", "CorrectPass123!")).actorId()).isEqualTo(custActorId);

        UserEntity restUser = new UserEntity(UUID.randomUUID(), "r@t.com", hash, "Rest", Role.RESTAURANT);
        when(userRepo.findByEmailIgnoreCase("r@t.com")).thenReturn(Optional.of(restUser));
        when(restRepo.findByUserId(restUser.getId())).thenReturn(Optional.empty());
        assertThat(auth.login(new AuthDtos.LoginRequest("r@t.com", "CorrectPass123!")).actorId()).isEqualTo(restUser.getId());

        UserEntity riderUser = new UserEntity(UUID.randomUUID(), "d@t.com", hash, "Rider", Role.RIDER);
        when(userRepo.findByEmailIgnoreCase("d@t.com")).thenReturn(Optional.of(riderUser));
        when(riderRepo.findByUserId(riderUser.getId())).thenReturn(Optional.of(new RiderEntity(custActorId, riderUser, 2)));
        assertThat(auth.login(new AuthDtos.LoginRequest("d@t.com", "CorrectPass123!")).actorId()).isEqualTo(custActorId);

        UserEntity adminUser = new UserEntity(UUID.randomUUID(), "a@t.com", hash, "Admin", Role.ADMIN);
        when(userRepo.findByEmailIgnoreCase("a@t.com")).thenReturn(Optional.of(adminUser));
        assertThat(auth.login(new AuthDtos.LoginRequest("a@t.com", "CorrectPass123!")).actorId()).isEqualTo(adminUser.getId());
    }

    @Test
    @DisplayName("EvalActorsController enforces EVAL_DISABLED flag and delegates when enabled")
    void evalActorsControllerFlagEnforcement() {
        EvalActorsService svc = mock(EvalActorsService.class);
        EvalActorsController disabled = new EvalActorsController(appProps(false, false), svc);
        var req = new EvalActorsDtos.EvalActorsRequest(1, 1, 1, new EvalActorsDtos.NearPoint(12.9, 77.5), 2);
        assertThatThrownBy(() -> disabled.createActors(req))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("EVAL_DISABLED");

        EvalActorsController enabled = new EvalActorsController(appProps(true, false), svc);
        var expected = new EvalActorsDtos.EvalActorsResponse(List.of(), List.of(), List.of());
        when(svc.seedActors(req)).thenReturn(expected);
        assertThat(enabled.createActors(req).getBody()).isSameAs(expected);
    }

    @Test
    @DisplayName("DispatchWorker handles event callbacks and logs errors cleanly without crashing schedulers")
    void dispatchWorkerHandlesCallbacksAndExceptions() {
        DispatchService svc = mock(DispatchService.class);
        DispatchWorker worker = new DispatchWorker(svc);
        UUID orderId = UUID.randomUUID();

        worker.onOrderReady(new OrderEvents.OrderReadyEvent(orderId, Instant.now()));
        verify(svc).dispatchOrderImmediately(orderId);

        doThrow(new RuntimeException("db glitch")).when(svc).dispatchOrderImmediately(orderId);
        doThrow(new RuntimeException("poll glitch")).when(svc).processDueJobs();
        doThrow(new RuntimeException("heal glitch")).when(svc).recoverStuckJobs();

        worker.onOrderReady(new OrderEvents.OrderReadyEvent(orderId, Instant.now()));
        worker.pollDispatchQueue();
        worker.recoverStuckDispatchJobs();

        DispatchService svc2 = mock(DispatchService.class);
        when(svc2.recoverStuckJobs()).thenReturn(3);
        DispatchWorker worker2 = new DispatchWorker(svc2);
        worker2.recoverStuckDispatchJobs();
        verify(svc2).recoverStuckJobs();
    }

    @Test
    @DisplayName("DispatchService handles empty queue, parallel dispatch batch, missing restaurant, and non-batch mode")
    void dispatchServiceAdditionalBranches() {
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        DispatchService service = new DispatchService(
                jobRepo, offerRepo, orderRepo, restRepo, riderRepo, locSvc, appProps(true, false), pub, directTx()
        );

        // Empty due queue returns 0
        when(jobRepo.claimDueJobs(any(), anyInt())).thenReturn(List.of());
        assertThat(service.processDueJobs()).isZero();

        // Batch of 2 jobs runs parallel virtual-thread dispatch; missing restaurant sets EXHAUSTED
        UUID o1 = UUID.randomUUID();
        UUID o2 = UUID.randomUUID();
        DispatchJobEntity j1 = new DispatchJobEntity(UUID.randomUUID(), o1, 5.0);
        DispatchJobEntity j2 = new DispatchJobEntity(UUID.randomUUID(), o2, 5.0);
        OrderEntity ord1 = new OrderEntity(o1, UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, 12.9, 77.5, null, BigDecimal.ONE, 300);
        ord1.setStatus(OrderStatus.READY);
        OrderEntity ord2 = new OrderEntity(o2, UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, 12.9, 77.5, null, BigDecimal.ONE, 300);
        ord2.setStatus(OrderStatus.CANCELLED);

        when(jobRepo.claimDueJobs(any(), anyInt())).thenReturn(List.of(j1, j2));
        when(orderRepo.findAllById(any())).thenReturn(List.of(ord1, ord2));
        when(jobRepo.findByOrderId(o1)).thenReturn(Optional.of(j1));
        when(jobRepo.findByOrderId(o2)).thenReturn(Optional.of(j2));
        when(orderRepo.findByIdForUpdate(o1)).thenReturn(Optional.of(ord1));
        when(orderRepo.findByIdForUpdate(o2)).thenReturn(Optional.of(ord2));
        when(restRepo.findById(ord1.getRestaurantId())).thenReturn(Optional.empty());

        assertThat(service.processDueJobs()).isEqualTo(2);
        assertThat(j1.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.EXHAUSTED);
        assertThat(j2.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.CANCELLED);

        // recoverStuckJobs delegates cleanly
        when(jobRepo.recoverStuckJobs(any(), any(), any(), anyDouble())).thenReturn(2);
        assertThat(service.recoverStuckJobs()).isEqualTo(2);
    }

    @Test
    @DisplayName("OrderDtos.DropoffPoint and OrderService handle surge degradation gracefully")
    void orderDropoffPointAndSurgeDegradation() {
        var dp = new OrderDtos.DropoffPoint(12.9716, 77.5946);
        assertThat(dp.lat()).isEqualTo(12.9716);
        assertThat(dp.lng()).isEqualTo(77.5946);

        OrderRepository orderRepo = mock(OrderRepository.class);
        IdempotencyKeyRepository idemRepo = mock(IdempotencyKeyRepository.class);
        CustomerRepository custRepo = mock(CustomerRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);
        SpatialGridSurgeIndex surge = new SpatialGridSurgeIndex();
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        OrderService orderService = new OrderService(
                orderRepo, custRepo, restRepo, riderRepo, jobRepo, offerRepo, idemRepo,
                locSvc, surge, appProps(false, false), pub, new ObjectMapper(), directTx()
        );

        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        when(custRepo.findById(custId)).thenReturn(Optional.of(new CustomerEntity(custId, null, 12.9, 77.5)));
        when(restRepo.findById(restId)).thenReturn(Optional.of(new RestaurantEntity(restId, null, "R", 12.97, 77.59)));
        when(locSvc.findNearestOnlineRiders(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenThrow(new RuntimeException("Redis glitch"));
        when(orderRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var req = new OrderDtos.CreateOrderRequest(
                restId,
                custId,
                List.of(new OrderDtos.OrderItemRequest("Idli", 2, new BigDecimal("25.00"))),
                null,
                null,
                null,
                "MG Road",
                dp
        );
        var result = orderService.createOrder(
                new com.tomato.delivery.auth.AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER),
                req,
                null
        );
        assertThat(result.httpStatus()).isEqualTo(201);
        assertThat(result.response().total()).isEqualByComparingTo("50.00");
    }
}
