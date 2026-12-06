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

/** V422 : index partiels sur les comptes rattachés d'un colis hors Yadony, sans toucher à V421 ni aux données. */
class V422ExternalParcelsUserIndexesMigrationTest {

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
    void v422_addsThePartialIndexesOnLinkedUsers() throws Exception {
        Flyway baseline = flywayUpTo("421");
        baseline.clean();
        baseline.migrate();
        assertThat(indexDefinitions()).isEmpty();

        flywayUpTo("422").migrate();

        List<String> definitions = indexDefinitions();
        assertThat(definitions).hasSize(2);
        assertThat(definitions).anySatisfy(d -> assertThat(d)
                .contains("idx_external_parcels_sender_user", "(sender_user_id)", "deleted_at IS NULL"));
        assertThat(definitions).anySatisfy(d -> assertThat(d)
                .contains("idx_external_parcels_recipient_user", "(recipient_user_id)", "deleted_at IS NULL"));
    }

    private static List<String> indexDefinitions() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT indexdef FROM pg_indexes WHERE tablename = ? "
                     + "AND indexname IN ('idx_external_parcels_sender_user', 'idx_external_parcels_recipient_user')")) {
            ps.setString(1, "external_parcels");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        }
        return result;
    }
}
