package com.yadony.api.shopping;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.media.PhotoPurgeOutcome;
import com.yadony.api.common.media.PhotoPurgeParticipant;
import com.yadony.api.matching.AnnouncementEntity;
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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Conservation et purge des fichiers d'un colis achat en ligne (PostgreSQL embarqué) : photos de réception, photos du
 * carton orphelin et captures de commande sont revendiquées par le rapprochement R2 tant qu'elles existent, puis
 * effacées et marquées après la rétention, sans toucher les fichiers des autres groupes.
 */
@SpringBootTest
@ActiveProfiles({"e2e", "cancellation-fee"})
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Rétention des photos et captures d'un colis achat en ligne (Postgres)")
class ShoppingPhotoRetentionIT {

    private static EmbeddedPostgres postgres;

    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ShoppingPhotoReferenceSource source;
    @Autowired ShoppingPhotoPurgeParticipant participant;
    @Autowired List<PhotoPurgeParticipant> participants;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;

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
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
        when(firebaseContact.getContact(anyString()))
                .thenReturn(new FirebaseContactService.Contact("+221770009911", null));
    }

    private record Files(UUID bidId, String reception1, String reception2, String stray, String capture) {}

    /** Colis annulé il y a {@code endedDaysAgo} jours, avec deux photos de réception, une du carton et une capture. */
    private Files cancelledParcelWithFiles(int endedDaysAgo) {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(3), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        Files files = new Files(bidId, "tracking/" + bidId + "/1_a.jpg", "tracking/" + bidId + "/2_b.jpg",
                "tracking/" + bidId + "/3_c.jpg", "bids/" + sender.id() + "/capture_" + bidId + ".jpg");
        jdbc.update("UPDATE shopping_parcels SET received_photo_keys = ?, stray_photo_keys = ? WHERE bid_id = ?",
                files.reception1() + "," + files.reception2(), files.stray(), bidId);
        jdbc.update("""
                INSERT INTO shopping_orders (id, bid_id, order_number, amount, currency, capture_key, created_at, updated_at)
                VALUES (?, ?, 'ORD-1', 25.00, 'EUR', ?, now(), now())
                """, UUID.randomUUID(), bidId, files.capture());
        jdbc.update("UPDATE bids SET status = 'CANCELLED', awaiting_payment_expires_at = NULL, "
                + "updated_at = now() - make_interval(days => ?) WHERE id = ?", endedDaysAgo, bidId);
        return files;
    }

    private Map<String, Object> markers(UUID bidId) {
        return jdbc.queryForMap("SELECT p.photos_purged_at, p.stray_photos_purged_at, "
                + "(SELECT capture_purged_at FROM shopping_orders o WHERE o.bid_id = p.bid_id) AS capture_purged_at "
                + "FROM shopping_parcels p WHERE p.bid_id = ?", bidId);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    @Test
    @DisplayName("receptionPhotosAndCapturesAreReferenced : les clés enregistrées sortent des références, sous leur préfixe")
    void receptionPhotosAndCapturesAreReferenced() {
        Files files = cancelledParcelWithFiles(1);

        assertThat(source.referencedKeys("tracking/")).contains(files.reception1(), files.reception2(), files.stray());
        assertThat(source.referencedKeys("bids/")).contains(files.capture());
        assertThat(participants).as("le participant est enregistré auprès du passage de purge")
                .anyMatch(p -> p instanceof ShoppingPhotoPurgeParticipant);
    }

    @Test
    @DisplayName("purgeMarksAndDeletesAfterRetention : fichiers effacés, marqueurs posés, audit sans donnée personnelle, plus revendiqués")
    void purgeMarksAndDeletesAfterRetention() {
        Files files = cancelledParcelWithFiles(30);

        PhotoPurgeOutcome outcome = participant.purgeDue(7, false, 500, now());

        assertThat(outcome.deleted()).isGreaterThanOrEqualTo(4);
        for (String key : List.of(files.reception1(), files.reception2(), files.stray(), files.capture())) {
            verify(storage).deleteFile(key);
        }
        assertThat(markers(files.bidId()).values()).allSatisfy(value -> assertThat(value).isNotNull());
        assertThat(source.referencedKeys("tracking/")).doesNotContain(files.reception1(), files.reception2(),
                files.stray());
        assertThat(source.referencedKeys("bids/")).doesNotContain(files.capture());
        assertThat(jdbc.queryForList("SELECT payload::text FROM audit_log WHERE entity_id = ? "
                + "AND action = 'SHOPPING_PHOTOS_PURGED'", String.class, files.bidId()))
                .singleElement().asString().contains("RETENTION_EXPIRED").doesNotContain("Lilas").doesNotContain("Fatou");
        assertThat(jdbc.queryForObject("SELECT actor_id FROM audit_log WHERE entity_id = ? "
                + "AND action = 'SHOPPING_PHOTOS_PURGED'", UUID.class, files.bidId())).isNull();

        org.mockito.Mockito.clearInvocations(storage);
        participant.purgeDue(7, false, 500, now());
        verify(storage, never()).deleteFile(files.reception1());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? "
                + "AND action = 'SHOPPING_PHOTOS_PURGED'", Long.class, files.bidId())).as("idempotent").isEqualTo(1);
    }

    @Test
    @DisplayName("purgeKeepsFilesBeforeTheRetentionEnds : un colis fini depuis moins de sept jours garde tout")
    void purgeKeepsFilesBeforeTheRetentionEnds() {
        Files files = cancelledParcelWithFiles(2);

        participant.purgeDue(7, false, 500, now());

        verify(storage, never()).deleteFile(files.reception1());
        verify(storage, never()).deleteFile(files.capture());
        assertThat(markers(files.bidId()).values()).allSatisfy(value -> assertThat(value).isNull());
        assertThat(source.referencedKeys("tracking/")).contains(files.reception1());
    }

    @Test
    @DisplayName("purgeKeepsFilesOfARunningParcel : un colis encore accepté ne perd jamais ses fichiers")
    void purgeKeepsFilesOfARunningParcel() {
        Files files = cancelledParcelWithFiles(60);
        jdbc.update("UPDATE bids SET status = 'ACCEPTED' WHERE id = ?", files.bidId());

        participant.purgeDue(7, false, 500, now());

        verify(storage, never()).deleteFile(files.reception1());
        assertThat(markers(files.bidId()).values()).allSatisfy(value -> assertThat(value).isNull());
    }

    @Test
    @DisplayName("abandonedPaymentCartCaptureIsPurged : offre supprimée en douceur, capture du panier purgée N jours après la suppression")
    void abandonedPaymentCartCaptureIsPurged() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        String cart = "bids/" + sender.id() + "/cart_" + UUID.randomUUID() + ".jpg";
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(3, null, cart), new BigDecimal("40")), new MockHttpServletRequest())
                .bidId();
        // Paiement jamais fait : AwaitingPaymentCleanupScheduler supprime l'offre en douceur, la fiche reste.
        jdbc.update("UPDATE bids SET status = 'AWAITING_PAYMENT', deleted_at = now() - make_interval(days => 2) "
                + "WHERE id = ?", bidId);

        participant.purgeDue(7, false, 500, now());
        verify(storage, never()).deleteFile(cart);
        assertThat(source.referencedKeys("bids/")).contains(cart);

        jdbc.update("UPDATE bids SET deleted_at = now() - make_interval(days => 8) WHERE id = ?", bidId);
        participant.purgeDue(7, false, 500, now());

        verify(storage).deleteFile(cart);
        assertThat(jdbc.queryForObject("SELECT cart_capture_purged_at FROM shopping_parcels WHERE bid_id = ?",
                java.sql.Timestamp.class, bidId)).isNotNull();
        assertThat(source.referencedKeys("bids/")).doesNotContain(cart);
    }
}
