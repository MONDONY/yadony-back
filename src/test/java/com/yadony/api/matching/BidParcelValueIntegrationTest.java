package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.model.PaymentIntent;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidCheckoutResponse;
import com.yadony.api.matching.dto.BidNegotiationResponse;
import com.yadony.api.matching.dto.BidNegotiationStartRequest;
import com.yadony.api.matching.dto.BidRequest;
import com.yadony.api.matching.dto.BidResponse;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.payments.cash.PaymentMethod;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Valeur estimée du colis sur PostgreSQL embarqué, toutes migrations Flyway (V420) et {@code ddl-auto=validate} :
 * les trois créations de proposition (offre ferme, paiement carte, proposition de prix) enregistrent le montant,
 * la devise du trajet, l'équivalent euros au vrai taux de la table {@code exchange_rates} et, au-delà de 500 €,
 * l'heure de la signature du risque de saisie douanière. Une ancienne app sans valeur crée toujours son colis.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Valeur du colis et signature douane sur les trois créations (Postgres)")
class BidParcelValueIntegrationTest {

    private static EmbeddedPostgres postgres;

    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;

    @MockitoBean StripeGateway stripeGateway;

    private UUID travelerId;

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
    void setUp() throws Exception {
        travelerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, gp_pro, is_pro_account,
                                   stripe_account_id, stripe_account_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', true, false, ?, 'ONBOARDING_COMPLETE')
                """, travelerId, "uid-parcel-value-" + travelerId,
                ("t" + travelerId.toString().replace("-", "")).substring(0, 20),
                "acct_" + travelerId.toString().replace("-", "").substring(0, 16));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'TRAVELER')", travelerId);
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_parcel_value_" + UUID.randomUUID());
            pi.setClientSecret("secret_parcel_value");
            return pi;
        });
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private record Sender(UUID id, String uid) {}

    private Sender sender() {
        UUID id = UUID.randomUUID();
        String uid = "uid-parcel-value-sender-" + id;
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, stripe_customer_id)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', 'cus_parcel_value')
                """, id, uid, ("s" + id.toString().replace("-", "")).substring(0, 20));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", id);
        return new Sender(id, uid);
    }

    /** Trajet avion au kilo (20 kg à 8 / kg), négociable, carte et espèces acceptées. */
    private AnnouncementEntity planeTrip(String currency) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setArrivalDate(LocalDate.now().plusDays(11));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Aéroport CDG");
        a.setPickupLat(new BigDecimal("49.009000"));
        a.setPickupLng(new BigDecimal("2.547000"));
        a.setDeliveryAddressLabel("Aéroport AIBD");
        a.setDeliveryLat(new BigDecimal("14.739000"));
        a.setDeliveryLng(new BigDecimal("-17.490000"));
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setCurrency(currency);
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setNegotiable(true);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
        return announcementRepository.saveAndFlush(a);
    }

    private static BigDecimal amount(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static BidRequest cashOffer(String parcelValue, Boolean acknowledged) {
        return new BidRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567", true, "CASH",
                null, null, null, null, null, null, null, null, null, null, amount(parcelValue), acknowledged);
    }

    private static BidCheckoutRequest card(UUID tripId, String parcelValue, Boolean acknowledged) {
        return new BidCheckoutRequest(tripId, new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, null, null, null, null, null, null, null, null, amount(parcelValue), acknowledged);
    }

    private static BidNegotiationStartRequest proposal(String parcelValue, Boolean acknowledged) {
        return new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, "CASH", null, null, null, new BigDecimal("50"), null, null, null, null, null, null, null,
                amount(parcelValue), acknowledged);
    }

    private Map<String, Object> parcelValueRow(UUID bidId) {
        return jdbc.queryForMap("""
                SELECT parcel_value_amount, parcel_value_currency, parcel_value_eur, customs_risk_acknowledged_at
                FROM bids WHERE id = ?
                """, bidId);
    }

    private long bids(UUID tripId) {
        return jdbc.queryForObject("SELECT count(*) FROM bids WHERE announcement_id = ?", Long.class, tripId);
    }

    // ── Offre ferme ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("offre ferme : 400 000 F CFA cochés → 400000.00 XOF, 609,7961 € au taux réel, signature, audit")
    void createBid_xofHighValueWithAck_persistsTheFourColumnsAndAudit() {
        AnnouncementEntity trip = planeTrip("XOF");
        Sender s = sender();

        BidResponse created = bidService.createBid(trip.getId(), s.uid(), cashOffer("400000", true),
                new MockHttpServletRequest());

        Map<String, Object> row = parcelValueRow(created.id());
        assertThat((BigDecimal) row.get("parcel_value_amount")).isEqualByComparingTo("400000.00");
        assertThat(row.get("parcel_value_currency")).isEqualTo("XOF");
        assertThat((BigDecimal) row.get("parcel_value_eur")).isEqualByComparingTo("609.7961");
        assertThat((Timestamp) row.get("customs_risk_acknowledged_at")).isNotNull();
        assertThat(created.parcelValue()).isEqualByComparingTo("400000");
        assertThat(created.parcelValueCurrency()).isEqualTo("XOF");
        assertThat(created.highValueParcel()).isTrue();
        String audit = jdbc.queryForObject(
                "SELECT payload::text FROM audit_log WHERE action = 'BID_CREATED' AND entity_id = ?",
                String.class, created.id());
        assertThat(audit).contains("\"parcelValue\": \"400000 XOF\"").contains("customsRiskAcknowledgedAt");
    }

    @Test
    @DisplayName("offre ferme d'une ancienne app sans valeur → colis créé, colonnes nulles, clés JSON présentes")
    void createBid_legacyWithoutValue_columnsNullAndKeysSerialized() {
        AnnouncementEntity trip = planeTrip("EUR");
        Sender s = sender();

        BidResponse created = bidService.createBid(trip.getId(), s.uid(), cashOffer(null, null),
                new MockHttpServletRequest());

        Map<String, Object> row = parcelValueRow(created.id());
        assertThat(row.get("parcel_value_amount")).isNull();
        assertThat(row.get("parcel_value_currency")).isNull();
        assertThat(row.get("parcel_value_eur")).isNull();
        assertThat(row.get("customs_risk_acknowledged_at")).isNull();
        JsonNode json = objectMapper.valueToTree(created);
        assertThat(json.has("parcelValue")).isTrue();
        assertThat(json.get("parcelValue").isNull()).isTrue();
        assertThat(json.has("parcelValueCurrency")).isTrue();
        assertThat(json.get("parcelValueCurrency").isNull()).isTrue();
        assertThat(json.get("highValueParcel").asBoolean()).isFalse();
    }

    // ── Paiement carte ───────────────────────────────────────────────────────

    @Test
    @DisplayName("paiement carte : 500 € exactement cochés → valeur et signature enregistrées (avertissement montré à toute valeur)")
    void checkout_eurAtThreshold_persistsValueAndSignature() {
        AnnouncementEntity trip = planeTrip("EUR");
        Sender s = sender();

        BidCheckoutResponse checkout = bidCheckoutService.checkout(s.uid(), card(trip.getId(), "500", true),
                new MockHttpServletRequest());

        Map<String, Object> row = parcelValueRow(checkout.bidId());
        assertThat((BigDecimal) row.get("parcel_value_amount")).isEqualByComparingTo("500.00");
        assertThat(row.get("parcel_value_currency")).isEqualTo("EUR");
        assertThat((BigDecimal) row.get("parcel_value_eur")).isEqualByComparingTo("500.0000");
        assertThat(row.get("customs_risk_acknowledged_at")).isNotNull();
    }

    @Test
    @DisplayName("paiement carte : 500,01 € sans case → 422 customs-risk-not-acknowledged, ni colis ni paiement")
    void checkout_highValueWithoutAck_noBidNoPayment() {
        AnnouncementEntity trip = planeTrip("EUR");
        Sender s = sender();

        assertThatThrownBy(() -> bidCheckoutService.checkout(s.uid(), card(trip.getId(), "500.01", null),
                new MockHttpServletRequest()))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                });

        assertThat(bids(trip.getId())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments p JOIN bids b ON b.id = p.bid_id "
                + "WHERE b.announcement_id = ?", Long.class, trip.getId())).isZero();
    }

    // ── Proposition de prix ──────────────────────────────────────────────────

    @Test
    @DisplayName("proposition de prix : 750 € refusés sans case, puis enregistrés avec la signature")
    void propose_highValue_refusedWithoutSignature_thenRecordedWithIt() {
        AnnouncementEntity trip = planeTrip("EUR");
        Sender s = sender();

        assertThatThrownBy(() -> bidNegotiationService.propose(trip.getId(), s.uid(), proposal("750", false),
                new MockHttpServletRequest()))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged"));
        assertThat(bids(trip.getId())).isZero();

        BidNegotiationResponse thread = bidNegotiationService.propose(trip.getId(), s.uid(), proposal("750", true),
                new MockHttpServletRequest());

        Map<String, Object> row = parcelValueRow(thread.bidId());
        assertThat((BigDecimal) row.get("parcel_value_amount")).isEqualByComparingTo("750.00");
        assertThat(row.get("parcel_value_currency")).isEqualTo("EUR");
        assertThat((BigDecimal) row.get("parcel_value_eur")).isEqualByComparingTo("750.0000");
        assertThat((Timestamp) row.get("customs_risk_acknowledged_at")).isNotNull();
    }
}
