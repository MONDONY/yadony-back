package com.yadony.api.matching;

import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCancelParams;
import com.stripe.param.PaymentIntentCreateParams;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidCheckoutResponse;
import com.yadony.api.matching.dto.BidQuoteRequest;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoCodeStatus;
import com.yadony.api.promo.PromoCodeTarget;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Code promo d'une demande payée par carte, sur PostgreSQL embarqué (rachat, verrou, contrainte d'unicité) et
 * passerelle Stripe bouchonnée : le montant débité est celui que le devis a annoncé, y compris quand l'expéditeur
 * ajoute, change ou retire son code après avoir quitté la feuille de paiement.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@DisplayName("Paiement par carte avec un code promo")
class BidCheckoutPromoIT {

    private static EmbeddedPostgres postgres;

    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PromoCodeRepository promoCodeRepository;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    /** PaymentIntents simulés, par identifiant, dans l'ordre de création. */
    private final Map<String, PaymentIntent> intents = new HashMap<>();
    private final List<Long> amounts = new ArrayList<>();
    private final List<String> canceled = new ArrayList<>();

    private UUID travelerId;
    private UUID senderId;
    private String senderUid;
    private UUID tripId;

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
        senderId = UUID.randomUUID();
        senderUid = "uid-card-promo-" + senderId;
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, stripe_account_id, stripe_account_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', ?, 'ONBOARDING_COMPLETE')
                """, travelerId, "uid-" + travelerId, username("t", travelerId), "acct_" + shortId(travelerId));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'TRAVELER')", travelerId);
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, stripe_customer_id)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', 'cus_card_promo')
                """, senderId, senderUid, username("s", senderId));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", senderId);
        tripId = trip();

        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntentCreateParams params = inv.getArgument(0);
            String id = "pi_" + UUID.randomUUID();
            PaymentIntent done = new PaymentIntent();
            done.setStatus("canceled");
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getId()).thenReturn(id);
            when(pi.getClientSecret()).thenReturn("secret_" + id);
            when(pi.getStatus()).thenReturn("requires_payment_method");
            when(pi.getAmount()).thenReturn(params.getAmount());
            when(pi.getCurrency()).thenReturn(params.getCurrency());
            when(pi.cancel(any(PaymentIntentCancelParams.class))).thenAnswer(c -> {
                canceled.add(id);
                return done;
            });
            intents.put(id, pi);
            amounts.add(params.getAmount());
            return pi;
        });
        when(stripeGateway.retrievePaymentIntent(anyString())).thenAnswer(inv -> intents.get(inv.<String>getArgument(0)));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static String shortId(UUID id) {
        return id.toString().replace("-", "").substring(0, 16);
    }

    private static String username(String prefix, UUID id) {
        return prefix + shortId(id);
    }

    /** Trajet avion à 14 € le kilo, carte acceptée. */
    private UUID trip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(20));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Gare de Lyon");
        a.setPickupLat(new BigDecimal("48.844300"));
        a.setPickupLng(new BigDecimal("2.374400"));
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("14.690000"));
        a.setDeliveryLng(new BigDecimal("-17.440000"));
        a.setAvailableKg(new BigDecimal("20"));
        a.setTotalKg(new BigDecimal("20"));
        a.setPricePerKg(new BigDecimal("14"));
        a.setPricePerKgEur(new BigDecimal("14"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        return announcementRepository.saveAndFlush(a).getId();
    }

    /** Code à un seul usage par compte, qui retire {@code points} au taux de frais. */
    private PromoCodeEntity code(String points) {
        PromoCodeEntity promo = new PromoCodeEntity();
        promo.setCode("CARTE" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        promo.setRate(new BigDecimal(points));
        promo.setTarget(PromoCodeTarget.SENDER);
        promo.setStatus(PromoCodeStatus.ACTIVE);
        promo.setPerUserLimit(1);
        promo.setMaxRedemptions(100);
        return promoCodeRepository.saveAndFlush(promo);
    }

    private BidCheckoutResponse pay(String promoCode) {
        return bidCheckoutService.checkout(senderUid, new BidCheckoutRequest(tripId, new BigDecimal("10"),
                "Vêtements", "OTHER", "Awa", "+221771234567", true, null, null, null, null, null, null, null, null,
                promoCode, null, null, null), new MockHttpServletRequest());
    }

    /** Total annoncé par le devis, en centimes. */
    private long quoted(String promoCode) {
        return bidService.quote(senderUid, new BidQuoteRequest(tripId, new BigDecimal("10"), promoCode, null))
                .totalEur().movePointRight(2).longValueExact();
    }

    private long activeRedemptions(PromoCodeEntity promo) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM promo_redemptions WHERE promo_code_id = ? AND released_at IS NULL",
                Long.class, promo.getId());
    }

    private int redeemedCount(PromoCodeEntity promo) {
        return jdbc.queryForObject("SELECT redeemed_count FROM promo_codes WHERE id = ?", Integer.class, promo.getId());
    }

    private Map<String, Object> bidRow(UUID bidId) {
        return jdbc.queryForMap("SELECT promo_code, promo_code_id FROM bids WHERE id = ?", bidId);
    }

    private long bids() {
        return jdbc.queryForObject("SELECT count(*) FROM bids WHERE announcement_id = ?", Long.class, tripId);
    }

    // ── Première demande ─────────────────────────────────────────────────────

    @Test
    @DisplayName("la carte est débitée du total remisé annoncé par le devis, et le code est racheté")
    void card_chargesTheDiscountedQuote_andRedeemsTheCode() {
        PromoCodeEntity promo = code("0.02");
        long full = quoted(null);
        long discounted = quoted(promo.getCode());
        assertThat(discounted).isLessThan(full);

        // Saisi en minuscules avec des espaces : même code.
        BidCheckoutResponse response = pay("  " + promo.getCode().toLowerCase() + " ");

        assertThat(amounts).containsExactly(discounted);
        assertThat(bidRow(response.bidId())).containsEntry("promo_code", promo.getCode())
                .containsEntry("promo_code_id", promo.getId());
        assertThat(activeRedemptions(promo)).isEqualTo(1);
        assertThat(redeemedCount(promo)).isEqualTo(1);
    }

    @Test
    @DisplayName("ancienne app sans code : prix plein, comme avant")
    void card_withoutCode_chargesFullPrice() {
        long full = quoted(null);

        BidCheckoutResponse response = pay(null);

        assertThat(amounts).containsExactly(full);
        assertThat(bidRow(response.bidId()).get("promo_code")).isNull();
    }

    @Test
    @DisplayName("code expiré entre le devis et le paiement : 422, ni colis ni débit au prix plein")
    void card_expiredCode_isRefusedBeforeAnyBidOrCharge() {
        PromoCodeEntity promo = code("0.02");
        promo.setValidTo(LocalDateTime.now(ZoneOffset.UTC).minusDays(2));
        promoCodeRepository.saveAndFlush(promo);

        assertThatThrownBy(() -> pay(promo.getCode())).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(ex.getErrorCode()).isEqualTo("promo-expired");
        });

        assertThat(bids()).isZero();
        assertThat(amounts).isEmpty();
    }

    // ── Reprise après avoir quitté la feuille de paiement ────────────────────

    @Test
    @DisplayName("code ajouté, changé puis retiré avant de payer : chaque reprise suit le devis et rend l'ancien code")
    void resume_followsTheCodeShownToTheSender() {
        PromoCodeEntity small = code("0.01");
        PromoCodeEntity big = code("0.02");
        long full = quoted(null);
        long withSmall = quoted(small.getCode());
        long withBig = quoted(big.getCode());

        UUID bidId = pay(null).bidId();
        assertThat(pay(small.getCode()).bidId()).isEqualTo(bidId);
        assertThat(activeRedemptions(small)).isEqualTo(1);

        assertThat(pay(big.getCode()).bidId()).isEqualTo(bidId);
        assertThat(activeRedemptions(small)).isZero();
        assertThat(redeemedCount(small)).isZero();
        assertThat(activeRedemptions(big)).isEqualTo(1);

        assertThat(pay(null).bidId()).isEqualTo(bidId);
        assertThat(activeRedemptions(big)).isZero();
        assertThat(bidRow(bidId).get("promo_code")).isNull();
        assertThat(bidRow(bidId).get("promo_code_id")).isNull();

        assertThat(amounts).containsExactly(full, withSmall, withBig, full);
        assertThat(canceled).hasSize(3);
        assertThat(bids()).isEqualTo(1);
    }

    @Test
    @DisplayName("même code à la reprise : même PaymentIntent, un seul rachat même pour un code à usage unique")
    void resume_withTheSameCode_keepsThePaymentIntent() {
        PromoCodeEntity promo = code("0.02");

        BidCheckoutResponse first = pay(promo.getCode());
        BidCheckoutResponse second = pay(promo.getCode());

        assertThat(second.clientSecret()).isEqualTo(first.clientSecret());
        assertThat(amounts).hasSize(1);
        assertThat(canceled).isEmpty();
        assertThat(redeemedCount(promo)).isEqualTo(1);
    }

    @Test
    @DisplayName("deux codes de même valeur : même montant, PaymentIntent gardé, mais c'est le nouveau code qui est racheté")
    void resume_withAnotherCodeOfSameValue_redeemsTheNewOne() {
        PromoCodeEntity first = code("0.02");
        PromoCodeEntity second = code("0.02");

        UUID bidId = pay(first.getCode()).bidId();
        pay(second.getCode());

        assertThat(amounts).hasSize(1);
        assertThat(canceled).isEmpty();
        assertThat(activeRedemptions(first)).isZero();
        assertThat(activeRedemptions(second)).isEqualTo(1);
        assertThat(bidRow(bidId)).containsEntry("promo_code_id", second.getId());
    }

    @Test
    @DisplayName("nouveau code refusé à la reprise : l'ancien code et l'ancien prix restent en place")
    void resume_withAnInvalidCode_keepsThePreviousOne() {
        PromoCodeEntity promo = code("0.02");
        UUID bidId = pay(promo.getCode()).bidId();

        assertThatThrownBy(() -> pay("INCONNU")).isInstanceOfSatisfying(YadonyBusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("promo-not-found"));

        assertThat(bidRow(bidId)).containsEntry("promo_code", promo.getCode());
        assertThat(activeRedemptions(promo)).isEqualTo(1);
        assertThat(canceled).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"processing", "requires_action", "requires_capture"})
    @DisplayName("paiement déjà engagé chez Stripe : changer ou retirer le code est refusé, l'ancien rachat reste compté")
    void resume_whenAlreadyCommittedAtStripe_neverFreesTheCode(String stripeStatus) {
        PromoCodeEntity promo = code("0.02");
        PromoCodeEntity other = code("0.01");
        UUID bidId = pay(promo.getCode()).bidId();
        intents.values().forEach(pi -> when(pi.getStatus()).thenReturn(stripeStatus));

        assertThatThrownBy(() -> pay(other.getCode())).isInstanceOf(YadonyBusinessException.class);
        assertThatThrownBy(() -> pay(null)).isInstanceOf(YadonyBusinessException.class);

        assertThat(bidRow(bidId)).containsEntry("promo_code", promo.getCode())
                .containsEntry("promo_code_id", promo.getId());
        assertThat(activeRedemptions(promo)).isEqualTo(1);
        assertThat(redeemedCount(promo)).isEqualTo(1);
        assertThat(activeRedemptions(other)).isZero();
        assertThat(canceled).isEmpty();
        assertThat(amounts).hasSize(1);
    }
}
