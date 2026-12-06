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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** V423 : instant du dernier push de la question de livraison d'un colis hors Yadony, sans toucher à V421 ni V422. */
class V423ExternalParcelsDeliveryQuestionNotifiedMigrationTest {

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
    void v423_addsTheNullableNotifiedAtColumn_withoutTouchingTheOthers() throws Exception {
        Flyway baseline = flywayUpTo("422");
        baseline.clean();
        baseline.migrate();
        assertThat(columnInfo("delivery_question_notified_at")).isEmpty();
        List<String> before = columnNames();

        flywayUpTo("423").migrate();

        assertThat(columnInfo("delivery_question_notified_at"))
                .containsExactly("timestamp without time zone/YES");
        List<String> after = columnNames();
        assertThat(after).containsAll(before).hasSize(before.size() + 1);
        // L'index partiel de la tâche (V421) est resté tel quel.
        assertThat(indexDefinition("idx_external_parcels_delivery_question_due"))
                .contains("(delivery_question_due_at)", "status");
    }

    private static List<String> columnInfo(String column) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT data_type, is_nullable FROM information_schema.columns "
                     + "WHERE table_name = 'external_parcels' AND column_name = ?")) {
            ps.setString(1, column);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1) + "/" + rs.getString(2));
                }
            }
        }
        return result;
    }

    private static List<String> columnNames() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT column_name FROM information_schema.columns "
                     + "WHERE table_name = 'external_parcels'")) {
            while (rs.next()) {
                result.add(rs.getString(1));
            }
        }
        return result;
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
