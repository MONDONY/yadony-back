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

/** V419 : le CHECK {@code chk_reports_reason} accepte les quatre motifs du guichet et refuse toujours un inconnu. */
class V419ReportsParcelIssueReasonsMigrationTest {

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
    void v414_accepts_the_four_parcel_issue_reasons_and_keeps_the_old_ones() throws Exception {
        Flyway baseline = flywayUpTo("418");
        baseline.clean();
        baseline.migrate();
        assertThatThrownBy(() -> seed("PARCEL_DAMAGED"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_reports_reason");

        flywayUpTo("419").migrate();

        for (String reason : new String[] {"PARCEL_DAMAGED", "PARCEL_OPENED", "WRONG_PARCEL", "PARCEL_MISSING",
                "OTHER", "SCREEN_BUG", "PAYMENT_ISSUE"}) {
            assertThat(seed(reason)).isNotNull();
        }
        assertThatThrownBy(() -> seed("NOT_A_REASON"))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_reports_reason");
    }

    private static UUID seed(String reason) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO reports (id, target_type, target_id, reason, status) VALUES (?, 'BID', ?, ?, 'OPEN')")) {
            ps.setObject(1, id);
            ps.setObject(2, UUID.randomUUID());
            ps.setString(3, reason);
            ps.executeUpdate();
        }
        return id;
    }
}
