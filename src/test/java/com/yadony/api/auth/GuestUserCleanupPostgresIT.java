package com.yadony.api.auth;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Purge des lignes invitées sur PostgreSQL, avec les vraies clés étrangères : H2 fabrique son schéma depuis les entités
 * et ne connaît ni la plupart de ces clés, ni leurs cascades.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Purge des lignes invitées sur PostgreSQL")
class GuestUserCleanupPostgresIT {

    private static EmbeddedPostgres postgres;

    @Autowired JdbcTemplate jdbc;
    @Autowired GuestUserCleanupScheduler scheduler;

    private long lastAuditId;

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

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM package_request_views");
        jdbc.update("DELETE FROM announcement_views");
        jdbc.update("DELETE FROM user_languages");
        jdbc.update("DELETE FROM package_requests");
        jdbc.update("DELETE FROM announcements");
        jdbc.update("DELETE FROM users");
        lastAuditId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_log", Long.class);
    }

    /** Recette du 29/12/2026 : un invité qui avait ouvert une demande arrêtait la purge de tous les autres. */
    @Test
    void guestWhoOpenedARequestOrATrip_isKept_andTheOthersAreDeleted() {
        UUID requestViewer = oldGuest();
        UUID tripViewer = oldGuest();
        UUID abandoned = oldGuest();
        jdbc.update("INSERT INTO package_request_views (id, package_request_id, viewer_id, created_at) VALUES (?, ?, ?, now())",
                UUID.randomUUID(), packageRequest(), requestViewer);
        jdbc.update("INSERT INTO announcement_views (id, announcement_id, viewer_id, created_at) VALUES (?, ?, ?, now())",
                UUID.randomUUID(), announcement(), tripViewer);

        scheduler.purgeAbandonedGuestRows();

        assertThat(exists(abandoned)).isFalse();
        assertThat(exists(requestViewer)).isTrue();
        assertThat(exists(tripViewer)).isTrue();
        assertThat(auditedIds()).containsExactly(abandoned.toString());
    }

    /** Une clé étrangère que le critère ne connaît pas ({@code user_languages}) n'épargne que sa propre ligne. */
    @Test
    void unforeseenForeignKey_blocksOnlyItsOwnRow() {
        List<UUID> abandoned = List.of(oldGuest(), oldGuest(), oldGuest());
        UUID held = oldGuest();
        UUID last = oldGuest();
        holdByUnforeseenKey(held);

        scheduler.purgeAbandonedGuestRows();

        assertThat(abandoned).noneMatch(this::exists);
        assertThat(exists(last)).isFalse();
        assertThat(exists(held)).isTrue();
        assertThat(auditedIds()).hasSize(4).doesNotContain(held.toString());
    }

    /** Une cascade oubliée détruirait des données sans bruit : toute nouvelle cascade vers users doit être au critère. */
    @Test
    void everyCascadingForeignKeyToUsers_isInThePredicate() {
        List<String> cascades = jdbc.queryForList("""
                SELECT c.conrelid::regclass::text FROM pg_constraint c
                WHERE c.contype = 'f' AND c.confrelid = 'public.users'::regclass AND c.confdeltype = 'c'
                """, String.class);

        assertThat(cascades).isNotEmpty()
                .allSatisfy(table -> assertThat(UserRepository.ABANDONED_GUEST_ROW_PREDICATE).contains("FROM " + table + " "));
    }

    private void holdByUnforeseenKey(UUID userId) {
        assertThat(UserRepository.ABANDONED_GUEST_ROW_PREDICATE).doesNotContain("user_languages");
        jdbc.update("INSERT INTO user_languages (user_id, language) VALUES (?, 'fr')", userId);
    }

    private UUID oldGuest() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, created_at)
                VALUES (?, ?, ?, 'ACTIVE', 'NOT_STARTED', now() - interval '90 days')
                """, id, "uid-guest-" + id, ("g" + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    /** Compte réel : son rôle le tient hors de la purge. */
    private UUID account() {
        UUID id = oldGuest();
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", id);
        return id;
    }

    private UUID announcement() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO announcements (id, traveler_id, departure_city, arrival_city, departure_date,
                  available_kg, price_per_kg, transport_mode, total_kg,
                  pickup_address_label, pickup_lat, pickup_lng,
                  delivery_address_label, delivery_lat, delivery_lng, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 20.00, 8.00, 'PLANE', 20.00,
                  '12 rue de Paris', 48.8566, 2.3522, 'Plateau, Dakar', 14.69, -17.44, 'ACTIVE', now(), now())
                """, id, account());
        return id;
    }

    private UUID packageRequest() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO package_requests (id, sender_id, departure_city, arrival_city, weight_kg, parcel_size,
                  content_category, status, created_at, updated_at)
                VALUES (?, ?, 'Paris', 'Dakar', 5.00, 'SMALL', 'Vetements', 'OPEN', now(), now())
                """, id, account());
        return id;
    }

    private boolean exists(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = ?)",
                Boolean.class, id));
    }

    /** Lignes nommées par le passage de ce test : audit_log est immuable, les entrées d'avant restent. */
    private List<String> auditedIds() {
        return jdbc.queryForList("""
                SELECT jsonb_array_elements_text(payload::jsonb -> 'deletedUserIds') FROM audit_log
                WHERE action = 'GUEST_ROWS_PURGED' AND id > ?
                """, String.class, lastAuditId);
    }
}
