package com.yadony.api.tracking.declaration;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.tracking.TrackingService;
import com.yadony.api.tracking.dto.ConfirmDeliveryRequest;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le code de retrait et la confirmation de la déclaration de livraison arrivent en même temps, sur une vraie
 * base (PostgreSQL embarqué, toutes migrations, chaque appel commite) : le verrou du colis les sérialise, un
 * seul passe le colis en {@code COMPLETED} et publie {@link DeliveryConfirmedEvent} (un seul versement),
 * l'autre relit l'état et refuse (409 ou 422). Plusieurs manches pour laisser gagner l'un puis l'autre.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Code de retrait et déclaration de livraison simultanés : un seul versement (PostgreSQL)")
class DeliveryDeclarationConcurrencyPostgresIT {

    private static final String CODE = "482913";
    private static final int ROUNDS = 6;

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.handover-declarations.enabled", () -> true);
    }

    /** Toutes les publications de {@link DeliveryConfirmedEvent}, quel que soit le fil qui publie. */
    static class DeliveryEvents {
        final List<UUID> bidIds = new CopyOnWriteArrayList<>();

        @EventListener
        public void on(DeliveryConfirmedEvent event) {
            bidIds.add(event.getBidId());
        }
    }

    @TestConfiguration
    static class RecorderConfig {
        @Bean
        DeliveryEvents deliveryEvents() {
            return new DeliveryEvents();
        }
    }

    @Autowired TrackingService trackingService;
    @Autowired HandoverDeclarationService declarationService;
    @Autowired DeliveryEvents deliveryEvents;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("code et déclaration confirmés en même temps : un seul COMPLETED, un seul DeliveryConfirmedEvent")
    void codeAndDeclarationConfirmedConcurrently_onlyOneCompleted_oneDeliveryConfirmedEvent() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Fixture f = seed();

            List<Outcome> outcomes = race(
                    () -> trackingService.confirmDelivery(f.bid, new ConfirmDeliveryRequest(CODE), f.travelerUid),
                    () -> declarationService.confirmDelivery(f.declaration, f.senderUid));

            assertThat(outcomes).as("manche %d : un gagnant", round).filteredOn(Outcome::succeeded).hasSize(1);
            Outcome loser = outcomes.stream().filter(o -> !o.succeeded()).findFirst().orElseThrow();
            assertThat(loser.status()).as("manche %d : le perdant est refusé", round)
                    .isIn(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_ENTITY);

            assertThat(deliveryEvents.bidIds).as("manche %d : un seul versement", round)
                    .filteredOn(f.bid::equals).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, f.bid))
                    .isEqualTo("COMPLETED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tracking_events WHERE bid_id = ? "
                    + "AND event_type = 'ARRIVEE'", Integer.class, f.bid)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM handover_declarations WHERE id = ?", String.class,
                    f.declaration)).isIn("CONFIRMED", "SUPERSEDED");
        }
    }

    private record Outcome(boolean succeeded, HttpStatus status) {
    }

    private record Fixture(UUID bid, UUID declaration, String travelerUid, String senderUid) {
    }

    /** Les deux appels partent ensemble ; chacun commite ou échoue dans sa propre transaction. */
    private static List<Outcome> race(Callable<?> code, Callable<?> declaration) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<Outcome> a = pool.submit(() -> run(start, code));
            Future<Outcome> b = pool.submit(() -> run(start, declaration));
            return List.of(a.get(60, TimeUnit.SECONDS), b.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static Outcome run(CyclicBarrier start, Callable<?> call) throws Exception {
        start.await(30, TimeUnit.SECONDS);
        try {
            call.call();
            return new Outcome(true, null);
        } catch (YadonyBusinessException e) {
            return new Outcome(false, e.getStatus());
        }
    }

    private Fixture seed() {
        UUID traveler = user("t");
        UUID sender = user("s");
        UUID announcement = UUID.randomUUID();
        // Trajet parti il y a deux jours : la livraison est permise.
        jdbc.update("""
                INSERT INTO announcements (id, traveler_id, departure_city, arrival_city, departure_date,
                  available_kg, price_per_kg, transport_mode, total_kg,
                  pickup_address_label, pickup_lat, pickup_lng,
                  delivery_address_label, delivery_lat, delivery_lng, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE - 2, 20.00, 8.00, 'PLANE', 20.00,
                  '12 rue de Paris', 48.8566, 2.3522, 'Plateau, Dakar', 14.69, -17.44, 'ACTIVE', now(), now())
                """, announcement, traveler);
        UUID bid = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO bids (id, announcement_id, sender_id, weight_kg, description,
                  recipient_name, recipient_phone, status, confirmation_code, confirmation_code_expiry,
                  confirmation_code_attempts, created_at, updated_at)
                VALUES (?, ?, ?, 5.00, 'Vetements', 'Aminata', '+221701234567', 'IN_TRANSIT', ?,
                  now() + interval '2 days', 0, now(), now())
                """, bid, announcement, sender, CODE);
        UUID declaration = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO handover_declarations (id, bid_id, announcement_id, stage, declared_by, declarer_id,
                  status, declared_at, auto_confirm_at, reminder_count, created_at, updated_at)
                VALUES (?, ?, ?, 'DELIVERY', 'TRAVELER', ?, 'PENDING', now(), now() + interval '48 hours', 0,
                  now(), now())
                """, declaration, bid, announcement, traveler);
        return new Fixture(bid, declaration, uidOf(traveler), uidOf(sender));
    }

    private UUID user(String prefix) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED')
                """, id, uidOf(id), (prefix + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    private static String uidOf(UUID id) {
        return "uid-deliv-" + id;
    }
}
