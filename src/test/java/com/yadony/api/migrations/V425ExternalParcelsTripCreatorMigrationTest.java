package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V425 : créateur du trajet recopié sur le colis hors Yadony. Une ligne déjà là est remplie depuis le trajet avant la
 * contrainte NOT NULL ; une ligne sans créateur est ensuite refusée ; l'index partiel de la liste « à confirmer »
 * existe.
 */
class V425ExternalParcelsTripCreatorMigrationTest {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;

    @BeforeAll
    static void startDatabase() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static Flyway flywayUpTo(String target) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").target(target).cleanDisabled(false).load();
    }

    @Test
    void v425_fillsExistingRowsFromTheTrip_thenRequiresTheCreator_andAddsThePartialIndex() throws Exception {
        Flyway baseline = flywayUpTo("424");
        baseline.clean();
        baseline.migrate();
        UUID traveler = UUID.randomUUID();
        UUID trip = UUID.randomUUID();
        UUID parcel = UUID.randomUUID();
        try (Connection c = dataSource.getConnection()) {
            relaxForeignKeys(c);
            insertTrip(c, trip, traveler);
            insertParcel(c, parcel, trip, "DON-V425AAAA", false, null);
        }

        flywayUpTo("425").migrate();

        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT trip_creator_id FROM external_parcels WHERE id = ?")) {
            ps.setObject(1, parcel);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getObject(1, UUID.class)).isEqualTo(traveler);
            }
        }
        assertThatThrownBy(() -> {
            try (Connection c = dataSource.getConnection()) {
                relaxForeignKeys(c);
                insertParcel(c, UUID.randomUUID(), trip, "DON-V425BBBB", true, null);
            }
        }).isInstanceOf(SQLException.class).hasMessageContaining("trip_creator_id");
        assertThat(indexDefinition("idx_external_parcels_creator_question_due"))
                .contains("(trip_creator_id, delivery_question_due_at)", "ARRIVED", "deleted_at IS NULL");
    }

    /**
     * Le trajet n'est qu'une source de {@code traveler_id} (un compte réel : la clé étrangère de V425 est vérifiée au
     * remplissage). Trajet au kilo ({@code chk_announcements_kg_or_m3}), statut et mode de transport de leur liste.
     */
    private static void insertTrip(Connection c, UUID trip, UUID traveler) throws SQLException {
        insertMinimal(c, "users", Map.of("id", "'" + traveler + "'"));
        Map<String, String> fixed = new LinkedHashMap<>();
        fixed.put("id", "'" + trip + "'");
        fixed.put("traveler_id", "'" + traveler + "'");
        fixed.put("status", "'ACTIVE'");
        fixed.put("transport_mode", "'PLANE'");
        fixed.put("available_kg", "10");
        fixed.put("total_kg", "10");
        fixed.put("price_per_kg", "5");
        insertMinimal(c, "announcements", fixed);
    }

    /**
     * Une ligne de {@code table} : les valeurs {@code fixed}, et pour toute autre colonne obligatoire sans défaut une
     * valeur neutre selon son type.
     */
    private static void insertMinimal(Connection c, String table, Map<String, String> fixed)
            throws SQLException {
        Map<String, String> row = new LinkedHashMap<>(fixed);
        try (PreparedStatement ps = c.prepareStatement("SELECT column_name, data_type FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = ? AND is_nullable = 'NO' AND column_default IS NULL")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    row.putIfAbsent(rs.getString(1), neutral(rs.getString(2)));
                }
            }
        }
        try (Statement s = c.createStatement()) {
            s.execute("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                    + String.join(", ", row.values()) + ")");
        }
    }

    private static String neutral(String dataType) {
        return switch (dataType) {
            case "uuid" -> "'" + UUID.randomUUID() + "'";
            case "integer", "bigint", "smallint", "numeric", "double precision", "real" -> "1";
            case "boolean" -> "false";
            case "date" -> "current_date";
            case "timestamp without time zone", "timestamp with time zone" -> "now()";
            case "time without time zone" -> "'12:00'";
            default -> "'x'";
        };
    }

    private static void insertParcel(Connection c, UUID id, UUID trip, String trackingNumber, boolean withCreatorColumn,
                                     UUID creator) throws SQLException {
        String columns = "id, announcement_id, created_by, tracking_number, public_token_hash, photo_key, weight_kg, "
                + "content_category, status, created_at, updated_at" + (withCreatorColumn ? ", trip_creator_id" : "");
        String values = "?, ?, ?, ?, ?, 'external-parcels/x.jpg', 1, 'CLOTHING', 'ARRIVED', now(), now()"
                + (withCreatorColumn ? ", ?" : "");
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO external_parcels (" + columns + ") VALUES (" + values + ")")) {
            ps.setObject(1, id);
            ps.setObject(2, trip);
            ps.setObject(3, UUID.randomUUID());
            ps.setString(4, trackingNumber);
            ps.setString(5, id.toString().replace("-", "") + id.toString().replace("-", ""));
            if (withCreatorColumn) {
                ps.setObject(6, creator);
            }
            ps.executeUpdate();
        }
    }

    private static void relaxForeignKeys(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
        }
    }

    private static String indexDefinition(String name) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT indexdef FROM pg_indexes WHERE indexname = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }
}
