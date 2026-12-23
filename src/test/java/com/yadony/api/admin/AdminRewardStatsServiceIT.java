package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.admin.dto.RewardStatsResponse;
import com.yadony.api.admin.dto.WheelStatsResponse;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.commission.CommissionGridEntity;
import com.yadony.api.common.commission.CommissionGridRepository;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.commission.CommissionTier;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.wallet.WalletTransactionType;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoRedemptionEntity;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.promo.PromoService;
import com.yadony.api.referral.ReferralInvitationEntity;
import com.yadony.api.referral.ReferralInvitationRepository;
import com.yadony.api.referral.ReferralRewardChoice;
import com.yadony.api.referral.ReferralRewardStatus;
import com.yadony.api.voucher.CommissionVoucherEntity;
import com.yadony.api.voucher.CommissionVoucherRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Suivi mensuel des récompenses sur PostgreSQL embarqué (vrai Flyway) : frais abandonnés, soldes offerts,
 * comptages, bornes du mois à l'heure de Paris. Chaque test a son propre mois, dans le futur : la base est
 * partagée par la classe.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@DisplayName("AdminRewardStatsService : suivi mensuel des récompenses (PostgreSQL)")
class AdminRewardStatsServiceIT {

    private static EmbeddedPostgres postgres;
    /** Un mois neuf par test. */
    private static YearMonth nextMonth = YearMonth.of(2040, 1);

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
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

    @Autowired AdminRewardStatsService service;
    @Autowired com.yadony.api.rewards.RewardBudgetService budgets;
    @Autowired AdminWheelStatsService wheelStats;
    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired AnnouncementRepository announcements;
    @Autowired BidRepository bids;
    @Autowired PromoService promoService;
    @Autowired PromoRedemptionRepository redemptions;
    @Autowired ReferralInvitationRepository invitations;
    @Autowired CommissionVoucherRepository vouchers;
    @Autowired CommissionGridRepository grids;
    @Autowired CommissionRateResolver rates;

    private YearMonth month;
    private UserEntity traveler;
    private UserEntity sender;

    @BeforeEach
    void setUp() {
        month = nextMonth;
        nextMonth = nextMonth.plusMonths(2);
        traveler = user(null);
        sender = user("0.05");
    }

    // ── Données ──────────────────────────────────────────────────────────────

