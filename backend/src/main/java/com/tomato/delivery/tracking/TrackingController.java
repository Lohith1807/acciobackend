package com.tomato.delivery.tracking;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final TrackingService trackingService;

    public TrackingController(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @GetMapping("/{id}/track")
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        return trackingService.subscribe(id, principal);
    }
}
