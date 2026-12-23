package com.yadony.api.rewards.wheel;

import com.yadony.api.admin.RewardBudgetAlertJob;
import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.rewards.WheelWalletRewardWonEvent;
import com.yadony.api.disputes.AdminDisputeOpeningService;
import com.yadony.api.disputes.AdminDisputeReason;
import com.yadony.api.disputes.DisputeParty;
import com.yadony.api.disputes.dto.AdminOpenDisputeRequest;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.events.AdminPaymentRefundedEvent;
import com.yadony.api.payments.integrity.MoneyIntegrityMonitor;
import com.yadony.api.payments.wallet.WalletCreditRecoveryJob;
import com.yadony.api.payments.wallet.WalletService;
import com.yadony.api.payments.wallet.WalletTransactionType;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoCodeStatus;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoRedemptionEntity;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.promo.PromoService;
import com.yadony.api.referral.ReferralInvitationEntity;
import com.yadony.api.referral.ReferralInvitationRepository;
import com.yadony.api.referral.ReferralRewardStatus;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.GoldSourceConfig;
import com.yadony.api.rewards.wheel.config.GoldSourceType;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSection;
import com.yadony.api.rewards.wheel.dto.WheelRulesResponse;
import com.yadony.api.rewards.wheel.dto.WheelSpinResponse;
import com.yadony.api.rewards.wheel.dto.WheelStateResponse;
import com.yadony.api.tracking.AdminBidStatusService;
import com.yadony.api.tracking.dto.AdminBidStatusChangeRequest;
import com.yadony.api.tracking.AdminForcedBidStatus;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Roue en or sur un vrai PostgreSQL : chances à la livraison, litiges, remboursement, solde crédité une seule fois,
 * budget du mois jamais dépassé. Les événements sont publiés dans une transaction, comme en production.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("e2e")
@DisplayName("Roue en or : livraison, litiges, solde et budget (PostgreSQL)")
class GoldWheelPostgresIT {

    /** Tirages : le lot de 5 € occupe [0, 200[, 2 € [200, 1000[, 1 € [1000, 2500[, puis le code à 80 %. */
    private static final int FIRST = 0;
    private static final int LOSE = 9_999;

    private static EmbeddedPostgres postgres;

    @Autowired WheelStateService states;
    @Autowired WheelSpinService spins;
    @Autowired WheelSeriesRepository seriesRepository;
    @Autowired WheelConfigService config;
    @Autowired WheelCancellationListener cancellations;
    @Autowired GoldWheelListener goldListener;
    @Autowired AdminDisputeOpeningService disputeOpening;
    @Autowired AdminBidStatusService bidStatus;
    @Autowired WalletCreditRecoveryJob recovery;
    @Autowired WalletService walletService;
    @Autowired RewardBudgetAlertJob budgetAlerts;
    @Autowired MoneyIntegrityMonitor monitor;
    @Autowired UserRepository userRepository;
    @Autowired BidRepository bidRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ReferralInvitationRepository invitations;
    @Autowired PromoCodeRepository promoCodeRepository;
    @Autowired PromoRedemptionRepository redemptions;
    @Autowired PromoService promoService;
    @Autowired ApplicationEventPublisher events;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired CacheManager caches;
    @Autowired MockMvc mockMvc;

    @MockitoBean FirebaseContactService firebaseContact;

    private volatile int roll;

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

