package com.yadony.api.migrations;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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

/**
 * V442, partie parrainage : les récompenses déjà DISPONIBLES gardent la promesse d'avant (5,00 EUR,
 * PRICE_PERCENT 5, 6 mois), les autres n'ont aucune condition figée, et le statut CAPPED est accepté.
 */
class V442RewardTermsFrozenMigrationTest {

    private static EmbeddedPostgres postgres;
    private static DataSource dataSource;
    private static JdbcTemplate jdbc;

    private static UUID available;
    private static UUID none;

    @BeforeAll
    static void migrate() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
        dataSource = postgres.getPostgresDatabase();
        jdbc = new JdbcTemplate(dataSource);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA IF NOT EXISTS kyc_schema");
        }
        Flyway before = flywayUpTo("441");
        before.clean();
        before.migrate();

        UUID referrer = user();
        available = UUID.randomUUID();
        none = UUID.randomUUID();
        jdbc.update("INSERT INTO referral_invitations (id, referrer_user_id, referee_user_id, status, reward_status, "
                + "reward_available_at) VALUES (?, ?, ?, 'FIRST_DELIVERY', 'AVAILABLE', now())",
                available, referrer, user());
        jdbc.update("INSERT INTO referral_invitations (id, referrer_user_id, referee_user_id, status) "
                + "VALUES (?, ?, ?, 'SIGNED_UP')", none, referrer, user());

        flywayUpTo("442").migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (postgres != null) postgres.close();
    }

    private static Flyway flywayUpTo(String target) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .schemas("public", "kyc_schema").target(target).cleanDisabled(false).load();
    }

    private static UUID user() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, firebase_uid, username, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'ACTIVE', now(), now())", id, "uid-" + id, "u-" + id.toString().substring(0, 8));
        return id;
    }

    @Test
    void availableReward_keepsTheHistoricalTerms() {
        Map<String, Object> row = jdbc.queryForMap("SELECT reward_wallet_amount, reward_discount_kind, "
                + "reward_discount_percent, reward_validity_months FROM referral_invitations WHERE id = ?", available);
        assertThat(row.get("reward_wallet_amount")).hasToString("5.00");
        assertThat(row.get("reward_discount_kind")).isEqualTo("PRICE_PERCENT");
        assertThat(row.get("reward_discount_percent")).isEqualTo(5);
        assertThat(row.get("reward_validity_months")).isEqualTo(6);
    }

    @Test
    void invitationWithoutAvailableReward_hasNoFrozenTerms() {
        Map<String, Object> row = jdbc.queryForMap("SELECT reward_wallet_amount, reward_discount_kind, "
                + "reward_discount_percent, reward_validity_months FROM referral_invitations WHERE id = ?", none);
        assertThat(row.values()).containsOnlyNulls();
    }

    @Test
    void cappedStatus_isAccepted_andUnknownStatusStillRefused() {
        jdbc.update("UPDATE referral_invitations SET reward_status = 'CAPPED' WHERE id = ?", none);
        assertThat(jdbc.queryForObject("SELECT reward_status FROM referral_invitations WHERE id = ?",
                String.class, none)).isEqualTo("CAPPED");

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE referral_invitations SET reward_status = 'OTHER' WHERE id = ?", none))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void assertRefused(String column, Object value) {
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE referral_invitations SET " + column + " = ? WHERE id = ?", value, none))
                .as("%s = %s", column, value)
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void frozenColumns_refuseValuesOutsideTheirRange() {
        assertRefused("reward_discount_kind", "NOT_A_KIND");
        assertRefused("reward_discount_percent", 0);
        assertRefused("reward_discount_percent", 101);
        assertRefused("reward_wallet_amount", java.math.BigDecimal.ZERO);
        assertRefused("reward_wallet_amount", new java.math.BigDecimal("-1.00"));
        assertRefused("reward_validity_months", 0);
        assertRefused("reward_validity_months", 25);
    }

    @Test
    void frozenColumns_acceptTheLimitsAndNull() {
        UUID row = UUID.randomUUID();
        jdbc.update("INSERT INTO referral_invitations (id, referrer_user_id, referee_user_id, status, "
                + "reward_status, reward_wallet_amount, reward_discount_kind, reward_discount_percent, "
                + "reward_validity_months) VALUES (?, ?, ?, 'FIRST_DELIVERY', 'AVAILABLE', 0.01, "
                + "'COMMISSION_PERCENT', 100, 24)", row, user(), user());
        jdbc.update("UPDATE referral_invitations SET reward_discount_kind = 'PRICE_PERCENT', "
                + "reward_discount_percent = 1, reward_validity_months = 1 WHERE id = ?", row);
        // Une récompense écrite par l'ancienne version n'a aucune condition figée : NULL reste permis.
        jdbc.update("UPDATE referral_invitations SET reward_wallet_amount = NULL, reward_discount_kind = NULL, "
                + "reward_discount_percent = NULL, reward_validity_months = NULL WHERE id = ?", row);
        assertThat(jdbc.queryForObject("SELECT reward_discount_percent FROM referral_invitations WHERE id = ?",
                Integer.class, row)).isNull();
    }
}
