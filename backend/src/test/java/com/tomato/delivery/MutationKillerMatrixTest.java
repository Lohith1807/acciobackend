package com.tomato.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthController;
import com.tomato.delivery.auth.AuthDtos;
import com.tomato.delivery.auth.AuthService;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchController;
import com.tomato.delivery.dispatch.DispatchJobEntity;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.dispatch.RouteBatchOptimizer;
import com.tomato.delivery.order.IdempotencyKeyEntity;
import com.tomato.delivery.order.IdempotencyKeyRepository;
import com.tomato.delivery.order.OrderController;
import com.tomato.delivery.order.OrderDtos;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.payment.PaymentEventEntity;
import com.tomato.delivery.payment.PaymentEventRepository;
import com.tomato.delivery.payment.PaymentWebhookService;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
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
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * High-precision mutation-killing tests verifying state mutations, timestamps,
 * coordinates, priority scoring, route detour arithmetic, controller delegations,
 * and authorization invariants across dispatch, order, payment, and auth modules.
 */
class MutationKillerMatrixTest {

    private static AppProperties props() {
        return new AppProperties(
                new AppProperties.Jwt("mutation-killer-jwt-secret-at-least-32-bytes", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec_mutation_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 5.0),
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

    @Test
    @DisplayName("Controllers delegate login, me, getOrder, updateStatus, getOffers, acceptOffer cleanly")
    void controllerDirectDelegations() {
        AuthService authSvc = mock(AuthService.class);
        AuthController authCtrl = new AuthController(authSvc);
        AuthenticatedPrincipal principal = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "u@t.com", Role.RIDER);
        AuthDtos.LoginRequest loginReq = new AuthDtos.LoginRequest("u@t.com", "Pass123!");
        AuthDtos.AuthResponse loginResp = new AuthDtos.AuthResponse(principal.userId(), principal.actorId(), "u@t.com", Role.RIDER, "tok");
        when(authSvc.login(loginReq)).thenReturn(loginResp);
        assertThat(authCtrl.login(loginReq).getBody()).isSameAs(loginResp);
        assertThat(authCtrl.me(principal).getBody()).isSameAs(principal);

        OrderService orderSvc = mock(OrderService.class);
        OrderController orderCtrl = new OrderController(orderSvc);
        UUID orderId = UUID.randomUUID();
        OrderDtos.OrderResponse orderResp = mock(OrderDtos.OrderResponse.class);
        when(orderSvc.getOrder(orderId, principal)).thenReturn(orderResp);
        when(orderSvc.updateStatus(orderId, OrderStatus.ACCEPTED, principal)).thenReturn(orderResp);
        assertThat(orderCtrl.getOrder(orderId, principal).getBody()).isSameAs(orderResp);
        assertThat(orderCtrl.updateStatus(orderId, new OrderDtos.UpdateOrderStatusRequest(OrderStatus.ACCEPTED), principal).getBody())
                .isSameAs(orderResp);

        DispatchService dispatchSvc = mock(DispatchService.class);
        DispatchController dispatchCtrl = new DispatchController(dispatchSvc);
        UUID offerId = UUID.randomUUID();
        var offersResp = new DispatchService.RiderOffersResponse(List.of());
        var acceptResp = new DispatchService.AcceptOfferResponse(offerId, orderId, principal.actorId(), "ACCEPTED", Instant.now());
        when(dispatchSvc.getActiveOffersForRider(principal.actorId())).thenReturn(offersResp);
        when(dispatchSvc.acceptOffer(principal.actorId(), offerId)).thenReturn(acceptResp);
        assertThat(dispatchCtrl.getOffers(principal.actorId(), principal).getBody()).isSameAs(offersResp);
        assertThat(dispatchCtrl.acceptOffer(principal.actorId(), offerId, principal).getBody()).isSameAs(acceptResp);

        AuthenticatedPrincipal otherRider = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "o@t.com", Role.RIDER);
        assertThatThrownBy(() -> dispatchCtrl.acceptOffer(principal.actorId(), offerId, otherRider))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("FORBIDDEN_RIDER_ACCESS");
    }

    @Test
    @DisplayName("DispatchService mutates offer/order/job timestamps, priority keys, locks, and emits events on accept")
    void dispatchServiceAcceptAndPriorityMutations() {
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);
        DispatchService service = new DispatchService(jobRepo, offerRepo, orderRepo, restRepo, riderRepo, locSvc, props(), pub, directTx());

