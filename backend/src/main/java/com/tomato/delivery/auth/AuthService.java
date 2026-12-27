package com.tomato.delivery.auth;

import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthDtos.AuthResponse register(AuthDtos.RegisterRequest req) {
        if (req.role() == Role.ADMIN) {
            throw DomainExceptions.forbidden("ADMIN_REGISTRATION_FORBIDDEN", "Self-registration as ADMIN is not permitted");
        }
        String normalizedEmail = req.email().trim().toLowerCase(java.util.Locale.ROOT);
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw DomainExceptions.conflict("EMAIL_ALREADY_REGISTERED", "An account with this email already exists");
        }

        UUID userId = UUID.randomUUID();
        UserEntity user = userRepository.save(new UserEntity(
                userId,
                normalizedEmail,
                passwordEncoder.encode(req.password()),
                req.fullName().trim(),
                req.role()
        ));

        double lat = req.lat() != null ? req.lat() : 12.9716;
        double lng = req.lng() != null ? req.lng() : 77.5946;

        UUID actorId = switch (req.role()) {
            case CUSTOMER -> customerRepository.save(
                    new CustomerEntity(UUID.randomUUID(), user, lat, lng)
            ).getId();
            case RESTAURANT -> restaurantRepository.save(
                    new RestaurantEntity(
                            UUID.randomUUID(),
                            user,
                            req.restaurantName() != null && !req.restaurantName().isBlank()
                                    ? req.restaurantName().trim()
                                    : req.fullName().trim(),
                            lat,
                            lng
                    )
            ).getId();
            case RIDER -> riderRepository.save(
                    new RiderEntity(UUID.randomUUID(), user, req.capacity() != null ? req.capacity() : 1)
            ).getId();
            case ADMIN -> userId;
        };

        String token = jwtService.issueToken(userId, actorId, user.getEmail(), user.getRole());
        return new AuthDtos.AuthResponse(userId, actorId, user.getEmail(), user.getRole(), token);
    }

    @Transactional(readOnly = true)
    public AuthDtos.AuthResponse login(AuthDtos.LoginRequest req) {
        UserEntity user = userRepository.findByEmailIgnoreCase(req.email().trim())
                .orElseThrow(() -> DomainExceptions.unauthorized("INVALID_CREDENTIALS", "Invalid email or password"));

        if (!user.isActive() || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw DomainExceptions.unauthorized("INVALID_CREDENTIALS", "Invalid email or password");
        }

        UUID actorId = resolveActorId(user);
        String token = jwtService.issueToken(user.getId(), actorId, user.getEmail(), user.getRole());
        return new AuthDtos.AuthResponse(user.getId(), actorId, user.getEmail(), user.getRole(), token);
    }

    private UUID resolveActorId(UserEntity user) {
        return switch (user.getRole()) {
            case CUSTOMER -> customerRepository.findByUserId(user.getId())
                    .map(CustomerEntity::getId)
                    .orElse(user.getId());
            case RESTAURANT -> restaurantRepository.findByUserId(user.getId())
                    .map(RestaurantEntity::getId)
                    .orElse(user.getId());
            case RIDER -> riderRepository.findByUserId(user.getId())
                    .map(RiderEntity::getId)
                    .orElse(user.getId());
            case ADMIN -> user.getId();
        };
    }
}
