package com.tomato.delivery.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class AiSupportService {

    private final SupportOrderTool supportOrderTool;

    public AiSupportService(SupportOrderTool supportOrderTool) {
        this.supportOrderTool = supportOrderTool;
    }

    public record AskRequest(
            @JsonAlias({"order_id"}) @NotNull UUID orderId,
            @JsonAlias({"message", "query"}) @NotBlank String question
    ) {}

    public record GroundedFacts(
            OrderStatus status,
            PaymentStatus paymentStatus,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Boolean riderOnline,
            Integer etaSeconds
    ) {}

    public record AskResponse(
            UUID orderId,
            String answer,
            SupportOrderTool.DelayClassification delayClassification,
            GroundedFacts groundedFacts,
            List<String> toolCallsExecuted
    ) {}

    public AskResponse answerQuestion(AskRequest request, AuthenticatedPrincipal principal) {
        SupportOrderTool.OrderSnapshot snapshot = supportOrderTool.fetchOrderSnapshot(request.orderId(), principal);
        String answer = synthesizeGroundedAnswer(snapshot, request.question());

        return new AskResponse(
                snapshot.orderId(),
                answer,
                snapshot.delayClassification(),
                new GroundedFacts(
                        snapshot.orderStatus(),
                        snapshot.paymentStatus(),
                        snapshot.riderId(),
                        snapshot.riderLat(),
                        snapshot.riderLng(),
                        snapshot.riderOnline(),
                        snapshot.etaSeconds()
                ),
                List.of("fetchOrderSnapshot", "classifyDelay")
        );
    }

    private String synthesizeGroundedAnswer(SupportOrderTool.OrderSnapshot s, String question) {
        String lower = question.toLowerCase(Locale.ROOT);
        boolean askingWhyLate = lower.contains("late") || lower.contains("delay") || lower.contains("why");

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(s.orderId())
                .append(" from ").append(s.restaurantName())
                .append(" is currently ").append(s.orderStatus())
                .append(" (payment: ").append(s.paymentStatus()).append("). ");

        if (s.riderId() != null) {
            sb.append("Assigned rider ").append(s.riderId());
            if (s.riderLat() != null && s.riderLng() != null) {
                sb.append(String.format(Locale.ROOT, " is at (%.5f, %.5f)", s.riderLat(), s.riderLng()));
            }
            if (Boolean.FALSE.equals(s.riderOnline())) {
                sb.append(" [currently offline]");
            }
            sb.append(". ");
        } else {
            sb.append("No rider has accepted the order yet. ");
        }

        if (s.etaSeconds() != null && s.orderStatus() != OrderStatus.DELIVERED && s.orderStatus() != OrderStatus.CANCELLED) {
            int mins = Math.max(1, (int) Math.round(s.etaSeconds() / 60.0));
            sb.append("Estimated arrival is in ~").append(mins).append(" min (").append(s.etaSeconds()).append("s). ");
        }

        if (askingWhyLate || s.delayClassification() != SupportOrderTool.DelayClassification.ON_TRACK) {
            sb.append("Operational assessment: ").append(describeDelay(s.delayClassification())).append(".");
        }
        return sb.toString().trim();
    }

    private String describeDelay(SupportOrderTool.DelayClassification classification) {
        return switch (classification) {
            case AWAITING_PAYMENT -> "payment confirmation has not succeeded yet";
            case RESTAURANT_ACCEPTANCE_DELAY -> "waiting for the restaurant to accept the order";
            case KITCHEN_PREP_DELAY -> "kitchen preparation is taking longer than expected";
            case DISPATCH_SEARCHING_RIDER -> "order is ready and dispatch is searching for the nearest available rider";
            case RIDER_OFFER_TIMEOUT_OR_REASSIGNING -> "previous rider offer timed out and dispatch is offering to the next rider";
            case RIDER_OFFLINE_REASSIGNING -> "assigned rider appears offline (>60s without location ping)";
            case IN_TRANSIT_TRAFFIC_OR_DISTANCE -> "order is in transit with extended travel time";
            case ON_TRACK -> "order is progressing normally";
            case DELIVERED -> "order has already been delivered";
            case CANCELLED -> "order was cancelled";
        };
    }
}
