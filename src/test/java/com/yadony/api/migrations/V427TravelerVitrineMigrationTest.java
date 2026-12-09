package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V427 : table des affiches de vitrine (contraintes, index uniques partiels) et phrase d'accroche sur users. */
class V427TravelerVitrineMigrationTest {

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

    private UUID userId;

    @BeforeEach
    void migrate() throws Exception {
        Flyway baseline = flywayUpTo("426");
        baseline.clean();
        baseline.migrate();
        assertThat(columnType("users", "tagline")).isNull();
        flywayUpTo("427").migrate();
        userId = UUID.randomUUID();
        exec("INSERT INTO users (id, firebase_uid, username, status, created_at, updated_at) "
                + "VALUES ('" + userId + "', 'uid-" + userId + "', 'u" + userId.toString().substring(0, 8)
                + "', 'ACTIVE', now(), now())");
    }

    @Test
    void addsTheNullableTaglineColumn_ofFortyCharacters() throws Exception {
        assertThat(columnType("users", "tagline")).isEqualTo("character varying/40/YES");
    }

    @Test
    void focalDefaultsToTheMiddle_andMustStayBetweenZeroAndOne() throws Exception {
        UUID id = insertPoster("PENDING", null);
        assertThat(focalOf(id)).isEqualTo("0.500");

        assertThatThrownBy(() -> exec("INSERT INTO traveler_posters (id, user_id, storage_key, focal_y, status, "
                + "created_at, updated_at) VALUES (gen_random_uuid(), '" + userId + "', 'k', 1.2, 'REPLACED', now(), now())"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_traveler_posters_focal_y");
    }

    @Test
    void statusAndReasonAreClosedLists() {
        assertThatThrownBy(() -> insertPoster("DRAFT", null))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_traveler_posters_status");
        assertThatThrownBy(() -> insertPoster("REJECTED", "UGLY"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_traveler_posters_reject_reason");
    }

    @Test
    void onePendingAndOneApprovedPerUser_butAnyNumberOfOthers() throws Exception {
        insertPoster("PENDING", null);
        insertPoster("APPROVED", null);
        insertPoster("REPLACED", null);
        insertPoster("REPLACED", null);
        insertPoster("REJECTED", "BLURRY");
        insertPoster("REJECTED", "OTHER");

        assertThatThrownBy(() -> insertPoster("PENDING", null))
                .isInstanceOf(SQLException.class).hasMessageContaining("uq_traveler_posters_pending");
        assertThatThrownBy(() -> insertPoster("APPROVED", null))
                .isInstanceOf(SQLException.class).hasMessageContaining("uq_traveler_posters_approved");
    }

    @Test
    void aSoftDeletedPendingPoster_freesTheSlot() throws Exception {
        UUID old = insertPoster("PENDING", null);
        exec("UPDATE traveler_posters SET deleted_at = now() WHERE id = '" + old + "'");

        insertPoster("PENDING", null);
    }

    private UUID insertPoster(String status, String reason) throws SQLException {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO traveler_posters (id, user_id, storage_key, status, reject_reason, created_at, updated_at) "
                + "VALUES ('" + id + "', '" + userId + "', 'posters/" + userId + "/" + id + ".jpg', '" + status + "', "
                + (reason == null ? "NULL" : "'" + reason + "'") + ", now(), now())");
        return id;
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String focalOf(UUID id) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT focal_y FROM traveler_posters WHERE id = '" + id + "'")) {
            return rs.next() ? rs.getBigDecimal(1).toPlainString() : null;
        }
    }

    private static String columnType(String table, String column) throws SQLException {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT data_type, character_maximum_length, is_nullable "
                     + "FROM information_schema.columns WHERE table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) + "/" + rs.getString(2) + "/" + rs.getString(3) : null;
            }
        }
    }
}
