package com.yadony.api.referral;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoDiscountKind;
import com.yadony.api.promo.PromoService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ReferralService — unit tests")
class ReferralServiceTest {

    @Mock private ReferralCodeRepository referralCodeRepository;
    @Mock private ReferralInvitationRepository referralInvitationRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private com.yadony.api.voucher.CommissionVoucherService voucherService;
    @Mock private PromoService promoService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private com.yadony.api.common.CommissionRateResolver commissionRateResolver;

    private ReferralConfig config;
    /** Conditions en vigueur, modifiables par un test : le service les relit à chaque appel. */
    private final java.util.concurrent.atomic.AtomicReference<com.yadony.api.common.rewards.ReferralTerms> terms =
            new java.util.concurrent.atomic.AtomicReference<>(new com.yadony.api.common.rewards.ReferralTerms(
                    new java.math.BigDecimal("5.00"), "EUR", PromoDiscountKind.PRICE_PERCENT, 5,
                    PromoDiscountKind.PRICE_PERCENT, 5, 6, 50));

    private ReferralService referralService;

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID REFERRER_ID = UUID.randomUUID();
    private static final String FIREBASE_UID = "uid-referral-test-001";
    private static final String REFERRER_UID = "uid-referral-referrer-001";
    private static final String CODE = "JEAN1234";

    @BeforeEach
    void setUp() {
        config = new ReferralConfig();
        config.setCodeRegenerationCooldownDays(30);
        com.yadony.api.voucher.VoucherConfig voucherConfig = new com.yadony.api.voucher.VoucherConfig();
        voucherConfig.setFactor(new java.math.BigDecimal("0.50"));
        referralService = new ReferralService(
                referralCodeRepository, referralInvitationRepository,
                userRepository, auditService, config, terms::get, voucherService, voucherConfig,
                promoService, eventPublisher, commissionRateResolver);
        lenient().when(commissionRateResolver.globalRate()).thenReturn(new java.math.BigDecimal("0.05"));
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static void setId(Object entity, UUID id) {
        try {
            Class<?> c = entity.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("id");
                    f.setAccessible(true);
                    f.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private UserEntity userWithName(UUID id, String uid, String firstName, String lastName) {
        UserEntity u = new UserEntity();
        setId(u, id);
        u.setFirebaseUid(uid);
        u.setFirstName(firstName);
        u.setLastName(lastName);
        return u;
    }

    private ReferralCodeEntity codeEntity(UUID userId, String code) {
        ReferralCodeEntity e = new ReferralCodeEntity();
        e.setUserId(userId);
        e.setCode(code);
        return e;
    }

    // ── 1. generateCode_createsUniqueCode ─────────────────────────────────────

    @Test
    @DisplayName("generateCode_createsUniqueCode — code is saved with correct prefix")
    void generateCode_createsUniqueCode() {
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.existsByCode(anyString())).thenReturn(false);
        when(referralCodeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ReferralCodeEntity result = referralService.generateCodeForUser(USER_ID);

        ArgumentCaptor<ReferralCodeEntity> captor = ArgumentCaptor.forClass(ReferralCodeEntity.class);
        verify(referralCodeRepository).save(captor.capture());
        ReferralCodeEntity saved = captor.getValue();

        assertThat(saved.getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getCode()).startsWith("JEAN");
        assertThat(saved.getCode()).hasSize(8); // 4 prefix + 4 digits
    }

    // ── 2. generateCode_retryOnDuplicate ─────────────────────────────────────

    @Test
    @DisplayName("generateCode_retryOnDuplicate — retries until unique code found")
    void generateCode_retryOnDuplicate() {
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        // First 3 attempts are duplicates, 4th is unique
        when(referralCodeRepository.existsByCode(anyString()))
                .thenReturn(true).thenReturn(true).thenReturn(true).thenReturn(false);
        when(referralCodeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        referralService.generateCodeForUser(USER_ID);

        // save should have been called exactly once with the unique code
        verify(referralCodeRepository, times(1)).save(any());
        verify(referralCodeRepository, atLeast(4)).existsByCode(anyString());
    }

    @Test
    @DisplayName("getMyReferral_feeMode — le champ historique porte l'équivalent en % du prix, le vrai pourcentage va dans le champ dédié")
    void getMyReferral_feeMode() {
        terms.set(new com.yadony.api.common.rewards.ReferralTerms(new java.math.BigDecimal("5.00"), "EUR",
                PromoDiscountKind.COMMISSION_PERCENT, 80, PromoDiscountKind.COMMISSION_PERCENT, 100, 6, 30));
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.of(codeEntity(USER_ID, "JEAN9999")));
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of());

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        // 80 × 0,05 / 1,05 = 3,8 : arrondi vers le bas, jamais plus que la réalité.
        assertThat(response.rewardDiscountPercent()).isEqualTo(3);
        assertThat(response.rewardFeeDiscountPercent()).isEqualTo(80);
        assertThat(response.welcomeFeeDiscountPercent()).isEqualTo(100);
        assertThat(response.maxRewardedReferees()).isEqualTo(30);
        // Filleul à 100 % des frais : 100 × 0,05 / 1,05 = 4,76, arrondi vers le bas.
        assertThat(response.welcomeDiscountPercent()).isEqualTo(4);
        assertThat(response.codeValidityMonths()).isEqualTo(6);
    }

    @Test
    @DisplayName("getMyReferral_priceMode — barème courant (10 % du prix, 2 mois) : pourcentage tel quel et validité du barème")
    void getMyReferral_priceMode_exposesCurrentScale() {
        terms.set(new com.yadony.api.common.rewards.ReferralTerms(new java.math.BigDecimal("5.00"), "EUR",
                PromoDiscountKind.PRICE_PERCENT, 10, PromoDiscountKind.PRICE_PERCENT, 8, 2, 50));
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.of(codeEntity(USER_ID, "JEAN9999")));
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of());

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        assertThat(response.rewardDiscountPercent()).isEqualTo(10);
        assertThat(response.welcomeDiscountPercent()).isEqualTo(8);
        assertThat(response.codeValidityMonths()).isEqualTo(2);
    }

