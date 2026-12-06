package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V421 : colis hors Yadony. Le poids est strictement positif, le statut reste dans la liste fermée, et un numéro de
 * suivi vivant est unique (un numéro d'une ligne supprimée en douceur redevient libre).
 */
class V421ExternalParcelsMigrationTest {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
        Flyway flyway = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").target("421").cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (postgres != null) postgres.close();
    }

    @Test
    void validRow_isAccepted() throws Exception {
        assertThat(insert("DON-AAAAAAAA", "AT_DEPARTURE_STORE", "12.50")).isNotNull();
    }

    @Test
    void zeroWeight_isRejectedByCheck() {
        assertThatThrownBy(() -> insert("DON-ZEROZERO", "AT_DEPARTURE_STORE", "0"))
                .isInstanceOf(SQLException.class).hasMessageContaining("external_parcels_weight_kg_check");
    }

    @Test
    void unknownStatus_isRejectedByCheck() {
        assertThatThrownBy(() -> insert("DON-BADSTATU", "LOST_IN_SPACE", "1"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_external_parcels_status");
    }

    @Test
    void duplicateLiveTrackingNumber_isRejected() throws Exception {
        insert("DON-DUPLIVE1", "WITH_TRAVELER", "1");
        assertThatThrownBy(() -> insert("DON-DUPLIVE1", "WITH_TRAVELER", "1"))
                .isInstanceOf(SQLException.class).hasMessageContaining("uq_external_parcels_tracking_number");
    }

    @Test
    void duplicateTrackingNumber_allowedWhenFirstSoftDeleted() throws Exception {
        UUID first = insert("DON-DUPSOFT1", "CANCELLED", "1");
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE external_parcels SET deleted_at = now() WHERE id = ?")) {
            ps.setObject(1, first);
            ps.executeUpdate();
        }
        assertThat(insert("DON-DUPSOFT1", "AT_DEPARTURE_STORE", "1")).isNotNull();
    }

    @Test
    void unknownEventType_isRejectedByCheck() throws Exception {
        UUID parcel = insert("DON-EVENTCHK", "AT_DEPARTURE_STORE", "1");
        assertThat(insertEvent(parcel, "CREATED")).isNotNull();
        assertThatThrownBy(() -> insertEvent(parcel, "EXPLODED"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_external_parcel_events_type");
    }

    /** Les clés étrangères vers users et announcements sont neutralisées : ce test ne vise que les contraintes du colis. */
    private static UUID insert(String trackingNumber, String status, String weightKg) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            relaxForeignKeys(c);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO external_parcels (id, announcement_id, created_by, tracking_number, public_token_enc, "
                            + "public_token_hash, photo_key, weight_kg, content_category, status, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, 'enc', ?, 'external-parcels/x.jpg', ?::numeric, 'CLOTHING', ?, now(), now())")) {
                ps.setObject(1, id);
                ps.setObject(2, UUID.randomUUID());
                ps.setObject(3, UUID.randomUUID());
                ps.setString(4, trackingNumber);
                ps.setString(5, id.toString().replace("-", "") + id.toString().replace("-", ""));
                ps.setString(6, weightKg);
                ps.setString(7, status);
                ps.executeUpdate();
            }
        }
        return id;
    }

    private static UUID insertEvent(UUID parcelId, String type) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            relaxForeignKeys(c);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO external_parcel_events (id, external_parcel_id, type, actor_id, occurred_at, "
                            + "created_at, updated_at) VALUES (?, ?, ?, ?, now(), now(), now())")) {
                ps.setObject(1, id);
                ps.setObject(2, parcelId);
                ps.setString(3, type);
                ps.setObject(4, UUID.randomUUID());
                ps.executeUpdate();
            }
        }
        return id;
    }

    private static void relaxForeignKeys(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
        }
    }
}
