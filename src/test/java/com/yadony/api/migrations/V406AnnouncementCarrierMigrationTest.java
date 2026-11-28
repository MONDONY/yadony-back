package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V406 : porteur facultatif d'un trajet (carrier_id) et palier de relance, additifs. */
@DisplayName("V406 : porteur d'un trajet (announcements.carrier_id), additive")
class V406AnnouncementCarrierMigrationTest {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;
    private static JdbcTemplate jdbc;
    private static final UUID EXISTING = UUID.randomUUID();

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
        jdbc = new JdbcTemplate(dataSource);
        flywayUpTo("405").migrate();
        // Un trajet écrit avant la migration ; triggers coupés le temps de l'insertion (traveler_id sans compte).
        jdbc.execute("ALTER TABLE announcements DISABLE TRIGGER ALL");
        insertBare(EXISTING);
        jdbc.execute("ALTER TABLE announcements ENABLE TRIGGER ALL");
        flywayUpTo("406").migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static Flyway flywayUpTo(String version) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").target(version).load();
    }

    /** Insère une ligne minimale : les colonnes NOT NULL sans défaut sont découvertes dans le catalogue. */
    private static void insertBare(UUID id) {
        var cols = jdbc.queryForList("""
                SELECT column_name, data_type FROM information_schema.columns
                WHERE table_name = 'announcements' AND table_schema = 'public'
                  AND is_nullable = 'NO' AND column_default IS NULL
                """);
        StringBuilder names = new StringBuilder();
        StringBuilder values = new StringBuilder();
        for (Map<String, Object> col : cols) {
            String name = (String) col.get("column_name");
            String type = (String) col.get("data_type");
            if (names.length() > 0) { names.append(", "); values.append(", "); }
            names.append(name);
            Map<String, String> fixed = Map.of("arrival_city", "'Dakar'", "pickup_lat", "48.88", "pickup_lng", "2.35",
                    "delivery_lat", "14.7", "delivery_lng", "-17.4", "transport_mode", "'PLANE'");
            if (fixed.containsKey(name)) values.append(fixed.get(name));
            else if (type.equals("uuid")) values.append("'").append(UUID.randomUUID()).append("'");
            else if (type.startsWith("character") || type.equals("text")) values.append("'Paris'");
            else if (type.equals("date")) values.append("CURRENT_DATE");
            else if (type.startsWith("timestamp")) values.append("now()");
            else if (type.equals("boolean")) values.append("false");
            else values.append("1");
        }
        jdbc.update("INSERT INTO announcements (id, " + names + ", available_kg, total_kg, price_per_kg) VALUES (?, "
                + values + ", 20, 23, 8)", id);
    }

    @Test
    @DisplayName("carrier_id est un uuid facultatif, carrier_reminder_stage un smallint NOT NULL défaut 0")
    void colonnes() {
        Map<String, Object> carrier = jdbc.queryForMap("""
                SELECT data_type, is_nullable FROM information_schema.columns
                WHERE table_name = 'announcements' AND column_name = 'carrier_id'
                """);
        assertThat(carrier.get("data_type")).isEqualTo("uuid");
        assertThat(carrier.get("is_nullable")).isEqualTo("YES");
        Map<String, Object> stage = jdbc.queryForMap("""
                SELECT data_type, is_nullable, column_default FROM information_schema.columns
                WHERE table_name = 'announcements' AND column_name = 'carrier_reminder_stage'
                """);
        assertThat(stage.get("data_type")).isEqualTo("smallint");
        assertThat(stage.get("is_nullable")).isEqualTo("NO");
        assertThat(String.valueOf(stage.get("column_default"))).contains("0");
    }

    @Test
    @DisplayName("un trajet écrit avant la migration n'a pas de porteur et reste au palier 0")
    void trajetExistantSansPorteur() {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT carrier_id, carrier_reminder_stage FROM announcements WHERE id = ?", EXISTING);
        assertThat(row.get("carrier_id")).isNull();
        assertThat(((Number) row.get("carrier_reminder_stage")).intValue()).isZero();
    }

    @Test
    @DisplayName("le porteur doit être un compte existant")
    void porteurInconnuRefuse() {
        assertThatThrownBy(() -> jdbc.update("UPDATE announcements SET carrier_id = ? WHERE id = ?",
                UUID.randomUUID(), EXISTING)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
