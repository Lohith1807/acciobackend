package com.tomato.delivery.auth;

import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private CustomerRepository customerRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderRepository riderRepository;

    private AuthService authService;
    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("test-secret-at-least-32-bytes-long-for-hs256", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        authService = new AuthService(
                userRepository, customerRepository, restaurantRepository, riderRepository,
                passwordEncoder, new JwtService(props)
        );
    }

    @Test
    @DisplayName("Should register customer with hashed password and issue JWT")
    void registersCustomer() {
        when(userRepository.existsByEmailIgnoreCase("alice@tomato.local")).thenReturn(false);
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(customerRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var resp = authService.register(new AuthDtos.RegisterRequest(
                "Alice@Tomato.local", "SuperSecret123", "Alice", Role.CUSTOMER, 12.97, 77.59, null, null
        ));

        assertThat(resp.email()).isEqualTo("alice@tomato.local");
        assertThat(resp.role()).isEqualTo(Role.CUSTOMER);
        assertThat(resp.token()).isNotBlank();
    }

    @Test
    @DisplayName("Should reject login with invalid password")
    void rejectsWrongPassword() {
        UUID userId = UUID.randomUUID();
        UserEntity user = new UserEntity(
                userId, "bob@tomato.local", passwordEncoder.encode("CorrectPass123"), "Bob", Role.RIDER
        );
        when(userRepository.findByEmailIgnoreCase("bob@tomato.local")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new AuthDtos.LoginRequest("bob@tomato.local", "WrongPass")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Invalid email or password");
    }
}
