package com.tomato.delivery.order;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record OrderItemRequest(
            @NotBlank String name,
            @Min(1) @Max(100) int quantity,
            @JsonAlias({"unit_price", "price"})
            @NotNull @DecimalMin("0.00") BigDecimal unitPrice
    ) {}

    public record DropoffPoint(
            @Min(-90) @Max(90) double lat,
            @Min(-180) @Max(180) double lng
    ) {}

    public record CreateOrderRequest(
            @JsonAlias({"restaurant_id"})
            @NotNull UUID restaurantId,
            @JsonAlias({"customer_id"})
            UUID customerId,
            @Valid List<OrderItemRequest> items,
            @JsonAlias({"amount"})
            @DecimalMin("0.01") BigDecimal total,
            @JsonAlias({"dropoff_lat", "delivery_lat"})
            @Min(-90) @Max(90) Double dropoffLat,
            @JsonAlias({"dropoff_lng", "delivery_lng"})
            @Min(-180) @Max(180) Double dropoffLng,
            @JsonAlias({"delivery_address"})
            String deliveryAddress,
            @Valid @JsonAlias({"location"}) DropoffPoint dropoff
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status
    ) {}

    public record OrderItemResponse(
            UUID id,
            String name,
            int quantity,
            BigDecimal unitPrice
    ) {}

    public record OrderResponse(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            BigDecimal total,
            String currency,
            double dropoffLat,
            double dropoffLng,
            String deliveryAddress,
            BigDecimal surgeMultiplier,
            Integer etaSeconds,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            List<OrderItemResponse> items
    ) {
        public static OrderResponse from(OrderEntity order) {
            List<OrderItemResponse> itemDtos = order.getItems().stream()
                    .map(i -> new OrderItemResponse(i.getId(), i.getName(), i.getQuantity(), i.getUnitPrice()))
                    .toList();
            return new OrderResponse(
                    order.getId(),
                    order.getCustomerId(),
                    order.getRestaurantId(),
                    order.getRiderId(),
                    order.getStatus(),
                    order.getPaymentStatus(),
                    order.getTotal(),
                    order.getCurrency(),
                    order.getDropoffLat(),
                    order.getDropoffLng(),
                    order.getDeliveryAddress(),
                    order.getSurgeMultiplier(),
                    order.getEtaSeconds(),
                    order.getPlacedAt(),
                    order.getAcceptedAt(),
                    order.getReadyAt(),
                    order.getAssignedAt(),
                    order.getPickedUpAt(),
                    order.getDeliveredAt(),
                    order.getCancelledAt(),
                    itemDtos
            );
        }
    }
}