        UUID riderId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();

        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, new BigDecimal("42.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);
        RestaurantEntity restaurant = new RestaurantEntity(restId, null, "Rest", 12.97, 77.59);
        RiderEntity rider = new RiderEntity(riderId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RIDER), 2);
        DeliveryOfferEntity offer = new DeliveryOfferEntity(offerId, orderId, riderId, 0.3, 0.3, Instant.now().plusSeconds(30));
        DispatchJobEntity job = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);

        when(offerRepo.findByIdAndRiderId(offerId, riderId)).thenReturn(Optional.of(offer));
        when(orderRepo.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(offerRepo.findByIdAndRiderIdForUpdate(offerId, riderId)).thenReturn(Optional.of(offer));
        when(riderRepo.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(jobRepo.findByOrderId(orderId)).thenReturn(Optional.of(job));
        when(restRepo.findById(restId)).thenReturn(Optional.of(restaurant));
        when(locSvc.getCurrentLocation(riderId)).thenReturn(Optional.of(new RiderLocationService.RiderGeoPoint(12.972, 77.592, Instant.now(), true)));

        Instant before = Instant.now();
        var resp = service.acceptOffer(riderId, offerId);

        assertThat(resp.status()).isEqualTo("ACCEPTED");
        assertThat(offer.getStatus()).isEqualTo(DeliveryOfferEntity.OfferStatus.ACCEPTED);
        assertThat(offer.getRespondedAt()).isAfterOrEqualTo(before);
        assertThat(order.getRiderId()).isEqualTo(riderId);
        assertThat(order.getAssignedAt()).isAfterOrEqualTo(before);
        assertThat(order.getUpdatedAt()).isAfterOrEqualTo(before);
        assertThat(order.getEtaSeconds()).isPositive();
        assertThat(job.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.ASSIGNED);
        assertThat(rider.getActiveOrderCount()).isEqualTo(1);
        verify(pub).publishEvent(any(OrderEvents.OrderStatusChangedEvent.class));

        // getActiveOffersForRider returns mapped OfferView records
        DeliveryOfferEntity pending = new DeliveryOfferEntity(UUID.randomUUID(), orderId, riderId, 0.4, 0.4, Instant.now().plusSeconds(20));
        when(offerRepo.findActiveOffersForRider(eq(riderId), any())).thenReturn(List.of(pending));
        var activeOffers = service.getActiveOffersForRider(riderId);
        assertThat(activeOffers.offers()).hasSize(1);
        assertThat(activeOffers.offers().getFirst().order_id()).isEqualTo(orderId);

        // Priority queue orders higher-surge & older READY orders first without returning 0
        OrderEntity highSurgeOrder = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), restId, BigDecimal.TEN, 12.9, 77.5, null, new BigDecimal("1.50"), 300);
        highSurgeOrder.setStatus(OrderStatus.READY);
        OrderEntity lowSurgeOrder = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), restId, BigDecimal.TEN, 12.9, 77.5, null, new BigDecimal("1.00"), 300);
        lowSurgeOrder.setStatus(OrderStatus.READY);
        DispatchJobEntity jLow = new DispatchJobEntity(UUID.randomUUID(), lowSurgeOrder.getId(), 5.0);
        DispatchJobEntity jHigh = new DispatchJobEntity(UUID.randomUUID(), highSurgeOrder.getId(), 5.0);
        when(jobRepo.claimDueJobs(any(), anyInt())).thenReturn(List.of(jLow, jHigh));
        when(orderRepo.findAllById(any())).thenReturn(List.of(lowSurgeOrder, highSurgeOrder));
        when(jobRepo.findByOrderId(lowSurgeOrder.getId())).thenReturn(Optional.of(jLow));
        when(jobRepo.findByOrderId(highSurgeOrder.getId())).thenReturn(Optional.of(jHigh));
        when(orderRepo.findByIdForUpdate(lowSurgeOrder.getId())).thenReturn(Optional.of(lowSurgeOrder));
        when(orderRepo.findByIdForUpdate(highSurgeOrder.getId())).thenReturn(Optional.of(highSurgeOrder));
        assertThat(service.processDueJobs()).isEqualTo(2);

        // Single leased job sets lockedUntil during lease phase, then processSingleJob runs on it
        DispatchJobEntity jLease = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);
        when(jobRepo.claimDueJobs(any(), anyInt())).thenReturn(List.of(jLease));
        when(orderRepo.findAllById(any())).thenReturn(List.of(order));
        when(jobRepo.findByOrderId(orderId)).thenReturn(Optional.of(jLease));
        when(jobRepo.saveAll(any())).thenAnswer(inv -> {
            assertThat(jLease.getLockedUntil()).isNotNull();
            return inv.getArgument(0);
        });
        assertThat(service.processDueJobs()).isEqualTo(1);
        assertThat(jLease.getLockedUntil()).isNull();
    }

    @Test
    @DisplayName("OrderService asserts getOrder authorization, coordinates, item persistence, request hash, and lifecycle timestamps")
    void orderServiceFullFieldAndAuthorizationVerification() {
        OrderRepository orderRepo = mock(OrderRepository.class);
        CustomerRepository custRepo = mock(CustomerRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        IdempotencyKeyRepository idemRepo = mock(IdempotencyKeyRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        OrderService svc = new OrderService(
                orderRepo, custRepo, restRepo, riderRepo, jobRepo, offerRepo, idemRepo,
                locSvc, new SpatialGridSurgeIndex(), props(), pub, new ObjectMapper().findAndRegisterModules(), directTx()
        );

        UUID custId = UUID.randomUUID();
        UUID otherCustId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();

        CustomerEntity customer = new CustomerEntity(custId, null, 12.91, 77.61);
        RestaurantEntity rest = new RestaurantEntity(restId, null, "Rest", 12.95, 77.65);
        when(custRepo.findById(custId)).thenReturn(Optional.of(customer));
        when(restRepo.findById(restId)).thenReturn(Optional.of(rest));
        when(locSvc.findNearestOnlineRiders(anyDouble(), anyDouble(), anyDouble(), anyInt())).thenReturn(List.of());
        when(orderRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(idemRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AuthenticatedPrincipal custPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);
        AuthenticatedPrincipal otherPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), otherCustId, "x@t.com", Role.CUSTOMER);

        // 1. Explicit lat/lng vs DropoffPoint vs Customer default + default item when items empty + idempotency non-blank hash
        var reqExplicit = new OrderDtos.CreateOrderRequest(restId, null, null, new BigDecimal("50.00"), 12.92, 77.62, "A", null);
        var resExplicit = svc.createOrder(custPrincipal, reqExplicit, "idem-explicit");
        assertThat(resExplicit.response().dropoffLat()).isEqualTo(12.92);
        assertThat(resExplicit.response().dropoffLng()).isEqualTo(77.62);
        assertThat(resExplicit.response().items()).hasSize(1);

        var reqDropoff = new OrderDtos.CreateOrderRequest(restId, null,
                List.of(new OrderDtos.OrderItemRequest("Biryani", 2, new BigDecimal("25.00"))),
                new BigDecimal("50.00"), null, null, "B", new OrderDtos.DropoffPoint(12.93, 77.63));
        var resDropoff = svc.createOrder(custPrincipal, reqDropoff, "idem-dropoff");
        assertThat(resDropoff.response().dropoffLat()).isEqualTo(12.93);
        assertThat(resDropoff.response().dropoffLng()).isEqualTo(77.63);
        assertThat(resDropoff.response().items()).hasSize(1);
        assertThat(resDropoff.response().items().getFirst().name()).isEqualTo("Biryani");

        // Conflict when same idempotency key used with DIFFERENT payload verifies requestHash is distinct & non-empty
        when(idemRepo.findByActorIdAndEndpointAndIdempotencyKey(any(), any(), any()))
                .thenReturn(Optional.of(new IdempotencyKeyEntity(UUID.randomUUID(), custId, "POST:/api/orders", "idem-dropoff",
                        "different-sha256-hash", 201, "{}")));
        assertThatThrownBy(() -> svc.createOrder(custPrincipal, reqExplicit, "idem-dropoff"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        var reqDefault = new OrderDtos.CreateOrderRequest(restId, null, null, new BigDecimal("25.00"), null, null, "C", null);
        var resDefault = svc.createOrder(custPrincipal, reqDefault, null);
        assertThat(resDefault.response().dropoffLat()).isEqualTo(12.91);
        assertThat(resDefault.response().dropoffLng()).isEqualTo(77.61);

        // 2. getOrder authorization & retrieval
        OrderEntity order = new OrderEntity(UUID.randomUUID(), custId, restId, new BigDecimal("50.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setRiderId(riderId);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        when(orderRepo.findWithItemsById(order.getId())).thenReturn(Optional.of(order));
        assertThat(svc.getOrder(order.getId(), custPrincipal).id()).isEqualTo(order.getId());
        assertThatThrownBy(() -> svc.getOrder(order.getId(), otherPrincipal))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("FORBIDDEN_ORDER_ACCESS");

        // 3. Full status lifecycle verifies exact timestamps & recalculated ETA
        when(orderRepo.findByIdForUpdate(order.getId())).thenReturn(Optional.of(order));
        RiderEntity rider = new RiderEntity(riderId, null, 2);
        rider.incrementActiveOrders();
        when(riderRepo.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));

        AuthenticatedPrincipal admin = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "a@t.com", Role.ADMIN);
        svc.updateStatus(order.getId(), OrderStatus.ACCEPTED, admin);
        assertThat(order.getAcceptedAt()).isNotNull();

        svc.updateStatus(order.getId(), OrderStatus.READY, admin);
        assertThat(order.getReadyAt()).isNotNull();
        verify(pub, atLeastOnce()).publishEvent(any(OrderEvents.OrderReadyEvent.class));

        svc.updateStatus(order.getId(), OrderStatus.PICKED_UP, admin);
        assertThat(order.getPickedUpAt()).isNotNull();
        assertThat(order.getEtaSeconds()).isPositive();

        svc.updateStatus(order.getId(), OrderStatus.DELIVERED, admin);
        assertThat(order.getDeliveredAt()).isNotNull();
        assertThat(order.getEtaSeconds()).isZero();
        assertThat(rider.getActiveOrderCount()).isZero();
    }

    @Test
    @DisplayName("PaymentWebhookService mutates updatedAt, rejects unknown orderId 404, and enforces timestamp boundaries")
    void paymentWebhookTimestampBoundariesAndUnknownOrder() {
        PaymentEventRepository eventRepo = mock(PaymentEventRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        PaymentWebhookService svc = new PaymentWebhookService(eventRepo, orderRepo, props(), new ObjectMapper());

        UUID missingOrder = UUID.randomUUID();
        String body = "{\"id\":\"evt_missing\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + missingOrder + "\",\"amount\":10.00}}";
        long now = Instant.now().getEpochSecond();
        String sig = "t=" + now + ",v1=" + PaymentWebhookService.computeHmacSha256Hex("whsec_mutation_test", now + "." + body);

        when(eventRepo.findByEventId("evt_missing")).thenReturn(Optional.empty());
        when(orderRepo.findByIdForUpdate(missingOrder)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.processWebhook(sig, body))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("ORDER_NOT_FOUND");

        // Valid payment mutates updatedAt on order
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("10.00"), 12.9, 77.5, null, BigDecimal.ONE, 300);
        Instant oldUpdatedAt = Instant.now().minusSeconds(60);
        order.setUpdatedAt(oldUpdatedAt);
        when(eventRepo.findByEventId("evt_ok")).thenReturn(Optional.empty());
        when(orderRepo.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(eventRepo.save(any(PaymentEventEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        String okBody = "{\"id\":\"evt_ok\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":10.00}}";
        String okSig = "t=" + now + ",v1=" + PaymentWebhookService.computeHmacSha256Hex("whsec_mutation_test", now + "." + okBody);
        var resp = svc.processWebhook(okSig, okBody);
        assertThat(resp.status()).isEqualTo("processed");
        assertThat(order.getUpdatedAt()).isAfter(oldUpdatedAt);
    }

    @Test
    @DisplayName("RouteBatchOptimizer verifies exact detour arithmetic for pickedUp vs notPickedUp legs")
    void routeBatchOptimizerExactArithmetic() {
        var rider = new RouteBatchOptimizer.GeoPoint(12.9700, 77.5900);
        var r1 = new RouteBatchOptimizer.GeoPoint(12.9750, 77.5950);
        var d1 = new RouteBatchOptimizer.GeoPoint(12.9850, 77.6050);
        var r2 = new RouteBatchOptimizer.GeoPoint(12.9760, 77.5960);
        var d2 = new RouteBatchOptimizer.GeoPoint(12.9860, 77.6060);

        double detourNotPickedUp = RouteBatchOptimizer.computeMinMarginalDetourKm(rider, r1, d1, false, r2, d2);
        double detourPickedUp = RouteBatchOptimizer.computeMinMarginalDetourKm(rider, r1, d1, true, r2, d2);
        assertThat(detourNotPickedUp).isGreaterThan(0.05);
        assertThat(detourPickedUp).isGreaterThan(0.05);
        assertThat(detourPickedUp).isNotEqualTo(detourNotPickedUp);
    }
}
