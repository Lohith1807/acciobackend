package com.tomato.delivery.rider;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {

    private final RiderLocationService locationService;

    public RiderLocationController(RiderLocationService locationService) {
        this.locationService = locationService;
    }

    public record LocationUpdateRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record LocationUpdateResponse(
            UUID riderId,
            double lat,
            double lng,
            boolean online,
            Instant recordedAt
    ) {}

    @PostMapping("/{id}/location")
    public ResponseEntity<LocationUpdateResponse> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationUpdateRequest request,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        if (principal.role() != Role.ADMIN && !(principal.role() == Role.RIDER && principal.actorId().equals(id))) {
            throw DomainExceptions.forbidden("FORBIDDEN_RIDER_ACCESS", "Cannot update location for another rider");
        }
        Instant recordedAt = locationService.recordPing(id, request.lat(), request.lng());
        return ResponseEntity.ok(new LocationUpdateResponse(id, request.lat(), request.lng(), true, recordedAt));
    }
}
