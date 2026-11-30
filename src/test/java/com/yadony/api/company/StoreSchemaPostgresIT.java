package com.yadony.api.company;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code company_stores} (V408) sur PostgreSQL embarqué, toutes migrations Flyway sur base vide et
 * {@code ddl-auto=validate} : le démarrage prouve que la migration s'applique et que le mapping colle ; puis un
 * aller-retour relit le jsonb des horaires comme un objet (et non une chaîne enveloppée, comme le fait H2), le soft
 * delete masque la ligne et les contraintes refusent un statut ou une latitude hors bornes.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Magasins (V408, Postgres, validate)")
class StoreSchemaPostgresIT {

    private static EmbeddedPostgres postgres;

    @Autowired StoreRepository stores;
    @Autowired StoreService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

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

    private UUID company() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, firebase_uid, username) VALUES (?, ?, ?)",
                id, "uid-" + id, ("c" + id.toString().replace("-", "")).substring(0, 20));
        return id;
    }

    private StoreEntity store(UUID companyId) {
        return new StoreEntity(companyId, "Magasin de Paris 18e", "12 rue Marcadet, 75018 Paris", "Paris", "FR",
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33142000000", "Europe/Paris",
                "{\"monday\":[{\"open\":\"09:00\",\"close\":\"19:00\"}],\"tuesday\":[]}");
    }

    @Test
    void round_trip_reads_every_column_and_the_jsonb_as_an_object() throws Exception {
        UUID companyId = company();
        StoreEntity saved = stores.saveAndFlush(store(companyId));

        StoreEntity read = stores.findByIdAndCompanyIdAndStatus(saved.getId(), companyId, StoreStatus.ACTIVE).orElseThrow();
        assertThat(read.getName()).isEqualTo("Magasin de Paris 18e");
        assertThat(read.getLat()).isEqualByComparingTo("48.8912");
        assertThat(read.getLng()).isEqualByComparingTo("2.3456");
        assertThat(read.getPhoneE164()).isEqualTo("+33142000000");
        assertThat(mapper.readTree(read.getOpeningHours()).get("monday").get(0).get("close").asText()).isEqualTo("19:00");
        assertThat(jdbc.queryForObject(
                "SELECT jsonb_typeof(opening_hours) FROM company_stores WHERE id = ?", String.class, saved.getId()))
                .isEqualTo("object");
        assertThat(stores.countByCompanyIdAndStatus(companyId, StoreStatus.ACTIVE)).isEqualTo(1);
    }

    @Test
    void service_view_reads_back_from_postgres_with_open_now_in_the_store_zone() {
        UUID companyId = company();
        StoreEntity saved = stores.saveAndFlush(store(companyId));
        // 2026-11-30 (lundi) 10:00 UTC = 11:00 à Paris : ouvert de 09:00 à 19:00
        var view = service.view(stores.findById(saved.getId()).orElseThrow(), Instant.parse("2026-11-30T10:00:00Z"), false);
        assertThat(view.openNow()).isTrue();
        assertThat(view.phoneE164()).isNull();
        assertThat(view.timezone()).isEqualTo(ZoneId.of("Europe/Paris").getId());
        assertThat(view.openingHours().get("monday").get(0).get("open").asText()).isEqualTo("09:00");
    }

    @Test
    void soft_delete_hides_the_row_and_archive_leaves_it_readable() {
        UUID companyId = company();
        StoreEntity archived = store(companyId);
        archived.archive();
        stores.saveAndFlush(archived);
        StoreEntity deleted = stores.saveAndFlush(store(companyId));
        deleted.softDelete();
        stores.saveAndFlush(deleted);

        assertThat(stores.findById(archived.getId())).isPresent();
        assertThat(stores.findById(deleted.getId())).isEmpty();
        assertThat(stores.countByCompanyIdAndStatus(companyId, StoreStatus.ACTIVE)).isZero();
    }

    @Autowired com.yadony.api.matching.AnnouncementRepository announcements;

    @Test
    void store_in_use_query_reads_the_v410_trip_columns() {
        UUID companyId = company();
        StoreEntity store = stores.saveAndFlush(store(companyId));
        assertThat(stores.isUsedByUnfinishedTrip(store.getId())).isFalse();

        com.yadony.api.matching.AnnouncementEntity a = new com.yadony.api.matching.AnnouncementEntity();
        a.setTravelerId(companyId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(java.time.LocalDate.now().plusDays(10));
        a.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
        a.setPickupAddressLabel(store.getAddressLabel());
        a.setPickupLat(store.getLat());
        a.setPickupLng(store.getLng());
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("5.320000"));
        a.setDeliveryLng(new BigDecimal("-4.020000"));
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(com.yadony.api.matching.AnnouncementStatus.DRAFT);
        a.setArrivalStoreId(store.getId());
        UUID tripId = announcements.saveAndFlush(a).getId();

        // Un brouillon compte comme un trajet non terminé.
        assertThat(stores.isUsedByUnfinishedTrip(store.getId())).isTrue();
        for (String finished : java.util.List.of("COMPLETED", "CANCELLED", "REMOVED_BY_ADMIN")) {
            jdbc.update("UPDATE announcements SET status = ? WHERE id = ?", finished, tripId);
            assertThat(stores.isUsedByUnfinishedTrip(store.getId())).as(finished).isFalse();
        }
        jdbc.update("UPDATE announcements SET status = 'ACTIVE', arrival_store_id = NULL, departure_store_id = ? "
                + "WHERE id = ?", store.getId(), tripId);
        assertThat(stores.isUsedByUnfinishedTrip(store.getId())).isTrue();
        // La clé étrangère refuse un magasin inconnu.
        assertThatThrownBy(() -> jdbc.update("UPDATE announcements SET departure_store_id = ? WHERE id = ?",
                UUID.randomUUID(), tripId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void constraints_reject_unknown_status_and_out_of_range_latitude() {
        UUID companyId = company();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO company_stores (id, company_id, name, address_label, city, country, lat, lng, timezone,
                    opening_hours, status, created_at, updated_at)
                VALUES (?, ?, 'n', 'a', 'c', 'FR', 1, 1, 'UTC', '{}'::jsonb, 'DELETED', now(), now())
                """, UUID.randomUUID(), companyId)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO company_stores (id, company_id, name, address_label, city, country, lat, lng, timezone,
                    opening_hours, status, created_at, updated_at)
                VALUES (?, ?, 'n', 'a', 'c', 'FR', 91, 1, 'UTC', '{}'::jsonb, 'ACTIVE', now(), now())
                """, UUID.randomUUID(), companyId)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
