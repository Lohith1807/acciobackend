package com.tomato.delivery.auth;

import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Point;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class EvalActorsService {

    private static final Logger log = LoggerFactory.getLogger(EvalActorsService.class);

    private final UserRepository userRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final RiderLocationService riderLocationService;

    public EvalActorsService(
            UserRepository userRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            RiderLocationService riderLocationService
    ) {
        this.userRepository = userRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.riderLocationService = riderLocationService;
    }

    @Transactional
    public EvalActorsDtos.EvalActorsResponse seedActors(EvalActorsDtos.EvalActorsRequest req) {
        double baseLat = req.near() != null ? req.near().lat() : 12.9716;
        double baseLng = req.near() != null ? req.near().lng() : 77.5946;
        int capacity = req.rider_capacity() != null ? req.rider_capacity() : 1;

        // Compute BCrypt hash once for synthetic eval actors to keep bulk seeding sub-second
        String sharedHash = passwordEncoder.encode("EvalActorPass123!");
        String batchTag = UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();

        List<UserEntity> users = new ArrayList<>();
        List<RiderEntity> riderEntities = new ArrayList<>();
        List<RestaurantEntity> restaurantEntities = new ArrayList<>();
        List<CustomerEntity> customerEntities = new ArrayList<>();

        List<EvalActorsDtos.RiderActor> riderResponses = new ArrayList<>();
        List<EvalActorsDtos.SimpleActor> restaurantResponses = new ArrayList<>();
        List<EvalActorsDtos.SimpleActor> customerResponses = new ArrayList<>();
        Map<UUID, Point> initialRiderPoints = new HashMap<>();

        for (int i = 0; i < req.riders(); i++) {
            UUID userId = UUID.randomUUID();
            UUID riderId = UUID.randomUUID();
            String email = "eval-rider-" + batchTag + "-" + i + "@tomato.local";
            UserEntity user = new UserEntity(userId, email, sharedHash, "Eval Rider " + i, Role.RIDER);
            users.add(user);

            double offset = (i % 10) * 0.0005;
            double lat = baseLat + offset;
            double lng = baseLng + offset;

            RiderEntity rider = new RiderEntity(riderId, user, capacity);
            rider.setOnline(true);
            rider.setLastLat(lat);
            rider.setLastLng(lng);
            rider.setLastSeenAt(now);
            riderEntities.add(rider);

            initialRiderPoints.put(riderId, new Point(lng, lat));
            String token = jwtService.issueToken(userId, riderId, email, Role.RIDER);
            riderResponses.add(new EvalActorsDtos.RiderActor(riderId, token, capacity));
        }

        for (int i = 0; i < req.restaurants(); i++) {
            UUID userId = UUID.randomUUID();
            UUID restaurantId = UUID.randomUUID();
            String email = "eval-restaurant-" + batchTag + "-" + i + "@tomato.local";
            UserEntity user = new UserEntity(userId, email, sharedHash, "Eval Restaurant " + i, Role.RESTAURANT);
            users.add(user);

            double offset = (i % 5) * 0.0003;
            restaurantEntities.add(new RestaurantEntity(
                    restaurantId, user, "Eval Kitchen " + i, baseLat + offset, baseLng - offset
            ));
            String token = jwtService.issueToken(userId, restaurantId, email, Role.RESTAURANT);
            restaurantResponses.add(new EvalActorsDtos.SimpleActor(restaurantId, token));
        }

        for (int i = 0; i < req.customers(); i++) {
            UUID userId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            String email = "eval-customer-" + batchTag + "-" + i + "@tomato.local";
            UserEntity user = new UserEntity(userId, email, sharedHash, "Eval Customer " + i, Role.CUSTOMER);
            users.add(user);

            double offset = (i % 10) * 0.0008;
            customerEntities.add(new CustomerEntity(
                    customerId, user, baseLat + 0.01 + offset, baseLng + 0.01 - offset
            ));
            String token = jwtService.issueToken(userId, customerId, email, Role.CUSTOMER);
            customerResponses.add(new EvalActorsDtos.SimpleActor(customerId, token));
        }

        userRepository.saveAll(users);
        riderRepository.saveAll(riderEntities);
        restaurantRepository.saveAll(restaurantEntities);
        customerRepository.saveAll(customerEntities);

        try {
            riderLocationService.seedInitialLocations(initialRiderPoints, now);
        } catch (Exception ex) {
            log.warn("Unable to seed initial rider locations in Redis during eval actor creation: {}", ex.getMessage());
        }

        return new EvalActorsDtos.EvalActorsResponse(riderResponses, restaurantResponses, customerResponses);
    }
}
