package com.tomato.delivery;

import com.tomato.delivery.auth.AuthController;
import com.tomato.delivery.auth.AuthDtos;
import com.tomato.delivery.auth.AuthService;
import com.tomato.delivery.auth.EvalActorsController;
import com.tomato.delivery.auth.EvalActorsDtos;
import com.tomato.delivery.auth.EvalActorsService;
import com.tomato.delivery.auth.JwtAuthenticationFilter;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.config.SecurityConfig;
import com.tomato.delivery.dispatch.DispatchController;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.order.OrderController;
import com.tomato.delivery.order.OrderDtos;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.payment.PaymentWebhookController;
import com.tomato.delivery.payment.PaymentWebhookService;
import com.tomato.delivery.rider.RiderLocationController;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.support.AiSupportController;
import com.tomato.delivery.support.AiSupportService;
import com.tomato.delivery.support.SupportOrderTool;
import com.tomato.delivery.tracking.TrackingController;
import com.tomato.delivery.tracking.TrackingService;
import io.restassured.http.ContentType;
import io.restassured.module.mockmvc.RestAssuredMockMvc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.context.WebApplicationContext;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.module.mockmvc.RestAssuredMockMvc.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@WebMvcTest({
        AuthController.class,
        EvalActorsController.class,
        OrderController.class,
        DispatchController.class,
        RiderLocationController.class,
        PaymentWebhookController.class,
        TrackingController.class,
        AiSupportController.class
})
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class, RateLimitFilter.class, GlobalExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-at-least-32-bytes-long-for-hs256",
        "app.jwt.expiration-seconds=3600",
        "app.eval.enabled=true",
        "app.rate-limit.enabled=false"
})
class RestAssuredApiContractWebMvcTest {

    @Autowired private WebApplicationContext context;
    @Autowired private JwtService jwtService;

    @MockitoBean private AuthService authService;
    @MockitoBean private EvalActorsService evalActorsService;
    @MockitoBean private OrderService orderService;
    @MockitoBean private DispatchService dispatchService;
    @MockitoBean private RiderLocationService riderLocationService;
    @MockitoBean private PaymentWebhookService paymentWebhookService;
    @MockitoBean private TrackingService trackingService;
    @MockitoBean private AiSupportService aiSupportService;

    @BeforeEach
    void initRestAssured() {
        RestAssuredMockMvc.webAppContextSetup(context);
    }

    @TestFactory
    @DisplayName("REST Assured: Unauthenticated requests to all protected routes return 401 ProblemDetail")
    Stream<DynamicTest> unauthenticatedAccessBlockedAcrossRoutes() {
        UUID id = UUID.randomUUID();
        List<String[]> routes = List.of(
                new String[]{"GET", "/api/auth/me"},
                new String[]{"POST", "/api/orders"},
                new String[]{"GET", "/api/orders/" + id},
                new String[]{"POST", "/api/orders/" + id + "/status"},
                new String[]{"GET", "/api/orders/" + id + "/track"},
                new String[]{"POST", "/api/riders/" + id + "/location"},
                new String[]{"GET", "/api/riders/" + id + "/offers"},
                new String[]{"POST", "/api/riders/" + id + "/offers/" + id + "/accept"},
                new String[]{"POST", "/api/support/ask"}
        );
        return routes.stream().map(r -> DynamicTest.dynamicTest(r[0] + " " + r[1] + " -> 401", () ->
                given()
                        .contentType(ContentType.JSON)
                        .body("{}")
                .when()
                        .request(r[0], r[1])
                .then()
                        .statusCode(401)
                        .body("code", equalTo("UNAUTHORIZED"))
        ));
    }

