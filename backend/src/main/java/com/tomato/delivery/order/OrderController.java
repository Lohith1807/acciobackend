package com.tomato.delivery.order;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.common.DomainExceptions;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest request
    ) {
        if (idempotencyKey != null && idempotencyKey.trim().length() > 255) {
            throw DomainExceptions.badRequest("VALIDATION_ERROR", "Idempotency-Key must not exceed 255 characters");
        }
        OrderService.CreateOrderResult result = orderService.createOrder(principal, request, idempotencyKey);
        return ResponseEntity
                .status(result.httpStatus())
                .location(URI.create("/api/orders/" + result.response().id()))
                .body(result.response());
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderDtos.OrderResponse> getOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        return ResponseEntity.ok(orderService.getOrder(id, principal));
    }

    @PostMapping("/{id}/status")
    public ResponseEntity<OrderDtos.OrderResponse> updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        return ResponseEntity.ok(orderService.updateStatus(id, request.status(), principal));
    }
}
