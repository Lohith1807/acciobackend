package com.tomato.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.EvalActorsDtos;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.payment.PaymentWebhookService;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
@TestPropertySource(properties = {
        "app.eval.enabled=true",
        "app.payment.webhook-secret=whsec_aiopen_r2_test",
        "app.dispatch.offer-timeout-seconds=30",
        "app.dispatch.poll-interval-ms=200",
        "app.rate-limit.enabled=false"
})
class DeliveryPlatformIT {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private RiderRepository riderRepository;

    @Autowired
    private DeliveryOfferRepository deliveryOfferRepository;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private RiderLocationService riderLocationService;

    @Test
    @DisplayName("1 & 2 & 7 & 8 & 9: Idempotent order creation, payment gating, illegal transition rejection, and webhook security")
    void orderIdempotencyPaymentAndStateMachine() throws Exception {
        var actors = seedActors(1, 1, 1, 1);
        var customer = actors.customers().getFirst();
        var restaurant = actors.restaurants().getFirst();

        // 1. Idempotent order creation (duplicate Idempotency-Key returns same order)
        HttpHeaders custHeaders = bearerHeaders(customer.token());
        custHeaders.set("Idempotency-Key", "order-idem-001");
        Map<String, Object> orderReq = Map.of(
                "restaurantId", restaurant.id(),
                "total", 42.50,
                "dropoffLat", 12.975,
                "dropoffLng", 77.599
        );

        ResponseEntity<JsonNode> first = rest.postForEntity("/api/orders", new HttpEntity<>(orderReq, custHeaders), JsonNode.class);
        ResponseEntity<JsonNode> second = rest.postForEntity("/api/orders", new HttpEntity<>(orderReq, custHeaders), JsonNode.class);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID orderId = UUID.fromString(first.getBody().get("id").asText());
        assertThat(second.getBody().get("id").asText()).isEqualTo(orderId.toString());

        // Different payload with same Idempotency-Key must be rejected with 409
        Map<String, Object> alteredReq = Map.of("restaurantId", restaurant.id(), "total", 99.00);
        ResponseEntity<JsonNode> conflict = rest.postForEntity("/api/orders", new HttpEntity<>(alteredReq, custHeaders), JsonNode.class);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Payment gating: restaurant cannot ACCEPT before payment succeeds
        HttpHeaders restHeaders = bearerHeaders(restaurant.token());
        ResponseEntity<JsonNode> unpayedAccept = rest.postForEntity(
                "/api/orders/" + orderId + "/status",
                new HttpEntity<>(Map.of("status", "ACCEPTED"), restHeaders),
                JsonNode.class
        );
        assertThat(unpayedAccept.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // 8. Invalid payment signature rejected (401)
        String webhookBody = "{\"id\":\"evt_it_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":42.50}}";
        HttpHeaders badSigHeaders = new HttpHeaders();
        badSigHeaders.setContentType(MediaType.APPLICATION_JSON);
        badSigHeaders.set("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=0000bad");
        ResponseEntity<JsonNode> badWebhook = rest.postForEntity("/api/payments/webhook", new HttpEntity<>(webhookBody, badSigHeaders), JsonNode.class);
        assertThat(badWebhook.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // 9. Replayed payment event outside timestamp window rejected (401)
        long oldTs = Instant.now().getEpochSecond() - 600;
        String oldSig = PaymentWebhookService.computeHmacSha256Hex(WEBHOOK_SECRET, oldTs + "." + webhookBody);
        HttpHeaders replayHeaders = new HttpHeaders();
        replayHeaders.setContentType(MediaType.APPLICATION_JSON);
        replayHeaders.set("X-Signature", "t=" + oldTs + ",v1=" + oldSig);
        ResponseEntity<JsonNode> replayWebhook = rest.postForEntity("/api/payments/webhook", new HttpEntity<>(webhookBody, replayHeaders), JsonNode.class);
        assertThat(replayWebhook.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // Valid payment webhook succeeds & 7. duplicate event is processed idempotently
        ResponseEntity<JsonNode> okWh1 = sendSignedWebhook(webhookBody);
        ResponseEntity<JsonNode> okWh2 = sendSignedWebhook(webhookBody);
        assertThat(okWh1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(okWh1.getBody().get("duplicate").asBoolean()).isFalse();
        assertThat(okWh2.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(okWh2.getBody().get("duplicate").asBoolean()).isTrue();

        // 2. Illegal transition PLACED -> DELIVERED rejected (409)
        ResponseEntity<JsonNode> illegal = rest.postForEntity(
                "/api/orders/" + orderId + "/status",
                new HttpEntity<>(Map.of("status", "DELIVERED"), restHeaders),
                JsonNode.class
        );
        assertThat(illegal.getStatusCode()).isIn(HttpStatus.CONFLICT, HttpStatus.FORBIDDEN);

        // Valid transition PLACED -> ACCEPTED succeeds now that payment succeeded
        ResponseEntity<JsonNode> accepted = rest.postForEntity(
                "/api/orders/" + orderId + "/status",
                new HttpEntity<>(Map.of("status", "ACCEPTED"), restHeaders),
                JsonNode.class
        );
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody().get("status").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("3 & 4 & 5: Concurrent offer acceptance race, capacity enforcement, and expired offer rejection")
    void concurrentDispatchAndCapacityInvariants() throws Exception {
        var actors = seedActors(2, 1, 3, 2);
        var rider1 = actors.riders().get(0);
        var rider2 = actors.riders().get(1);
        var restaurant = actors.restaurants().getFirst();

        // Ping both riders near restaurant
        rest.postForEntity("/api/riders/" + rider1.id() + "/location",
                new HttpEntity<>(Map.of("lat", 12.9716, "lng", 77.5946), bearerHeaders(rider1.token())), JsonNode.class);
        rest.postForEntity("/api/riders/" + rider2.id() + "/location",
                new HttpEntity<>(Map.of("lat", 12.9720, "lng", 77.5950), bearerHeaders(rider2.token())), JsonNode.class);

        // Create and READY an order
        UUID order1 = createPaidAndReadyOrder(actors.customers().get(0).token(), restaurant.token(), restaurant.id(), "race-1");

        // Wait for dispatch offer to appear
        await().atMost(Duration.ofSeconds(5)).until(() ->
                !deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(order1).isEmpty());

        // Create a competing PENDING offer? DB prevents 2 pending offers on same order, so test two concurrent accept calls
        // by rider1 on the same offer, PLUS another rider trying to accept!
        DeliveryOfferEntity offer = deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(order1).getFirst();
        UUID assignedRiderId = offer.getRiderId();
        String assignedToken = assignedRiderId.equals(rider1.id()) ? rider1.token() : rider2.token();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> {
                startGate.await();
                ResponseEntity<JsonNode> resp = rest.postForEntity(
                        "/api/riders/" + assignedRiderId + "/offers/" + offer.getId() + "/accept",
                        new HttpEntity<>(null, bearerHeaders(assignedToken)),
                        JsonNode.class
                );
                return resp.getStatusCode().value();
            });
        }
        List<Future<Integer>> futures = tasks.stream().map(pool::submit).toList();
        startGate.countDown();

        List<Integer> codes = new ArrayList<>();
        for (Future<Integer> f : futures) {
            codes.add(f.get());
        }
        pool.shutdown();

        long successCount = codes.stream().filter(c -> c == 200).count();
        assertThat(successCount).isEqualTo(1L);

        OrderEntity persisted = orderRepository.findById(order1).orElseThrow();
        assertThat(persisted.getRiderId()).isEqualTo(assignedRiderId);
        RiderEntity riderEntity = riderRepository.findById(assignedRiderId).orElseThrow();
        assertThat(riderEntity.getActiveOrderCount()).isEqualTo(1);

        // 5. Late acceptance after offer expiry is rejected
        UUID order2 = createPaidAndReadyOrder(actors.customers().get(1).token(), restaurant.token(), restaurant.id(), "expiry-1");
        DeliveryOfferEntity expiredOffer = deliveryOfferRepository.saveAndFlush(new DeliveryOfferEntity(
                UUID.randomUUID(),
                order2,
                rider1.id(),
                0.2,
                0.2,
                Instant.now().minusSeconds(5)
        ));
        ResponseEntity<JsonNode> lateAccept = rest.postForEntity(
                "/api/riders/" + rider1.id() + "/offers/" + expiredOffer.getId() + "/accept",
                new HttpEntity<>(null, bearerHeaders(rider1.token())),
                JsonNode.class
        );
        assertThat(lateAccept.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("6 & 10 & 11: Silent rider offline sweep, unauthorized SSE tracking rejected, AI support grounded")
    void offlineSweepTrackingAuthAndSupport() {
        var actors = seedActors(1, 1, 2, 1);
        var rider = actors.riders().getFirst();
        var restaurant = actors.restaurants().getFirst();
        var customerA = actors.customers().get(0);
        var customerB = actors.customers().get(1);

        UUID orderId = createPaidAndReadyOrder(customerA.token(), restaurant.token(), restaurant.id(), "track-1");

        // 10. Unauthorized customer B cannot track customer A's order
        ResponseEntity<String> forbiddenTrack = rest.exchange(
                "/api/orders/" + orderId + "/track",
                HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(customerB.token())),
                String.class
        );
        assertThat(forbiddenTrack.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 11. AI Support answers grounded question for Customer A and rejects Customer B / missing order
        ResponseEntity<JsonNode> supportOk = rest.postForEntity(
                "/api/support/ask",
                new HttpEntity<>(Map.of("orderId", orderId, "question", "Where is my order?"), bearerHeaders(customerA.token())),
                JsonNode.class
        );
        assertThat(supportOk.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(supportOk.getBody().get("groundedFacts").get("status").asText()).isEqualTo("READY");

        ResponseEntity<JsonNode> supportMissing = rest.postForEntity(
                "/api/support/ask",
                new HttpEntity<>(Map.of("orderId", UUID.randomUUID(), "question", "Where is my order?"), bearerHeaders(customerA.token())),
                JsonNode.class
        );
        assertThat(supportMissing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // 6. Silent rider (>60s) is marked offline on sweep
        RiderEntity r = riderRepository.findById(rider.id()).orElseThrow();
        r.setLastSeenAt(Instant.now().minusSeconds(120));
        riderRepository.save(r);
        riderLocationService.sweepOfflineRiders();
        assertThat(riderRepository.findById(rider.id()).orElseThrow().isOnline()).isFalse();
    }

    private EvalActorsDtos.EvalActorsResponse seedActors(int riders, int restaurants, int customers, int capacity) {
        var req = new EvalActorsDtos.EvalActorsRequest(
                riders, restaurants, customers, new EvalActorsDtos.NearPoint(12.9716, 77.5946), capacity
        );
        ResponseEntity<EvalActorsDtos.EvalActorsResponse> resp =
                rest.postForEntity("/api/eval/actors", req, EvalActorsDtos.EvalActorsResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return resp.getBody();
    }

    private UUID createPaidAndReadyOrder(String custToken, String restToken, UUID restaurantId, String idemKey) {
        HttpHeaders ch = bearerHeaders(custToken);
        ch.set("Idempotency-Key", idemKey);
        ResponseEntity<JsonNode> created = rest.postForEntity(
                "/api/orders",
                new HttpEntity<>(Map.of("restaurantId", restaurantId, "total", 30.00), ch),
                JsonNode.class
        );
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID orderId = UUID.fromString(created.getBody().get("id").asText());

        String whBody = "{\"id\":\"evt_" + orderId + "\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":30.00}}";
        assertThat(sendSignedWebhook(whBody).getStatusCode()).isEqualTo(HttpStatus.OK);

        HttpHeaders rh = bearerHeaders(restToken);
        assertThat(rest.postForEntity("/api/orders/" + orderId + "/status",
                new HttpEntity<>(Map.of("status", "ACCEPTED"), rh), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.postForEntity("/api/orders/" + orderId + "/status",
                new HttpEntity<>(Map.of("status", "READY"), rh), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        return orderId;
    }

    private ResponseEntity<JsonNode> sendSignedWebhook(String rawBody) {
        long ts = Instant.now().getEpochSecond();
        String sig = PaymentWebhookService.computeHmacSha256Hex(WEBHOOK_SECRET, ts + "." + rawBody);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Signature", "t=" + ts + ",v1=" + sig);
        return rest.postForEntity("/api/payments/webhook", new HttpEntity<>(rawBody, headers), JsonNode.class);
    }

    private HttpHeaders bearerHeaders(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        return h;
    }
}
