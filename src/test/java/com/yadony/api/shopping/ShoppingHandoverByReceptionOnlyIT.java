package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.tracking.declaration.DeclarationParty;
import com.yadony.api.tracking.declaration.DeclarationStage;
import com.yadony.api.tracking.declaration.DeclarationStatus;
import com.yadony.api.tracking.declaration.HandoverDeclarationEntity;
import com.yadony.api.tracking.declaration.HandoverDeclarationRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Un colis achat en ligne ne se remet au transport que par la réception du voyageur : le scan DEPART (QR ou numéro) et
 * les déclarations de remise (« j'ai remis », « Reçu ») sont refusés en 409 {@code shopping-handover-by-reception-only}.
 * Le colis ordinaire garde son scan. Les déclarations d'absence (voyageur ou expéditeur absent à la remise) sont
 * refusées elles aussi : 409 {@code shopping-noshow-not-applicable}, rien n'est écrit.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.handover-declarations.enabled=true"})
@DisplayName("Colis achat en ligne : remise par la réception seulement (Postgres)")
class ShoppingHandoverByReceptionOnlyIT {

    private static final String CODE = "shopping-handover-by-reception-only";

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired HandoverDeclarationRepository declarations;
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
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private record Parcel(UUID bidId, UUID tripId, ShoppingBidFixtures.Sender sender) {}

    private Parcel acceptedBid(boolean shoppingParcel) {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                shoppingParcel ? proposal("STRIPE", shopping(3), new BigDecimal("40"))
                        : proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        if (shoppingParcel) {
            jdbc.update("""
                    UPDATE shopping_parcels
                    SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                        reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                        reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla'
                    WHERE bid_id = ?
                    """, bidId);
        }
        jdbc.update("UPDATE bids SET status = 'ACCEPTED', awaiting_payment_expires_at = NULL, qr_token = ? "
                + "WHERE id = ?", "qr-" + bidId, bidId);
        return new Parcel(bidId, trip.getId(), sender);
    }

    private static RequestPostProcessor as(String uid, String role) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private ResultActions scan(UUID bidId, String method) throws Exception {
        return mockMvc.perform(post("/tracking/events").with(as(fx.travelerUid(), "TRAVELER"))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(
                        Map.of("bidId", bidId, "eventType", "DEPART", "scanMethod", method))));
    }

    private HandoverDeclarationEntity declaration(Parcel parcel, DeclarationStatus status) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        d.setBidId(parcel.bidId());
        d.setAnnouncementId(parcel.tripId());
        d.setStage(DeclarationStage.HANDOVER);
        d.setDeclaredBy(DeclarationParty.SENDER);
        d.setStatus(status);
        d.setDeclarerId(parcel.sender().id());
        d.setDeclaredAt(LocalDateTime.now(ZoneOffset.UTC));
        d.setReminderCount(0);
        return declarations.save(d);
    }

    private ResultActions respond(HandoverDeclarationEntity d, String action) throws Exception {
        return mockMvc.perform(post("/tracking/declarations/{id}/respond", d.getId())
                .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("action", action))));
    }

    private long departSteps(UUID bidId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'", Long.class, bidId);
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    // ── Scan DEPART ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("scan DEPART par QR d'un colis achat en ligne : 409, aucune remise")
    void qrDepartScanOfShoppingBidIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);

        scan(parcel.bidId(), "QR").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(departSteps(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("scan DEPART par numéro de suivi d'un colis achat en ligne : 409, aucune remise")
    void manualDepartScanOfShoppingBidIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);

        scan(parcel.bidId(), "MANUAL").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(departSteps(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("un colis ordinaire se scanne toujours au DEPART")
    void standardBidStillScans() throws Exception {
        Parcel parcel = acceptedBid(false);

        scan(parcel.bidId(), "QR").andExpect(status().isCreated());

        assertThat(bidStatus(parcel.bidId())).isEqualTo("HANDED_OVER");
        assertThat(departSteps(parcel.bidId())).isEqualTo(1);
    }

    // ── Déclarations de remise ───────────────────────────────────────────────

    @Test
    @DisplayName("« j'ai remis mon colis » sur un colis achat en ligne : 409, aucune déclaration")
    void senderHandedOverDeclarationIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);

        mockMvc.perform(post("/tracking/{id}/declarations", parcel.bidId()).with(as(parcel.sender().uid(), "SENDER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("action", "HANDED_OVER"))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM handover_declarations WHERE bid_id = ?", Long.class,
                parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("« Reçu » du voyageur sur une déclaration de remise d'un colis achat en ligne : 409, colis inchangé")
    void travelerConfirmationIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);
        HandoverDeclarationEntity d = declaration(parcel, DeclarationStatus.PENDING);

        respond(d, "CONFIRM").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(departSteps(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("correction « Pas reçu » vers « Reçu » sur un colis achat en ligne : 409")
    void correctionToReceivedIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);
        HandoverDeclarationEntity d = declaration(parcel, DeclarationStatus.DENIED);

        respond(d, "CORRECT_TO_RECEIVED").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("« J'ai tout reçu » en lot sur un colis achat en ligne : 409, rien n'est remis")
    void confirmAllIsRefused() throws Exception {
        Parcel parcel = acceptedBid(true);
        HandoverDeclarationEntity d = declaration(parcel, DeclarationStatus.PENDING);

        mockMvc.perform(post("/tracking/announcements/{id}/declarations/confirm-all", parcel.tripId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("declarationIds", List.of(d.getId())))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(CODE));

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("la remise d'un colis ordinaire par déclaration fonctionne toujours")
    void standardBidDeclarationStillWorks() throws Exception {
        Parcel parcel = acceptedBid(false);
        HandoverDeclarationEntity d = declaration(parcel, DeclarationStatus.PENDING);

        respond(d, "CONFIRM").andExpect(status().isOk());

        assertThat(bidStatus(parcel.bidId())).isEqualTo("HANDED_OVER");
    }
    // ── Déclarations d'absence ───────────────────────────────────────────────

    private static final String NOSHOW_CODE = "shopping-noshow-not-applicable";

    /** Colis accepté dont la date limite de dépôt est passée : le seul cas où une absence est signalable. */
    private Parcel acceptedBidPastDeadline(boolean shoppingParcel) {
        Parcel parcel = acceptedBid(shoppingParcel);
        jdbc.update("UPDATE bids SET handover_deadline = now() at time zone 'utc' - interval '3 hours' WHERE id = ?",
                parcel.bidId());
        return parcel;
    }

    private long cancellationRows(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM cancellations WHERE bid_id = ?", Long.class, bidId);
    }

    @Test
    @DisplayName("le voyageur ne peut pas déclarer l'expéditeur absent sur un colis achat en ligne : 409, rien d'écrit")
    void travelerCannotReportSenderNoShowOnShoppingBid() throws Exception {
        Parcel parcel = acceptedBidPastDeadline(true);

        mockMvc.perform(post("/cancellations/bids/{id}/report-noshow", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(NOSHOW_CODE));

        assertThat(cancellationRows(parcel.bidId())).isZero();
        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("SELECT no_show_at FROM bids WHERE id = ?", Object.class, parcel.bidId()))
                .isNull();
    }

    @Test
    @DisplayName("l'expéditeur ne peut pas déclarer le voyageur absent sur un colis achat en ligne : 409, rien d'écrit")
    void senderCannotReportTravelerNoShowOnShoppingBid() throws Exception {
        Parcel parcel = acceptedBidPastDeadline(true);

        mockMvc.perform(post("/cancellations/bids/{id}/report-traveler-noshow", parcel.bidId())
                        .with(as(parcel.sender().uid(), "SENDER")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value(NOSHOW_CODE));

        assertThat(cancellationRows(parcel.bidId())).isZero();
        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("SELECT no_show_at FROM bids WHERE id = ?", Object.class, parcel.bidId()))
                .isNull();
    }

    @Test
    @DisplayName("un colis ordinaire reste signalable : le voyageur déclare l'expéditeur absent")
    void standardBidNoShowIsStillReportable() throws Exception {
        Parcel parcel = acceptedBidPastDeadline(false);

        mockMvc.perform(post("/cancellations/bids/{id}/report-noshow", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")))
                .andExpect(status().isOk());

        assertThat(cancellationRows(parcel.bidId())).isEqualTo(1);
    }
}
