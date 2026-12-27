package com.tomato.delivery.auth;

import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class EvalActorsServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private CustomerRepository customerRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderRepository riderRepository;
    @Mock private RiderLocationService riderLocationService;

    @Test
    @DisplayName("Should seed requested riders, restaurants, and customers with valid JWTs and capacity")
    void seedsAllActorGroups() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("test-secret-at-least-32-bytes-long-for-hs256", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        JwtService jwtService = new JwtService(props);
        EvalActorsService service = new EvalActorsService(
                userRepository, customerRepository, restaurantRepository, riderRepository,
                new BCryptPasswordEncoder(), jwtService, riderLocationService
        );

        var resp = service.seedActors(new EvalActorsDtos.EvalActorsRequest(
                3, 2, 4, new EvalActorsDtos.NearPoint(12.97, 77.59), 2
        ));

        assertThat(resp.riders()).hasSize(3);
        assertThat(resp.riders()).allSatisfy(r -> {
            assertThat(r.capacity()).isEqualTo(2);
            assertThat(jwtService.parseAndValidate(r.token()).actorId()).isEqualTo(r.id());
            assertThat(jwtService.parseAndValidate(r.token()).role()).isEqualTo(Role.RIDER);
        });
        assertThat(resp.restaurants()).hasSize(2);
        assertThat(resp.customers()).hasSize(4);
        verify(riderLocationService).seedInitialLocations(any(), any());
    }
}