    @Test
    @DisplayName("getMyReferral_mixedKinds — le code du parrain en prix, celui du filleul en frais : chacun son sens")
    void getMyReferral_mixedKinds() {
        terms.set(new com.yadony.api.common.rewards.ReferralTerms(new java.math.BigDecimal("5.00"), "EUR",
                PromoDiscountKind.PRICE_PERCENT, 7, PromoDiscountKind.COMMISSION_PERCENT, 100, 6, 50));
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.of(codeEntity(USER_ID, "JEAN9999")));
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of());

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        assertThat(response.rewardDiscountPercent()).isEqualTo(7);
        assertThat(response.rewardFeeDiscountPercent()).isNull();
        assertThat(response.welcomeFeeDiscountPercent()).isEqualTo(100);
    }

    // ── 3. getMyReferral_createsCodeIfAbsent ─────────────────────────────────

    @Test
    @DisplayName("getMyReferral_createsCodeIfAbsent — lazily generates code and returns stats")
    void getMyReferral_createsCodeIfAbsent() {
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());
        when(referralCodeRepository.existsByCode(anyString())).thenReturn(false);
        ReferralCodeEntity generated = codeEntity(USER_ID, "JEAN9999");
        when(referralCodeRepository.save(any())).thenReturn(generated);
        when(referralInvitationRepository.countByReferrerUserId(USER_ID)).thenReturn(3L);
        when(referralInvitationRepository.countByReferrerUserIdAndRefereeUserIdIsNotNull(USER_ID)).thenReturn(3L);
        when(referralInvitationRepository.countByReferrerUserIdAndStatusIn(eq(USER_ID), any())).thenReturn(2L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.CHOSEN)).thenReturn(1L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.AVAILABLE)).thenReturn(1L);
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of());
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(false);

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        assertThat(response.code()).isEqualTo("JEAN9999");
        assertThat(response.shareUrl()).isEqualTo("https://yadony.com/r/JEAN9999");
        // Compteurs cumulatifs : les 3 invités sont inscrits, 2 ont envoyé un premier
        // colis, dont 1 récompense choisie et 1 en attente de choix.
        assertThat(response.totalInvited()).isEqualTo(3);
        assertThat(response.signedUp()).isEqualTo(3);
        assertThat(response.firstDelivery()).isEqualTo(2);
        assertThat(response.rewarded()).isEqualTo(1);
        assertThat(response.pendingRewardCount()).isEqualTo(1);
        assertThat(response.rewardWalletAmount()).isEqualByComparingTo("5.00");
        assertThat(response.rewardWalletCurrency()).isEqualTo("EUR");
        assertThat(response.rewardDiscountPercent()).isEqualTo(5);
        // Mode prix : rien de nouveau n'est annoncé, le contrat reste celui d'avant.
        assertThat(response.rewardFeeDiscountPercent()).isNull();
        assertThat(response.welcomeFeeDiscountPercent()).isNull();
        assertThat(response.maxRewardedReferees()).isEqualTo(50);
        assertThat(response.activeVoucherCount()).isZero();
        // Le facteur reste annoncé même sans bon actif : c'est le barème courant.
        assertThat(response.voucherFactor()).isEqualByComparingTo("0.50");
        assertThat(response.hasBeenReferred()).isFalse();
    }

    @Test
    @DisplayName("getMyReferral_reportsActiveVoucher — count/expiry from the voucher, factor from the current barème")
    void getMyReferral_reportsActiveVoucher() {
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        ReferralCodeEntity code = codeEntity(USER_ID, "JEAN9999");
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.of(code));
        when(referralInvitationRepository.countByReferrerUserId(USER_ID)).thenReturn(1L);
        when(referralInvitationRepository.countByReferrerUserIdAndRefereeUserIdIsNotNull(USER_ID)).thenReturn(1L);
        when(referralInvitationRepository.countByReferrerUserIdAndStatusIn(eq(USER_ID), any())).thenReturn(1L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.CHOSEN)).thenReturn(1L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.AVAILABLE)).thenReturn(0L);
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(false);
        // Le bon a été octroyé sous un ancien barème (0.30) : la réponse doit annoncer
        // le barème COURANT (0.50, celui de VoucherConfig dans setUp), pas celui figé
        // sur ce bon précis — c'est la promesse pour le PROCHAIN parrainage.
        com.yadony.api.voucher.CommissionVoucherEntity voucher =
                mock(com.yadony.api.voucher.CommissionVoucherEntity.class);
        java.time.LocalDateTime expiresAt = java.time.LocalDateTime.now().plusMonths(5);
        lenient().when(voucher.getFactor()).thenReturn(new java.math.BigDecimal("0.30"));
        lenient().when(voucher.getExpiresAt()).thenReturn(expiresAt);
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of(voucher));

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        assertThat(response.activeVoucherCount()).isEqualTo(1);
        assertThat(response.voucherFactor()).isEqualByComparingTo("0.50");
        assertThat(response.nextVoucherExpiresAt()).isEqualTo(expiresAt);
    }

    @Test
    @DisplayName("getMyReferral_hasBeenReferred_true — hasBeenReferred is true when user has any invitation as referee")
    void getMyReferral_hasBeenReferred_true() {
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        ReferralCodeEntity code = codeEntity(USER_ID, "ALID1234");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByUserId(USER_ID)).thenReturn(Optional.of(code));
        when(referralInvitationRepository.countByReferrerUserId(USER_ID)).thenReturn(0L);
        when(referralInvitationRepository.countByReferrerUserIdAndRefereeUserIdIsNotNull(USER_ID)).thenReturn(0L);
        when(referralInvitationRepository.countByReferrerUserIdAndStatusIn(eq(USER_ID), any())).thenReturn(0L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.CHOSEN)).thenReturn(0L);
        when(referralInvitationRepository.countByReferrerUserIdAndRewardStatus(USER_ID, ReferralRewardStatus.AVAILABLE)).thenReturn(0L);
        when(voucherService.listActive(USER_ID)).thenReturn(java.util.List.of());
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(true);

        MyReferralResponse response = referralService.getMyReferral(FIREBASE_UID);

        assertThat(response.hasBeenReferred()).isTrue();
    }

    // ── 4. redeemCode_success ─────────────────────────────────────────────────

    @Test
    @DisplayName("redeemCode_success — creates SIGNED_UP invitation")
    void redeemCode_success() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        ReferralCodeEntity codeEntity = codeEntity(REFERRER_ID, CODE);

        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(false);
        when(referralInvitationRepository.save(any())).thenAnswer(inv -> {
            ReferralInvitationEntity e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
        stubWelcomeCode("ALI05");

        referralService.redeemCode(FIREBASE_UID, CODE);

        // Le filleul est verrouillé AVANT le test « déjà parrainé » : deux saisies simultanées
        // ne créent plus deux invitations.
        var order = inOrder(userRepository, referralInvitationRepository);
        order.verify(userRepository).lockForUpdate(USER_ID);
        order.verify(referralInvitationRepository).existsByRefereeUserId(USER_ID);

        ArgumentCaptor<ReferralInvitationEntity> captor =
                ArgumentCaptor.forClass(ReferralInvitationEntity.class);
        verify(referralInvitationRepository).save(captor.capture());
        ReferralInvitationEntity saved = captor.getValue();

        assertThat(saved.getReferrerUserId()).isEqualTo(REFERRER_ID);
        assertThat(saved.getRefereeUserId()).isEqualTo(USER_ID);
        assertThat(saved.getStatus()).isEqualTo("SIGNED_UP");
        assertThat(saved.getCodeUsed()).isEqualTo(CODE);
    }

    private com.yadony.api.promo.PromoCodeEntity stubWelcomeCode(String code) {
        com.yadony.api.promo.PromoCodeEntity promo = new com.yadony.api.promo.PromoCodeEntity();
        setId(promo, UUID.randomUUID());
        promo.setCode(code);
        when(promoService.createReferralWelcomeCode(any(), any(), any(), any())).thenReturn(promo);
        return promo;
    }

    @Test
    @DisplayName("redeem_createsWelcomeCodeAndLinksInvitation — code 5 % / 6 mois lié à l'invitation")
    void redeem_createsWelcomeCodeAndLinksInvitation() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Amina", "Diallo");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity(REFERRER_ID, CODE)));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(false);
        when(referralInvitationRepository.save(any())).thenAnswer(inv -> {
            ReferralInvitationEntity e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
        var promo = stubWelcomeCode("AMINA05");

        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);
        referralService.redeemCode(FIREBASE_UID, CODE);

        ArgumentCaptor<PromoDiscount> percent = ArgumentCaptor.forClass(PromoDiscount.class);
        ArgumentCaptor<LocalDateTime> validTo = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(promoService).createReferralWelcomeCode(eq(USER_ID), eq("Amina"), percent.capture(),
                validTo.capture());
        assertThat(percent.getValue().kind()).isEqualTo(PromoDiscountKind.PRICE_PERCENT);
        assertThat(percent.getValue().value()).isEqualByComparingTo("0.05");
        assertThat(validTo.getValue()).isAfter(before.plusMonths(6).minusMinutes(1))
                .isBefore(LocalDateTime.now(ZoneOffset.UTC).plusMonths(6).plusMinutes(1));

        ArgumentCaptor<ReferralInvitationEntity> inv = ArgumentCaptor.forClass(ReferralInvitationEntity.class);
        verify(referralInvitationRepository, atLeastOnce()).save(inv.capture());
        assertThat(inv.getValue().getWelcomePromoCodeId()).isEqualTo(promo.getId());
    }

    @Test
    @DisplayName("redeem_welcomeCodeFollowsCurrentTerms — 100 % des frais, 3 mois : relus à chaque saisie")
    void redeem_welcomeCodeFollowsCurrentTerms() {
        terms.set(new com.yadony.api.common.rewards.ReferralTerms(new java.math.BigDecimal("5.00"), "EUR",
                PromoDiscountKind.COMMISSION_PERCENT, 80, PromoDiscountKind.COMMISSION_PERCENT, 100, 3, 50));
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Amina", "Diallo");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity(REFERRER_ID, CODE)));
        when(referralInvitationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        stubWelcomeCode("AMINA100");

        referralService.redeemCode(FIREBASE_UID, CODE);

        ArgumentCaptor<PromoDiscount> discount = ArgumentCaptor.forClass(PromoDiscount.class);
        ArgumentCaptor<LocalDateTime> validTo = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(promoService).createReferralWelcomeCode(eq(USER_ID), eq("Amina"), discount.capture(), validTo.capture());
        assertThat(discount.getValue().kind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);
        assertThat(discount.getValue().value()).isEqualByComparingTo("1.00");
        assertThat(validTo.getValue()).isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMonths(3).minusMinutes(1))
                .isBefore(LocalDateTime.now(ZoneOffset.UTC).plusMonths(3).plusMinutes(1));
        // La notification doit dire la même chose que le code créé.
        ArgumentCaptor<Object> evt = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(evt.capture());
        var welcome = (com.yadony.api.referral.events.ReferralWelcomeCodeCreatedEvent) evt.getValue();
        assertThat(welcome.discountKind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);
        assertThat(welcome.discountPercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("redeem_publishesWelcomeEventWithReferrerFirstName")
    void redeem_publishesWelcomeEventWithReferrerFirstName() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Amina", "Diallo");
        UserEntity referrer = userWithName(REFERRER_ID, REFERRER_UID, "Jean", "Dupont");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(userRepository.findById(REFERRER_ID)).thenReturn(Optional.of(referrer));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity(REFERRER_ID, CODE)));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(false);
        when(referralInvitationRepository.save(any())).thenAnswer(inv -> {
            ReferralInvitationEntity e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
        stubWelcomeCode("AMINA05");

        referralService.redeemCode(FIREBASE_UID, CODE);

        ArgumentCaptor<Object> evt = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(evt.capture());
        assertThat(evt.getValue()).isEqualTo(new com.yadony.api.referral.events.ReferralWelcomeCodeCreatedEvent(
                USER_ID, REFERRER_ID, "Jean", "AMINA05", PromoDiscountKind.PRICE_PERCENT, 5));
    }

    @Test
    @DisplayName("redeem_unknownReferrerName_publishesEventWithNullName")
    void redeem_unknownReferrerName_publishesEventWithNullName() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Amina", "Diallo");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(userRepository.findById(REFERRER_ID)).thenReturn(Optional.empty());
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity(REFERRER_ID, CODE)));
        when(referralInvitationRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        stubWelcomeCode("AMINA05");

        referralService.redeemCode(FIREBASE_UID, CODE);

        ArgumentCaptor<Object> evt = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(evt.capture());
        assertThat(((com.yadony.api.referral.events.ReferralWelcomeCodeCreatedEvent) evt.getValue())
                .referrerFirstName()).isNull();
    }

    @Test
    @DisplayName("redeem_rejected_createsNoCode — 404, 409 auto-parrainage, 409 déjà parrainé")
    void redeem_rejected_createsNoCode() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));

        // 404 : code inconnu
        when(referralCodeRepository.findByCode("INCONNU")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, "INCONNU"))
                .isInstanceOf(YadonyBusinessException.class);

        // 409 : auto-parrainage
        when(referralCodeRepository.findByCode("MIEN")).thenReturn(Optional.of(codeEntity(USER_ID, "MIEN")));
        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, "MIEN"))
                .isInstanceOf(YadonyBusinessException.class);

        // 409 : déjà parrainé
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity(REFERRER_ID, CODE)));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(true);
        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, CODE))
                .isInstanceOf(YadonyBusinessException.class);

        verify(promoService, never()).createReferralWelcomeCode(any(), any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any(Object.class));
        verify(referralInvitationRepository, never()).save(any());
    }

    // ── 5. redeemCode_selfReferral_throws409 ─────────────────────────────────

    @Test
    @DisplayName("redeemCode_selfReferral_throws409 — cannot use own code")
    void redeemCode_selfReferral_throws409() {
        // The referee and the code owner are the same user
        UserEntity user = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        ReferralCodeEntity ownCode = codeEntity(USER_ID, CODE); // same USER_ID

        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(ownCode));

        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, CODE))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(ex -> {
                    YadonyBusinessException dbe = (YadonyBusinessException) ex;
                    assertThat(dbe.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(dbe.getErrorCode()).isEqualTo("self-referral");
                });
    }

    // ── 6. redeemCode_alreadyReferred_throws409 ───────────────────────────────

    @Test
    @DisplayName("redeemCode_alreadyReferred_throws409 — user already referred (invitation past SIGNED_UP)")
    void redeemCode_alreadyReferred_throws409() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        ReferralCodeEntity codeEntity = codeEntity(REFERRER_ID, CODE);

        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(true);

        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, CODE))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(ex -> {
                    YadonyBusinessException dbe = (YadonyBusinessException) ex;
                    assertThat(dbe.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(dbe.getErrorCode()).isEqualTo("already-referred");
                });
    }

    // ── 7. redeemCode_alreadySignedUp_throws409 ───────────────────────────────

    @Test
    @DisplayName("redeemCode_alreadySignedUp_throws409 — user already has SIGNED_UP invitation")
    void redeemCode_alreadySignedUp_throws409() {
        UserEntity referee = userWithName(USER_ID, FIREBASE_UID, "Ali", "Diallo");
        ReferralCodeEntity codeEntity = codeEntity(REFERRER_ID, CODE);

        when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(referee));
        when(referralCodeRepository.findByCode(CODE)).thenReturn(Optional.of(codeEntity));
        when(referralInvitationRepository.existsByRefereeUserId(USER_ID)).thenReturn(true);

        assertThatThrownBy(() -> referralService.redeemCode(FIREBASE_UID, CODE))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(ex -> {
                    YadonyBusinessException dbe = (YadonyBusinessException) ex;
                    assertThat(dbe.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(dbe.getErrorCode()).isEqualTo("already-referred");
                });
    }

}
