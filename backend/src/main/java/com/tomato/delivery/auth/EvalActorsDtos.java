package com.tomato.delivery.auth;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

public final class EvalActorsDtos {

    private EvalActorsDtos() {}

    public record NearPoint(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) int riders,
            @Min(0) @Max(500) int restaurants,
            @Min(0) @Max(500) int customers,
            @Valid NearPoint near,
            @JsonAlias({"riderCapacity"})
            @Min(1) @Max(10) Integer rider_capacity
    ) {}

    public record RiderActor(UUID id, String token, int capacity) {}

    public record SimpleActor(UUID id, String token) {}

    public record EvalActorsResponse(
            List<RiderActor> riders,
            List<SimpleActor> restaurants,
            List<SimpleActor> customers
    ) {}
}
