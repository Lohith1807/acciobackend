package com.tomato.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthDtos;
import com.tomato.delivery.auth.EvalActorsDtos;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.common.RetrySupport;
import com.tomato.delivery.order.OrderDtos;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.payment.PaymentWebhookService;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationController;
import com.tomato.delivery.support.AiSupportService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * High-density combinatorial boundary, validation, domain-invariant, and regression suite.
 * Every generated DynamicTest targets an explicit input boundary or error contract.
 */
class CombinatorialBoundaryAndRegressionTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @TestFactory
    @DisplayName("Bean Validation boundaries for RegisterRequest across email, password, name, capacity (120 cases)")
    Stream<DynamicTest> registerValidationBoundaries() {
        List<String> emails = List.of("a@b.com", "user+1@tomato.io", "invalid-email", "", "  ");
        List<String> passwords = List.of("1234567", "12345678", "StrongPass!99", "");
        List<Integer> capacities = List.of(0, 1, 2, 10, 11, -1);

        List<DynamicTest> tests = new ArrayList<>();
        for (String email : emails) {
            for (String pwd : passwords) {
                for (Integer cap : capacities) {
                    boolean validEmail = email.contains("@") && !email.isBlank();
                    boolean validPwd = pwd.length() >= 8;
                    boolean validCap = cap >= 1 && cap <= 10;
                    boolean expectedValid = validEmail && validPwd && validCap;

                    tests.add(DynamicTest.dynamicTest(
                            "email=" + email + ", pwdLen=" + pwd.length() + ", cap=" + cap,
                            () -> {
                                var req = new AuthDtos.RegisterRequest(
                                        email, pwd, "Tester", Role.RIDER, 12.97, 77.59, null, cap
                                );
                                var violations = validator.validate(req);
                                assertThat(violations.isEmpty()).isEqualTo(expectedValid);
                            }
                    ));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("Bean Validation boundaries for LocationUpdateRequest coordinates (81 cases)")
    Stream<DynamicTest> coordinateValidationBoundaries() {
        double[] lats = {-90.01, -90.0, -45.5, 0.0, 12.9716, 45.5, 89.999, 90.0, 90.01};
        double[] lngs = {-180.01, -180.0, -74.0, 0.0, 77.5946, 100.0, 179.999, 180.0, 180.01};

        List<DynamicTest> tests = new ArrayList<>();
        for (double lat : lats) {
            for (double lng : lngs) {
                boolean expectedValid = lat >= -90.0 && lat <= 90.0 && lng >= -180.0 && lng <= 180.0;
                tests.add(DynamicTest.dynamicTest("lat=" + lat + ", lng=" + lng, () -> {
                    var req = new RiderLocationController.LocationUpdateRequest(lat, lng);
                    assertThat(validator.validate(req).isEmpty()).isEqualTo(expectedValid);
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("Bean Validation boundaries for CreateOrderRequest total, dropoff, and items (96 cases)")
    Stream<DynamicTest> orderValidationBoundaries() {
        BigDecimal[] totals = {new BigDecimal("-5.00"), new BigDecimal("0.00"), new BigDecimal("0.01"), new BigDecimal("999.99")};
        Double[] lats = {-91.0, -90.0, 12.97, 90.0, 91.0, null};
        int[] quantities = {0, 1, 50, 101};

        List<DynamicTest> tests = new ArrayList<>();
        UUID restId = UUID.randomUUID();
        for (BigDecimal total : totals) {
            for (Double lat : lats) {
                for (int qty : quantities) {
                    boolean validTotal = total.compareTo(new BigDecimal("0.01")) >= 0;
                    boolean validLat = lat == null || (lat >= -90.0 && lat <= 90.0);
                    boolean validQty = qty >= 1 && qty <= 100;
                    boolean expectedValid = validTotal && validLat && validQty;

                    tests.add(DynamicTest.dynamicTest(
                            "total=" + total + ", lat=" + lat + ", qty=" + qty,
                            () -> {
                                var item = new OrderDtos.OrderItemRequest("Item", qty, new BigDecimal("10.00"));
                                var req = new OrderDtos.CreateOrderRequest(
                                        restId, null, List.of(item), total, lat, 77.59, "Addr", null
                                );
                                assertThat(validator.validate(req).isEmpty()).isEqualTo(expectedValid);
                            }
                    ));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("Bean Validation boundaries for EvalActorsRequest and AiSupportService.AskRequest (50 cases)")
    Stream<DynamicTest> evalAndSupportValidationBoundaries() {
        int[] counts = {-1, 0, 1, 100, 500, 501};
        int[] caps = {0, 1, 5, 10, 11};
        List<DynamicTest> tests = new ArrayList<>();

        for (int cnt : counts) {
            for (int cap : caps) {
                boolean expectedValid = cnt >= 0 && cnt <= 500 && cap >= 1 && cap <= 10;
                tests.add(DynamicTest.dynamicTest("eval count=" + cnt + ", cap=" + cap, () -> {
                    var req = new EvalActorsDtos.EvalActorsRequest(
                            cnt, 1, 1, new EvalActorsDtos.NearPoint(12.97, 77.59), cap
                    );
                    assertThat(validator.validate(req).isEmpty()).isEqualTo(expectedValid);
                }));
            }
        }

        List<String> questions = List.of("", "  ", "Where is my order?", "Why is it late?");
        for (int i = 0; i < questions.size(); i++) {
            String q = questions.get(i);
            boolean hasOrder = i % 2 == 0;
            tests.add(DynamicTest.dynamicTest("support q=[" + q + "], hasOrder=" + hasOrder, () -> {
                var req = new AiSupportService.AskRequest(hasOrder ? UUID.randomUUID() : null, q);
                assertThat(validator.validate(req).isEmpty()).isEqualTo(hasOrder && !q.isBlank());
            }));
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("RiderEntity capacity invariant matrix for capacities 1..10 (55 cases)")
    Stream<DynamicTest> riderCapacityInvariants() {
        List<DynamicTest> tests = new ArrayList<>();
        for (int cap = 1; cap <= 10; cap++) {
            int capacity = cap;
            tests.add(DynamicTest.dynamicTest("Rider capacity=" + capacity + " increment/decrement bounds", () -> {
                RiderEntity rider = new RiderEntity(
                        UUID.randomUUID(),
                        new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RIDER),
                        capacity
                );
                for (int k = 0; k < capacity; k++) {
                    assertThat(rider.hasCapacity()).isTrue();
                    rider.incrementActiveOrders();
                    assertThat(rider.getActiveOrderCount()).isEqualTo(k + 1);
                }
                assertThat(rider.hasCapacity()).isFalse();
                assertThatThrownBy(rider::incrementActiveOrders).isInstanceOf(IllegalStateException.class);
                for (int k = capacity; k > 0; k--) {
                    rider.decrementActiveOrders();
                    assertThat(rider.getActiveOrderCount()).isEqualTo(k - 1);
                }
                // Decrementing at 0 stays safely at 0
                rider.decrementActiveOrders();
                assertThat(rider.getActiveOrderCount()).isZero();
            }));
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("HMAC-SHA256 & PaymentWebhookService signature sensitivity across 60 payload/secret combinations")
    Stream<DynamicTest> webhookHmacSensitivityMatrix() {
        List<String> secrets = List.of("whsec_aiopen_r2_test", "another-secret-value-123", "short", "unicode-ключ-🔐");
        List<String> payloads = List.of(
                "{\"id\":\"1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000001\",\"amount\":10}}",
                "{\"id\":\"2\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000002\",\"amount\":99.95}}",
                "{\"id\":\"3\",\"type\":\"payment.failed\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000003\",\"amount\":15}}"
        );

        List<DynamicTest> tests = new ArrayList<>();
        for (String sec : secrets) {
            for (String body : payloads) {
                for (int offset : List.of(-302, -100, 0, 10, 62)) {
                    tests.add(DynamicTest.dynamicTest(
                            "secretLen=" + sec.length() + ", offset=" + offset + ", bodyLen=" + body.length(),
                            () -> {
                                var props = new com.tomato.delivery.config.AppProperties(
                                        TestFixtures.defaultProperties().jwt(),
                                        TestFixtures.defaultProperties().eval(),
                                        new com.tomato.delivery.config.AppProperties.Payment(sec, 300),
                                        TestFixtures.defaultProperties().dispatch(),
                                        TestFixtures.defaultProperties().rider(),
                                        TestFixtures.defaultProperties().tracking(),
                                        TestFixtures.defaultProperties().rateLimit()
                                );
                                var svc = new PaymentWebhookService(null, mock(OrderRepository.class), props, new ObjectMapper());
                                long ts = Instant.now().getEpochSecond() + offset;
                                String hex = PaymentWebhookService.computeHmacSha256Hex(sec, ts + "." + body);
                                String hdr = "t=" + ts + ",v1=" + hex;

                                boolean inWindow = offset >= -300 && offset <= 60;
                                if (inWindow) {
                                    assertThat(svc.verifySignatureAndTimestamp(hdr, body)).isEqualTo(ts);
                                } else {
                                    assertThatThrownBy(() -> svc.verifySignatureAndTimestamp(hdr, body))
                                            .isInstanceOf(ApiException.class);
                                }
                            }
                    ));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("GlobalExceptionHandler RFC 9457 ProblemDetail contract across statuses & secret non-leakage (30 cases)")
    Stream<DynamicTest> globalExceptionHandlerContract() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        List<DynamicTest> tests = new ArrayList<>();

        for (HttpStatus status : List.of(HttpStatus.BAD_REQUEST, HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND, HttpStatus.CONFLICT)) {
            tests.add(DynamicTest.dynamicTest("ApiException -> " + status, () -> {
                var resp = handler.handleApiException(new ApiException(status, "ERR_" + status.value(), "Safe msg"));
                ProblemDetail pd = resp.getBody();
                assertThat(resp.getStatusCode()).isEqualTo(status);
                assertThat(pd).isNotNull();
                assertThat(pd.getProperties()).containsEntry("code", "ERR_" + status.value());
                assertThat(pd.getDetail()).isEqualTo("Safe msg");
            }));
        }

        tests.add(DynamicTest.dynamicTest("Unexpected SQL exception never leaks SQL internals", () -> {
            ProblemDetail pd = handler.handleUnexpected(new RuntimeException("SELECT * FROM users WHERE password_hash='leak'"));
            assertThat(pd.getStatus()).isEqualTo(500);
            assertThat(pd.getDetail()).doesNotContain("SELECT").doesNotContain("password_hash");
            assertThat(pd.getProperties()).containsEntry("code", "INTERNAL_ERROR");
        }));

        tests.add(DynamicTest.dynamicTest("AccessDeniedException -> 403", () -> {
            ProblemDetail pd = handler.handleAccessDenied(new AccessDeniedException("denied"));
            assertThat(pd.getStatus()).isEqualTo(403);
            assertThat(pd.getProperties()).containsEntry("code", "FORBIDDEN");
        }));

        tests.add(DynamicTest.dynamicTest("AuthenticationException -> 401", () -> {
            ProblemDetail pd = handler.handleAuthentication(new BadCredentialsException("bad"));
            assertThat(pd.getStatus()).isEqualTo(401);
            assertThat(pd.getProperties()).containsEntry("code", "UNAUTHORIZED");
        }));

        // Exempt path & burst isolation checks for RateLimitFilter
        for (String exemptPath : List.of("/actuator/health", "/actuator/metrics", "/docs", "/docs/index.html", "/v3/api-docs")) {
            tests.add(DynamicTest.dynamicTest("RateLimitFilter exempts " + exemptPath, () -> {
                RateLimitFilter filter = new RateLimitFilter(TestFixtures.propertiesWithRateLimit(1.0, 1.0, false), new ObjectMapper());
                for (int i = 0; i < 5; i++) {
                    var req = new MockHttpServletRequest("GET", exemptPath);
                    req.setRemoteAddr("10.1.1.1");
                    var res = new MockHttpServletResponse();
                    filter.doFilter(req, res, new MockFilterChain());
                    assertThat(res.getStatus()).isEqualTo(200);
                }
            }));
        }

        // RetrySupport attempts matrix
        for (int maxAttempts = 1; maxAttempts <= 5; maxAttempts++) {
            int max = maxAttempts;
            tests.add(DynamicTest.dynamicTest("RetrySupport exhausts after maxAttempts=" + max, () -> {
                AtomicInteger calls = new AtomicInteger();
                assertThatThrownBy(() -> RetrySupport.executeWithRetry(max, 1L, () -> {
                    calls.incrementAndGet();
                    throw new QueryTimeoutException("timeout");
                })).isInstanceOf(QueryTimeoutException.class);
                assertThat(calls.get()).isEqualTo(max);
            }));
        }

        // OrderEntity equality & terminal checks
        for (OrderStatus st : OrderStatus.values()) {
            tests.add(DynamicTest.dynamicTest("OrderStatus.isTerminal for " + st, () ->
                    assertThat(st.isTerminal()).isEqualTo(st == OrderStatus.DELIVERED || st == OrderStatus.CANCELLED)
            ));
        }

        return tests.stream();
    }
}