    @BeforeEach
    void openWheel() {
        roll = LOSE;
        when(firebaseContact.getContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33612345678", null, null));
        when(firebaseContact.readContactStrict(any())).thenReturn(Optional.of(FirebaseContactService.Contact.EMPTY));
        ReflectionTestUtils.setField(spins, "random", (RandomGenerator) new RandomGenerator() {
            @Override
            public long nextLong() {
                return 0;
            }

            @Override
            public int nextInt(int bound) {
                return bound == 10_000 ? roll : 0;
            }
        });
        gold(true, 2);
        sources(true);
        config.update(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, true, null)), null);
        jdbc.update("update reward_settings set monthly_budget_eur = null, max_rewarded_referees = 50");
        caches.getCache("reward-settings").clear();
    }

    // ── Décor ────────────────────────────────────────────────────────────────────

    private static PrizeConfig wallet(String amount, int bp) {
        return new PrizeConfig(UUID.nameUUIDFromBytes(("gold-it-" + amount).getBytes()), PrizeType.WALLET, null,
                new BigDecimal(amount), null, bp, WheelAudience.TRAVELER, true);
    }

    private static PrizeConfig code80() {
        return new PrizeConfig(UUID.nameUUIDFromBytes("gold-it-80".getBytes()), PrizeType.FEE_CODE, 80, null, 30, 1500,
                WheelAudience.ALL, true);
    }

    private void gold(boolean active, int walletCap) {
        gold(active, walletCap, List.of(wallet("5.00", 200), wallet("2.00", 800), wallet("1.00", 1500), code80()));
    }

    private void gold(boolean active, int walletCap, List<PrizeConfig> prizes) {
        config.update(WheelSection.GOLD, new GoldWheelConfig(active, 3, 4, walletCap, 18, 30, prizes), null);
    }

    private void sources(boolean active) {
        config.update(WheelSection.GOLD_SOURCES, List.of(
                new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 2, active),
                new GoldSourceConfig(GoldSourceType.REFEREE_DELIVERED, 4, active)), null);
    }

    private UserEntity user() {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("gold-it-" + UUID.randomUUID());
        user.setFirstName("Awa");
        user.setLastName("Diallo");
        user.setBirthDate(LocalDate.of(1990, 1, 1));
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.PENDING);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity trip(UserEntity owner, String currency, AnnouncementStatus status) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(owner.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Gare du Nord");
        a.setPickupLat(new BigDecimal("48.880000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Plateau");
        a.setDeliveryLat(new BigDecimal("14.690000"));
        a.setDeliveryLng(new BigDecimal("-17.440000"));
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setAvailableKg(new BigDecimal("200.00"));
        a.setTotalKg(new BigDecimal("200.00"));
        a.setPricePerKg(new BigDecimal("XOF".equals(currency) ? "13120" : "20.00"));
        a.setCurrency(currency);
        a.setTimezone("Europe/Paris");
        a.setStatus(status);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.CASH));
        return announcementRepository.saveAndFlush(a);
    }

    private AnnouncementEntity trip(UserEntity owner) {
        return trip(owner, "EUR", AnnouncementStatus.ACTIVE);
    }

    /** Colis en espèces de 10 kg, dans la devise du trajet. */
    private UUID bid(AnnouncementEntity trip, UserEntity sender, BidStatus status) {
        BidEntity b = new BidEntity();
        b.setAnnouncementId(trip.getId());
        b.setSenderId(sender.getId());
        b.setWeightKg(new BigDecimal("10"));
        b.setDescription("Vêtements");
        b.setContentCategory("CLOTHING");
        b.setRecipientName("Aminata");
        b.setRecipientPhone("+221701234567");
        b.setCurrency(trip.getCurrency());
        b.setPaymentMethod(PaymentMethod.CASH);
        b.setCommissionRate(new BigDecimal("0.010000"));
        b.setStatus(status);
        return bidRepository.saveAndFlush(b).getId();
    }

    private void publish(Object event) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> events.publishEvent(event));
    }

    private void confirmed(UUID bidId, UserEntity sender, UserEntity traveler) {
        publish(new DeliveryConfirmedEvent(bidId, sender.getId(), traveler.getId()));
    }

    /** Un colis livré, sa livraison annoncée. */
    private UUID delivered(UserEntity sender, UserEntity traveler) {
        UUID bidId = bid(trip(traveler), sender, BidStatus.COMPLETED);
        confirmed(bidId, sender, traveler);
        return bidId;
    }

    private List<WheelSeriesEntity> earned(UserEntity user) {
        return seriesRepository.findAll().stream().filter(s -> s.getUserId().equals(user.getId())
                && s.getWheel() == WheelKind.GOLD).toList();
    }

    private WheelSeriesEntity only(UserEntity user) {
        assertThat(earned(user)).hasSize(1);
        return earned(user).get(0);
    }

    private WheelStateResponse goldOf(UserEntity user) {
        return states.mine(user.getFirebaseUid()).gold();
    }

    private WheelSpinResponse spin(UserEntity user) {
        return spins.spin(user.getFirebaseUid(), WheelKind.GOLD, UUID.randomUUID());
    }

    /** Fait gagner {@code amount} au voyageur, deuxième lot du réglage par défaut du test. */
    private WheelSpinResponse winWallet(UserEntity traveler) {
        roll = 200;
        WheelSpinResponse won = spin(traveler);
        assertThat(won.prize().type()).isEqualTo("WALLET");
        return won;
    }

    private void assertRefused(UserEntity user, String code) {
        assertThatThrownBy(() -> spin(user)).isInstanceOfSatisfying(YadonyBusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }

    private BigDecimal balance(UserEntity user) {
        return jdbc.queryForObject("select coalesce(sum(balance), 0) from wallet_accounts where user_id = ?",
                BigDecimal.class, user.getId());
    }

    private long credits(UserEntity user) {
        return jdbc.queryForObject("select count(*) from wallet_transactions where user_id = ? "
                + "and type = 'WHEEL_REWARD'", Long.class, user.getId());
    }

    private UsernamePasswordAuthenticationToken admin() {
        return new UsernamePasswordAuthenticationToken(
                new AdminPrincipal(UUID.randomUUID(), "a@yadony.test", AdminRole.ADMIN, false, "uid-a"), null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN"), new SimpleGrantedAuthority("DISPUTE_RESOLVE"),
                        new SimpleGrantedAuthority("REWARD_MANAGE")));
    }

    private UUID openDispute(UUID bidId) {
        return disputeOpening.open(bidId, UUID.randomUUID(), new AdminOpenDisputeRequest(DisputeParty.SENDER,
                AdminDisputeReason.PARCEL_DAMAGED, "Colis arrivé abîmé")).disputeId();
    }

    private void resolve(UUID disputeId, String resolution) throws Exception {
        mockMvc.perform(post("/admin/disputes/{id}/resolve", disputeId).with(authentication(admin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\": \"" + resolution + "\", \"note\": \"essai\"}"))
                .andExpect(status().isOk());
    }

    /** Une vraie panne : la base refuse les lignes visées pendant l'appel. */
    private <T> T whileRefusing(String table, String check, Supplier<T> action) {
        jdbc.execute("alter table " + table + " add constraint it_down check (" + check + ") not valid");
        try {
            return action.get();
        } finally {
            jdbc.execute("alter table " + table + " drop constraint it_down");
        }
    }

    private <T> Future<T> async(Callable<T> action) {
        ExecutorService one = Executors.newSingleThreadExecutor();
        try {
            return one.submit(action);
        } finally {
            one.shutdown();
        }
    }

    /** Attend que {@code count} connexions soient bloquées sur un verrou ; échoue après 5 s sinon : le test ne prouverait rien. */
    private void awaitBlocked(int count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Integer blocked = jdbc.queryForObject("select count(*) from pg_stat_activity where wait_event_type = 'Lock'",
                    Integer.class);
            if (blocked >= count) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("Moins de " + count + " connexions bloquées");
    }

    /** Dépense du mois, telle que la page Récompenses de l'admin la montre. */
    private BigDecimal spent() throws Exception {
        String json = mockMvc.perform(get("/admin/rewards/stats").with(authentication(admin())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return new BigDecimal(com.jayway.jsonpath.JsonPath.read(json, "$.spentEur").toString());
    }

    private void leave(String remaining) throws Exception {
        jdbc.update("update reward_settings set monthly_budget_eur = ?", spent().add(new BigDecimal(remaining)));
    }

    private static List<String> prizes(WheelStateResponse wheel) {
        return wheel.segments().stream().filter(s -> !"NONE".equals(s.type()))
                .map(s -> s.amount() == null ? s.type() + s.percent() : s.amount().setScale(0).toPlainString()).toList();
    }

    // ── Livraison ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("vrai passage à « livré » : une série par personne, au public de son rôle ; événement rejoué : rien de plus")
    void deliveryGivesOneSeriesEach() {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = bid(trip(traveler), sender, BidStatus.ARRIVED);

        bidStatus.changeStatus(bidId, UUID.randomUUID(),
                new AdminBidStatusChangeRequest(AdminForcedBidStatus.COMPLETED, "Livraison prouvée par écrit"));
        confirmed(bidId, sender, traveler);

        for (UserEntity person : List.of(sender, traveler)) {
            assertThat(only(person)).satisfies(s -> {
                assertThat(s.getSource()).isEqualTo(WheelSeriesSource.PARCEL_DELIVERED);
                assertThat(s.getReference()).isEqualTo(bidId.toString());
                assertThat(s.getChancesTotal()).isEqualTo(2);
                assertThat(s.getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
            });
        }
        assertThat(only(sender).getAudience()).isEqualTo(WheelAudience.SENDER);
        assertThat(only(traveler).getAudience()).isEqualTo(WheelAudience.TRAVELER);
        assertThat(prizes(goldOf(sender))).containsExactly("FEE_CODE80");
        assertThat(prizes(goldOf(traveler))).containsExactly("5", "2", "1", "FEE_CODE80");
    }

    @Test
    @DisplayName("roue éteinte, source éteinte, colis pas livré, même compte des deux côtés, mineur ou suspendu : rien")
    void nothingWhenItShouldNot() {
        UserEntity sender = user();
        UserEntity traveler = user();
        gold(false, 2);
        delivered(sender, traveler);
        gold(true, 2);
        sources(false);
        delivered(sender, traveler);
        sources(true);
        UUID arrived = bid(trip(traveler), sender, BidStatus.ARRIVED);
        confirmed(arrived, sender, traveler);
        delivered(sender, sender);
        jdbc.update("update users set birth_date = current_date - 3650 where id = ?", sender.getId());
        jdbc.update("update users set status = 'SUSPENDED' where id = ?", traveler.getId());
        delivered(sender, traveler);

        assertThat(earned(sender)).isEmpty();
        assertThat(earned(traveler)).isEmpty();
    }

    @Test
    @DisplayName("Firebase en panne ou roue en panne en base : la livraison passe, l'autre personne garde ses chances")
    void deliveryNeverWaitsForTheWheel() {
        when(firebaseContact.getContact(any())).thenThrow(new IllegalStateException("Firebase appelé"));
        when(firebaseContact.readContactStrict(any())).thenThrow(new IllegalStateException("Firebase appelé"));
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = bid(trip(traveler), sender, BidStatus.ARRIVED);

        whileRefusing("reward_wheel_series", "user_id <> '" + sender.getId() + "'", () -> bidStatus.changeStatus(bidId,
                UUID.randomUUID(), new AdminBidStatusChangeRequest(AdminForcedBidStatus.COMPLETED, "Livraison prouvée")));

        assertThat(bidRepository.findById(bidId).orElseThrow().getStatus()).isEqualTo(BidStatus.COMPLETED);
        assertThat(earned(sender)).isEmpty();
        assertThat(earned(traveler)).hasSize(1);
    }

    // ── Filleul ──────────────────────────────────────────────────────────────────

    private UserEntity referee(UserEntity referrer) {
        UserEntity referee = user();
        ReferralInvitationEntity i = new ReferralInvitationEntity();
        i.setReferrerUserId(referrer.getId());
        i.setRefereeUserId(referee.getId());
        i.setStatus("SIGNED_UP");
        i.setRewardStatus(ReferralRewardStatus.NONE);
        invitations.saveAndFlush(i);
        return referee;
    }

    @Test
    @DisplayName("premier envoi livré d'un filleul : une série au parrain, voyageur s'il a un trajet publié, sinon "
            + "expéditeur ; pas au deuxième envoi ; pas si sa récompense est plafonnée")
    void refereeDelivered() {
        UserEntity withTrip = user();
        trip(withTrip);
        UserEntity withDraft = user();
        trip(withDraft, "EUR", AnnouncementStatus.DRAFT);
        UserEntity first = referee(withTrip);
        UUID bidId = delivered(first, user());
        delivered(first, user());
        delivered(referee(withDraft), user());

        assertThat(only(withTrip)).satisfies(s -> {
            assertThat(s.getSource()).isEqualTo(WheelSeriesSource.REFEREE_DELIVERED);
            assertThat(s.getReference()).isEqualTo(bidId.toString());
            assertThat(s.getAudience()).isEqualTo(WheelAudience.TRAVELER);
            assertThat(s.getChancesTotal()).isEqualTo(4);
        });
        assertThat(only(withDraft).getAudience()).isEqualTo(WheelAudience.SENDER);

        jdbc.update("update reward_settings set max_rewarded_referees = 1");
        caches.getCache("reward-settings").clear();
        UserEntity cappedReferee = referee(withTrip);
        delivered(cappedReferee, user());
        assertThat(earned(withTrip)).hasSize(1);
        assertThat(earned(cappedReferee)).hasSize(1);
    }

    // ── Litiges ──────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {"RESOLVED_FOR_TRAVELER", "DISMISSED"})
    @DisplayName("litige avant le tour : chances gelées pour les deux personnes et le parrain, rendues à la clôture")
    void disputeBeforeTheSpin(String resolution) throws Exception {
        UserEntity referrer = user();
        UserEntity sender = referee(referrer);
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);

        UUID disputeId = openDispute(bidId);

        for (UserEntity person : List.of(sender, traveler, referrer)) {
            assertThat(only(person).getStatus()).isEqualTo(WheelSeriesStatus.SUSPENDED);
            assertThat(goldOf(person).status()).isEqualTo(WheelStatus.SUSPENDED);
            assertRefused(person, "wheel-suspended");
        }
        resolve(disputeId, resolution);
        for (UserEntity person : List.of(sender, traveler, referrer)) {
            assertThat(only(person).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
            assertThat(goldOf(person).status()).isEqualTo(WheelStatus.READY);
        }
    }

    @Test
    @DisplayName("litige tranché pour l'expéditeur : chances annulées, livraison rejouée : rien de plus")
    void disputeLost() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);

        resolve(openDispute(bidId), "RESOLVED_FOR_SENDER");
        confirmed(bidId, sender, traveler);

        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
    }

    @Test
    @DisplayName("fonds de garantie versé à l'expéditeur : annulé")
    void guaranteePaidToTheSender() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID disputeId = openDispute(delivered(sender, traveler));

        mockMvc.perform(post("/admin/disputes/{id}/guarantee-fund", disputeId).with(authentication(admin()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"amountCents\": 1000, \"beneficiaryUserId\": \""
                        + sender.getId() + "\", \"reason\": \"essai\"}")).andExpect(status().isOk());

        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
    }

    @Test
    @DisplayName("deux litiges : clore le premier ne rend rien ; litige déjà ouvert à la livraison : chances nées gelées")
    void severalDisputes() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        UUID first = openDispute(bidId);
        UUID second = UUID.randomUUID();
        insertOpenDispute(second, bidId);

        resolve(first, "DISMISSED");
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.SUSPENDED);
        resolve(second, "DISMISSED");
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);

        UserEntity other = user();
        UUID disputed = bid(trip(traveler), other, BidStatus.COMPLETED);
        insertOpenDispute(UUID.randomUUID(), disputed);
        confirmed(disputed, other, traveler);
        confirmed(disputed, other, traveler);
        assertThat(only(other).getStatus()).isEqualTo(WheelSeriesStatus.SUSPENDED);
    }

    @Test
    @DisplayName("événement de litige republié alors que le litige est clos : rien n'est gelé ; une série restée gelée "
            + "sans litige ouvert est rendue à la lecture, ou au tour")
    void neverFrozenForEver() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        resolve(openDispute(bidId), "DISMISSED");

        publish(new DisputeOpenedEvent(bidId, sender.getId(), traveler.getId(), "ADMIN_PARCEL_DAMAGED"));
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);

        jdbc.update("update reward_wheel_series set status = 'SUSPENDED', suspended_at = now() where reference = ?",
                bidId.toString());
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.READY);
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
        assertThat(spin(traveler).won()).isFalse();

        jdbc.update("update reward_wheel_series set status = 'SUSPENDED', suspended_at = now() where reference = ?",
                bidId.toString());
        jdbc.update("update disputes set resolution_type = 'RESOLVED_FOR_SENDER' where bid_id = ?", bidId);
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.LOCKED);
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertRefused(traveler, "wheel-not-ready");
    }

    @Test
    @DisplayName("litige enregistré après le passage de l'écouteur : chances gelées ; un second litige du même type, "
            + "que l'écouteur a pris pour l'ancien : aucun tour quand même")
    void disputeRowInsertedLate() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = bid(trip(traveler), sender, BidStatus.COMPLETED);
        UserEntity silent = user();
        insertOpenDispute(UUID.randomUUID(), delivered(user(), silent));
        assertThat(only(silent).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
        assertRefused(silent, "wheel-suspended");

        confirmed(bidId, sender, traveler);
        DisputeOpenedEvent event =
                new DisputeOpenedEvent(bidId, sender.getId(), traveler.getId(), "DELIVERY_UNCONFIRMED");
        goldListener.onDisputeOpened(event);
        UUID first = UUID.randomUUID();
        insertOpenDispute(first, bidId);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.SUSPENDED);
        assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.SUSPENDED);
        resolve(first, "DISMISSED");
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);

        goldListener.onDisputeOpened(event);
        insertOpenDispute(UUID.randomUUID(), bidId);
        assertRefused(traveler, "wheel-suspended");
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.SUSPENDED);
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.SUSPENDED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("voyageur et parrain du même filleul : deux séries pour un colis ; tour et litige, ou remboursement, "
            + "simultanés : ni interblocage, ni gel ou annulation perdus")
    void bothSeriesOfOneParcel(boolean dispute) throws Exception {
        UUID bidId;
        // Le cas qui se croise : la série du colis a le plus grand id, celle du filleul le plus petit.
        UserEntity both;
        do {
            both = user();
            bidId = delivered(referee(both), both);
        } while (id(both, WheelSeriesSource.PARCEL_DELIVERED).compareTo(
                id(both, WheelSeriesSource.REFEREE_DELIVERED)) < 0);
        UserEntity player = both;
        UUID parcel = bidId;
        assertThat(earned(player)).hasSize(2);
        if (dispute) {
            insertOpenDispute(UUID.randomUUID(), parcel);
        }

        List<Future<?>> calls = new TransactionTemplate(transactionManager).execute(tx -> {
            jdbc.update("update reward_wheel_series set status = status where user_id = ? and source = "
                    + "'REFEREE_DELIVERED'", player.getId());
            Future<?> spin = async(() -> spin(player));
            awaitBlocked(1);
            Future<?> end = async(() -> {
                if (dispute) {
                    goldListener.onDisputeOpened(new DisputeOpenedEvent(parcel, null, null, "DELIVERY_UNCONFIRMED"));
                } else {
                    cancellations.onAdminPaymentRefunded(
                            new AdminPaymentRefundedEvent(UUID.randomUUID(), parcel, null, null));
                }
                return null;
            });
            awaitBlocked(2);
            return List.of(spin, end);
        });
        try {
            calls.get(0).get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            assertThat(e.getCause()).isInstanceOfSatisfying(YadonyBusinessException.class,
                    refused -> assertThat(refused.getErrorCode()).isIn("wheel-suspended", "wheel-not-ready"));
        }
        calls.get(1).get(30, TimeUnit.SECONDS);
        assertThat(earned(player)).hasSize(2).allSatisfy(s -> assertThat(s.getStatus())
                .isEqualTo(dispute ? WheelSeriesStatus.SUSPENDED : WheelSeriesStatus.CANCELLED));
    }

    /** L'id en texte, trié comme par PostgreSQL ({@link UUID#compareTo} est signé). */
    private String id(UserEntity user, WheelSeriesSource source) {
        return earned(user).stream().filter(s -> s.getSource() == source).findFirst().orElseThrow().getId().toString();
    }

    @ParameterizedTest
    @EnumSource(value = WheelAudience.class, names = {"SENDER", "TRAVELER"})
    @DisplayName("règles : les probabilités annoncées sont celles de la série qui sera jouée, jamais d'une série gelée "
            + "ou expirée passée devant")
    void rulesDescribeTheSeriesToPlay(WheelAudience frozen) {
        gold(true, 2, List.of(wallet("1.00", 1500), code80(), new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE,
                100, null, 30, 500, WheelAudience.SENDER, true)));
        UserEntity user = user();
        UUID asSender = delivered(user, user());
        UUID asTraveler = delivered(user(), user);
        UUID first = frozen == WheelAudience.SENDER ? asSender : asTraveler;
        jdbc.update("update reward_wheel_series set expires_at = expires_at - interval '1 day' where reference = ?",
                first.toString());
        openDispute(first);

        String[] expected = frozen == WheelAudience.SENDER ? new String[]{"1", "FEE_CODE80"}
                : new String[]{"FEE_CODE80", "FEE_CODE100"};
        assertThat(announced(user)).containsExactly(expected);
        assertThat(goldOf(user).status()).isEqualTo(WheelStatus.READY);
        assertThat(prizes(goldOf(user))).containsExactly(expected);

        jdbc.update("update disputes set status = 'RESOLVED', resolution_type = 'DISMISSED' where bid_id = ?", first);
        jdbc.update("update reward_wheel_series set status = 'ACTIVE', suspended_at = null, "
                + "expires_at = now() - interval '1 day' where reference = ?", first.toString());
        assertThat(announced(user)).containsExactly(expected);
    }

    @ParameterizedTest
    @EnumSource(value = WheelAudience.class, names = {"SENDER", "TRAVELER"})
    @DisplayName("règles : un litige ouvert que la roue n'a pas encore vu écarte sa série, sans rien écrire")
    void rulesSkipAnUnseenDispute(WheelAudience frozen) {
        gold(true, 2, List.of(wallet("1.00", 1500), code80(), new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE,
                100, null, 30, 500, WheelAudience.SENDER, true)));
        UserEntity user = user();
        UUID asSender = delivered(user, user());
        UUID asTraveler = delivered(user(), user);
        UUID first = frozen == WheelAudience.SENDER ? asSender : asTraveler;
        jdbc.update("update reward_wheel_series set expires_at = expires_at - interval '1 day' where reference = ?",
                first.toString());
        insertOpenDispute(UUID.randomUUID(), first);

        String[] expected = frozen == WheelAudience.SENDER ? new String[]{"1", "FEE_CODE80"}
                : new String[]{"FEE_CODE80", "FEE_CODE100"};
        assertThat(announced(user)).containsExactly(expected);
        assertThat(earned(user)).hasSize(2).allMatch(s -> s.getStatus() == WheelSeriesStatus.ACTIVE);
        assertThat(prizes(goldOf(user))).containsExactly(expected);
        // Seule la série en litige reste : la roue en pause et ses règles montrent les mêmes lots.
        jdbc.update("update reward_wheel_series set status = 'CANCELLED', ended_at = now() where user_id = ? "
                + "and reference <> ?", user.getId(), first.toString());
        assertThat(goldOf(user).status()).isEqualTo(WheelStatus.SUSPENDED);
        assertThat(announced(user)).containsExactlyElementsOf(prizes(goldOf(user)));
    }

    private List<String> announced(UserEntity user) {
        return states.rules(user.getFirebaseUid(), WheelKind.GOLD).odds().stream().filter(o -> !"NONE".equals(o.type()))
                .map(o -> o.amount() == null ? o.type() + o.percent() : o.amount().setScale(0).toPlainString()).toList();
    }

    @Test
    @DisplayName("litige de remise tranché pour l'expéditeur avant la livraison : sans effet ; après : annulé")
    void handoverDisputeBeforeTheDelivery() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = bid(trip(traveler), sender, BidStatus.ARRIVED);
        jdbc.update("insert into disputes (id, bid_id, type, status, refund_frozen, resolution_type, resolved_at, "
                + "created_at, updated_at) values (gen_random_uuid(), ?, 'HANDOVER_DENIED', 'RESOLVED', false, "
                + "'RESOLVED_FOR_SENDER', now() - interval '1 day', now(), now())", bidId);
        bidStatus.changeStatus(bidId, UUID.randomUUID(),
                new AdminBidStatusChangeRequest(AdminForcedBidStatus.COMPLETED, "Livraison prouvée par écrit"));
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);

        resolve(openDispute(bidId), "DISMISSED");
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.ACTIVE);
        jdbc.update("update disputes set resolved_at = now() + interval '1 minute' where bid_id = ? "
                + "and type = 'HANDOVER_DENIED'", bidId);
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.LOCKED);
    }

    @Test
    @DisplayName("remboursement pendant un litige, puis clôture sans suite : les chances ne reviennent pas")
    void refundThenDisputeClosed() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        UUID disputeId = openDispute(bidId);
        cancellations.onAdminPaymentRefunded(new AdminPaymentRefundedEvent(UUID.randomUUID(), bidId, null, null));
        resolve(disputeId, "DISMISSED");
        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);

        // Même sans l'événement, un paiement remboursé suffit.
        UUID other = delivered(sender, user());
        disputeId = openDispute(other);
        jdbc.update("insert into payments (id, bid_id, amount, commission_amount, currency, status, created_at, "
                + "updated_at) values (gen_random_uuid(), ?, 10, 1, 'EUR', 'REFUNDED', now(), now())", other);
        resolve(disputeId, "DISMISSED");
        assertThat(earned(sender)).allSatisfy(
                s -> assertThat(s.getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED));
    }

    /** Le paiement du colis, rattaché au colis ou, pour une demande négociée, à son fil. */
    private UUID payment(UUID bidId, UserEntity sender, UserEntity traveler, boolean negotiated) {
        UUID thread = null;
        if (negotiated) {
            UUID request = UUID.randomUUID();
            thread = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO package_requests (id, sender_id, departure_city, arrival_city, desired_date,
                        weight_kg, parcel_size, content_category, transport_mode, status)
                    VALUES (?, ?, 'Paris', 'Dakar', CURRENT_DATE + 10, 5, 'LARGE', 'CLOTHES', 'PLANE', 'OPEN')""",
                    request, sender.getId());
            jdbc.update("""
                    INSERT INTO negotiation_threads (id, package_request_id, traveler_id, traveler_travel_date,
                        traveler_available_kg, status, current_price_eur, created_at, updated_at)
                    VALUES (?, ?, ?, CURRENT_DATE + 10, 200, 'OPEN', 100.0, now(), now())""",
                    thread, request, traveler.getId());
            jdbc.update("update bids set linked_negotiation_thread_id = ? where id = ?", thread, bidId);
        }
        UUID id = UUID.randomUUID();
        jdbc.update("insert into payments (id, bid_id, negotiation_thread_id, amount, commission_amount, currency, "
                + "status, created_at, updated_at) values (?, ?, ?, 10, 1, 'EUR', 'RELEASED', now(), now())", id,
                negotiated ? null : bidId, thread);
        return id;
    }

    /** La contestation telle que {@code ChargebackService} l'enregistre à l'ouverture. */
    private UUID openChargeback(UUID paymentId) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into chargebacks (id, stripe_dispute_id, payment_id, amount, currency, status, opened_at) "
                + "values (?, ?, ?, 1000, 'EUR', 'OPEN', now())", id, "du_" + id, paymentId);
        return id;
    }

    private void closeChargeback(UUID id, String status, String outcome) {
        jdbc.update("update chargebacks set status = ?, outcome = ?, resolved_at = now() where id = ?", status, outcome,
                id);
    }

    @ParameterizedTest(name = "demande négociée : {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("paiement contesté à la banque : aucun tour en or ; gagnée, les chances reviennent ; perdue, elles sont "
            + "annulées")
    void chargeback(boolean negotiated) {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        UUID paymentId = payment(bidId, sender, traveler, negotiated);

        UUID first = openChargeback(paymentId);
        // Refusé au tour lui-même, avant toute lecture de la roue.
        assertRefused(traveler, "wheel-suspended");
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.SUSPENDED);
        assertThat(goldOf(sender).chancesLeft()).isEqualTo(2);

        closeChargeback(first, "WON", "won");
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.READY);
        assertThat(spin(traveler).won()).isFalse();

        UUID second = openChargeback(paymentId);
        assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.SUSPENDED);
        closeChargeback(second, "LOST", "lost");
        assertRefused(traveler, "wheel-not-ready");
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.LOCKED);
        for (UserEntity person : List.of(sender, traveler)) {
            assertThat(goldOf(person).chancesLeft()).isZero();
            assertThat(only(person).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        }
    }

    @Test
    @DisplayName("simple demande d'information de la banque, close sans contestation (enregistrée LOST) : chances rendues ; "
            + "contestation d'un autre paiement : sans effet")
    void chargebackInquiry() {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        UUID inquiry = openChargeback(payment(bidId, sender, traveler, false));
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.SUSPENDED);
        closeChargeback(inquiry, "LOST", "warning_closed");
        assertThat(goldOf(sender).status()).isEqualTo(WheelStatus.READY);

        UserEntity other = user();
        UUID otherBid = delivered(user(), other);
        openChargeback(payment(otherBid, user(), other, false));
        assertThat(goldOf(other).status()).isEqualTo(WheelStatus.SUSPENDED);
        assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.READY);
    }

    @Test
    @DisplayName("litige après une chance jouée sur deux : il en reste une, gelée puis rendue")
    void disputeBetweenTwoSpins() throws Exception {
        UserEntity traveler = user();
        UUID bidId = delivered(user(), traveler);
        assertThat(spin(traveler).won()).isFalse();
        UUID disputeId = openDispute(bidId);
        assertRefused(traveler, "wheel-suspended");
        assertThat(goldOf(traveler).chancesLeft()).isEqualTo(1);
        resolve(disputeId, "RESOLVED_FOR_TRAVELER");
        assertThat(goldOf(traveler).chancesLeft()).isEqualTo(1);
        winWallet(traveler);
    }

    private void insertOpenDispute(UUID id, UUID bidId) {
        jdbc.update("insert into disputes (id, bid_id, type, status, refund_frozen, created_at, updated_at) "
                + "values (?, ?, 'DELIVERY_UNCONFIRMED', 'OPEN', true, now(), now())", id, bidId);
    }

    @RepeatedTest(3)
    @DisplayName("litige ouvert pendant l'octroi : jamais de chances jouables")
    void disputeDuringTheGrant() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = bid(trip(traveler), sender, BidStatus.COMPLETED);
        List<Future<?>> calls = new TransactionTemplate(transactionManager).execute(tx -> {
            jdbc.update("update users set city = city where id = ?", sender.getId());
            Future<?> grant = async(() -> {
                confirmed(bidId, sender, traveler);
                return null;
            });
            awaitBlocked(1);
            Future<?> dispute = async(() -> openDispute(bidId));
            awaitBlocked(2);
            return List.of(grant, dispute);
        });
        for (Future<?> call : calls) {
            call.get(30, TimeUnit.SECONDS);
        }
        assertThat(earned(sender)).extracting(WheelSeriesEntity::getStatus)
                .containsExactly(WheelSeriesStatus.SUSPENDED);
        assertThat(earned(traveler)).extracting(WheelSeriesEntity::getStatus)
                .containsExactly(WheelSeriesStatus.SUSPENDED);
    }

    @Test
    @DisplayName("litige puis remboursement après le tour : le solde gagné reste ; le code jamais utilisé est retiré ; "
            + "les chances restantes sont annulées")
    void afterTheSpin() throws Exception {
        UserEntity referrer = user();
        UserEntity sender = referee(referrer);
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);
        winWallet(traveler);
        String code = spinCode(sender);

        UUID disputeId = openDispute(bidId);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.WON);
        assertThat(balance(traveler)).isEqualByComparingTo("2.00");
        resolve(disputeId, "RESOLVED_FOR_SENDER");
        cancellations.onAdminPaymentRefunded(new AdminPaymentRefundedEvent(UUID.randomUUID(), bidId, null, null));

        assertThat(balance(traveler)).isEqualByComparingTo("2.00");
        assertThat(credits(traveler)).isEqualTo(1);
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.WON);
        assertThat(promoCodeRepository.findByCode(code).orElseThrow().getStatus()).isEqualTo(PromoCodeStatus.DISABLED);
        assertThat(only(referrer).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
    }

    private String spinCode(UserEntity sender) {
        roll = FIRST;
        return spin(sender).reward().code();
    }

    @Test
    @DisplayName("remboursement avant le tour, sans litige : chances annulées")
    void refundBeforeTheSpin() {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID bidId = delivered(sender, traveler);

        cancellations.onAdminPaymentRefunded(new AdminPaymentRefundedEvent(UUID.randomUUID(), bidId, null, null));

        assertThat(only(sender).getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
        assertRefused(traveler, "wheel-not-ready");
    }

    // ── Solde ────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("gain en solde : réponse, crédit unique, audit, historiques, moniteur d'argent à zéro ; tour et "
            + "événement rejoués : un seul mouvement")
    void walletWin() throws Exception {
        UserEntity traveler = user();
        delivered(user(), traveler);
        roll = 200;
        UUID key = UUID.randomUUID();
        WheelSpinResponse won = spins.spin(traveler.getFirebaseUid(), WheelKind.GOLD, key);
        WheelSpinResponse again = spins.spin(traveler.getFirebaseUid(), WheelKind.GOLD, key);
        UUID grantId = won.reward().id();
        publish(new WheelWalletRewardWonEvent(grantId, traveler.getId(), new BigDecimal("2.00"), "EUR"));

        assertThat(again).isEqualTo(won);
        assertThat(balance(traveler)).isEqualByComparingTo("2.00");
        assertThat(jdbc.queryForMap("select amount, currency, payment_ref, idempotency_key from wallet_transactions "
                + "where user_id = ?", traveler.getId())).containsEntry("amount", new BigDecimal("2.00"))
                .containsEntry("currency", "EUR").containsEntry("payment_ref", grantId.toString())
                .containsEntry("idempotency_key", "wheel-reward:" + grantId);
        assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'WHEEL_WON' and actor_id = ? "
                + "and payload::text like '%WALLET%'", Long.class, traveler.getId())).isEqualTo(1);
        assertThat(monitor.runAll()).containsEntry("INV-01", 0L).containsEntry("INV-03", 0L);
        var user = authentication(new UsernamePasswordAuthenticationToken(traveler.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
        mockMvc.perform(get("/me/rewards").with(user)).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].origin").value("WHEEL_GOLD"))
                .andExpect(jsonPath("$.content[0].type").value("WALLET"))
                .andExpect(jsonPath("$.content[0].amount").value(2.0))
                .andExpect(jsonPath("$.content[0].status").value("USED"));
        mockMvc.perform(get("/wallet/balance").with(user)).andExpect(status().isOk())
                .andExpect(jsonPath("$..type").value(org.hamcrest.Matchers.hasItem("WHEEL_REWARD")));
        String stored = jdbc.queryForObject("select response from reward_wheel_spins where id = ?", String.class,
                won.spinId());
        assertThat(stored).contains("\"reward\":{\"id\":\"" + grantId + "\",\"amount\":2.00,\"currency\":\"EUR\"}");
    }

    @Test
    @DisplayName("crédit en panne : le tour reste gagné, le rattrapage crédite une fois ; jamais un compte supprimé")
    void failedCreditIsRecovered() {
        UserEntity traveler = user();
        UserEntity deleted = user();
        delivered(user(), traveler);
        delivered(user(), deleted);
        whileRefusing("wallet_transactions", "type <> 'WHEEL_REWARD'", () -> {
            winWallet(deleted);
            return winWallet(traveler);
        });
        assertThat(only(traveler).getStatus()).isEqualTo(WheelSeriesStatus.WON);
        assertThat(balance(traveler)).isEqualByComparingTo("0");

        recovery.recoverMissedCredits();
        assertThat(credits(traveler)).as("délai de grâce").isZero();
        jdbc.update("update reward_grants set obtained_at = obtained_at - interval '20 minutes' where user_id in (?, ?)",
                traveler.getId(), deleted.getId());
        jdbc.update("update users set deleted_at = now() where id = ?", deleted.getId());
        recovery.recoverMissedCredits();
        recovery.recoverMissedCredits();

        assertThat(credits(traveler)).isEqualTo(1);
        assertThat(balance(traveler)).isEqualByComparingTo("2.00");
        assertThat(credits(deleted)).isZero();
    }

    @Test
    @DisplayName("compte supprimé avant le crédit : jamais crédité, même par l'écouteur")
    void deletedAccountIsNeverCredited() {
        UserEntity traveler = user();
        delivered(user(), traveler);
        UUID grantId = whileRefusing("wallet_transactions", "type <> 'WHEEL_REWARD'", () -> winWallet(traveler))
                .reward().id();
        jdbc.update("update users set deleted_at = now() where id = ?", traveler.getId());

        publish(new WheelWalletRewardWonEvent(grantId, traveler.getId(), new BigDecimal("2.00"), "EUR"));

        assertThat(credits(traveler)).isZero();
    }

    private void insertWallet(UserEntity owner, String currency, String balance) {
        walletService.credit(owner.getId(), currency, new BigDecimal(balance), WalletTransactionType.TOP_UP, null,
                "gold-it-" + UUID.randomUUID());
    }

    @Test
    @DisplayName("écouteur et rattrapage en même temps : un seul mouvement")
    void listenerAndRecoveryTogether() throws Exception {
        UserEntity traveler = user();
        insertWallet(traveler, "EUR", "1.00");
        delivered(user(), traveler);
        UUID grantId = whileRefusing("wallet_transactions", "type <> 'WHEEL_REWARD'", () -> winWallet(traveler))
                .reward().id();
        jdbc.update("update reward_grants set obtained_at = obtained_at - interval '20 minutes' where id = ?", grantId);

        List<Future<?>> calls = new TransactionTemplate(transactionManager).execute(tx -> {
            jdbc.update("update wallet_accounts set balance = balance where user_id = ?", traveler.getId());
            List<Future<?>> started = List.of(
                    async(() -> {
                        publish(new WheelWalletRewardWonEvent(grantId, traveler.getId(), new BigDecimal("2.00"), "EUR"));
                        return null;
                    }),
                    async(() -> {
                        recovery.recoverMissedCredits();
                        return null;
                    }));
            awaitBlocked(2);
            return started;
        });
        for (Future<?> call : calls) {
            call.get(30, TimeUnit.SECONDS);
        }

        assertThat(credits(traveler)).isEqualTo(1);
        assertThat(balance(traveler)).isEqualByComparingTo("3.00");
    }

    @Test
    @DisplayName("gagnant avec un portefeuille en francs CFA : il n'est pas touché, le gain va dans celui en euros")
    void winnerWithAnXofWallet() {
        UserEntity traveler = user();
        insertWallet(traveler, "XOF", "1000");
        delivered(user(), traveler);
        winWallet(traveler);
        assertThat(jdbc.queryForList("select currency || balance from wallet_accounts where user_id = ? "
                + "order by currency", String.class, traveler.getId())).containsExactly("EUR2.00", "XOF1000.00");
    }

    @Test
    @DisplayName("plafond mensuel des gains en solde : au-delà, il ne reste que les codes")
    void monthlyWalletCap() {
        gold(true, 1);
        UserEntity traveler = user();
        delivered(user(), traveler);
        delivered(user(), traveler);
        winWallet(traveler);

        assertThat(prizes(goldOf(traveler))).containsExactly("FEE_CODE80");
        roll = FIRST;
        assertThat(spin(traveler).prize().type()).isEqualTo("FEE_CODE");
    }

    // ── Budget ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("reste de 2 € : le lot à 5 € n'est ni dessiné, ni annoncé, ni tirable ; sa probabilité va à « perdu »")
    void lotLargerThanTheRest() throws Exception {
        UserEntity traveler = user();
        delivered(user(), traveler);
        leave("2.00");

        assertThat(prizes(goldOf(traveler))).containsExactly("2", "1", "FEE_CODE80");
        assertThat(goldOf(traveler).segments()).hasSize(10);
        WheelRulesResponse rules = states.rules(traveler.getFirebaseUid(), WheelKind.GOLD);
        assertThat(rules.odds()).extracting(WheelRulesResponse.Odd::probabilityBp)
                .containsExactly(800, 1500, 1500, 10_000 - 3_800);

        roll = 3_800; // gagnant si le lot à 5 € comptait encore
        assertThat(spin(traveler).won()).isFalse();
        roll = FIRST;
        assertThat(spin(traveler).prize().amount()).isEqualByComparingTo("2.00");
        delivered(user(), traveler);
        assertThat(prizes(goldOf(traveler))).as("budget épuisé").containsExactly("FEE_CODE80");
    }

    @Test
    @DisplayName("budget épuisé et aucun autre lot : roue fermée, chances gardées ; budget nul : aucune limite")
    void exhaustedThenUnlimited() throws Exception {
        gold(true, 2, List.of(wallet("5.00", 200)));
        UserEntity traveler = user();
        delivered(user(), traveler);
        leave("4.99");
        assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.CLOSED);
        assertRefused(traveler, "wheel-closed");
        assertThat(only(traveler).getChancesLeft()).isEqualTo(2);

        jdbc.update("update reward_settings set monthly_budget_eur = null");
        assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.READY);
        roll = FIRST;
        assertThat(spin(traveler).prize().amount()).isEqualByComparingTo("5.00");
    }

    @RepeatedTest(3)
    @DisplayName("deux tours simultanés, un seul lot à 5 € dans le budget : jamais dépassé, l'autre gagne le lot suivant")
    void twoSpinsNeverExceedTheBudget() throws Exception {
        gold(true, 2, List.of(wallet("5.00", 200), code80()));
        UserEntity one = user();
        UserEntity two = user();
        delivered(user(), one);
        delivered(user(), two);
        leave("5.00");
        roll = FIRST;

        List<Future<WheelSpinResponse>> calls = new TransactionTemplate(transactionManager).execute(tx -> {
            jdbc.update("update reward_settings set updated_at = updated_at");
            List<Future<WheelSpinResponse>> started = List.of(async(() -> spin(one)), async(() -> spin(two)));
            awaitBlocked(2);
            return started;
        });

        assertThat(List.of(calls.get(0).get(30, TimeUnit.SECONDS).prize().type(),
                calls.get(1).get(30, TimeUnit.SECONDS).prize().type())).containsExactlyInAnyOrder("WALLET", "FEE_CODE");
        assertThat(balance(one).add(balance(two))).isEqualByComparingTo("5.00");
        assertThat(spent()).isEqualByComparingTo(jdbc.queryForObject(
                "select monthly_budget_eur from reward_settings", BigDecimal.class));
    }

    @Test
    @DisplayName("colis en francs CFA : chances données, solde en euros ; les frais abandonnés par un code de roue, en "
            + "EUR ou en XOF, réduisent le reste, rendus si le code l'est")
    void currencies() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        UUID xof = bid(trip(traveler, "XOF", AnnouncementStatus.ACTIVE), sender, BidStatus.COMPLETED);
        confirmed(xof, sender, traveler);
        UUID eur = delivered(sender, traveler);
        assertThat(earned(traveler)).hasSize(2);
        jdbc.update("update users set commission_rate_override = 0.05 where id = ?", sender.getId());
        BigDecimal before = spent();
        jdbc.update("update reward_settings set monthly_budget_eur = ?", before.add(new BigDecimal("17.00")));

        // 131 200 XOF x (5 % - 1 %) = 8 €, et 200 € x (5 % - 1 %) = 8 €.
        redeem(xof, sender, PromoCodeOrigin.WHEEL);
        PromoRedemptionEntity second = redeem(eur, sender, PromoCodeOrigin.WHEEL_GOLD);

        assertThat(spent()).isEqualByComparingTo(before.add(new BigDecimal("16.00")));
        assertThat(prizes(goldOf(traveler))).containsExactly("1", "FEE_CODE80");
        second.setReleasedAt(java.time.OffsetDateTime.now(ZoneOffset.UTC));
        second.setReleaseReason("BID_CANCELLED");
        redemptions.saveAndFlush(second);
        assertThat(prizes(goldOf(traveler))).containsExactly("5", "2", "1", "FEE_CODE80");

        winWallet(traveler);
        assertThat(jdbc.queryForList("select currency from wallet_transactions where user_id = ?", String.class,
                traveler.getId())).containsExactly("EUR");
        assertThat(spent()).isEqualByComparingTo(before.add(new BigDecimal("10.00")));
    }

    @Test
    @DisplayName("taux de change absent : dépense inconnue, aucun lot en solde tant qu'un budget est réglé ; sans "
            + "budget, aucune limite ; les statistiques répondent toujours")
    void unknownSpendingClosesTheWallet() throws Exception {
        UserEntity sender = user();
        UserEntity traveler = user();
        delivered(sender, traveler);
        UUID bidId = bid(trip(traveler, "XAF", AnnouncementStatus.ACTIVE), sender, BidStatus.COMPLETED);
        BigDecimal rate = jdbc.queryForObject("select units_per_eur from exchange_rates where currency = 'XAF'",
                BigDecimal.class);
        PromoRedemptionEntity used = redeem(bidId, sender, PromoCodeOrigin.WHEEL);
        jdbc.update("delete from exchange_rates where currency = 'XAF'");
        caches.getCache("exchange-rates").clear();
        try {
            leave("1000.00");
            assertThat(prizes(goldOf(traveler))).containsExactly("FEE_CODE80");
            roll = FIRST;
            assertThat(spin(traveler).prize().type()).isEqualTo("FEE_CODE");
            gold(false, 2);
            assertThat(config.offersWallet()).isFalse();
            gold(true, 2);
            assertThat(config.offersWallet()).isTrue();
            budgetAlerts.run();
            budgetAlerts.run();
            assertThat(jdbc.queryForList("select detail from admin_alerts where type like 'reward-spending-unknown-%'",
                    String.class)).singleElement().asString().contains("solde");
            jdbc.update("update reward_settings set monthly_budget_eur = null");
            delivered(sender, traveler);
            assertThat(prizes(goldOf(traveler))).containsExactly("5", "2", "1", "FEE_CODE80");
        } finally {
            jdbc.update("insert into exchange_rates (currency, units_per_eur) values ('XAF', ?)", rate);
            caches.getCache("exchange-rates").clear();
            used.setReleasedAt(java.time.OffsetDateTime.now(ZoneOffset.UTC));
            used.setReleaseReason("BID_CANCELLED");
            redemptions.saveAndFlush(used);
        }
    }

    private PromoRedemptionEntity redeem(UUID bidId, UserEntity sender, PromoCodeOrigin origin) {
        PromoCodeEntity promo = promoService.createPersonalCode(sender.getId(), "ROUE-AWA",
                PromoDiscount.commissionPercent(new BigDecimal("0.80")),
                LocalDateTime.now(ZoneOffset.UTC).plus(Duration.ofDays(30)), origin);
        PromoRedemptionEntity r = new PromoRedemptionEntity();
        r.setPromoCodeId(promo.getId());
        r.setUserId(sender.getId());
        r.setBidId(bidId);
        r.setAppliedRate(new BigDecimal("0.010000"));
        r.setRedeemedAt(LocalDateTime.now(ZoneOffset.UTC));
        return redemptions.saveAndFlush(r);
    }
}
