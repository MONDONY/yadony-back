package com.yadony.api.ratings;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V429 sur PostgreSQL embarqué, toutes migrations Flyway et {@code ddl-auto=validate} : le démarrage du
 * contexte prouve que {@code RatingRequestEntity} et les nouveaux champs de {@code RatingEntity}
 * (notamment {@code tags text[]}) collent aux colonnes ; puis un aller-retour relit les valeurs.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Demandes d'avis (V429, Postgres, validate)")
class RatingRequestPostgresMappingIT {

    private static EmbeddedPostgres postgres;

    @Autowired RatingRequestRepository requests;
    @Autowired RatingRepository ratings;
    @Autowired JdbcTemplate jdbc;
    @Autowired RatingRequestListener listener;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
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
    }

    private UUID user() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, firebase_uid, username) VALUES (?, ?, ?)",
                id, "uid-" + id, ("u" + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    @Test
    @DisplayName("note : tags text[], published_at et rating_request_id font l'aller-retour")
    void ratingRoundTrip() {
        RatingEntity rating = new RatingEntity();
        rating.setRaterId(UUID.randomUUID());
        rating.setRatedUserId(UUID.randomUUID());
        rating.setBidId(UUID.randomUUID());
        rating.setStars(5);
        rating.setTags(List.of("ponctuel", "aimable"));
        rating.setPublishedAt(LocalDateTime.of(2026, 12, 10, 8, 30));
        UUID saved = ratings.saveAndFlush(rating).getId();

        RatingEntity found = ratings.findById(saved).orElseThrow();
        assertThat(found.getTags()).containsExactly("ponctuel", "aimable");
        assertThat(found.getPublishedAt()).isEqualTo(LocalDateTime.of(2026, 12, 10, 8, 30));
        assertThat(jdbc.queryForObject("SELECT pg_typeof(tags)::text FROM ratings WHERE id = ?", String.class, saved))
                .isEqualTo("text[]");
    }

    @Test
    @DisplayName("note sans étiquette : tableau vide en base")
    void emptyTags() {
        RatingEntity rating = new RatingEntity();
        rating.setRaterId(UUID.randomUUID());
        rating.setRatedUserId(UUID.randomUUID());
        rating.setBidId(UUID.randomUUID());
        rating.setStars(3);
        UUID saved = ratings.saveAndFlush(rating).getId();

        assertThat(jdbc.queryForObject("SELECT tags = '{}' FROM ratings WHERE id = ?", Boolean.class, saved)).isTrue();
        assertThat(ratings.findById(saved).orElseThrow().getTags()).isEmpty();
    }

    @Test
    @DisplayName("demande : colonnes et liaison des colis font l'aller-retour")
    void requestRoundTrip() {
        UUID sender = user();
        UUID traveler = user();
        UUID announcement = UUID.randomUUID();
        insertRow("announcements", java.util.Map.of("id", announcement, "traveler_id", traveler,
                "transport_mode", "'PLANE'", "available_kg", "10", "total_kg", "10", "price_per_kg", "5"));
        UUID bid = UUID.randomUUID();
        insertRow("bids", java.util.Map.of("id", bid, "announcement_id", announcement, "sender_id", sender,
                "status", "'COMPLETED'"));

        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(sender);
        r.setRatedUserId(traveler);
        r.setAnnouncementId(announcement);
        r.setRaterRole(RatingRaterRole.SENDER);
        LocalDateTime delivered = LocalDateTime.of(2026, 12, 8, 10, 0);
        r.setFirstDeliveredAt(delivered);
        r.setLastDeliveredAt(delivered);
        r.setExpiresAt(delivered.plusDays(14));
        r.setBidIds(Set.of(bid));
        UUID id = requests.saveAndFlush(r).getId();

        RatingRequestEntity found = requests.findById(id).orElseThrow();
        assertThat(found.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(found.getExpiresAt()).isEqualTo(delivered.plusDays(14));
        assertThat(found.getBidIds()).containsExactly(bid);
        assertThat(requests.findByBidIdAndRaterId(bid, sender)).isPresent();
        assertThat(requests.findPendingForRater(sender, delivered.plusDays(1))).hasSize(1);
        assertThat(requests.findPendingForRater(sender, delivered.plusDays(15))).isEmpty();
    }

    @Test
    @DisplayName("verrou de ligne : 1 sur une demande existante, 0 sinon (UPDATE neutre valide sous Postgres)")
    void lockByTriple() {
        UUID sender = user();
        UUID traveler = user();
        UUID announcement = UUID.randomUUID();
        insertRow("announcements", java.util.Map.of("id", announcement, "traveler_id", traveler,
                "transport_mode", "'PLANE'", "available_kg", "10", "total_kg", "10", "price_per_kg", "5"));
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(sender);
        r.setRatedUserId(traveler);
        r.setAnnouncementId(announcement);
        r.setRaterRole(RatingRaterRole.SENDER);
        LocalDateTime delivered = LocalDateTime.of(2026, 12, 8, 10, 0);
        r.setFirstDeliveredAt(delivered);
        r.setLastDeliveredAt(delivered);
        r.setExpiresAt(delivered.plusDays(14));
        requests.saveAndFlush(r);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);

        int locked = tx.execute(s -> requests.lockByTriple(sender, traveler, announcement));
        int missing = tx.execute(s -> requests.lockByTriple(traveler, sender, announcement));
        assertThat(locked).isEqualTo(1);
        assertThat(missing).isZero();
    }

    @Test
    @DisplayName("deux colis de la même paire livrés en même temps : une demande par sens, les deux colis liés")
    void concurrentDeliveries_sameNewPair() throws Exception {
        UUID sender = user();
        UUID traveler = user();
        UUID announcement = UUID.randomUUID();
        insertRow("announcements", java.util.Map.of("id", announcement, "traveler_id", traveler,
                "transport_mode", "'PLANE'", "available_kg", "10", "total_kg", "10", "price_per_kg", "5"));
        UUID bidA = UUID.randomUUID();
        UUID bidB = UUID.randomUUID();
        for (UUID bid : List.of(bidA, bidB)) {
            insertRow("bids", java.util.Map.of("id", bid, "announcement_id", announcement, "sender_id", sender,
                    "status", "'COMPLETED'"));
        }
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<?>> calls = new java.util.ArrayList<>();
            for (UUID bid : List.of(bidA, bidB)) {
                calls.add(pool.submit(() -> {
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    listener.onDeliveryConfirmed(
                            new com.yadony.api.tracking.events.DeliveryConfirmedEvent(bid, sender, traveler));
                    return null;
                }));
            }
            for (var call : calls) call.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM rating_requests WHERE announcement_id = ?",
                Integer.class, announcement)).isEqualTo(2);
        assertThat(requests.findByRaterIdAndRatedUserIdAndAnnouncementId(sender, traveler, announcement)
                .orElseThrow().getBidIds()).containsExactlyInAnyOrder(bidA, bidB);
        assertThat(requests.findByRaterIdAndRatedUserIdAndAnnouncementId(traveler, sender, announcement)
                .orElseThrow().getBidIds()).containsExactlyInAnyOrder(bidA, bidB);
    }

    /**
     * Insère une ligne minimale : les valeurs fournies sont des fragments SQL (ou des UUID), les autres
     * colonnes NOT NULL sans défaut reçoivent une valeur neutre selon leur type.
     */
    private void insertRow(String table, java.util.Map<String, Object> given) {
        List<String> cols = jdbc.queryForList("SELECT column_name || ':' || data_type FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = '" + table + "' AND is_nullable = 'NO' "
                + "AND column_default IS NULL", String.class);
        java.util.Map<String, Object> all = new java.util.LinkedHashMap<>(given);
        for (String c : cols) {
            String[] p = c.split(":", 2);
            if (all.containsKey(p[0])) continue;
            all.put(p[0], switch (p[1]) {
                case "uuid" -> "gen_random_uuid()";
                case "boolean" -> "false";
                case "integer", "smallint", "bigint", "numeric" -> "1";
                case "date" -> "current_date";
                case "timestamp without time zone", "timestamp with time zone" -> "now()";
                case "jsonb", "json" -> "'{}'";
                default -> "'x'";
            });
        }
        List<Object> params = new java.util.ArrayList<>();
        StringBuilder names = new StringBuilder();
        StringBuilder values = new StringBuilder();
        for (java.util.Map.Entry<String, Object> e : all.entrySet()) {
            if (names.length() > 0) {
                names.append(", ");
                values.append(", ");
            }
            names.append(e.getKey());
            if (e.getValue() instanceof UUID u) {
                values.append('?');
                params.add(u);
            } else {
                values.append(e.getValue());
            }
        }
        jdbc.update("INSERT INTO " + table + " (" + names + ") VALUES (" + values + ")", params.toArray());
    }

    @Test
    @DisplayName("requêtes des rappels : sélection, réservation et silence après envoi sous Postgres")
    void reminderQueries_runOnPostgres() {
        UUID sender = user();
        UUID traveler = user();
        UUID announcement = UUID.randomUUID();
        insertRow("announcements", java.util.Map.of("id", announcement, "traveler_id", traveler,
                "transport_mode", "'PLANE'", "available_kg", "10", "total_kg", "10", "price_per_kg", "5"));
        LocalDateTime delivered = LocalDateTime.of(2026, 12, 8, 10, 0);
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(sender);
        r.setRatedUserId(traveler);
        r.setAnnouncementId(announcement);
        r.setRaterRole(RatingRaterRole.SENDER);
        r.setFirstDeliveredAt(delivered);
        r.setLastDeliveredAt(delivered);
        r.setExpiresAt(delivered.plusDays(14));
        UUID id = requests.saveAndFlush(r).getId();
        LocalDateTime now = delivered.plusDays(2);
        var page = org.springframework.data.domain.PageRequest.of(0, 1000);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);

        assertThat(requests.findRaterIdsToRemind(now, now.minusDays(1), (short) 2, new UUID(0L, 0L), page))
                .contains(sender);
        assertThat(requests.existsByRaterIdAndLastReminderAtAfter(sender, now.minusHours(20))).isFalse();

        int reserved = tx.execute(s -> requests.reserveReminder(id, (short) 0, (short) 1, now, now.minusDays(1)));
        int again = tx.execute(s -> requests.reserveReminder(id, (short) 0, (short) 1, now, now.minusDays(1)));

        assertThat(reserved).isEqualTo(1);
        assertThat(again).isZero();
        RatingRequestEntity found = requests.findById(id).orElseThrow();
        assertThat(found.getReminderCount()).isEqualTo((short) 1);
        assertThat(found.getLastReminderAt()).isEqualTo(now);
        assertThat(found.getUpdatedAt()).isEqualTo(now);
        assertThat(requests.existsByRaterIdAndLastReminderAtAfter(sender, now.minusHours(20))).isTrue();
    }

    @Test
    @DisplayName("requêtes du cycle de vie : SQL valide sous Postgres")
    void lifecycleQueries_runOnPostgres() {
        var page = org.springframework.data.domain.PageRequest.of(0, 10);
        LocalDateTime now = LocalDateTime.now();
        assertThat(requests.findLostDeliveries(now.minusDays(14), new UUID(0L, 0L), page)).isNotNull();
        assertThat(requests.findReleasableHoldIds("RESOLVED", new UUID(0L, 0L), page)).isNotNull();
        assertThat(requests.findHoldableIds("RESOLVED", new UUID(0L, 0L), page)).isNotNull();
        assertThat(requests.findExpiredIds(now, new UUID(0L, 0L), page)).isNotNull();
        assertThat(requests.findPublishableIds(now, new UUID(0L, 0L), page)).isNotNull();
    }
}
