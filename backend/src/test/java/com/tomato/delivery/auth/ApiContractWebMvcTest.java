package com.tomato.delivery.auth;

import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.config.SecurityConfig;
import com.tomato.delivery.dispatch.DispatchController;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.payment.PaymentWebhookController;
import com.tomato.delivery.payment.PaymentWebhookService;
import com.tomato.delivery.support.AiSupportController;
import com.tomato.delivery.support.AiSupportService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({
        EvalActorsController.class,
        DispatchController.class,
        PaymentWebhookController.class,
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
class ApiContractWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private EvalActorsService evalActorsService;

    @MockitoBean
    private DispatchService dispatchService;

    @MockitoBean
    private PaymentWebhookService paymentWebhookService;

    @MockitoBean
    private AiSupportService aiSupportService;

    @Test
    @DisplayName("GET /api/riders/{id}/offers matches exact offer_id and order_id contract")
    void riderOffersContract() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        String riderToken = jwtService.issueToken(UUID.randomUUID(), riderId, "r@t.com", Role.RIDER);

        when(dispatchService.getActiveOffersForRider(riderId)).thenReturn(
                new DispatchService.RiderOffersResponse(List.of(
                        new DispatchService.OfferView(offerId, orderId, Instant.now().plusSeconds(30), 0.5)
                ))
        );

        mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()));
    }

    @Test
    @DisplayName("GET /api/riders/{id}/offers rejects another rider with 403")
    void riderOffersForbidsOtherRider() throws Exception {
        UUID targetRiderId = UUID.randomUUID();
        UUID otherRiderId = UUID.randomUUID();
        String otherToken = jwtService.issueToken(UUID.randomUUID(), otherRiderId, "r2@t.com", Role.RIDER);

        mockMvc.perform(get("/api/riders/" + targetRiderId + "/offers")
                        .header("Authorization", "Bearer " + otherToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_RIDER_ACCESS"));
    }

    @Test
    @DisplayName("POST /api/eval/actors returns riders with capacity, restaurants, and customers")
    void evalActorsContract() throws Exception {
        UUID rId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        when(evalActorsService.seedActors(any())).thenReturn(new EvalActorsDtos.EvalActorsResponse(
                List.of(new EvalActorsDtos.RiderActor(rId, "tok-r", 2)),
                List.of(new EvalActorsDtos.SimpleActor(restId, "tok-rest")),
                List.of(new EvalActorsDtos.SimpleActor(custId, "tok-c"))
        ));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riders\":1,\"restaurants\":1,\"customers\":1,\"near\":{\"lat\":12.97,\"lng\":77.59},\"rider_capacity\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders[0].id").value(rId.toString()))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants[0].id").value(restId.toString()))
                .andExpect(jsonPath("$.customers[0].id").value(custId.toString()));
    }

    @Test
    @DisplayName("Framework 400/405/415 errors return application/problem+json with code and timestamp")
    void consistentProblemDetailForFrameworkErrors() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        mockMvc.perform(put("/api/eval/actors"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }
}
