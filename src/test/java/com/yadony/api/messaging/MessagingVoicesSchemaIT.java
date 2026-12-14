package com.yadony.api.messaging;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V434 (messaging_voices) sur un vrai PostgreSQL : migration complète, unicité, CHECK de durée et de taille. */
@DisplayName("Messages vocaux - schéma V434")
class MessagingVoicesSchemaIT {

    private static EmbeddedPostgres postgres;
    private static DataSource ds;

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        ds = postgres.getPostgresDatabase();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").cleanDisabled(false).load().migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static void insert(UUID conversationId, String messageId, int durationMs, int sizeBytes)
            throws SQLException {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO messaging_voices (id, conversation_id, bid_id, firestore_message_id, sender_id, "
                        + "voice_key, duration_ms, size_bytes, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'messaging/c/x_voice.m4a', ?, ?, now(), now())")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, conversationId);
            ps.setObject(3, UUID.randomUUID());
            ps.setString(4, messageId);
            ps.setObject(5, UUID.randomUUID());
            ps.setInt(6, durationMs);
            ps.setInt(7, sizeBytes);
            ps.executeUpdate();
        }
    }

    @Test
    @DisplayName("un vocal de 1 s à 60 s et de 1 octet à 2 Mio est accepté, bornes comprises")
    void boundsAreAccepted() throws Exception {
        UUID conversation = UUID.randomUUID();
        insert(conversation, "min", 1_000, 1);
        insert(conversation, "max", 60_000, 2 * 1024 * 1024);
    }

    @Test
    @DisplayName("durée hors de 1 s à 60 s refusée par la base")
    void durationOutsideBoundsIsRejected() {
        UUID conversation = UUID.randomUUID();
        assertThatThrownBy(() -> insert(conversation, "short", 999, 100))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_messaging_voices_duration");
        assertThatThrownBy(() -> insert(conversation, "long", 60_001, 100))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_messaging_voices_duration");
    }

    @Test
    @DisplayName("taille nulle ou de plus de 2 Mio refusée par la base")
    void sizeOutsideBoundsIsRejected() {
        UUID conversation = UUID.randomUUID();
        assertThatThrownBy(() -> insert(conversation, "empty", 5_000, 0))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_messaging_voices_size");
        assertThatThrownBy(() -> insert(conversation, "huge", 5_000, 2 * 1024 * 1024 + 1))
                .isInstanceOf(SQLException.class).hasMessageContaining("chk_messaging_voices_size");
    }

    @Test
    @DisplayName("un même message ne porte qu'un vocal dans une conversation")
    void sameMessageTwiceIsRejected() throws Exception {
        UUID conversation = UUID.randomUUID();
        insert(conversation, "dup", 5_000, 100);
        assertThatThrownBy(() -> insert(conversation, "dup", 5_000, 100))
                .isInstanceOf(SQLException.class).hasMessageContaining("uq_messaging_voices_message");
        insert(UUID.randomUUID(), "dup", 5_000, 100); // autre conversation : même id possible
    }

    @Test
    @DisplayName("l'index partiel de la purge existe")
    void liveBidIndexExists() throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE tablename = 'messaging_voices' "
                        + "AND indexname = 'idx_messaging_voices_live_bid'")) {
            var rs = ps.executeQuery();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).contains("purged_at IS NULL").contains("deleted_at IS NULL");
        }
    }
}
