package com.yadony.api.referral;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.promo.PromoDiscountKind;
import com.yadony.api.rewards.RewardSettingsEntity;
import com.yadony.api.rewards.RewardSettingsRepository;
import org.springframework.cache.CacheManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DisplayName("ReferralController — integration tests")
class ReferralControllerIntegrationTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired ReferralCodeRepository referralCodeRepository;
    @Autowired ReferralInvitationRepository referralInvitationRepository;
    @Autowired RewardSettingsRepository rewardSettingsRepository;
    @Autowired CacheManager cacheManager;
    @Autowired CommissionRateResolver commissionRateResolver;

    private static final String FIREBASE_UID_SENDER   = "uid-ref-it-sender-001";
    private static final String FIREBASE_UID_REFERRER = "uid-ref-it-referrer-001";

    @BeforeEach
    void setUp() {
        referralInvitationRepository.deleteAll();
        referralCodeRepository.deleteAll();
        userRepository.deleteAll();

        // Seed sender user
        UserEntity sender = new UserEntity();
        sender.setFirebaseUid(FIREBASE_UID_SENDER);
        sender.setFirstName("Ali");
        sender.setLastName("Diallo");
        sender.setStatus(UserStatus.ACTIVE);
        sender.setKycStatus(KycStatus.NOT_STARTED);
        sender.setRoles(Set.of(Role.SENDER));
        userRepository.save(sender);

        // Seed referrer user with a pre-generated code
        UserEntity referrer = new UserEntity();
        referrer.setFirebaseUid(FIREBASE_UID_REFERRER);
        referrer.setFirstName("Jean");
        referrer.setLastName("Dupont");
        referrer.setStatus(UserStatus.ACTIVE);
        referrer.setKycStatus(KycStatus.NOT_STARTED);
        referrer.setRoles(Set.of(Role.SENDER));
        // Save and flush to get the generated UUID
        UserEntity savedReferrer = userRepository.saveAndFlush(referrer);

        ReferralCodeEntity code = new ReferralCodeEntity();
        code.setUserId(savedReferrer.getId());
        code.setCode("JEAN1234");
        referralCodeRepository.save(code);
    }

    /** La ligne de réglages est partagée entre les tests du contexte : on la remet aux valeurs de départ. */
    @AfterEach
    void resetRewardSettings() {
        settings(false, 5, 5);
    }

    /**
     * Écrit la ligne de réglages directement : le verrou {@code FOR NO KEY UPDATE} du service n'existe pas
     * sur H2 (il est couvert sur PostgreSQL par RewardSettingsPostgresIT). Le cache des conditions est vidé.
     */
    private void settings(boolean feeMode, int discountPercent, int welcomePercent) {
        RewardSettingsEntity row = rewardSettingsRepository.findById(RewardSettingsEntity.SINGLETON_ID)
                .orElseGet(RewardSettingsEntity::defaults);
        row.setDiscountPercent(discountPercent);
        row.setWelcomePercent(welcomePercent);
        row.setFeeDiscountEnabled(feeMode);
        rewardSettingsRepository.saveAndFlush(row);
        cacheManager.getCache("reward-settings").clear();
    }

    private UUID idOf(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid).orElseThrow().getId();
    }

    /** Invitation du parrain « Jean » vers le filleul « Ali », avec les conditions figées passées. */
    private void invitation(ReferralRewardStatus rewardStatus, PromoDiscountKind frozenKind, Integer frozenPercent) {
        ReferralInvitationEntity inv = new ReferralInvitationEntity();
        inv.setReferrerUserId(idOf(FIREBASE_UID_REFERRER));
        inv.setRefereeUserId(idOf(FIREBASE_UID_SENDER));
        inv.setStatus("FIRST_DELIVERY");
        inv.setRewardStatus(rewardStatus);
        if (rewardStatus == ReferralRewardStatus.AVAILABLE) {
            inv.setRewardAvailableAt(LocalDateTime.now());
        }
        if (frozenKind != null) {
            inv.setRewardWalletAmount(new BigDecimal("5.00"));
            inv.setRewardDiscountKind(frozenKind);
            inv.setRewardDiscountPercent(frozenPercent);
            inv.setRewardValidityMonths(6);
        }
        referralInvitationRepository.saveAndFlush(inv);
    }

    private UsernamePasswordAuthenticationToken asSender(String uid) {
        return new UsernamePasswordAuthenticationToken(
                uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER")));
    }

    // ── 1. getMyReferral_anonymous_returns401 ─────────────────────────────────

    @Test
    @DisplayName("GET /me/referral — anonymous → 401")
    void getMyReferral_anonymous_returns401() throws Exception {
        mockMvc.perform(get("/me/referral"))
                .andExpect(status().isUnauthorized());
    }

    // ── 2. getMyReferral_asSender_returns200 ─────────────────────────────────

    @Test
    @DisplayName("GET /me/referral — authenticated sender → 200 with code")
    void getMyReferral_asSender_returns200() throws Exception {
        mockMvc.perform(get("/me/referral")
                .with(authentication(asSender(FIREBASE_UID_SENDER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").exists())
                .andExpect(jsonPath("$.shareUrl").exists())
                .andExpect(jsonPath("$.totalInvited").value(0))
                .andExpect(jsonPath("$.signedUp").value(0))
                .andExpect(jsonPath("$.rewarded").value(0));
    }

    // ── 3. redeemCode_missingCode_returns422 ─────────────────────────────────
    // GlobalExceptionHandler returns 422 (UNPROCESSABLE_ENTITY) for @NotBlank violations.

    @Test
    @DisplayName("POST /referral/redeem — blank code → 422 Unprocessable Entity")
    void redeemCode_missingCode_returns422() throws Exception {
        String body = objectMapper.writeValueAsString(new RedeemCodeRequest(""));
        mockMvc.perform(post("/referral/redeem")
                .with(authentication(asSender(FIREBASE_UID_SENDER)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .andExpect(status().isUnprocessableEntity());
    }

    // ── 4. redeemCode_asSender_returns204 ────────────────────────────────────

    @Test
    @DisplayName("POST /referral/redeem — valid code → 204 No Content")
    void redeemCode_asSender_returns204() throws Exception {
        String body = objectMapper.writeValueAsString(new RedeemCodeRequest("JEAN1234"));
        mockMvc.perform(post("/referral/redeem")
                .with(authentication(asSender(FIREBASE_UID_SENDER)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .andExpect(status().isNoContent());
    }

    // ── 5. regenerate_asSender_returns200 ────────────────────────────────────
    // The sender has no existing code yet, so regenerate will create one (no cooldown applies).

    @Test
    @DisplayName("POST /me/referral/regenerate — sender with no prior code → 200 with new code")
    void regenerate_asSender_returns200() throws Exception {
        // The SENDER user has no code yet in setUp — regenerate creates one fresh (no cooldown)
        mockMvc.perform(post("/me/referral/regenerate")
                .with(authentication(asSender(FIREBASE_UID_SENDER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").exists())
                .andExpect(jsonPath("$.shareUrl").exists());
    }

    // ── 6. regenerate_withinCooldown_returns429 ───────────────────────────────

    @Test
    @DisplayName("POST /me/referral/regenerate — within cooldown → 429 Too Many Requests")
    void regenerate_withinCooldown_returns429() throws Exception {
        // REFERRER already has a code created in setUp — cooldown applies
        mockMvc.perform(post("/me/referral/regenerate")
                .with(authentication(asSender(FIREBASE_UID_REFERRER))))
                .andExpect(status().isTooManyRequests());
    }

    // ── 7. Remise sur les frais : contrat pour l'app ─────────────────────────

    @Test
    @DisplayName("GET /me/referral — mode frais : le champ historique reste honnête (équivalent en % du prix)")
    void myReferral_feeMode_keepsLegacyFieldHonest() throws Exception {
        settings(true, 80, 60);

        // Taux global du profil de test : 12 %. 80 % des frais = 80 × 0,12 / 1,12 = 8,57 % du prix, arrondi à 8.
        org.assertj.core.api.Assertions.assertThat(commissionRateResolver.globalRate()).isEqualByComparingTo("0.12");
        mockMvc.perform(get("/me/referral").with(authentication(asSender(FIREBASE_UID_SENDER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rewardFeeDiscountPercent").value(80))
                .andExpect(jsonPath("$.rewardDiscountPercent").value(8))
                .andExpect(jsonPath("$.welcomeFeeDiscountPercent").value(60))
                // 60 × 0,12 / 1,12 = 6,43 arrondi à 6.
                .andExpect(jsonPath("$.welcomeDiscountPercent").value(6))
                .andExpect(jsonPath("$.codeValidityMonths").value(6))
                .andExpect(jsonPath("$.maxRewardedReferees").value(50));
    }

    @Test
    @DisplayName("GET /me/referral — mode prix : contrat inchangé, aucun champ de frais")
    void myReferral_priceMode_unchanged() throws Exception {
        mockMvc.perform(get("/me/referral").with(authentication(asSender(FIREBASE_UID_SENDER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rewardDiscountPercent").value(5))
                .andExpect(jsonPath("$.rewardFeeDiscountPercent").doesNotExist())
                .andExpect(jsonPath("$.welcomeFeeDiscountPercent").doesNotExist())
                .andExpect(jsonPath("$.welcomeDiscountPercent").value(5))
                .andExpect(jsonPath("$.codeValidityMonths").value(6))
                .andExpect(jsonPath("$.maxRewardedReferees").value(50));
    }

    @Test
    @DisplayName("GET /me/referral/referees — CAPPED rendu NONE pour les anciennes apps, avec capped = true")
    void referees_capped_isRenderedAsNoneWithCappedFlag() throws Exception {
        invitation(ReferralRewardStatus.CAPPED, null, null);

        mockMvc.perform(get("/me/referral/referees").with(authentication(asSender(FIREBASE_UID_REFERRER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].rewardStatus").value("NONE"))
                .andExpect(jsonPath("$.content[0].capped").value(true))
                .andExpect(jsonPath("$.content[0].offeredFeeDiscountPercent").doesNotExist())
                .andExpect(jsonPath("$.content[0].offeredDiscountPercent").doesNotExist())
                .andExpect(jsonPath("$.content[0].offeredValidityMonths").doesNotExist())
                .andExpect(jsonPath("$.content[0].offeredWalletAmount").doesNotExist());
    }

    @Test
    @DisplayName("GET /me/referral/referees — récompense AVAILABLE : valeurs figées proposées, capped = false")
    void referees_available_exposesFrozenOffer() throws Exception {
        invitation(ReferralRewardStatus.AVAILABLE, PromoDiscountKind.COMMISSION_PERCENT, 80);

        mockMvc.perform(get("/me/referral/referees").with(authentication(asSender(FIREBASE_UID_REFERRER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].rewardStatus").value("AVAILABLE"))
                .andExpect(jsonPath("$.content[0].capped").value(false))
                .andExpect(jsonPath("$.content[0].offeredFeeDiscountPercent").value(80))
                // 80 × 0,12 / 1,12 = 8,57 arrondi à 8 (taux global du profil de test).
                .andExpect(jsonPath("$.content[0].offeredDiscountPercent").value(8))
                .andExpect(jsonPath("$.content[0].offeredValidityMonths").value(6))
                .andExpect(jsonPath("$.content[0].offeredWalletAmount").value(5.0));
    }

    @Test
    @DisplayName("GET /me/referral/referees — récompense AVAILABLE en mode prix : pas de pourcentage de frais")
    void referees_available_priceMode_hasNoFeePercent() throws Exception {
        invitation(ReferralRewardStatus.AVAILABLE, PromoDiscountKind.PRICE_PERCENT, 5);

        mockMvc.perform(get("/me/referral/referees").with(authentication(asSender(FIREBASE_UID_REFERRER))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].offeredFeeDiscountPercent").doesNotExist())
                .andExpect(jsonPath("$.content[0].offeredDiscountPercent").value(5))
                .andExpect(jsonPath("$.content[0].offeredValidityMonths").value(6))
                .andExpect(jsonPath("$.content[0].offeredWalletAmount").value(5.0));
    }
}
