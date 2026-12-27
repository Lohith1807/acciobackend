package com.tomato.delivery.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class PaymentWebhookCryptoTest {

    private static final String SECRET = "whsec_aiopen_r2_test";

    @Mock
    private PaymentEventRepository paymentEventRepository;
    @Mock
    private OrderRepository orderRepository;

    private PaymentWebhookService createService() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("test-secret-at-least-32-bytes-long-for-hs256", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment(SECRET, 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        return new PaymentWebhookService(paymentEventRepository, orderRepository, props, new ObjectMapper());
    }

    @Test
    @DisplayName("Should verify valid HMAC-SHA256 signature over raw body")
    void verifiesValidSignature() {
        PaymentWebhookService service = createService();
        long ts = Instant.now().getEpochSecond();
        String rawBody = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"00000000-0000-0000-0000-000000000001\",\"amount\":100}}";
        String sig = PaymentWebhookService.computeHmacSha256Hex(SECRET, ts + "." + rawBody);

        long verifiedTs = service.verifySignatureAndTimestamp("t=" + ts + ",v1=" + sig, rawBody);
        assertThat(verifiedTs).isEqualTo(ts);
    }

    @Test
    @DisplayName("Should reject signature when raw body whitespace is altered")
    void rejectsAlteredRawBody() {
        PaymentWebhookService service = createService();
        long ts = Instant.now().getEpochSecond();
        String rawBody = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}";
        String sig = PaymentWebhookService.computeHmacSha256Hex(SECRET, ts + "." + rawBody);

        assertThatThrownBy(() -> service.verifySignatureAndTimestamp("t=" + ts + ",v1=" + sig, rawBody + " "))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Invalid webhook HMAC signature");
    }

    @Test
    @DisplayName("Should reject replayed webhook outside timestamp tolerance")
    void rejectsExpiredTimestamp() {
        PaymentWebhookService service = createService();
        long staleTs = Instant.now().getEpochSecond() - 600;
        String rawBody = "{\"id\":\"evt_old\"}";
        String sig = PaymentWebhookService.computeHmacSha256Hex(SECRET, staleTs + "." + rawBody);

        assertThatThrownBy(() -> service.verifySignatureAndTimestamp("t=" + staleTs + ",v1=" + sig, rawBody))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("replay window");
    }

    @Test
    @DisplayName("Should reject forged or missing signature headers")
    void rejectsMissingOrForgedSignature() {
        PaymentWebhookService service = createService();
        assertThatThrownBy(() -> service.verifySignatureAndTimestamp(null, "{}"))
                .isInstanceOf(ApiException.class);

        long ts = Instant.now().getEpochSecond();
        assertThatThrownBy(() -> service.verifySignatureAndTimestamp("t=" + ts + ",v1=deadbeef", "{}"))
                .isInstanceOf(ApiException.class);
    }
}
