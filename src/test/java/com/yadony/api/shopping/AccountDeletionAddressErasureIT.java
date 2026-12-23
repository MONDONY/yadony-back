package com.yadony.api.shopping;

import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressErasure;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.AccountFinalizationService;
import com.yadony.api.auth.FinalizationReason;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * RGPD : compte supprimé pour de bon, ses adresses quittent la base. Le carnet tout de suite, l'adresse gardée sur ses
 * achats en ligne tout de suite ou à la fin du délai de retrait d'un carton. Par la vraie finalisation, sur PostgreSQL
 * avec toutes les migrations.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Compte supprimé : adresses effacées (Postgres)")
class AccountDeletionAddressErasureIT {

    private static EmbeddedPostgres postgres;

    @Autowired AccountFinalizationService finalization;
    @Autowired UserRepository users;
    @Autowired AnnouncementRepository announcements;
    @Autowired BidNegotiationService negotiations;
    @Autowired PickupAddressRepository pickupAddresses;
    @Autowired PickupAddressErasure pickupErasure;
    @Autowired ShoppingReceptionErasure erasure;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    private ShoppingBidFixtures fx;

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
        fx = new ShoppingBidFixtures(jdbc, announcements);
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private UUID address(UUID userId, boolean isDefault) {
        PickupAddressEntity a = new PickupAddressEntity();
        a.setUserId(userId);
        a.setLabel("Chez Awa");
        a.setStreet("12 rue des Lilas");
        a.setFloorApartment("Code 45B12");
        a.setInstructions("Sonner chez Diallo");
        a.setPostalCode("75019");
        a.setCity("Paris");
        a.setLatitude(48.88);
        a.setLongitude(2.39);
        a.setDefault(isDefault);
        return pickupAddresses.saveAndFlush(a).getId();
    }

