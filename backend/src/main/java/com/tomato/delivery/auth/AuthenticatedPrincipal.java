package com.tomato.delivery.auth;

import java.util.UUID;

public record AuthenticatedPrincipal(
        UUID userId,
        UUID actorId,
        String email,
        Role role
) {}
