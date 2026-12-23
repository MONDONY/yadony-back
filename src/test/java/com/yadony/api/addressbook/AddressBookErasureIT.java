package com.yadony.api.addressbook;

import com.yadony.api.auth.AccountFinalizationService;
import com.yadony.api.auth.FinalizationReason;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.payments.StripeGateway;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RGPD : compte supprimé pour de bon, tout son carnet est vidé : adresses de remise et de livraison, destinataires (des
 * proches qui n'ont pas de compte), nom donné aux personnes invitées. Par la vraie finalisation, sur PostgreSQL avec
 * toutes les migrations.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Compte supprimé : carnet vidé (Postgres)")
class AddressBookErasureIT {

    /** Tout ce que le décor écrit et qui ne doit plus se lire nulle part dans les quatre tables. */
    private static final String[] SECRETS =
            {"Lilas", "45B12", "Diallo", "75019", "Médina", "Mariama", "77123", "Tante", "48.88", "14.69"};

    private static EmbeddedPostgres postgres;

    @Autowired AccountFinalizationService finalization;
    @Autowired UserRepository users;
    @Autowired AddressBookErasure erasure;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    private UUID userId;
    private UUID otherId;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @BeforeEach
    void setUp() {
        userId = user();
        otherId = user();
        fill(userId);
        fill(otherId);
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private UUID user() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED')
                """, id, "uid-carnet-" + id, ("c" + id.toString().replace("-", "")).substring(0, 20));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", id);
        return id;
    }

    /** Deux lignes par table, dont une déjà retirée par l'utilisateur. */
    private void fill(UUID owner) {
        for (String deletedAt : new String[] {null, "2026-01-02 03:04:05"}) {
            jdbc.update("""
                    INSERT INTO pickup_addresses (user_id, label, street, postal_code, city, floor_apartment,
                        instructions, latitude, longitude, is_default, deleted_at)
                    VALUES (?, 'Chez Awa', '12 rue des Lilas', '75019', 'Paris', 'Code 45B12', 'Sonner chez Diallo',
                        48.88, 2.39, ?, ?::timestamp)
                    """, owner, deletedAt == null, deletedAt);
            jdbc.update("""
                    INSERT INTO delivery_addresses (user_id, label, street, city, instructions, latitude, longitude,
                        is_default, deleted_at)
                    VALUES (?, 'Tante', 'Rue 11, Médina', 'Dakar', 'Demander Mariama', 14.69, -17.44, ?, ?::timestamp)
                    """, owner, deletedAt == null, deletedAt);
            UUID recipientId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO recipients (id, user_id, full_name, relationship, phone_e164, whatsapp_e164, street,
                        city, country, notes, is_default, deleted_at)
                    VALUES (?, ?, 'Mariama Diallo', 'Tante', '+221771234567', '+221771234568', 'Rue 11, Médina',
                        'Dakar', 'SN', 'Appeler Mariama', ?, ?::timestamp)
                    """, recipientId, owner, deletedAt == null, deletedAt);
            jdbc.update("""
                    INSERT INTO recipient_invitations (id, inviter_user_id, channel, target_hash, masked_target, status,
                        recipient_id, label, created_at, updated_at, deleted_at)
                    VALUES (?, ?, 'PHONE', ?, '+221 •• 67', 'ACCEPTED', ?, 'Mariama', NOW(), NOW(), ?::timestamp)
                    """, UUID.randomUUID(), owner, UUID.randomUUID().toString().replace("-", ""), recipientId, deletedAt);
        }
    }

    private void finalizeAccount(UUID id) {
        tx.executeWithoutResult(status -> finalization.finalize(users.findById(id).orElseThrow(),
                FinalizationReason.HARD_IMMEDIATE));
    }

    private List<Map<String, Object>> rows(String table, String owner, UUID id) {
        return jdbc.queryForList("SELECT * FROM " + table + " WHERE " + owner + " = ?", id);
    }

    private String everything(UUID id) {
        return "" + rows("pickup_addresses", "user_id", id) + rows("delivery_addresses", "user_id", id)
                + rows("recipients", "user_id", id) + rows("recipient_invitations", "inviter_user_id", id);
    }

    private List<String> audits(UUID id) {
        return jdbc.queryForList("""
                SELECT payload::jsonb::text FROM audit_log WHERE entity_id = ? AND action = 'ADDRESS_BOOK_GDPR_ERASED'
                """, String.class, id);
    }

    private void assertErased(UUID id) {
        assertThat(everything(id)).doesNotContain(SECRETS);
        for (String table : List.of("pickup_addresses", "delivery_addresses", "recipients")) {
            assertThat(rows(table, "user_id", id)).hasSize(2).allSatisfy(row -> {
                assertThat(row.get("deleted_at")).as(table).isNotNull();
                assertThat(row).containsEntry("is_default", false);
            });
            // La date d'un retrait plus ancien reste.
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                    + " WHERE user_id = ? AND deleted_at < '2026-01-04'", Integer.class, id)).as(table).isEqualTo(1);
        }
        assertThat(rows("recipient_invitations", "inviter_user_id", id)).hasSize(2)
                .allSatisfy(row -> assertThat(row).containsEntry("label", null).containsEntry("status", "ACCEPTED"));
    }

    // ── Règles ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("tout le carnet est vidé, lignes déjà retirées comprises ; celui des autres reste entier")
    void wholeAddressBookIsErased() {
        String others = everything(otherId);

        finalizeAccount(userId);

        assertErased(userId);
        assertThat(everything(otherId)).isEqualTo(others).contains("Lilas", "Médina", "Mariama Diallo");
    }

    @Test
    @DisplayName("audit : les nombres seuls, une fois ; rien pour un carnet vide")
    void auditCarriesCountsOnly() {
        finalizeAccount(userId);
        assertThat(audits(userId)).singleElement().asString()
                .contains("\"recipients\": 2", "\"pickups\": 2", "\"deliveries\": 2",
                        "\"invitationLabels\": 2", "HARD_IMMEDIATE")
                .doesNotContain(SECRETS);

        UUID empty = user();
        finalizeAccount(empty);
        assertThat(audits(empty)).isEmpty();
    }

    @Test
    @DisplayName("compte supprimé avant cette règle : repris par le balayage, une seule fois, jamais un compte vivant")
    void leftoversAreErasedOnce() {
        jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", userId);
        String others = everything(otherId);

        erasure.eraseLeftovers();
        erasure.eraseLeftovers();

        assertErased(userId);
        assertThat(audits(userId)).hasSize(1);
        assertThat(everything(otherId)).isEqualTo(others);
    }
}
