package com.tomato.delivery.config;

import com.tomato.delivery.common.ResilientCircuitBreaker;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.rider.RiderLocationService;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("deliverySubsystem")
public class SystemHealthIndicator implements HealthIndicator {

    private final RiderLocationService riderLocationService;
    private final DispatchJobRepository dispatchJobRepository;

    public SystemHealthIndicator(
            RiderLocationService riderLocationService,
            DispatchJobRepository dispatchJobRepository
    ) {
        this.riderLocationService = riderLocationService;
        this.dispatchJobRepository = dispatchJobRepository;
    }

    @Override
    public Health health() {
        ResilientCircuitBreaker.State redisCircuit = riderLocationService.getRedisCircuitState();
        long activeJobs = dispatchJobRepository.countActiveJobs();
        Health.Builder builder = redisCircuit == ResilientCircuitBreaker.State.CLOSED
                ? Health.up()
                : Health.status("DEGRADED");
        return builder
                .withDetail("redisGeoCircuit", redisCircuit.name())
                .withDetail("activeDispatchJobs", activeJobs)
                .build();
    }
}