    /** Achat en ligne de {@code traveler}, son adresse et son nom sur la fiche, dans l'état voulu. */
    private UUID parcel(ShoppingBidFixtures traveler, String bidStatus, boolean revealed) {
        UUID bidId = negotiations.propose(traveler.planeTrip(10).getId(), traveler.sender().uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                UPDATE shopping_parcels SET reception_label = 'Chez moi', reception_street = '12 rue des Lilas',
                    reception_extra = 'Bât. B', reception_postal_code = '75019', reception_city = 'Paris',
                    reception_country = 'FR', reception_recipient_name = 'Awa Diallo', consent_at = ?,
                    address_revealed_at = ? WHERE bid_id = ?
                """, now, revealed ? now : null, bidId);
        jdbc.update("UPDATE bids SET status = ? WHERE id = ?", bidStatus, bidId);
        return bidId;
    }

    private void finalizeAccount(UUID userId) {
        tx.executeWithoutResult(status -> finalization.finalize(users.findById(userId).orElseThrow(),
                FinalizationReason.HARD_IMMEDIATE));
    }

    private Map<String, Object> pickup(UUID id) {
        return jdbc.queryForMap("SELECT * FROM pickup_addresses WHERE id = ?", id);
    }

    private void assertReception(UUID bidId, String street, String name) {
        assertThat(jdbc.queryForMap("SELECT * FROM shopping_parcels WHERE bid_id = ?", bidId))
                .containsEntry("reception_street", street)
                .containsEntry("reception_recipient_name", name)
                .containsEntry("reception_label", street == null ? null : "Chez moi")
                .containsEntry("reception_extra", street == null ? null : "Bât. B")
                .containsEntry("reception_postal_code", street == null ? null : "75019")
                .containsEntry("reception_city", street == null ? null : "Paris");
    }

    // ── Carnet ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("carnet : tout est vidé, adresse déjà retirée comprise ; celui des autres reste")
    void pickupAddressesAreErased() {
        UUID kept = address(fx.travelerId, true);
        UUID removed = address(fx.travelerId, false);
        jdbc.update("UPDATE pickup_addresses SET deleted_at = '2026-01-02 03:04:05' WHERE id = ?", removed);
        ShoppingBidFixtures other = new ShoppingBidFixtures(jdbc, announcements);
        UUID others = address(other.travelerId, true);

        finalizeAccount(fx.travelerId);

        for (UUID id : List.of(kept, removed)) {
            assertThat(pickup(id)).containsEntry("label", "").containsEntry("street", "")
                    .containsEntry("postal_code", "").containsEntry("city", "")
                    .containsEntry("floor_apartment", null).containsEntry("instructions", null)
                    .containsEntry("latitude", null).containsEntry("longitude", null)
                    .containsEntry("is_default", false);
            assertThat(pickup(id).get("deleted_at")).isNotNull();
        }
        // La date du retrait d'origine reste.
        assertThat(pickup(removed).get("deleted_at").toString()).startsWith("2026-01-02 03:04:05");
        assertThat(pickup(others)).containsEntry("street", "12 rue des Lilas").containsEntry("deleted_at", null);
        assertThat(pickupAddresses.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(fx.travelerId)).isEmpty();

        String audit = jdbc.queryForObject("""
                SELECT payload::text FROM audit_log WHERE entity_id = ? AND action = 'PICKUP_ADDRESS_GDPR_ERASED'
                """, String.class, fx.travelerId);
        assertThat(audit).contains("2").doesNotContain("Lilas", "Diallo", "75019");
    }

    @Test
    @DisplayName("compte supprimé avant cette règle : le balayage vide son carnet, jamais celui d'un compte vivant")
    void leftoversOfDeletedAccountsAreErased() {
        UUID left = address(fx.travelerId, true);
        jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", fx.travelerId);
        ShoppingBidFixtures other = new ShoppingBidFixtures(jdbc, announcements);
        UUID alive = address(other.travelerId, true);

        pickupErasure.eraseLeftovers();

        assertThat(pickup(left)).containsEntry("street", "").containsEntry("instructions", null);
        assertThat(pickup(left).get("deleted_at")).isNotNull();
        assertThat(pickup(alive)).containsEntry("street", "12 rue des Lilas").containsEntry("deleted_at", null);
    }

    @Test
    @DisplayName("carnet vide : la suppression passe, sans trace inutile")
    void emptyAddressBook() {
        finalizeAccount(fx.travelerId);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_log WHERE entity_id = ? AND action = 'PICKUP_ADDRESS_GDPR_ERASED'
                """, Integer.class, fx.travelerId)).isZero();
    }

    // ── Achats en ligne ──────────────────────────────────────────────────────

    @Test
    @DisplayName("achats en ligne : effacé tout de suite si jamais montrée ou livré ; sinon après le délai de retrait")
    void shoppingReceptionAddressesAreErased() {
        UUID neverShown = parcel(fx, "NEGOTIATING", false);
        UUID delivered = parcel(fx, "COMPLETED", true);
        // Le client a peut-être commandé : son carton arrive chez le voyageur, le support doit pouvoir l'aider.
        UUID maybeOnItsWay = parcel(fx, "CANCELLED", true);
        ShoppingBidFixtures other = new ShoppingBidFixtures(jdbc, announcements);
        UUID others = parcel(other, "COMPLETED", true);

        finalizeAccount(fx.travelerId);
        assertReception(neverShown, null, null);
        assertReception(delivered, null, null);
        assertReception(maybeOnItsWay, "12 rue des Lilas", "Awa Diallo");

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        erasure.eraseAt(now.plusDays(29));
        assertReception(maybeOnItsWay, "12 rue des Lilas", "Awa Diallo");
        erasure.eraseAt(now.plusDays(31));
        assertReception(maybeOnItsWay, null, null);
        // Compte vivant : jamais touché, même livré depuis longtemps.
        assertReception(others, "12 rue des Lilas", "Awa Diallo");
    }
}
