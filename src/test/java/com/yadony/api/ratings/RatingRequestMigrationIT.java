package com.yadony.api.ratings;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V429 sur un vrai PostgreSQL (la suite H2 désactive Flyway) : on migre jusqu'à V428, on insère des
 * colis livrés et un avis existant en SQL brut, puis on migre jusqu'au bout et on vérifie le remplissage
 * des demandes d'avis.
 */
@DisplayName("Demandes d'avis (V429) - migration et remplissage")
class RatingRequestMigrationIT {

    /** Fragment SQL inséré tel quel (pas un paramètre). */
    private record Sql(String expr) {}

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;

    private static final UUID SENDER = UUID.randomUUID();
    private static final UUID TRAVELER = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT = UUID.randomUUID();
    private static final UUID BID_A = UUID.randomUUID(); // livré il y a 2 jours, noté par l'expéditeur
    private static final UUID BID_B = UUID.randomUUID(); // livré il y a 3 jours
    private static final UUID BID_C = UUID.randomUUID(); // livré il y a 20 jours : hors fenêtre
    private static final UUID BID_D = UUID.randomUUID(); // pas COMPLETED : ignoré
    private static final UUID RATING_S_TO_V = UUID.randomUUID();
    private static final UUID RATING_ANONYMOUS = UUID.randomUUID();

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        exec("CREATE SCHEMA IF NOT EXISTS kyc_schema");

        flyway().target("428").load().migrate();

        insertUser(SENDER);
        insertUser(TRAVELER);
        insert("announcements", map("id", ANNOUNCEMENT, "traveler_id", TRAVELER,
                "transport_mode", "PLANE", "available_kg", 10, "total_kg", 10, "price_per_kg", 5));
        insertBid(BID_A, "COMPLETED", new Sql("(now() at time zone 'utc') - interval '2 days'"));
        insertBid(BID_B, "COMPLETED", new Sql("(now() at time zone 'utc') - interval '3 days'"));
        insertBid(BID_C, "COMPLETED", new Sql("(now() at time zone 'utc') - interval '20 days'"));
        insertBid(BID_D, "ACCEPTED", new Sql("(now() at time zone 'utc') - interval '1 days'"));
        // L'expéditeur a déjà noté le voyageur sur A ; un destinataire anonyme a noté sur C.
        insert("ratings", map("id", RATING_S_TO_V, "rater_id", SENDER, "rated_user_id", TRAVELER,
                "bid_id", BID_A, "stars", 5, "created_at", new Sql("now() - interval '1 day'")));
        insert("ratings", map("id", RATING_ANONYMOUS, "rated_user_id", TRAVELER, "bid_id", BID_C,
                "tracking_token", "tok-anonyme", "stars", 4, "created_at", new Sql("now() - interval '15 days'")));

        flyway().load().migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway() {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").cleanDisabled(false);
    }

