package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.dto.BidNegotiationCounterRequest;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.payments.StripeGateway;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Accord de réception du voyageur d'un colis achat en ligne ({@code PUT /bids/{id}/shopping/reception-consent}) et ce
 * qu'il commande : pas de contre-offre ni d'acceptation du voyageur sans lui, acceptation automatique du colis
 * négocié une fois payé par carte. Sur PostgreSQL embarqué avec toutes les migrations Flyway et
 * {@code ddl-auto=validate}. Drapeau éteint : voir {@link ShoppingHttpFlagOffIT}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Accord de réception du voyageur d'un colis achat en ligne (Postgres)")
class ShoppingConsentIT {

    private static EmbeddedPostgres postgres;

    private static final BigDecimal VALUE = new BigDecimal("40");

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidService bidService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PickupAddressRepository pickupAddresses;
    @Autowired ApplicationEventPublisher eventPublisher;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    private ShoppingBidFixtures fx;
    private AnnouncementEntity trip;
    private ShoppingBidFixtures.Sender sender;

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
        trip = fx.planeTrip(10);
        sender = fx.sender();
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    /** Fil de négociation shopping ouvert par l'expéditeur : {@code NEGOTIATING}, au tour du voyageur. */
    private UUID shoppingThread() {
        return bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(7), VALUE), new MockHttpServletRequest()).bidId();
    }

    /** Offre ferme shopping payée par carte, en attente de l'acceptation du voyageur. */
    private UUID firmEscrowedShoppingBid() {
        UUID bidId = bidService.createBid(trip.getId(), sender.uid(), firmOffer("STRIPE", shopping(7), VALUE),
                new MockHttpServletRequest()).id();
        jdbc.update("UPDATE bids SET status = 'PAYMENT_ESCROWED', awaiting_payment_expires_at = NULL WHERE id = ?",
                bidId);
        return bidId;
    }

    private Map<String, Object> address() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", "Chez moi");
        body.put("street", "12 rue des Lilas");
        body.put("extra", "Bâtiment B, 3e étage");
        body.put("postalCode", "75019");
        body.put("city", "Paris");
        body.put("country", "FR");
        body.put("recipientName", "Awa Diallo");
        body.put("consent", true);
        return body;
    }

    private ResultActions consent(String uid, UUID bidId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/bids/{id}/shopping/reception-consent", bidId).with(as(uid))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private void consentOk(UUID bidId) throws Exception {
        consent(fx.travelerUid(), bidId, address()).andExpect(status().isOk());
    }

    private static void assertRefused(Runnable action, HttpStatus status, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(status);
            assertThat(ex.getErrorCode()).isEqualTo(code);
        });
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("SELECT * FROM shopping_parcels WHERE bid_id = ? AND deleted_at IS NULL", bidId);
    }

    private int round(UUID bidId) {
        return jdbc.queryForObject("SELECT negotiation_round FROM bids WHERE id = ?", Integer.class, bidId);
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    private void counterAsTraveler(UUID bidId) {
        bidNegotiationService.counter(bidId, fx.travelerUid(),
                new BidNegotiationCounterRequest(new BigDecimal("60"), null));
    }

    // ── L'accord de réception ────────────────────────────────────────────────

    @Test
    @DisplayName("l'accord copie l'adresse et le nom sur la fiche, passe CONSENTED et ne renvoie aucune adresse")
    void consentStoresTheReceptionAddressAndAnswersWithoutIt() throws Exception {
        UUID bidId = shoppingThread();

        String response = consent(fx.travelerUid(), bidId, address())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bidId").value(bidId.toString()))
                .andExpect(jsonPath("$.state").value("CONSENTED"))
                .andExpect(jsonPath("$.consentAt").exists())
                .andReturn().getResponse().getContentAsString();

        assertThat(response).doesNotContain("Lilas").doesNotContain("75019").doesNotContain("Awa Diallo");
        Map<String, Object> row = parcelRow(bidId);
        assertThat(row.get("state")).isEqualTo("CONSENTED");
        assertThat(row.get("consent_at")).isNotNull();
        assertThat(row.get("reception_label")).isEqualTo("Chez moi");
        assertThat(row.get("reception_street")).isEqualTo("12 rue des Lilas");
        assertThat(row.get("reception_extra")).isEqualTo("Bâtiment B, 3e étage");
        assertThat(row.get("reception_postal_code")).isEqualTo("75019");
        assertThat(row.get("reception_city")).isEqualTo("Paris");
        assertThat(row.get("reception_country")).isEqualTo("FR");
        assertThat(row.get("reception_recipient_name")).isEqualTo("Awa Diallo");
        assertThat(row.get("address_revealed_at")).isNull();
    }

    @Test
    @DisplayName("l'audit SHOPPING_RECEPTION_CONSENTED ne contient ni adresse, ni nom, ni téléphone")
    void auditPayloadHoldsNoPersonalData() throws Exception {
        UUID bidId = shoppingThread();

        consentOk(bidId);

        List<String> payloads = jdbc.queryForList("""
                SELECT COALESCE(payload::text, '') FROM audit_log
                WHERE entity_id = ? AND action = 'SHOPPING_RECEPTION_CONSENTED'
                """, String.class, bidId);
        assertThat(payloads).singleElement().satisfies(payload ->
                assertThat(payload).doesNotContain("Lilas").doesNotContain("75019").doesNotContain("Paris")
                        .doesNotContain("Awa").doesNotContain("Diallo").doesNotContain("+221")
                        .doesNotContain("Chez moi"));
        assertThat(jdbc.queryForObject("""
                SELECT actor_id FROM audit_log WHERE entity_id = ? AND action = 'SHOPPING_RECEPTION_CONSENTED'
                """, UUID.class, bidId)).isEqualTo(fx.travelerId);
    }

    @Test
    @DisplayName("numéro à appeler pour la livraison : gardé au format international, sans fuite ; absent ou vidé : aucun")
    void deliveryPhoneIsOptionalAndNormalized() throws Exception {
        UUID bidId = shoppingThread();
        consentOk(bidId);
        assertThat(parcelRow(bidId).get("reception_phone")).as("ancienne app, sans le champ").isNull();

        Map<String, Object> withPhone = address();
        withPhone.put("phone", " +33 6 12.34-56 78 ");
        String response = consent(fx.travelerUid(), bidId, withPhone).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(parcelRow(bidId).get("reception_phone")).isEqualTo("+33612345678");
        assertThat(response).doesNotContain("612345678");
        assertThat(jdbc.queryForList("""
                SELECT COALESCE(payload::text, '') FROM audit_log
                WHERE entity_id = ? AND action = 'SHOPPING_RECEPTION_CONSENTED'
                """, String.class, bidId)).hasSize(2)
                .allSatisfy(payload -> assertThat(payload).doesNotContain("612345678"));

        Map<String, Object> cleared = address();
        cleared.put("phone", " \u200B ");
        consent(fx.travelerUid(), bidId, cleared).andExpect(status().isOk());
        assertThat(parcelRow(bidId).get("reception_phone")).as("vidé par le voyageur").isNull();
    }

    @Test
    @DisplayName("numéro sans indicatif, trop court ou avec du texte : 422 shopping-invalid-phone, rien d'enregistré")
    void invalidDeliveryPhoneIs422() throws Exception {
        UUID bidId = shoppingThread();
        for (String phone : List.of("06 12 34 56 78", "+33 6", "+33 6 12 34 56 78 poste 4", "+3361234567890123")) {
            Map<String, Object> body = address();
            body.put("phone", phone);
            consent(fx.travelerUid(), bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("shopping-invalid-phone"));
        }
        assertThat(parcelRow(bidId).get("consent_at")).isNull();
        assertThat(parcelRow(bidId).get("reception_phone")).isNull();
    }

    @Test
    @DisplayName("adresse du carnet du voyageur : copiée sur la fiche, la modifier ensuite ne la change pas")
    void pickupAddressIsCopiedFromTheTravelerAddressBook() throws Exception {
        UUID bidId = shoppingThread();
        PickupAddressEntity saved = pickupAddress(fx.travelerId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pickupAddressId", saved.getId());
        body.put("recipientName", "Awa Diallo");
        body.put("consent", true);
        consent(fx.travelerUid(), bidId, body).andExpect(status().isOk());

        Map<String, Object> row = parcelRow(bidId);
        assertThat(row.get("reception_label")).isEqualTo("Maison");
        assertThat(row.get("reception_street")).isEqualTo("5 avenue Foch");
        assertThat(row.get("reception_postal_code")).isEqualTo("69006");
        assertThat(row.get("reception_city")).isEqualTo("Lyon");
        assertThat(row.get("reception_country")).isEqualTo("FR");
        assertThat(row.get("reception_extra")).isEqualTo("Étage 2");

        saved.setStreet("9 rue Neuve");
        pickupAddresses.saveAndFlush(saved);
        assertThat(parcelRow(bidId).get("reception_street")).isEqualTo("5 avenue Foch");
    }

    @Test
    @DisplayName("adresse du carnet inconnue ou d'un autre utilisateur : 404, rien d'enregistré")
    void unknownOrForeignPickupAddressIs404() throws Exception {
        UUID bidId = shoppingThread();
        PickupAddressEntity foreign = pickupAddress(sender.id());

        for (UUID addressId : List.of(UUID.randomUUID(), foreign.getId())) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("pickupAddressId", addressId);
            body.put("recipientName", "Awa Diallo");
            body.put("consent", true);
            consent(fx.travelerUid(), bidId, body)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("shopping-pickup-address-not-found"));
        }
        assertThat(parcelRow(bidId).get("consent_at")).isNull();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("AWAITING_CONSENT");
    }

    @Test
    @DisplayName("sans adresse (ni carnet, ni champs) : 422 shopping-reception-address-required")
    void missingAddressIs422() throws Exception {
        UUID bidId = shoppingThread();
        Map<String, Object> body = address();
        body.remove("street");

        consent(fx.travelerUid(), bidId, body)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-reception-address-required"));
        assertThat(parcelRow(bidId).get("consent_at")).isNull();
    }

    @Test
    @DisplayName("case décochée ou nom absent : 422 de validation, rien d'enregistré")
    void uncheckedBoxOrMissingNameIs422() throws Exception {
        UUID bidId = shoppingThread();
        Map<String, Object> unchecked = address();
        unchecked.put("consent", false);
        Map<String, Object> noName = address();
        noName.put("recipientName", " ");

        consent(fx.travelerUid(), bidId, unchecked).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.consent").exists());
        consent(fx.travelerUid(), bidId, noName).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.recipientName").exists());
        assertThat(parcelRow(bidId).get("consent_at")).isNull();
    }

    @Test
    @DisplayName("un autre utilisateur, même l'expéditeur du colis : 403")
    void consentByAnotherUserIsForbidden() throws Exception {
        UUID bidId = shoppingThread();
        ShoppingBidFixtures.Sender stranger = fx.sender();

        consent(stranger.uid(), bidId, address()).andExpect(status().isForbidden());
        consent(sender.uid(), bidId, address()).andExpect(status().isForbidden());
        assertThat(parcelRow(bidId).get("consent_at")).isNull();
    }

    @Test
    @DisplayName("colis ordinaire ou offre inconnue : 404")
    void standardOrUnknownBidIs404() throws Exception {
        UUID standard = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();

        consent(fx.travelerUid(), standard, address()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-parcel-not-found"));
        consent(fx.travelerUid(), UUID.randomUUID(), address()).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("bid-not-found"));
    }

    @Test
    @DisplayName("modifiable tant que le colis n'est pas accepté ; accepté : 409 shopping-consent-locked")
    void consentIsEditableUntilAcceptedThenLocked() throws Exception {
        UUID bidId = firmEscrowedShoppingBid();
        consentOk(bidId);

        Map<String, Object> changed = address();
        changed.put("street", "7 rue Neuve");
        consent(fx.travelerUid(), bidId, changed).andExpect(status().isOk());
        assertThat(parcelRow(bidId).get("reception_street")).isEqualTo("7 rue Neuve");

        for (String open : List.of("AWAITING_PAYMENT", "PENDING", "PAYMENT_ESCROWED")) {
            jdbc.update("UPDATE bids SET status = ? WHERE id = ?", open, bidId);
            consent(fx.travelerUid(), bidId, address()).andExpect(status().isOk());
        }

        for (String closed : List.of("ACCEPTED", "HANDED_OVER", "CANCELLED", "REJECTED", "COMPLETED")) {
            jdbc.update("UPDATE bids SET status = ? WHERE id = ?", closed, bidId);
            consent(fx.travelerUid(), bidId, changed).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-consent-locked"));
        }
        assertThat(parcelRow(bidId).get("reception_street")).isEqualTo("12 rue des Lilas");
    }

    // ── Sans accord, ni contre-offre ni acceptation du voyageur ───────────────

    @Test
    @DisplayName("contre-offre du voyageur sans accord : 422 shopping-reception-consent-required, tour inchangé")
    void travelerCounterWithoutConsentIsRejected() {
        UUID bidId = shoppingThread();
        int roundBefore = round(bidId);

        assertRefused(() -> counterAsTraveler(bidId), HttpStatus.UNPROCESSABLE_ENTITY,
                "shopping-reception-consent-required");

        assertThat(round(bidId)).isEqualTo(roundBefore);
        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bid_negotiation_messages WHERE bid_id = ?",
                Long.class, bidId)).isEqualTo(1L);
    }

    @Test
    @DisplayName("acceptation du prix de l'expéditeur par le voyageur sans accord : 422, fil inchangé")
    void travelerAcceptingTheProposalWithoutConsentIsRejected() {
        UUID bidId = shoppingThread();

        assertRefused(() -> bidNegotiationService.accept(bidId, fx.travelerUid()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-reception-consent-required");

        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
    }

    @Test
    @DisplayName("contre-offre du voyageur après l'accord : passe, c'est au tour de l'expéditeur")
    void travelerCounterAfterConsentWorks() throws Exception {
        UUID bidId = shoppingThread();
        consentOk(bidId);

        counterAsTraveler(bidId);

        assertThat(round(bidId)).isEqualTo(2);
        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
    }

    @Test
    @DisplayName("proposition, accord, contre-offre du voyageur, acceptation de l'expéditeur : AWAITING_PAYMENT")
    void senderCanAcceptTravelerCounterOnlyBecauseConsentExists() throws Exception {
        UUID bidId = shoppingThread();
        consentOk(bidId);
        counterAsTraveler(bidId);

        bidNegotiationService.accept(bidId, sender.uid());

        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");
        assertThat(jdbc.queryForObject("SELECT negotiated_gross_eur FROM bids WHERE id = ?", BigDecimal.class,
                bidId)).isEqualByComparingTo("60");
    }

    @Test
    @DisplayName("acceptation d'un colis à prix ferme payé, sans accord : 422, colis toujours PAYMENT_ESCROWED")
    void acceptBidWithoutConsentIsRejected() throws Exception {
        UUID bidId = firmEscrowedShoppingBid();

        mockMvc.perform(put("/bids/{id}/accept", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-reception-consent-required"))
                .andExpect(jsonPath("$.type").value(endsWith("/shopping-reception-consent-required")));

        assertThat(bidStatus(bidId)).isEqualTo("PAYMENT_ESCROWED");
    }

    @Test
    @DisplayName("acceptation après l'accord : ACCEPTED, délai de remise du trajet, aucun lieu de remise")
    void acceptAfterConsentKeepsNoHandoverLocation() throws Exception {
        LocalDateTime deadline = LocalDateTime.now(ZoneOffset.UTC).plusDays(5).withNano(0);
        jdbc.update("UPDATE announcements SET handover_deadline = ? WHERE id = ?", deadline, trip.getId());
        UUID bidId = firmEscrowedShoppingBid();
        consentOk(bidId);

        mockMvc.perform(put("/bids/{id}/accept", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isOk());

        Map<String, Object> bid = jdbc.queryForMap(
                "SELECT status, handover_location, handover_deadline FROM bids WHERE id = ?", bidId);
        assertThat(bid.get("status")).isEqualTo("ACCEPTED");
        assertThat(bid.get("handover_location")).isNull();
        assertThat(((java.sql.Timestamp) bid.get("handover_deadline")).toLocalDateTime()).isEqualTo(deadline);
    }

    // ── Acceptation automatique du colis négocié et payé ─────────────────────

    /** Colis négocié, accord posé, payé par carte : l'état que laisse {@code PaymentService.promoteBid}. */
    private UUID negotiatedPaidShoppingBid() throws Exception {
        UUID bidId = shoppingThread();
        consentOk(bidId);
        counterAsTraveler(bidId);
        bidNegotiationService.accept(bidId, sender.uid());
        jdbc.update("UPDATE bids SET status = 'PAYMENT_ESCROWED', awaiting_payment_expires_at = NULL WHERE id = ?",
                bidId);
        return bidId;
    }

    /** Publie l'événement de la promotion dans une transaction : l'écouteur AFTER_COMMIT part au commit. */
    private void publishBidCreated(UUID bidId) {
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(new BidCreatedEvent(
                bidId, trip.getId(), fx.travelerId, sender.id(), "Awa", new BigDecimal("5"), "Paris → Dakar", false)));
    }

    @Test
    @DisplayName("colis négocié payé par carte : accepté sans appel du voyageur, aucun lieu de remise")
    void negotiatedPaidBidIsAcceptedAutomatically() throws Exception {
        UUID bidId = negotiatedPaidShoppingBid();

        publishBidCreated(bidId);

        Map<String, Object> bid = jdbc.queryForMap(
                "SELECT status, handover_location FROM bids WHERE id = ?", bidId);
        assertThat(bid.get("status")).isEqualTo("ACCEPTED");
        assertThat(bid.get("handover_location")).isNull();
    }

    @Test
    @DisplayName("prix ferme, même consenti : pas d'acceptation automatique, le voyageur décide")
    void firmPriceBidIsNotAutoAccepted() throws Exception {
        UUID bidId = firmEscrowedShoppingBid();
        consentOk(bidId);

        publishBidCreated(bidId);

        assertThat(bidStatus(bidId)).isEqualTo("PAYMENT_ESCROWED");
    }

    @Test
    @DisplayName("négocié payé mais sans accord de réception : reste PAYMENT_ESCROWED, rien n'est levé")
    void negotiatedPaidBidWithoutConsentIsLeftToTheTraveler() throws Exception {
        UUID bidId = negotiatedPaidShoppingBid();
        jdbc.update("UPDATE shopping_parcels SET consent_at = NULL, state = 'AWAITING_CONSENT' WHERE bid_id = ?",
                bidId);

        publishBidCreated(bidId);

        assertThat(bidStatus(bidId)).isEqualTo("PAYMENT_ESCROWED");
    }

    @Test
    @DisplayName("acceptation automatique impossible (trajet annulé) : journalisée, le colis reste à accepter à la main")
    void autoAcceptFailureLeavesTheBidToTheTraveler() throws Exception {
        UUID bidId = negotiatedPaidShoppingBid();
        jdbc.update("UPDATE announcements SET status = 'CANCELLED' WHERE id = ?", trip.getId());

        publishBidCreated(bidId);

        assertThat(bidStatus(bidId)).isEqualTo("PAYMENT_ESCROWED");
    }

    // ── Les colis ordinaires ne changent pas ─────────────────────────────────

    @Test
    @DisplayName("colis ordinaire : contre-offre, acceptation de l'expéditeur et du voyageur sans aucun accord")
    void standardBidIsUnaffected() throws Exception {
        UUID thread = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        counterAsTraveler(thread);
        bidNegotiationService.accept(thread, sender.uid());
        assertThat(bidStatus(thread)).isEqualTo("AWAITING_PAYMENT");

        UUID firm = bidService.createBid(trip.getId(), fx.sender().uid(), firmOffer("STRIPE", null, null),
                new MockHttpServletRequest()).id();
        jdbc.update("UPDATE bids SET status = 'PAYMENT_ESCROWED', awaiting_payment_expires_at = NULL WHERE id = ?",
                firm);
        mockMvc.perform(put("/bids/{id}/accept", firm).with(as(fx.travelerUid()))).andExpect(status().isOk());

        Map<String, Object> bid = jdbc.queryForMap(
                "SELECT status, handover_location FROM bids WHERE id = ?", firm);
        assertThat(bid.get("status")).isEqualTo("ACCEPTED");
        assertThat(bid.get("handover_location")).isEqualTo("Aéroport CDG");
    }

    @Test
    @DisplayName("colis ordinaire négocié et payé : jamais accepté automatiquement")
    void standardNegotiatedPaidBidIsNotAutoAccepted() throws Exception {
        UUID thread = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        counterAsTraveler(thread);
        bidNegotiationService.accept(thread, sender.uid());
        jdbc.update("UPDATE bids SET status = 'PAYMENT_ESCROWED', awaiting_payment_expires_at = NULL WHERE id = ?",
                thread);

        publishBidCreated(thread);

        assertThat(bidStatus(thread)).isEqualTo("PAYMENT_ESCROWED");
    }

    // ── Carnet d'adresses ────────────────────────────────────────────────────

    private PickupAddressEntity pickupAddress(UUID userId) {
        PickupAddressEntity address = new PickupAddressEntity();
        address.setUserId(userId);
        address.setLabel("Maison");
        address.setStreet("5 avenue Foch");
        address.setPostalCode("69006");
        address.setCity("Lyon");
        address.setCountry("FR");
        address.setFloorApartment("Étage 2");
        return pickupAddresses.saveAndFlush(address);
    }
}
