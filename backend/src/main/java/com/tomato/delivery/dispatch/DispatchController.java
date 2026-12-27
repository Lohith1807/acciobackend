package com.tomato.delivery.dispatch;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class DispatchController {

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    public ResponseEntity<DispatchService.RiderOffersResponse> getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        assertRiderAuthorized(id, principal);
        return ResponseEntity.ok(dispatchService.getActiveOffersForRider(id));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    public ResponseEntity<DispatchService.AcceptOfferResponse> acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedPrincipal principal
    ) {
        assertRiderAuthorized(id, principal);
        return ResponseEntity.ok(dispatchService.acceptOffer(id, offerId));
    }

    private void assertRiderAuthorized(UUID riderId, AuthenticatedPrincipal principal) {
        if (principal.role() != Role.ADMIN && !(principal.role() == Role.RIDER && principal.actorId().equals(riderId))) {
            throw DomainExceptions.forbidden("FORBIDDEN_RIDER_ACCESS", "Cannot access offers for another rider");
        }
    }
}
