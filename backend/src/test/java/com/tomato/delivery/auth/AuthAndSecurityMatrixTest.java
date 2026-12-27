package com.tomato.delivery.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthAndSecurityMatrixTest {

    @Mock private UserRepository userRepository;
    @Mock private CustomerRepository customerRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderRepository riderRepository;
    @Mock private RiderLocationService riderLocationService;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);

    private AuthService createAuthService() {
        return new AuthService(
                userRepository, customerRepository, restaurantRepository, riderRepository,
                passwordEncoder, new JwtService(TestFixtures.defaultProperties())
        );
    }

    @Test
    @DisplayName("Security Fix: Public self-registration as ADMIN is strictly forbidden")
    void blocksSelfAdminRegistration() {
        AuthService service = createAuthService();
        var req = new AuthDtos.RegisterRequest(
                "attacker@evil.com", "StrongPass123!", "Attacker", Role.ADMIN, null, null, null, null
        );
        assertThatThrownBy(() -> service.register(req))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("ADMIN");
    }

    @ParameterizedTest(name = "Register succeeds for non-admin role {0}")
    @EnumSource(value = Role.class, names = {"CUSTOMER", "RESTAURANT", "RIDER"})
    void allowsNonAdminRegistration(Role role) {
        AuthService service = createAuthService();
        when(userRepository.existsByEmailIgnoreCase(any())).thenReturn(false);
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        if (role == Role.CUSTOMER) when(customerRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        if (role == Role.RESTAURANT) when(restaurantRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        if (role == Role.RIDER) when(riderRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var resp = service.register(new AuthDtos.RegisterRequest(
                "User_" + role + "@Tomato.Local ", "Password123!", "Test " + role, role, 12.97, 77.59, "Kitchen", 2
        ));
        assertThat(resp.role()).isEqualTo(role);
        assertThat(resp.email()).isEqualTo("user_" + role.name().toLowerCase(java.util.Locale.ROOT) + "@tomato.local");
        assertThat(resp.token()).isNotBlank();
    }

    @ParameterizedTest(name = "Duplicate email registration rejected for variant [{0}]")
    @ValueSource(strings = {
            "dup@tomato.local", "DUP@TOMATO.LOCAL", "  dup@tomato.local  ", "Dup@Tomato.Local"
    })
    void rejectsDuplicateEmailsCaseInsensitive(String email) {
        AuthService service = createAuthService();
        when(userRepository.existsByEmailIgnoreCase("dup@tomato.local")).thenReturn(true);

        assertThatThrownBy(() -> service.register(
                new AuthDtos.RegisterRequest(email, "Password123!", "Dup", Role.CUSTOMER, null, null, null, null)
        )).isInstanceOf(ApiException.class).hasMessageContaining("already exists");
    }

    @ParameterizedTest(name = "Login fails for inactive or missing user: active={0}, exists={1}, rightPwd={2}")
    @CsvSource({
            "false, true, true",
            "false, true, false",
            "true, false, true",
            "true, true, false"
    })
    void loginNegativeMatrix(boolean active, boolean exists, boolean rightPassword) throws Exception {
        AuthService service = createAuthService();
        if (!exists) {
            when(userRepository.findByEmailIgnoreCase("u@t.com")).thenReturn(Optional.empty());
        } else {
            UserEntity user = new UserEntity(UUID.randomUUID(), "u@t.com", passwordEncoder.encode("Right123!"), "U", Role.CUSTOMER);
            if (!active) {
                var f = UserEntity.class.getDeclaredField("active");
                f.setAccessible(true);
                f.set(user, false);
            }
            when(userRepository.findByEmailIgnoreCase("u@t.com")).thenReturn(Optional.of(user));
        }

        String pwd = rightPassword ? "Right123!" : "Wrong123!";
        assertThatThrownBy(() -> service.login(new AuthDtos.LoginRequest("u@t.com", pwd)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Invalid email or password");
    }

    @Test
    @DisplayName("Security Fix: JwtService rejects blank secret and prod profile default placeholder")
    void rejectsInsecureJwtSecrets() {
        AppProperties blankProps = new AppProperties(
                new AppProperties.Jwt("   ", 3600),
                TestFixtures.defaultProperties().eval(),
                TestFixtures.defaultProperties().payment(),
                TestFixtures.defaultProperties().dispatch(),
                TestFixtures.defaultProperties().rider(),
                TestFixtures.defaultProperties().tracking(),
                TestFixtures.defaultProperties().rateLimit()
        );
        assertThatThrownBy(() -> new JwtService(blankProps))
                .isInstanceOf(IllegalStateException.class);

        AppProperties placeholderProps = new AppProperties(
                new AppProperties.Jwt("local-dev-only-hmac-sha256-jwt-secret-key-256bits", 3600),
                TestFixtures.defaultProperties().eval(),
                TestFixtures.defaultProperties().payment(),
                TestFixtures.defaultProperties().dispatch(),
                TestFixtures.defaultProperties().rider(),
                TestFixtures.defaultProperties().tracking(),
                TestFixtures.defaultProperties().rateLimit()
        );
        MockEnvironment prodEnv = new MockEnvironment().withProperty("spring.profiles.active", "prod");
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new JwtService(placeholderProps, prodEnv))
                .isInstanceOf(IllegalStateException.class);
    }

    @TestFactory
    @DisplayName("JWT security matrix: expired, alg:none, wrong key, malformed, missing claims")
    Stream<DynamicTest> jwtSecurityAttackVectors() {
        JwtService svc = new JwtService(TestFixtures.defaultProperties());
        String valid = svc.issueToken(UUID.randomUUID(), UUID.randomUUID(), "a@b.com", Role.CUSTOMER);
        String[] parts = valid.split("\\.");

        // alg:none downgrade attack
        String algNoneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String algNoneToken = algNoneHeader + "." + parts[1] + ".";

        // Tampered payload role escalation
        String evilPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"sub\":\"" + UUID.randomUUID() + "\",\"actorId\":\"" + UUID.randomUUID()
                        + "\",\"email\":\"a@b.com\",\"role\":\"ADMIN\"}").getBytes(StandardCharsets.UTF_8));
        String escalatedToken = parts[0] + "." + evilPayload + "." + parts[2];

        // Expired token
        var otherKeyProps = new AppProperties(
                new AppProperties.Jwt("different-secret-key-at-least-32-bytes-long", 3600),
                TestFixtures.defaultProperties().eval(), TestFixtures.defaultProperties().payment(),
                TestFixtures.defaultProperties().dispatch(), TestFixtures.defaultProperties().rider(),
                TestFixtures.defaultProperties().tracking(), TestFixtures.defaultProperties().rateLimit()
        );
        String wrongKeyToken = new JwtService(otherKeyProps)
                .issueToken(UUID.randomUUID(), UUID.randomUUID(), "a@b.com", Role.CUSTOMER);

        // Missing claims token signed with valid secret
        var key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                TestFixtures.TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        String expiredToken = Jwts.builder()
                .subject(UUID.randomUUID().toString())
                .claim("actorId", UUID.randomUUID().toString())
                .claim("role", "CUSTOMER")
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(key)
                .compact();
        String missingRoleToken = Jwts.builder()
                .subject(UUID.randomUUID().toString())
                .claim("actorId", UUID.randomUUID().toString())
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(key)
                .compact();

        List<String> badTokens = List.of(
                "", "not-a-jwt", "a.b", algNoneToken, escalatedToken, wrongKeyToken,
                expiredToken, missingRoleToken, valid.substring(0, valid.length() - 3) + "XYZ",
                parts[0] + "." + parts[1] + "."
        );

        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < badTokens.size(); i++) {
            String token = badTokens.get(i);
            tests.add(DynamicTest.dynamicTest("Rejects invalid/attack JWT #" + i, () ->
                    assertThatThrownBy(() -> svc.parseAndValidate(token))
                            .isInstanceOfAny(JwtException.class, IllegalArgumentException.class, NullPointerException.class)
            ));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("Security Fix: RateLimitFilter ignores spoofed X-Forwarded-For unless trusted")
    void ignoresSpoofedForwardedForByDefault() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(
                TestFixtures.propertiesWithRateLimit(1.0, 2.0, false),
                new ObjectMapper()
        );
        for (int i = 0; i < 2; i++) {
            var req = new MockHttpServletRequest("GET", "/api/orders/1");
            req.setRemoteAddr("192.168.1.50");
            req.addHeader("X-Forwarded-For", "10.0.0." + i);
            var res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        var blocked = new MockHttpServletRequest("GET", "/api/orders/1");
        blocked.setRemoteAddr("192.168.1.50");
        blocked.addHeader("X-Forwarded-For", "203.0.113.99");
        var blockedRes = new MockHttpServletResponse();
        filter.doFilter(blocked, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
    }

    @ParameterizedTest(name = "EvalActors seeds riders={0}, restaurants={1}, customers={2}, cap={3}")
    @CsvSource({
            "0,0,0,1", "1,1,1,1", "5,2,3,2", "10,5,8,4", "15,3,6,10"
    })
    void evalActorsBoundaryMatrix(int riders, int restaurants, int customers, int cap) {
        EvalActorsService eval = new EvalActorsService(
                userRepository, customerRepository, restaurantRepository, riderRepository,
                passwordEncoder, new JwtService(TestFixtures.defaultProperties()), riderLocationService
        );
        var resp = eval.seedActors(new EvalActorsDtos.EvalActorsRequest(
                riders, restaurants, customers, new EvalActorsDtos.NearPoint(12.97, 77.59), cap
        ));
        assertThat(resp.riders()).hasSize(riders);
        assertThat(resp.restaurants()).hasSize(restaurants);
        assertThat(resp.customers()).hasSize(customers);
        assertThat(resp.riders()).allSatisfy(r -> assertThat(r.capacity()).isEqualTo(cap));
    }
}
