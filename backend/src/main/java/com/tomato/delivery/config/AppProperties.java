package com.tomato.delivery.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Eval eval,
        Payment payment,
        Dispatch dispatch,
        Rider rider,
        Tracking tracking,
        RateLimit rateLimit
) {
    public record Jwt(String secret, long expirationSeconds) {}

    public record Eval(boolean enabled) {}

    public record Payment(String webhookSecret, long toleranceSeconds) {}

    public record Dispatch(
            double initialRadiusKm,
            double maxRadiusKm,
            long offerTimeoutSeconds,
            long pollIntervalMs,
            int batchSize,
            boolean enableRouteBatching,
            double maxBatchDetourKm
    ) {}

    public record Rider(long offlineThresholdSeconds, long offlineSweepIntervalMs) {}

    public record Tracking(double averageSpeedKmh, int prepBufferSeconds, long heartbeatIntervalMs) {}

    public record RateLimit(boolean enabled, double requestsPerSecond, double burstCapacity, boolean trustForwardedHeaders) {}
}
