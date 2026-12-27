package com.tomato.delivery.payment;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private static final Logger log = LoggerFactory.getLogger(PaymentWebhookService.class);
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final PaymentEventRepository paymentEventRepository;
    private final OrderRepository orderRepository;
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public PaymentWebhookService(
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            AppProperties properties,
            ObjectMapper objectMapper
    ) {
        this(paymentEventRepository, orderRepository, properties, objectMapper, null);
    }

    @Autowired
    public PaymentWebhookService(
            PaymentEventRepository paymentEventRepository,
            OrderRepository orderRepository,
            AppProperties properties,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate
    ) {
        this.paymentEventRepository = paymentEventRepository;
        this.orderRepository = orderRepository;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public record WebhookData(
            @JsonAlias({"orderId"}) UUID order_id,
            BigDecimal amount
    ) {}

    public record WebhookPayload(
            String id,
            String type,
            WebhookData data
    ) {}

    public record WebhookResponse(
            String status,
            boolean duplicate,
            String event_id,
            UUID order_id,
            PaymentStatus payment_status
    ) {}

    public WebhookResponse processWebhook(String signatureHeader, String rawBody) {
        long signatureTimestamp = verifySignatureAndTimestamp(signatureHeader, rawBody);
        WebhookPayload payload = parsePayload(rawBody);

        if (payload.id() == null || payload.id().isBlank()
                || payload.type() == null || payload.type().isBlank()
                || payload.data() == null || payload.data().order_id() == null) {
            throw DomainExceptions.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook payload missing required fields");
        }

        if (transactionTemplate == null) {
            return processWebhookTransactional(payload, signatureTimestamp);
        }
        try {
            return transactionTemplate.execute(status -> processWebhookTransactional(payload, signatureTimestamp));
        } catch (DataIntegrityViolationException duplicateRace) {
            return transactionTemplate.execute(status -> lookupDuplicateResponse(payload.id(), payload.data().order_id()));
        }
    }

    private WebhookResponse lookupDuplicateResponse(String eventId, UUID fallbackOrderId) {
        var existingEvent = paymentEventRepository.findByEventId(eventId);
        if (existingEvent.isPresent()) {
            PaymentEventEntity prior = existingEvent.get();
            OrderEntity order = orderRepository.findById(prior.getOrderId()).orElse(null);
            return new WebhookResponse(
                    "already_processed",
                    true,
                    prior.getEventId(),
                    prior.getOrderId(),
                    order != null ? order.getPaymentStatus() : PaymentStatus.SUCCEEDED
            );
        }
        OrderEntity order = orderRepository.findById(fallbackOrderId).orElse(null);
        return new WebhookResponse(
                "already_processed",
                true,
                eventId,
                fallbackOrderId,
                order != null ? order.getPaymentStatus() : PaymentStatus.SUCCEEDED
        );
    }

    private WebhookResponse processWebhookTransactional(WebhookPayload payload, long signatureTimestamp) {
        var existingEvent = paymentEventRepository.findByEventId(payload.id());
        if (existingEvent.isPresent()) {
            PaymentEventEntity prior = existingEvent.get();
            OrderEntity order = orderRepository.findById(prior.getOrderId()).orElse(null);
            return new WebhookResponse(
                    "already_processed",
                    true,
                    prior.getEventId(),
                    prior.getOrderId(),
                    order != null ? order.getPaymentStatus() : PaymentStatus.SUCCEEDED
            );
        }

        BigDecimal amount = payload.data().amount();
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw DomainExceptions.badRequest("INVALID_PAYMENT_AMOUNT", "Webhook payment amount must be positive");
        }

        PaymentStatus nextPaymentStatus = switch (payload.type()) {
            case "payment.succeeded" -> PaymentStatus.SUCCEEDED;
            case "payment.failed" -> PaymentStatus.FAILED;
            case "payment.refunded" -> PaymentStatus.REFUNDED;
            default -> throw DomainExceptions.badRequest(
                    "UNSUPPORTED_WEBHOOK_EVENT",
                    "Unsupported payment event type: " + payload.type()
            );
        };

        UUID orderId = payload.data().order_id();
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (nextPaymentStatus == PaymentStatus.SUCCEEDED && amount.compareTo(order.getTotal()) < 0) {
            throw DomainExceptions.badRequest(
                    "UNDERPAYMENT_REJECTED",
                    "Webhook payment amount " + amount + " is less than order total " + order.getTotal()
            );
        }

        try {
            paymentEventRepository.saveAndFlush(new PaymentEventEntity(
                    UUID.randomUUID(),
                    payload.id(),
                    payload.type(),
                    orderId,
                    amount,
                    signatureTimestamp
            ));
        } catch (DataIntegrityViolationException duplicateRace) {
            if (transactionTemplate != null) {
                throw duplicateRace;
            }
            return new WebhookResponse(
                    "already_processed",
                    true,
                    payload.id(),
                    orderId,
                    order.getPaymentStatus()
            );
        }

        boolean canAdvancePayment = !order.getStatus().isTerminal() || nextPaymentStatus == PaymentStatus.REFUNDED;
        if (canAdvancePayment && (order.getPaymentStatus() != PaymentStatus.SUCCEEDED || nextPaymentStatus == PaymentStatus.REFUNDED)) {
            order.setPaymentStatus(nextPaymentStatus);
            order.setUpdatedAt(Instant.now());
            orderRepository.save(order);
        }

        return new WebhookResponse("processed", false, payload.id(), orderId, order.getPaymentStatus());
    }

    public long verifySignatureAndTimestamp(String signatureHeader, String rawBody) {
        String secret = properties.payment().webhookSecret();
        if (secret == null || secret.isBlank()) {
            throw DomainExceptions.unauthorized("WEBHOOK_SECRET_NOT_CONFIGURED", "Payment webhook secret is not configured");
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw DomainExceptions.unauthorized("MISSING_WEBHOOK_SIGNATURE", "Missing X-Signature header");
        }

        Long timestamp = null;
        String v1Hex = null;
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException ignored) {
                    throw DomainExceptions.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Malformed timestamp in X-Signature");
                }
            } else if (trimmed.startsWith("v1=")) {
                v1Hex = trimmed.substring(3);
            }
        }

        if (timestamp == null || v1Hex == null || v1Hex.isBlank()) {
            throw DomainExceptions.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Malformed X-Signature header");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        long tolerance = Math.max(30L, properties.payment().toleranceSeconds());
        if (timestamp < nowSeconds - tolerance || timestamp > nowSeconds + 60L) {
            throw DomainExceptions.unauthorized("WEBHOOK_TIMESTAMP_EXPIRED", "Webhook timestamp outside allowed replay window");
        }

        String signedPayload = timestamp + "." + rawBody;
        String expectedHex = computeHmacSha256Hex(secret, signedPayload);

        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = v1Hex.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
            throw DomainExceptions.unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid webhook HMAC signature");
        }

        return timestamp;
    }

    public static String computeHmacSha256Hex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }

    private WebhookPayload parsePayload(String rawBody) {
        try {
            return objectMapper.readValue(rawBody, WebhookPayload.class);
        } catch (JsonProcessingException e) {
            throw DomainExceptions.badRequest("INVALID_WEBHOOK_PAYLOAD", "Malformed JSON webhook body");
        }
    }
}