    @ParameterizedTest(name = "REST Assured: Rider location coordinate boundary lat={0}, lng={1} -> status={2}")
    @CsvSource({
            "-90.0, -180.0, 200",
            "90.0, 180.0, 200",
            "0.0, 0.0, 200",
            "-90.01, 0.0, 400",
            "90.01, 0.0, 400",
            "0.0, -180.01, 400",
            "0.0, 180.01, 400"
    })
    void riderLocationCoordinateBoundaries(double lat, double lng, int expectedStatus) {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.issueToken(UUID.randomUUID(), riderId, "r@t.com", Role.RIDER);
        when(riderLocationService.recordPing(eq(riderId), eq(lat), eq(lng))).thenReturn(Instant.now());

        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"lat\":" + lat + ",\"lng\":" + lng + "}")
        .when()
                .post("/api/riders/" + riderId + "/location")
        .then()
                .statusCode(expectedStatus);
    }

    @ParameterizedTest(name = "REST Assured: Invalid order payloads return 400 ProblemDetail: [{0}]")
    @ValueSource(strings = {
            "{}",
            "{\"restaurantId\":null,\"total\":10}",
            "{\"restaurantId\":\"not-a-uuid\",\"total\":10}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"total\":0}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"total\":-1.00}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"dropoffLat\":95.0,\"total\":10}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"dropoffLng\":-190.0,\"total\":10}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"items\":[{\"name\":\"\",\"quantity\":1,\"unitPrice\":10}]}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"items\":[{\"name\":\"A\",\"quantity\":0,\"unitPrice\":10}]}",
            "{\"restaurantId\":\"00000000-0000-0000-0000-000000000001\",\"items\":[{\"name\":\"A\",\"quantity\":101,\"unitPrice\":10}]}"
    })
    void orderPayloadValidationBoundaries(String json) {
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "c@t.com", Role.CUSTOMER);
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body(json)
        .when()
                .post("/api/orders")
        .then()
                .statusCode(400);
    }

    @ParameterizedTest(name = "REST Assured: Invalid register payloads return 400: [{0}]")
    @ValueSource(strings = {
            "{}",
            "{\"email\":\"bad-email\",\"password\":\"Password123\",\"fullName\":\"A\",\"role\":\"CUSTOMER\"}",
            "{\"email\":\"a@b.com\",\"password\":\"short\",\"fullName\":\"A\",\"role\":\"CUSTOMER\"}",
            "{\"email\":\"a@b.com\",\"password\":\"Password123\",\"fullName\":\"\",\"role\":\"CUSTOMER\"}",
            "{\"email\":\"a@b.com\",\"password\":\"Password123\",\"fullName\":\"A\"}",
            "{\"email\":\"a@b.com\",\"password\":\"Password123\",\"fullName\":\"A\",\"role\":\"CUSTOMER\",\"capacity\":0}",
            "{\"email\":\"a@b.com\",\"password\":\"Password123\",\"fullName\":\"A\",\"role\":\"CUSTOMER\",\"capacity\":11}"
    })
    void authRegisterValidationBoundaries(String json) {
        given()
                .contentType(ContentType.JSON)
                .body(json)
        .when()
                .post("/api/auth/register")
        .then()
                .statusCode(400);
    }

    @TestFactory
    @DisplayName("REST Assured: Cross-rider access returns 403 across location, offers, and accept endpoints")
    Stream<DynamicTest> crossRiderAccessForbidden() {
        UUID ownerRider = UUID.randomUUID();
        UUID otherRider = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        List<DynamicTest> tests = new ArrayList<>();

        for (Role role : List.of(Role.CUSTOMER, Role.RESTAURANT, Role.RIDER)) {
            UUID actorId = role == Role.RIDER ? otherRider : UUID.randomUUID();
            String token = jwtService.issueToken(UUID.randomUUID(), actorId, "u@t.com", role);

            tests.add(DynamicTest.dynamicTest("POST location denied for " + role, () ->
                    given().header("Authorization", "Bearer " + token)
                            .contentType(ContentType.JSON)
                            .body("{\"lat\":12.97,\"lng\":77.59}")
                            .when().post("/api/riders/" + ownerRider + "/location")
                            .then().statusCode(403)
            ));
            tests.add(DynamicTest.dynamicTest("GET offers denied for " + role, () ->
                    given().header("Authorization", "Bearer " + token)
                            .when().get("/api/riders/" + ownerRider + "/offers")
                            .then().statusCode(403)
            ));
            tests.add(DynamicTest.dynamicTest("POST accept denied for " + role, () ->
                    given().header("Authorization", "Bearer " + token)
                            .when().post("/api/riders/" + ownerRider + "/offers/" + offerId + "/accept")
                            .then().statusCode(403)
            ));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("REST Assured: Support endpoint contract validates and returns grounded response")
    void supportAskContract() {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "c@t.com", Role.CUSTOMER);
        when(aiSupportService.answerQuestion(any(), any())).thenReturn(new AiSupportService.AskResponse(
                orderId,
                "Order " + orderId + " is READY",
                SupportOrderTool.DelayClassification.DISPATCH_SEARCHING_RIDER,
                new AiSupportService.GroundedFacts(OrderStatus.READY, PaymentStatus.SUCCEEDED, null, null, null, null, 450),
                List.of("fetchOrderSnapshot", "classifyDelay")
        ));

        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"order_id\":\"" + orderId + "\",\"question\":\"Where is my order?\"}")
        .when()
                .post("/api/support/ask")
        .then()
                .statusCode(200)
                .body("orderId", equalTo(orderId.toString()))
                .body("delayClassification", equalTo("DISPATCH_SEARCHING_RIDER"))
                .body("groundedFacts.status", equalTo("READY"));
    }

    @Test
    @DisplayName("REST Assured: Register and order creation contracts preserve required response fields")
    void registerAndOrderContracts() {
        UUID userId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();

        when(authService.register(any())).thenReturn(
                new AuthDtos.AuthResponse(userId, actorId, "new@tomato.local", Role.CUSTOMER, "jwt-token")
        );
        given()
                .contentType(ContentType.JSON)
                .body("{\"email\":\"new@tomato.local\",\"password\":\"StrongPass1!\",\"fullName\":\"New\",\"role\":\"CUSTOMER\"}")
        .when()
                .post("/api/auth/register")
        .then()
                .statusCode(201)
                .body("token", equalTo("jwt-token"))
                .body("role", equalTo("CUSTOMER"));

        String token = jwtService.issueToken(userId, actorId, "new@tomato.local", Role.CUSTOMER);
        when(orderService.createOrder(any(), any(), eq("k-rest-assured"))).thenReturn(
                new OrderService.CreateOrderResult(
                        new OrderDtos.OrderResponse(
                                orderId, actorId, restId, null, OrderStatus.PLACED, PaymentStatus.PENDING,
                                new BigDecimal("42.00"), "USD", 12.97, 77.59, null, BigDecimal.ONE, 600,
                                Instant.now(), null, null, null, null, null, null, List.of()
                        ), 201
                )
        );
        given()
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "k-rest-assured")
                .contentType(ContentType.JSON)
                .body("{\"restaurant_id\":\"" + restId + "\",\"amount\":42.00}")
        .when()
                .post("/api/orders")
        .then()
                .statusCode(201)
                .body("id", equalTo(orderId.toString()))
                .body("status", equalTo("PLACED"))
                .body("total", notNullValue());
    }
}