    private UserEntity user(String commissionOverride) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("reward-stats-" + UUID.randomUUID());
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.NOT_STARTED);
        u.setFirstName("Awa");
        u.setLastName("Test");
        if (commissionOverride != null) {
            u.setCommissionRateOverride(new BigDecimal(commissionOverride));
        }
        return users.save(u);
    }

    /** Colis de {@code kg} kilos sur un trajet neuf à {@code pricePerKg}, commission facturée {@code chargedRate}. */
    private BidEntity bid(String currency, String kg, String pricePerKg, String chargedRate, Consumer<BidEntity> custom) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Départ");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Arrivée");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal(pricePerKg));
        a.setCurrency(currency);
        a.setAcceptedPaymentMethods(new HashSet<>(Set.of(PaymentMethod.CASH)));
        a.setStatus(AnnouncementStatus.ACTIVE);
        AnnouncementEntity trip = announcements.save(a);

        BidEntity b = new BidEntity();
        b.setAnnouncementId(trip.getId());
        b.setSenderId(sender.getId());
        b.setWeightKg(new BigDecimal(kg));
        b.setStatus(BidStatus.ACCEPTED);
        b.setPaymentMethod(PaymentMethod.CASH);
        b.setCurrency(currency);
        b.setCommissionRate(new BigDecimal(chargedRate));
        custom.accept(b);
        return bids.save(b);
    }

    /** Colis à 200 € : 10 kg à 20 €. */
    private BidEntity bid200(String chargedRate) {
        return bid("EUR", "10", "20.00", chargedRate, b -> { });
    }

    private PromoCodeEntity code(PromoCodeOrigin origin) {
        return code(origin, PromoDiscount.commissionPercent(new BigDecimal("0.80")));
    }

    private PromoCodeEntity code(PromoCodeOrigin origin, PromoDiscount discount) {
        return promoService.createPersonalCode(sender.getId(), "MERCI-AWA", discount,
                LocalDateTime.now(ZoneOffset.UTC).plusMonths(6), origin);
    }

    private PromoRedemptionEntity redeem(BidEntity bid, PromoCodeOrigin origin) {
        return redeem(bid, code(origin), month.atDay(15).atTime(12, 0));
    }

    private PromoRedemptionEntity redeem(BidEntity bid, PromoCodeEntity promo, LocalDateTime redeemedAtUtc) {
        PromoRedemptionEntity r = new PromoRedemptionEntity();
        r.setPromoCodeId(promo.getId());
        r.setUserId(sender.getId());
        r.setBidId(bid.getId());
        r.setAppliedRate(bid.getCommissionRate());
        r.setRedeemedAt(redeemedAtUtc);
        return redemptions.save(r);
    }

    private void walletCredit(String amount, String createdAtUtc, WalletTransactionType type) {
        // Table en ajout seul : la date est écrite à l'insertion, jamais corrigée après.
        jdbc.update("""
                INSERT INTO wallet_transactions (id, user_id, currency, type, amount, balance_after, idempotency_key, created_at)
                VALUES (?, ?, 'EUR', ?, ?, ?, ?, CAST(? AS TIMESTAMPTZ))""", UUID.randomUUID(), sender.getId(), type.name(),
                new BigDecimal(amount), new BigDecimal(amount), "reward-stats:" + UUID.randomUUID(), createdAtUtc);
    }

    private UUID invitation(String status, ReferralRewardStatus rewardStatus, LocalDateTime createdAt,
                            LocalDateTime rewardAvailableAt, LocalDateTime updatedAt) {
        ReferralInvitationEntity i = new ReferralInvitationEntity();
        i.setReferrerUserId(traveler.getId());
        i.setRefereeUserId(user(null).getId());
        i.setStatus(status);
        i.setRewardStatus(rewardStatus);
        i.setRewardAvailableAt(rewardAvailableAt);
        if (rewardStatus == ReferralRewardStatus.CHOSEN) {
            i.setRewardChoice(ReferralRewardChoice.WALLET_CREDIT);
            i.setRewardChosenAt(updatedAt);
        }
        UUID id = invitations.save(i).getId();
        jdbc.update("UPDATE referral_invitations SET created_at = ?, updated_at = ? WHERE id = ?", createdAt, updatedAt, id);
        return id;
    }

    private CommissionVoucherEntity voucher(UUID consumedOnBid) {
        CommissionVoucherEntity v = new CommissionVoucherEntity();
        v.setUserId(sender.getId());
        v.setFactor(new BigDecimal("0.50"));
        v.setGrantedAt(LocalDateTime.now(ZoneOffset.UTC));
        v.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusMonths(6));
        LocalDateTime past = LocalDateTime.of(2020, 1, 1, 0, 0);
        v.setSourceInvitationId(invitation("SIGNED_UP", ReferralRewardStatus.NONE, past, null, past));
        if (consumedOnBid != null) {
            v.setConsumedAt(LocalDateTime.now(ZoneOffset.UTC));
            v.setConsumedOnBidId(consumedOnBid);
        }
        return vouchers.save(v);
    }

    // ── Frais abandonnés ─────────────────────────────────────────────────────

    @Test
    @DisplayName("colis à 200 €, taux 5 %, remise de 80 % des frais : 8,00 € abandonnés, soldes offerts ajoutés au total")
    void waivedFees_areTheCommissionWithoutTheCodeMinusTheChargedOne() {
        redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);
        walletCredit("5.00", month + "-10 10:00:00+00", WalletTransactionType.REFERRAL_REWARD);
        walletCredit("7.00", month + "-10 10:00:00+00", WalletTransactionType.TOP_UP);

        RewardStatsResponse stats = service.stats(month);

        assertThat(stats.month()).isEqualTo(month.toString());
        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("8.00");
        assertThat(stats.walletGrantedEur()).isEqualByComparingTo("5.00");
        assertThat(stats.spentEur()).isEqualByComparingTo("13.00");
        assertThat(stats.codesUsed()).isEqualTo(1);
        assertThat(service.stats(month.plusMonths(1)).spentEur()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("code de réduction sur le prix (5 %, frais de 5 %) : toute la commission de 10,00 € est abandonnée")
    void pricePercentCode_countsTheWholeFee() {
        PromoCodeEntity promo = code(PromoCodeOrigin.REFERRAL_REWARD, PromoDiscount.pricePercent(new BigDecimal("0.05")));
        redeem(bid200("0.000000"), promo, month.atDay(15).atTime(12, 0));

        RewardStatsResponse stats = service.stats(month);

        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("10.00");
        assertThat(stats.codesUsed()).isEqualTo(1);
    }

    @Test
    @DisplayName("code de bienvenue compté ; code admin et rachat libéré comptent 0")
    void onlyActiveReferralRedemptionsCount() {
        redeem(bid200("0.000000"), PromoCodeOrigin.REFERRAL_WELCOME);
        redeem(bid200("0.010000"), PromoCodeOrigin.ADMIN);
        PromoRedemptionEntity released = redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);
        released.setReleasedAt(OffsetDateTime.now(ZoneOffset.UTC));
        released.setReleaseReason("BID_CANCELLED");
        redemptions.save(released);

        RewardStatsResponse stats = service.stats(month);

        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("10.00");
        assertThat(stats.codesUsed()).isEqualTo(1);
    }

    @Test
    @DisplayName("roue : codes utilisés et soldes gagnés comptés dans la dépense ; nombres du parrainage inchangés")
    void wheelIsPartOfTheSpending() {
        redeem(bid200("0.010000"), PromoCodeOrigin.WHEEL);
        redeem(bid200("0.010000"), PromoCodeOrigin.WHEEL_GOLD);
        jdbc.update("""
                INSERT INTO reward_grants (id, user_id, source, reference, type, amount, currency, prize, obtained_at)
                VALUES (gen_random_uuid(), ?, 'WHEEL_GOLD', ?, 'WALLET', 2.00, 'EUR', '{}', ?)""", sender.getId(),
                UUID.randomUUID().toString(), month.atDay(15).atTime(12, 0));

        RewardStatsResponse stats = service.stats(month);

        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("16.00");
        assertThat(stats.walletGrantedEur()).isEqualByComparingTo("2.00");
        assertThat(stats.spentEur()).isEqualByComparingTo("18.00");
        assertThat(stats.codesUsed()).isZero();
        assertThat(stats.codesIssued()).isZero();
    }

    @Test
    @DisplayName("un code supprimé après usage a tout de même coûté ses frais")
    void deletedCode_stillCounts() {
        PromoRedemptionEntity r = redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);
        jdbc.update("UPDATE promo_codes SET deleted_at = now() WHERE id = ?", r.getPromoCodeId());

        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("colis en XOF : converti en euros au taux de la table exchange_rates")
    void xofBid_isConvertedToEur() {
        // 131 200 XOF x (5 % - 1 %) = 5 248 XOF, soit 8,00 € à 655,957.
        redeem(bid("XOF", "10", "13120", "0.010000", b -> { }), PromoCodeOrigin.REFERRAL_REWARD);

        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("taux spécial au-dessus du taux global : c'est le taux global qui aurait été facturé")
    void overrideAboveGlobalRate_usesGlobalRate() {
        sender = user("0.90");
        BigDecimal full = new BigDecimal("200").multiply(rates.globalRate());
        redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);

        assertThat(service.stats(month).waivedFeesEur())
                .isEqualByComparingTo(full.subtract(new BigDecimal("2.00")).setScale(2, RoundingMode.HALF_UP));
    }

    @Test
    @DisplayName("bon -50 % consommé sur ce colis : les frais qu'il a déjà retirés ne sont pas imputés au code")
    void consumedVoucher_isNotCountedAsWaivedByTheCode() {
        BidEntity bid = bid200("0.005000");
        voucher(bid.getId());
        redeem(bid, PromoCodeOrigin.REFERRAL_REWARD);

        // 200 x 5 % x 0,5 = 5,00 € sans le code, 1,00 € facturé.
        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("4.00");
    }

    @Test
    @DisplayName("bon encore disponible du même expéditeur : sans effet sur un colis qui ne l'a pas consommé")
    void availableVoucher_isIgnored() {
        voucher(null);
        redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);

        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("colis à grille : minimum de la grille compris, taux spécial et bon figés sur le colis")
    void gridBid_usesTheFrozenGridAndReductions() {
        sender = user(null);
        CommissionGridEntity grid = grids.save(new CommissionGridEntity(LocalDateTime.now(ZoneOffset.UTC).minusDays(1),
                List.of(new CommissionTier(BigDecimal.ZERO, new BigDecimal("0.07"))),
                CommissionGridService.defaultMinimums(), null, UUID.randomUUID()));
        // 10 € x 7 % = 0,70 €, relevé au minimum de 1,00 € ; le code à 100 % n'a rien laissé.
        redeem(bid("EUR", "1", "10.00", "0.000000", b -> b.setCommissionGridId(grid.getId())), PromoCodeOrigin.REFERRAL_WELCOME);
        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("1.00");

        // 200 € x 4 % x 0,5 = 4,00 € sans le code, 0,80 € facturé.
        redeem(bid("EUR", "10", "20.00", "0.004000", b -> {
            b.setCommissionGridId(grid.getId());
            b.setCommissionOverrideRate(new BigDecimal("0.040000"));
            b.setCommissionVoucherFactor(new BigDecimal("0.500"));
        }), PromoCodeOrigin.REFERRAL_REWARD);
        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("4.20");
    }

    @Test
    @DisplayName("net incalculable ou taux de change absent : colis ignoré, la page répond avec le reste, sans WARN")
    void uncomputableBid_isSkipped() {
        jdbc.update("DELETE FROM exchange_rates WHERE currency = 'XAF'");
        redeem(bid("EUR", "10", "20.00", "0.010000", b -> b.setWeightKg(null)), PromoCodeOrigin.REFERRAL_REWARD);
        BidEntity unconvertible = bid("XAF", "10", "13120", "0.010000", b -> { });
        UUID failing = unconvertible.getId();
        redeem(unconvertible, PromoCodeOrigin.REFERRAL_REWARD);
        redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(com.yadony.api.rewards.RewardBudgetService.class);
        logger.addAppender(logs);

        RewardStatsResponse stats;
        try {
            stats = service.stats(month);
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("8.00");
        assertThat(stats.codesUsed()).isEqualTo(3);
        // Aucun WARN à la lecture : la roue lit ce calcul à chaque affichage. L'alerte du jour porte la cause.
        assertThat(logs.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN));
        assertThat(budgets.spending(new com.yadony.api.rewards.ParisMonth(month))).satisfies(s -> {
            assertThat(s.complete()).isFalse();
            assertThat(s.failure().bidIds()).containsExactly(failing);
            assertThat(s.failure().cause()).isNotNull();
        });
    }

    // ── Mois et comptages ────────────────────────────────────────────────────

    @Test
    @DisplayName("mois de Paris : le 31/12 à 23:30 UTC compte en janvier, le 31/01 à 23:00 UTC compte en février")
    void monthIsParisCalendarMonth() {
        walletCredit("5.00", "2030-12-31 23:30:00+00", WalletTransactionType.REFERRAL_REWARD);
        walletCredit("3.00", "2031-01-31 23:00:00+00", WalletTransactionType.REFERRAL_REWARD);

        assertThat(service.stats(YearMonth.of(2030, 12)).walletGrantedEur()).isEqualByComparingTo("0");
        assertThat(service.stats(YearMonth.of(2031, 1)).walletGrantedEur()).isEqualByComparingTo("5.00");
        assertThat(service.stats(YearMonth.of(2031, 2)).walletGrantedEur()).isEqualByComparingTo("3.00");
    }

    @Test
    @DisplayName("un code utilisé le 31/12 à 23:30 UTC (00:30 à Paris) compte en janvier, pas en décembre")
    void redemptionAtNewYearUtc_countsInParisJanuary() {
        redeem(bid200("0.010000"), code(PromoCodeOrigin.REFERRAL_REWARD), LocalDateTime.of(2032, 12, 31, 23, 30));

        assertThat(service.stats(YearMonth.of(2032, 12)).codesUsed()).isZero();
        RewardStatsResponse january = service.stats(YearMonth.of(2033, 1));
        assertThat(january.codesUsed()).isEqualTo(1);
        assertThat(january.waivedFeesEur()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("codes créés, filleuls inscrits et premiers envois livrés du mois, plafonnés compris")
    void counts() {
        LocalDateTime inMonth = month.atDay(10).atTime(9, 0);
        LocalDateTime before = month.minusMonths(2).atDay(10).atTime(9, 0);
        for (PromoCodeOrigin origin : PromoCodeOrigin.values()) {
            jdbc.update("UPDATE promo_codes SET created_at = ? WHERE id = ?", inMonth, code(origin).getId());
        }
        invitation("SIGNED_UP", ReferralRewardStatus.NONE, inMonth, null, inMonth);
        invitation("FIRST_DELIVERY", ReferralRewardStatus.AVAILABLE, before, inMonth, inMonth);
        // Plafonnée : pas de reward_available_at, la livraison est datée par updated_at.
        invitation("FIRST_DELIVERY", ReferralRewardStatus.CAPPED, before, null, inMonth);
        // Livrée un autre mois, récompense choisie ce mois-ci : ne compte pas.
        invitation("REWARDED", ReferralRewardStatus.CHOSEN, before, before, inMonth);

        RewardStatsResponse stats = service.stats(month);

        assertThat(stats.codesIssued()).isEqualTo(2);
        assertThat(stats.codesUsed()).isZero();
        assertThat(stats.refereesSignedUp()).isEqualTo(1);
        assertThat(stats.refereesDelivered()).isEqualTo(2);
    }

    // ── Réglages de bout en bout (le verrou ne s'exécute pas sous H2) ────────

    @Test
    @DisplayName("PUT des réglages : 200, relus par GET, audités au nom de l'admin, budget repris par le suivi")
    void putSettings_savesAuditsAndFeedsTheStats() throws Exception {
        UUID adminId = UUID.randomUUID();
        var admin = authentication(new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(adminId, "a@yadony.test", AdminRole.ADMIN, false, "uid-a"), null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("REWARD_MANAGE"))));

        mockMvc.perform(put("/admin/rewards/settings").with(admin).contentType(MediaType.APPLICATION_JSON).content("""
                        {"walletAmount":7.5,"discountPercent":80,"welcomePercent":100,"codeValidityMonths":12,
                         "maxRewardedReferees":30,"feeDiscountEnabled":true,"monthlyBudgetEur":200,"budgetAlertPercent":90}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.walletAmount").value(7.5))
                .andExpect(jsonPath("$.updatedBy").value(adminId.toString()));
        mockMvc.perform(get("/admin/rewards/settings").with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discountPercent").value(80))
                .andExpect(jsonPath("$.welcomePercent").value(100))
                .andExpect(jsonPath("$.codeValidityMonths").value(12))
                .andExpect(jsonPath("$.maxRewardedReferees").value(30))
                .andExpect(jsonPath("$.feeDiscountEnabled").value(true))
                .andExpect(jsonPath("$.monthlyBudgetEur").value(200.0))
                .andExpect(jsonPath("$.budgetAlertPercent").value(90));
        mockMvc.perform(get("/admin/rewards/stats").param("month", month.toString()).with(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.budgetEur").value(200.0));

        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT actor_id FROM audit_log WHERE action = 'REWARD_SETTINGS_UPDATED'");
        assertThat(audit.get("actor_id")).isEqualTo(adminId);
    }

    // ── Suivi de la roue ─────────────────────────────────────────────────────

    /** La date telle que Hibernate l'écrit ({@code jdbc.time_zone}) : décalée si le poste n'est pas en UTC. */
    private static LocalDateTime stored(LocalDateTime utc) {
        return utc.atZone(java.time.ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private void spin(UserEntity user, boolean won, LocalDateTime playedAtUtc) {
        UUID series = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO reward_wheel_series (id, user_id, wheel, source, reference, audience, chances_total,
                    chances_left, status, available_at, expires_at, ended_at, created_at)
                VALUES (?, ?, 'NORMAL', 'COOLDOWN', ?, 'ALL', 3, 0, 'LOST', ?, ?, ?, ?)""", series, user.getId(),
                series.toString(), playedAtUtc, playedAtUtc.plusDays(30), playedAtUtc, playedAtUtc);
        jdbc.update("""
                INSERT INTO reward_wheel_spins (id, user_id, series_id, wheel, idempotency_key, won, prize,
                    segment_index, played_at)
                VALUES (gen_random_uuid(), ?, ?, 'NORMAL', gen_random_uuid(), ?, CAST(? AS jsonb), 0, ?)""", user.getId(),
                series, won, won ? "{}" : null, stored(playedAtUtc));
    }

    private void walletGrant(String amount, LocalDateTime obtainedAtUtc) {
        jdbc.update("""
                INSERT INTO reward_grants (id, user_id, source, reference, type, amount, currency, prize, obtained_at)
                VALUES (gen_random_uuid(), ?, 'WHEEL_GOLD', gen_random_uuid(), 'WALLET', ?, 'EUR', '{}', ?)""",
                sender.getId(), new BigDecimal(amount), stored(obtainedAtUtc));
    }

    private PromoCodeEntity codeGrant(PromoCodeOrigin origin, LocalDateTime obtainedAtUtc) {
        PromoCodeEntity promo = code(origin);
        jdbc.update("""
                INSERT INTO reward_grants (id, user_id, source, reference, type, fee_percent, promo_code_id, prize, obtained_at)
                VALUES (gen_random_uuid(), ?, ?, gen_random_uuid(), 'FEE_CODE', 80, ?, '{}', ?)""", sender.getId(),
                origin.name(), promo.getId(), stored(obtainedAtUtc));
        return promo;
    }

    private void displayed(UserEntity user, LocalDate parisDay, String moment, String action, int times) {
        jdbc.update("INSERT INTO reward_wheel_displays (user_id, paris_day, moment, action, times) VALUES (?, ?, ?, ?, ?)",
                user.getId(), parisDay, moment, action, times);
    }

    /** {@code count} colis livrés de {@code from} à {@code to}, un par jour à partir de {@code firstUtc}. */
    private void deliveries(UserEntity from, UserEntity to, int count, LocalDateTime firstUtc, int everyDays) {
        UserEntity oldSender = sender;
        UserEntity oldTraveler = traveler;
        sender = from;
        traveler = to;
        for (int i = 0; i < count; i++) {
            UUID id = bid200("0.050000").getId();
            jdbc.update("UPDATE bids SET status = 'COMPLETED', delivered_at = ? WHERE id = ?",
                    stored(firstUtc.plusDays((long) i * everyDays)), id);
        }
        sender = oldSender;
        traveler = oldTraveler;
    }

    private static UsernamePasswordAuthenticationToken admin() {
        return new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(UUID.randomUUID(), "a@yadony.test", AdminRole.ADMIN, false, "uid-a"), null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("REWARD_MANAGE")));
    }

    private static WheelStatsResponse.SuspiciousPair pair(UserEntity one, UserEntity two, int deliveries) {
        // L'ordre des UUID de PostgreSQL est celui du texte, pas celui de Java (signé).
        boolean ordered = one.getId().toString().compareTo(two.getId().toString()) < 0;
        return new WheelStatsResponse.SuspiciousPair(ordered ? one.getId() : two.getId(),
                ordered ? two.getId() : one.getId(), deliveries);
    }

    @Test
    @DisplayName("roue : joueurs, tours, gains, codes et soldes du mois de Paris, parrainage exclu")
    void wheelCounts() {
        LocalDateTime mid = month.atDay(15).atTime(12, 0);
        // Janvier et les mois d'hiver commencent à 23:00Z la veille, ceux d'été à 22:00Z.
        LocalDateTime start = month.atDay(1).atStartOfDay(java.time.ZoneId.of("Europe/Paris"))
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        spin(sender, false, start);
        spin(sender, true, mid);
        spin(traveler, false, mid);
        spin(traveler, true, start.minusSeconds(1));
        walletGrant("2.00", mid);
        walletGrant("1.00", start.minusSeconds(1));
        walletCredit("5.00", month + "-10 10:00:00+00", WalletTransactionType.REFERRAL_REWARD);
        redeem(bid200("0.010000"), codeGrant(PromoCodeOrigin.WHEEL, mid), mid);
        codeGrant(PromoCodeOrigin.WHEEL_GOLD, mid);
        redeem(bid200("0.010000"), PromoCodeOrigin.REFERRAL_REWARD);

        WheelStatsResponse stats = wheelStats.stats(month);

        assertThat(stats.month()).isEqualTo(month.toString());
        assertThat(stats.players()).isEqualTo(2);
        assertThat(stats.spins()).isEqualTo(3);
        assertThat(stats.wins()).isEqualTo(1);
        assertThat(stats.codesIssued()).isEqualTo(2);
        assertThat(stats.codesUsed()).isEqualTo(1);
        assertThat(stats.walletGrantedEur()).isEqualByComparingTo("2.00");
        assertThat(stats.waivedFeesEur()).isEqualByComparingTo("8.00");
        // Le suivi commun, lui, additionne les deux.
        assertThat(service.stats(month).waivedFeesEur()).isEqualByComparingTo("16.00");
    }

    @Test
    @DisplayName("roue : montants bruts, un code désactivé ensuite compte toujours, jamais servi ou déjà utilisé")
    void wheelCountsDisabledCodes() {
        LocalDateTime mid = month.atDay(15).atTime(12, 0);
        PromoCodeEntity used = codeGrant(PromoCodeOrigin.WHEEL, mid);
        redeem(bid200("0.010000"), used, mid);
        PromoCodeEntity unused = codeGrant(PromoCodeOrigin.WHEEL_GOLD, mid);
        WheelStatsResponse before = wheelStats.stats(month);

        promoService.disable(used.getId(), "WHEEL_PARCEL_CANCELLED");
        promoService.disable(unused.getId(), "WHEEL_PARCEL_CANCELLED");

        assertThat(jdbc.queryForList("select status from promo_codes where id in (?, ?)", String.class, used.getId(),
                unused.getId())).containsOnly("DISABLED");
        assertThat(wheelStats.stats(month)).isEqualTo(before);
        assertThat(before.codesIssued()).isEqualTo(2);
        assertThat(before.codesUsed()).isEqualTo(1);
        assertThat(before.waivedFeesEur()).isEqualByComparingTo("8.00");
    }

    @Test
    @DisplayName("roue : affichages additionnés par moment, dans l'ordre du réglage ; moments jamais montrés absents")
    void wheelMoments() {
        displayed(sender, month.atDay(1), "TRIP_PUBLISHED", "SHOWN", 2);
        displayed(sender, month.atDay(1), "APP_OPEN", "SHOWN", 3);
        displayed(traveler, month.atEndOfMonth(), "APP_OPEN", "SHOWN", 2);
        displayed(traveler, month.atEndOfMonth(), "APP_OPEN", "PLAYED", 1);
        displayed(sender, month.atDay(2), "APP_OPEN", "LATER", 2);
        displayed(sender, month.atDay(2), "APP_OPEN", "CLOSED", 9);
        displayed(sender, month.plusMonths(1).atDay(1), "APP_OPEN", "SHOWN", 50);

        assertThat(wheelStats.stats(month).moments()).containsExactly(
                new WheelStatsResponse.MomentStats("APP_OPEN", 5, 1, 2),
                new WheelStatsResponse.MomentStats("TRIP_PUBLISHED", 2, 0, 0));
    }

    @Test
    @DisplayName("roue : paires à 4 livraisons en 30 jours, dans les deux sens, même à cheval sur deux mois")
    void wheelSuspicious() {
        LocalDateTime first = month.atDay(5).atTime(12, 0);
        UserEntity both = user(null);
        deliveries(sender, both, 2, first, 1);
        deliveries(both, sender, 3, first.plusDays(2), 1);
        // Exactement 30 jours entre la première et la quatrième : la dernière livraison est dans le mois.
        UserEntity straddling = user(null);
        deliveries(sender, straddling, 4, first.minusDays(20), 10);
        // Trop peu, ou trop étalées.
        deliveries(sender, user(null), 3, first, 1);
        deliveries(sender, user(null), 5, first.minusDays(30), 11);
        // Finies le mois précédent.
        deliveries(sender, user(null), 4, first.minusDays(12), 1);
        // Un compte avec lui-même n'est pas une paire.
        deliveries(sender, sender, 4, first, 1);

        assertThat(wheelStats.stats(month).suspicious())
                .containsExactly(pair(sender, both, 5), pair(sender, straddling, 4));
    }

    @Test
    @DisplayName("GET /admin/rewards/wheels/stats : forme du contrat, mois vide à zéro, mois hors bornes refusé")
    void wheelStatsJson() throws Exception {
        displayed(sender, month.atDay(3), "APP_OPEN", "SHOWN", 1);
        deliveries(sender, traveler, 4, month.atDay(5).atTime(12, 0), 1);
        String path = "/admin/rewards/wheels/stats";
        String a = pair(sender, traveler, 4).userIdA().toString();
        String b = pair(sender, traveler, 4).userIdB().toString();

        mockMvc.perform(get(path).param("month", month.toString()).with(authentication(admin())))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().json("""
                        {"month":"%s","players":0,"spins":0,"wins":0,"codesIssued":0,"codesUsed":0,
                         "walletGrantedEur":0.00,"waivedFeesEur":0.00,
                         "moments":[{"moment":"APP_OPEN","shown":1,"played":0,"later":0}],
                         "suspicious":[{"userIdA":"%s","userIdB":"%s","deliveries":4}]}""".formatted(month, a, b), true));
        mockMvc.perform(get(path).with(authentication(admin()))).andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value(YearMonth.now(java.time.ZoneId.of("Europe/Paris")).toString()));
        mockMvc.perform(get(path).param("month", "1999-01").with(authentication(admin())))
                .andExpect(status().isBadRequest());
    }
}