    @Test
    @DisplayName("expéditeur -> voyageur : DONE, lié à l'avis existant, couvre A et B")
    void senderRequestIsDoneAndGroupsBothBids() throws Exception {
        UUID requestId = requestId(SENDER, TRAVELER);
        assertThat(scalar("SELECT rater_role FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("SENDER");
        assertThat(scalar("SELECT status FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("DONE");
        assertThat(scalar("SELECT rating_id::text FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo(RATING_S_TO_V.toString());
        assertThat(scalar("SELECT announcement_id::text FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo(ANNOUNCEMENT.toString());
        assertThat(bidIds(requestId)).containsExactlyInAnyOrder(BID_A.toString(), BID_B.toString());
        // première = B (3 j), dernière = A (2 j), échéance = dernière livraison + 14 j
        assertThat(scalar("SELECT (first_delivered_at = (SELECT delivered_at FROM bids WHERE id = '" + BID_B
                + "') AT TIME ZONE 'UTC')::text FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("true");
    }

    @Test
    @DisplayName("voyageur -> expéditeur : PENDING, échéance = livraison de A + 14 jours")
    void travelerRequestIsPending() throws Exception {
        UUID requestId = requestId(TRAVELER, SENDER);
        assertThat(scalar("SELECT rater_role FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("TRAVELER");
        assertThat(scalar("SELECT status FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("PENDING");
        assertThat(scalar("SELECT rating_id::text FROM rating_requests WHERE id = '" + requestId + "'")).isNull();
        assertThat(scalar("SELECT (expires_at = (SELECT delivered_at FROM bids WHERE id = '" + BID_A
                + "') AT TIME ZONE 'UTC' + interval '14 days')::text FROM rating_requests WHERE id = '"
                + requestId + "'")).isEqualTo("true");
        assertThat(scalar("SELECT (last_delivered_at = (SELECT delivered_at FROM bids WHERE id = '" + BID_A
                + "') AT TIME ZONE 'UTC')::text FROM rating_requests WHERE id = '" + requestId + "'"))
                .isEqualTo("true");
        assertThat(scalar("SELECT reminder_count || '/' || on_hold FROM rating_requests WHERE id = '"
                + requestId + "'")).isEqualTo("0/false");
        assertThat(bidIds(requestId)).containsExactlyInAnyOrder(BID_A.toString(), BID_B.toString());
    }

    @Test
    @DisplayName("aucune demande pour C (livré il y a 20 jours) ni pour D (pas COMPLETED)")
    void noRequestOutsideWindowOrNotCompleted() throws Exception {
        assertThat(scalar("SELECT count(*)::text FROM rating_request_bids WHERE bid_id IN ('" + BID_C + "', '"
                + BID_D + "')")).isEqualTo("0");
        assertThat(scalar("SELECT count(*)::text FROM rating_requests")).isEqualTo("2");
    }

    @Test
    @DisplayName("toutes les notes existantes : published_at = created_at, tags vides par défaut")
    void existingRatingsArePublished() throws Exception {
        assertThat(scalar("SELECT count(*)::text FROM ratings")).isEqualTo("2");
        assertThat(scalar("SELECT count(*)::text FROM ratings WHERE published_at IS DISTINCT FROM created_at"))
                .isEqualTo("0");
        assertThat(scalar("SELECT count(*)::text FROM ratings WHERE tags = '{}'")).isEqualTo("2");
        UUID requestId = requestId(SENDER, TRAVELER);
        assertThat(scalar("SELECT rating_request_id::text FROM ratings WHERE id = '" + RATING_S_TO_V + "'"))
                .isEqualTo(requestId.toString());
        assertThat(scalar("SELECT rating_request_id::text FROM ratings WHERE id = '" + RATING_ANONYMOUS + "'"))
                .isNull();
    }

    @Test
    @DisplayName("un colis figure dans les deux demandes (un par sens) mais une seule fois dans chacune ; une paire n'a qu'une demande")
    void uniquenessIsEnforced() throws Exception {
        UUID requestId = requestId(SENDER, TRAVELER);
        assertThat(scalar("SELECT count(*)::text FROM rating_request_bids WHERE bid_id = '" + BID_A + "'"))
                .isEqualTo("2");
        org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> exec("INSERT INTO rating_request_bids (request_id, bid_id) VALUES ('" + requestId + "', '"
                        + BID_A + "')"));
        org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> exec("INSERT INTO ratings (id, rater_id, rated_user_id, bid_id, stars, created_at, updated_at, "
                        + "rating_request_id) VALUES (gen_random_uuid(), '" + SENDER + "', '" + TRAVELER + "', '"
                        + BID_B + "', 4, now(), now(), '" + requestId + "')"));
        org.junit.jupiter.api.Assertions.assertThrows(SQLException.class,
                () -> exec("INSERT INTO rating_requests (id, rater_id, rated_user_id, announcement_id, rater_role, "
                        + "status, first_delivered_at, last_delivered_at, expires_at, created_at, updated_at) "
                        + "SELECT gen_random_uuid(), rater_id, rated_user_id, announcement_id, rater_role, "
                        + "status, first_delivered_at, last_delivered_at, expires_at, now(), now() "
                        + "FROM rating_requests WHERE id = '" + requestId + "'"));
    }

    // ---- aides ----

    private static UUID requestId(UUID rater, UUID rated) throws SQLException {
        String id = scalar("SELECT id::text FROM rating_requests WHERE rater_id = '" + rater
                + "' AND rated_user_id = '" + rated + "' AND announcement_id = '" + ANNOUNCEMENT + "'");
        assertThat(id).as("demande %s -> %s", rater, rated).isNotNull();
        return UUID.fromString(id);
    }

    private static Set<String> bidIds(UUID requestId) throws SQLException {
        Set<String> out = new TreeSet<>();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT bid_id::text FROM rating_request_bids WHERE request_id = '"
                     + requestId + "'")) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static void insertUser(UUID id) throws SQLException {
        insert("users", map("id", id, "firebase_uid", "uid-" + id,
                "username", ("u" + id.toString().replace("-", "")).substring(0, 20)));
    }

    private static void insertBid(UUID id, String status, Sql deliveredAt) throws SQLException {
        insert("bids", map("id", id, "announcement_id", ANNOUNCEMENT, "sender_id", SENDER,
                "status", status, "delivered_at", deliveredAt));
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /**
     * Insère une ligne minimale : les colonnes NOT NULL sans défaut non fournies reçoivent une valeur
     * neutre selon leur type (un colis complet exige beaucoup de colonnes sans rapport ici).
     */
    private static void insert(String table, Map<String, Object> values) throws SQLException {
        Map<String, Object> all = new LinkedHashMap<>(values);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT column_name, data_type FROM information_schema.columns "
                     + "WHERE table_schema = 'public' AND table_name = '" + table
                     + "' AND is_nullable = 'NO' AND column_default IS NULL")) {
            while (rs.next()) {
                String col = rs.getString(1);
                if (all.containsKey(col)) continue;
                all.put(col, filler(rs.getString(2)));
            }
        }
        List<Object> params = new ArrayList<>();
        StringBuilder cols = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (Map.Entry<String, Object> e : all.entrySet()) {
            if (cols.length() > 0) {
                cols.append(", ");
                marks.append(", ");
            }
            cols.append(e.getKey());
            if (e.getValue() instanceof Sql sql) {
                marks.append(sql.expr());
            } else {
                marks.append('?');
                params.add(e.getValue());
            }
        }
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + " (" + cols + ") VALUES (" + marks + ")")) {
            for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
            ps.executeUpdate();
        }
    }

    private static Object filler(String dataType) {
        return switch (dataType) {
            case "uuid" -> UUID.randomUUID();
            case "boolean" -> false;
            case "integer", "smallint", "bigint" -> 1;
            case "numeric" -> new java.math.BigDecimal("1");
            case "date" -> java.sql.Date.valueOf(java.time.LocalDate.now());
            case "timestamp without time zone", "timestamp with time zone" -> new Sql("now()");
            case "jsonb", "json" -> new Sql("'{}'::jsonb");
            default -> "x";
        };
    }

    private static String scalar(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void exec(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
