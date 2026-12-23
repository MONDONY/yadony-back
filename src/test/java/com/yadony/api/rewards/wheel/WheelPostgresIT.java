package com.yadony.api.rewards.wheel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditLogEntity;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.promo.PromoCodeRepository;
import com.yadony.api.promo.PromoCodeStatus;
import com.yadony.api.promo.PromoDiscount;
import com.yadony.api.promo.PromoDiscountKind;
import com.yadony.api.promo.PromoService;
import com.yadony.api.referral.ReferralInvitationEntity;
import com.yadony.api.referral.ReferralInvitationRepository;
import com.yadony.api.referral.ReferralRewardChoice;
import com.yadony.api.referral.ReferralRewardStatus;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.LegalStatus;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSection;
import com.yadony.api.rewards.wheel.dto.WheelSpinResponse;
import com.yadony.api.rewards.wheel.dto.WheelStateResponse;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * La roue de bout en bout sur un vrai PostgreSQL (Flyway V444) : séries, attente, plafond, tirage, codes,
 * routes et concurrence. L'heure et le tirage sont fixés par le test ; chaque test a ses propres comptes.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@DisplayName("Roue : séries, tours, gains et routes (PostgreSQL)")
class WheelPostgresIT {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 23, 10, 0);
    /** Un lot à 80 % (0 à 599) puis un lot à 20 % (600 à 2 599) ; au-delà, perdu. */
    private static final int WIN = 0;
    private static final int LOSE = 9_999;

    private static EmbeddedPostgres postgres;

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

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired WheelSpinService spins;
    @Autowired WheelStateService states;
    @Autowired WheelSeriesService series;
    @Autowired WheelSeriesRepository seriesRepository;
    @Autowired WheelSpinRepository spinRepository;
    @Autowired RewardGrantRepository grantRepository;
    @Autowired WheelConfigService config;
    @Autowired UserRepository userRepository;
    @Autowired PromoService promoService;
    @Autowired PromoCodeRepository promoCodeRepository;
    @Autowired ReferralInvitationRepository invitationRepository;
    @Autowired AuditLogRepository auditLogRepository;

    @MockitoBean WheelClock clock;
    @MockitoBean FirebaseContactService firebaseContact;

    private volatile LocalDateTime now;
    private volatile int roll;

    @BeforeEach
    void openWheels() {
        now = T0;
        roll = LOSE;
        when(clock.now()).thenAnswer(i -> now);
        when(firebaseContact.getContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33612345678", null, null));
        when(firebaseContact.readContactStrict(any()))
                .thenReturn(Optional.of(FirebaseContactService.Contact.EMPTY));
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
        normal(2, 300, 2);
        gold(3, 4);
        config.update(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, true, null),
                new CountryConfig("221", null, false, null)), null);
    }

    private static PrizeConfig code(int percent, int validityDays, int bp, WheelAudience audience) {
        return new PrizeConfig(UUID.nameUUIDFromBytes(("it-" + percent + audience).getBytes()), PrizeType.FEE_CODE,
                percent, null, validityDays, bp, audience, true);
    }

    private void normal(int chances, int cooldownMinutes, int cap) {
        config.update(WheelSection.NORMAL, new WheelConfig(true, chances, cooldownMinutes, cap, 18, 30,
                List.of(code(80, 14, 600, WheelAudience.ALL), code(20, 14, 2000, WheelAudience.ALL))), null);
    }

    private void gold(int chances, int cap) {
        config.update(WheelSection.GOLD, new GoldWheelConfig(true, chances, cap, 2, 18, 30, List.of(
                code(100, 30, 500, WheelAudience.SENDER), code(80, 30, 1500, WheelAudience.TRAVELER),
                new PrizeConfig(UUID.nameUUIDFromBytes("it-wallet".getBytes()), PrizeType.WALLET, null,
                        new BigDecimal("1.00"), null, 1500, WheelAudience.TRAVELER, true))), null);
    }

    private UserEntity user(LocalDate birthDate) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("wheel-it-" + UUID.randomUUID());
        user.setFirstName("Aïssatou");
        user.setLastName("Test");
        user.setBirthDate(birthDate);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.PENDING);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UserEntity adult() {
        return user(LocalDate.of(1990, 1, 1));
    }

    private WheelStateResponse normalOf(UserEntity user) {
        return states.mine(user.getFirebaseUid()).normal();
    }

    private WheelStateResponse goldOf(UserEntity user) {
        return states.mine(user.getFirebaseUid()).gold();
    }

    private WheelSpinResponse spin(UserEntity user, WheelKind kind) {
        return spins.spin(user.getFirebaseUid(), kind, UUID.randomUUID());
    }

    private void assertRefused(UserEntity user, WheelKind kind, int http, String code) {
        assertThatThrownBy(() -> spin(user, kind)).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(code);
            assertThat(e.getStatus().value()).isEqualTo(http);
        });
    }

    private WheelSeriesEntity grant(UserEntity user, WheelKind kind, WheelSeriesSource source, String reference,
                                    WheelAudience audience, int chances) {
        return series.grant(user.getId(), kind, source, reference, audience, chances).orElseThrow();
    }

    private WheelSeriesEntity reload(WheelSeriesEntity s) {
        return seriesRepository.findById(s.getId()).orElseThrow();
    }

    private long count(String table, UserEntity user) {
        return jdbc.queryForObject("select count(*) from " + table + " where user_id = ?", Long.class, user.getId());
    }

    // ── Série normale et attente ─────────────────────────────────────────────────

    @Nested
    @DisplayName("série normale")
    class Normal {

        @Test
        @DisplayName("première lecture : une série créée, rien de plus à la deuxième")
        void firstReadCreatesOneSeries() {
            UserEntity user = adult();

            WheelStateResponse first = normalOf(user);
            normalOf(user);

            assertThat(first.status()).isEqualTo(WheelStatus.READY);
            assertThat(first.chancesLeft()).isEqualTo(2);
            assertThat(first.chancesTotal()).isEqualTo(2);
            assertThat(first.seriesSource()).isEqualTo(WheelSeriesSource.COOLDOWN);
            assertThat(first.segments()).hasSize(10);
            assertThat(count("reward_wheel_series", user)).isEqualTo(1);
        }

        @Test
        @DisplayName("deux chances perdues : attente depuis la fin, puis une nouvelle série ; perte non auditée")
        void lossesThenCooldownThenNewSeries() {
            UserEntity user = adult();
            WheelSpinResponse first = spin(user, WheelKind.NORMAL);
            assertThat(first.won()).isFalse();
            assertThat(first.prize()).isNull();
            assertThat(first.reward()).isNull();
            assertThat(first.wheel().status()).isEqualTo(WheelStatus.READY);
            assertThat(first.wheel().chancesLeft()).isEqualTo(1);
            assertThat(first.wheel().segments().get(first.segmentIndex()).type()).isEqualTo("NONE");

            now = T0.plusMinutes(10);
            WheelSpinResponse last = spin(user, WheelKind.NORMAL);

            assertThat(last.wheel().status()).isEqualTo(WheelStatus.WAITING);
            assertThat(last.wheel().chancesLeft()).isZero();
            assertThat(last.wheel().nextAt()).isEqualTo(Instant.parse("2026-12-23T15:10:00Z"));
            assertRefused(user, WheelKind.NORMAL, 409, "wheel-not-ready");

            now = T0.plusMinutes(309);
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.WAITING);
            now = T0.plusMinutes(310);
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.READY);
            assertThat(spin(user, WheelKind.NORMAL).wheel().chancesLeft()).isEqualTo(1);
            assertThat(auditLogRepository.findAll()).noneMatch(a -> "WHEEL_WON".equals(a.getAction())
                    && user.getId().equals(a.getActorId()));
        }

        @Test
        @DisplayName("un réglage changé ne touche ni l'attente commencée, ni les chances données")
        void configChangeDoesNotTouchStartedSeries() {
            UserEntity user = adult();
            normalOf(user);
            normal(5, 300, 2);
            assertThat(normalOf(user).chancesTotal()).isEqualTo(2);
            spin(user, WheelKind.NORMAL);
            spin(user, WheelKind.NORMAL);

            normal(1, 1000, 2);

            WheelStateResponse waiting = normalOf(user);
            assertThat(waiting.nextAt()).isEqualTo(Instant.parse("2026-12-23T15:00:00Z"));
            now = T0.plusMinutes(300);
            assertThat(normalOf(user).chancesLeft()).isEqualTo(5);
        }

        @Test
        @DisplayName("série expirée : jamais jouable, marquée à la lecture, la suivante a des chances et une durée entières")
        void expiredSeriesIsReplaced() {
            UserEntity user = adult();
            normalOf(user);
            WheelSeriesEntity first = seriesRepository.findOpen(user.getId(), WheelKind.NORMAL).get(0);

            now = T0.plusDays(100);
            WheelStateResponse state = normalOf(user);

            WheelSeriesEntity expired = reload(first);
            assertThat(expired.getStatus()).isEqualTo(WheelSeriesStatus.EXPIRED);
            assertThat(expired.getEndedAt()).isEqualTo(T0.plusDays(30));
            assertThat(state.status()).isEqualTo(WheelStatus.READY);
            WheelSeriesEntity next = seriesRepository.findOpen(user.getId(), WheelKind.NORMAL).get(0);
            assertThat(next.getReference()).isEqualTo(first.getId().toString());
            assertThat(next.getAvailableAt()).isEqualTo(T0.plusDays(30).plusMinutes(300));
            assertThat(next.getExpiresAt()).isEqualTo(now.plusDays(30));
            assertThat(next.getCreatedAt()).isEqualTo(now);
        }
    }

    // ── Gain ─────────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("gain")
    class Win {

        @Test
        @DisplayName("un gain finit la série, crée un code personnel sur les frais, le gain et l'audit")
        void winCreatesPersonalCode() {
            UserEntity user = adult();
            roll = WIN;

            WheelSpinResponse result = spin(user, WheelKind.NORMAL);

            assertThat(result.won()).isTrue();
            assertThat(result.prize().percent()).isEqualTo(80);
            assertThat(result.reward().code()).matches("ROUE-AISS-[A-Z2-9]{4}");
            assertThat(result.reward().feePercent()).isEqualTo(80);
            assertThat(result.reward().expiresAt()).isEqualTo(Instant.parse("2027-01-06T10:00:00Z"));
            assertThat(result.wheel().segments().get(result.segmentIndex()).percent()).isEqualTo(80);
            assertThat(result.wheel().status()).isEqualTo(WheelStatus.WAITING);

            PromoCodeEntity promo = promoCodeRepository.findByCode(result.reward().code()).orElseThrow();
            assertThat(promo.getOwnerUserId()).isEqualTo(user.getId());
            assertThat(promo.getOrigin()).isEqualTo(PromoCodeOrigin.WHEEL);
            assertThat(promo.getDiscountKind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);
            assertThat(promo.getRate()).isEqualByComparingTo("0.80");
            assertThat(promo.getMaxRedemptions()).isEqualTo(1);
            assertThat(promo.getValidTo()).isEqualTo(T0.plusDays(14));

            WheelSpinEntity spin = spinRepository.findById(result.spinId()).orElseThrow();
            assertThat(spin.getConfigVersion()).isEqualTo(config.versionId(WheelSection.NORMAL));
            assertThat(spin.getPrize()).contains("\"percent\"").contains("600");
            assertThat(spin.getPlayedAt()).isEqualTo(T0);
            RewardGrantEntity grant = grantRepository.findById(result.reward().id()).orElseThrow();
            assertThat(grant.getReference()).isEqualTo(result.spinId().toString());
            assertThat(grant.getSource()).isEqualTo(PromoCodeOrigin.WHEEL);
            assertThat(grant.getType()).isEqualTo(PrizeType.FEE_CODE);
            assertThat(grant.getFeePercent()).isEqualTo(80);
            assertThat(grant.getPromoCodeId()).isEqualTo(promo.getId());

            List<AuditLogEntity> audits = auditLogRepository.findAll().stream()
                    .filter(a -> "WHEEL_WON".equals(a.getAction()) && result.spinId().equals(a.getEntityId())).toList();
            assertThat(audits).hasSize(1);
            assertThat(audits.get(0).getActorId()).isEqualTo(user.getId());
        }

        @Test
        @DisplayName("même clé rejouée, même après fermeture et changement de réglage : même réponse, un seul code")
        void replayReturnsTheSameResponse() throws Exception {
            UserEntity user = adult();
            roll = WIN;
            UUID key = UUID.randomUUID();
            WheelSpinResponse first = spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key);

            now = T0.plusDays(1);
            roll = LOSE;
            config.update(WheelSection.NORMAL, new WheelConfig(false, 3, 300, 2, 18, 30,
                    List.of(code(5, 1, 100, WheelAudience.ALL))), null);
            WheelSpinResponse again = spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key);

            assertThat(mapper.writeValueAsString(again)).isEqualTo(mapper.writeValueAsString(first));
            assertThat(count("reward_wheel_spins", user)).isEqualTo(1);
            assertThat(count("reward_grants", user)).isEqualTo(1);
        }

        @Test
        @DisplayName("la clé d'un autre compte ne rend jamais sa réponse")
        void keysArePerAccount() {
            UserEntity winner = adult();
            UserEntity other = adult();
            UUID key = UUID.randomUUID();
            roll = WIN;
            spins.spin(winner.getFirebaseUid(), WheelKind.NORMAL, key);
            roll = LOSE;

            WheelSpinResponse mine = spins.spin(other.getFirebaseUid(), WheelKind.NORMAL, key);

            assertThat(mine.won()).isFalse();
            assertThat(mine.reward()).isNull();
        }

        @Test
        @DisplayName("la réponse porte les cases du tirage, rejouées à l'identique même si les lots ont changé")
        void responseCarriesTheDrawnSegments() {
            UserEntity user = adult();
            roll = WIN;
            UUID key = UUID.randomUUID();
            WheelSpinResponse first = spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key);
            assertThat(first.segments()).hasSize(10);
            assertThat(first.segments().get(first.segmentIndex())).isEqualTo(first.prize());

            config.update(WheelSection.NORMAL, new WheelConfig(true, 2, 300, 2, 18, 30,
                    List.of(code(5, 1, 100, WheelAudience.ALL))), null);

            assertThat(spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key).segments()).isEqualTo(first.segments());
        }

        @Test
        @DisplayName("clé déjà jouée sur l'autre roue : 409, aucune chance consommée")
        void keyOfTheOtherWheelConflicts() {
            UserEntity user = adult();
            WheelSeriesEntity gold = grant(user, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED,
                    "key-" + user.getId(), WheelAudience.SENDER, 1);
            UUID key = UUID.randomUUID();
            spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key);

            assertThatThrownBy(() -> spins.spin(user.getFirebaseUid(), WheelKind.GOLD, key))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo("wheel-key-conflict");
                        assertThat(e.getStatus().value()).isEqualTo(409);
                    });
            assertThat(reload(gold).getChancesLeft()).isEqualTo(1);
        }

        @Test
        @DisplayName("plafond du mois de Paris : aucun tour, séries gardées, de nouveau ouvert le 1er à minuit à Paris")
        void monthlyCapInParisTime() {
            normal(2, 5, 1);
            UserEntity user = adult();
            now = LocalDateTime.of(2026, 12, 31, 21, 0);
            WheelSeriesEntity objective = grant(user, WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, "p-cap" + user.getId(),
                    WheelAudience.SENDER, 3);
            roll = WIN;
            WheelSpinResponse win = spin(user, WheelKind.NORMAL);
            assertThat(win.wheel().status()).isEqualTo(WheelStatus.MONTHLY_CAP);
            assertThat(win.wheel().capResetsAt()).isEqualTo(Instant.parse("2026-12-31T23:00:00Z"));
            assertThat(reload(objective).getStatus()).isEqualTo(WheelSeriesStatus.WON);

            now = LocalDateTime.of(2026, 12, 31, 22, 59, 59);
            assertRefused(user, WheelKind.NORMAL, 409, "wheel-monthly-cap");
            now = LocalDateTime.of(2026, 12, 31, 23, 0);
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.READY);
            assertThat(spin(user, WheelKind.NORMAL).won()).isTrue();
        }
    }

    // ── Éligibilité ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("éligibilité")
    class Eligibility {

        private void assertClosed(UserEntity user) {
            WheelStateResponse state = normalOf(user);
            assertThat(state.status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(state.segments()).isEmpty();
            assertThat(state.objectives()).isEmpty();
            assertRefused(user, WheelKind.NORMAL, 403, "wheel-closed");
            assertThat(count("reward_wheel_series", user)).isZero();
        }

        @Test
        @DisplayName("pays fermé, numéro absent, mineur, roue éteinte : fermée, aucune série créée")
        void closedCases() {
            when(firebaseContact.getContact(any()))
                    .thenReturn(new FirebaseContactService.Contact("+221771234567", null, null));
            assertClosed(adult());
            when(firebaseContact.getContact(any())).thenReturn(FirebaseContactService.Contact.EMPTY);
            assertClosed(adult());
            when(firebaseContact.getContact(any()))
                    .thenReturn(new FirebaseContactService.Contact("+33612345678", null, null));
            assertClosed(user(LocalDate.of(2008, 12, 24)));
            config.update(WheelSection.NORMAL, new WheelConfig(false, 3, 300, 2, 18, 30,
                    List.of(code(80, 14, 600, WheelAudience.ALL))), null);
            UserEntity user = adult();
            assertClosed(user);
            assertThat(series.grant(user.getId(), WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, "off",
                    WheelAudience.SENDER, 3)).isEmpty();
        }

        @Test
        @DisplayName("Firebase muet : l'état reste fermé sans erreur, le tour répond 503 sans consommer de chance ; "
                + "relu, il se joue")
        void firebaseDownRefusesTheSpin() {
            UserEntity user = adult();
            normalOf(user);
            when(firebaseContact.getContact(any())).thenReturn(FirebaseContactService.Contact.EMPTY);
            when(firebaseContact.readContactStrict(any())).thenReturn(Optional.empty());

            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.CLOSED);
            assertRefused(user, WheelKind.NORMAL, 503, "wheel-contact-unavailable");
            assertThat(count("reward_wheel_spins", user)).isZero();
            assertThat(seriesRepository.findOpen(user.getId(), WheelKind.NORMAL).get(0).getChancesLeft()).isEqualTo(2);

            when(firebaseContact.readContactStrict(any()))
                    .thenReturn(Optional.of(new FirebaseContactService.Contact("+33612345678", null, null)));
            assertThat(spin(user, WheelKind.NORMAL).won()).isFalse();
        }

        @Test
        @DisplayName("compte suspendu, banni ou supprimé entre la lecture et le verrou : refusé, rien n'est joué")
        void blockedUnderTheLock() {
            for (String change : List.of("status = 'SUSPENDED'", "status = 'BANNED'", "deleted_at = now()")) {
                UserEntity user = adult();
                normalOf(user);
                // La lecture du contact est la dernière étape avant le verrou.
                when(firebaseContact.getContact(user.getFirebaseUid())).thenAnswer(i -> {
                    jdbc.update("update users set " + change + " where id = ?", user.getId());
                    return new FirebaseContactService.Contact("+33612345678", null, null);
                });
                assertRefused(user, WheelKind.NORMAL, 403, "wheel-closed");
                assertThat(count("reward_wheel_spins", user)).isZero();
            }
        }

        @Test
        @DisplayName("âge inconnu : demandé, aucune série créée")
        void unknownAge() {
            UserEntity user = user(null);
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.AGE_REQUIRED);
            assertThat(normalOf(user).segments()).hasSize(10);
            assertRefused(user, WheelKind.NORMAL, 403, "wheel-age-required");
            assertThat(count("reward_wheel_series", user)).isZero();
        }

        @Test
        @DisplayName("aucun lot tirable : jamais un tour sans chance de gagner")
        void noDrawablePrize() {
            config.update(WheelSection.NORMAL, new WheelConfig(true, 3, 300, 2, 18, 30, List.of()), null);
            UserEntity user = adult();
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.CLOSED);
            assertRefused(user, WheelKind.NORMAL, 403, "wheel-closed");
            assertThat(count("reward_wheel_spins", user)).isZero();
        }
    }

    // ── Objectifs, or, annulation, suspension ────────────────────────────────────

    @Nested
    @DisplayName("séries données")
    class Granted {

        @Test
        @DisplayName("un objectif se joue pendant l'attente, le plus proche d'expirer d'abord, sans toucher à l'attente")
        void objectivesPlayDuringTheWait() {
            UserEntity user = adult();
            spin(user, WheelKind.NORMAL);
            WheelStateResponse waiting = spin(user, WheelKind.NORMAL).wheel();
            assertThat(waiting.status()).isEqualTo(WheelStatus.WAITING);

            now = T0.plusHours(1);
            grant(user, WheelKind.NORMAL, WheelSeriesSource.ACCOUNT_COMPLETED, "once", WheelAudience.ALL, 1);
            now = T0.plusHours(2);
            grant(user, WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, "p1-" + user.getId(), WheelAudience.SENDER, 1);

            WheelStateResponse ready = normalOf(user);
            assertThat(ready.status()).isEqualTo(WheelStatus.READY);
            assertThat(ready.seriesSource()).isEqualTo(WheelSeriesSource.ACCOUNT_COMPLETED);
            assertThat(ready.objectives()).extracting(o -> o.type().name() + ":" + o.repeat() + ":" + o.done())
                    .containsExactly("ACCOUNT_COMPLETED:ONCE:true", "PARCEL_SENT:EACH_PARCEL:false",
                            "TRIP_FIRST_PARCEL:EACH_TRIP:false");

            assertThat(spin(user, WheelKind.NORMAL).wheel().seriesSource()).isEqualTo(WheelSeriesSource.PARCEL_SENT);
            WheelStateResponse after = spin(user, WheelKind.NORMAL).wheel();
            assertThat(after.status()).isEqualTo(WheelStatus.WAITING);
            assertThat(after.nextAt()).isEqualTo(waiting.nextAt());
        }

        @Test
        @DisplayName("grant rejoué, même après annulation : la même série, jamais de nouvelles chances")
        void grantIsIdempotent() {
            UserEntity user = adult();
            String parcel = "p-" + UUID.randomUUID();
            WheelSeriesEntity first = grant(user, WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, parcel, WheelAudience.SENDER, 3);
            assertThat(series.cancelUnplayed(List.of(WheelSeriesSource.PARCEL_SENT), parcel)).isEqualTo(1);
            assertThat(series.cancelUnplayed(List.of(WheelSeriesSource.PARCEL_SENT), parcel)).isZero();

            WheelSeriesEntity again = grant(user, WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, parcel, WheelAudience.SENDER, 3);

            assertThat(again.getId()).isEqualTo(first.getId());
            assertThat(again.getStatus()).isEqualTo(WheelSeriesStatus.CANCELLED);
            assertThat(series.grant(UUID.randomUUID(), WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, parcel,
                    WheelAudience.SENDER, 3)).isEmpty();
            assertThatThrownBy(() -> series.grant(user.getId(), WheelKind.NORMAL, WheelSeriesSource.COOLDOWN, "x",
                    WheelAudience.ALL, 3)).hasMessageContaining("COOLDOWN");
            assertThatThrownBy(() -> series.cancelUnplayed(List.of(WheelSeriesSource.COOLDOWN), "first"))
                    .hasMessageContaining("COOLDOWN");
            assertThatThrownBy(() -> series.suspend(List.of(WheelSeriesSource.COOLDOWN), "first")).hasMessageContaining("COOLDOWN");
            assertThatThrownBy(() -> series.resume(List.of(WheelSeriesSource.COOLDOWN), "first")).hasMessageContaining("COOLDOWN");
        }

        @Test
        @DisplayName("or : verrouillée sans série ; lots du public de la série, solde au voyageur seul ; jouée puis verrouillée")
        void goldFollowsTheSeriesAudience() {
            UserEntity traveler = adult();
            UserEntity sender = adult();
            assertThat(goldOf(traveler).status()).isEqualTo(WheelStatus.LOCKED);
            assertThat(goldOf(traveler).segments()).isEmpty();
            assertRefused(traveler, WheelKind.GOLD, 409, "wheel-not-ready");
            String parcel = "g-" + UUID.randomUUID();
            grant(traveler, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, parcel, WheelAudience.TRAVELER, 3);
            grant(sender, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, parcel, WheelAudience.SENDER, 3);

            assertThat(goldOf(traveler).segments()).extracting(s -> s.type() + s.percent())
                    .contains("FEE_CODE80", "WALLETnull").doesNotContain("FEE_CODE100");
            assertThat(goldOf(sender).segments()).extracting(s -> s.type() + s.percent())
                    .contains("FEE_CODE100").doesNotContain("FEE_CODE80", "WALLETnull");
            assertThat(goldOf(sender).objectives()).isEmpty();

            roll = WIN;
            WheelSpinResponse won = spin(sender, WheelKind.GOLD);
            assertThat(won.prize().percent()).isEqualTo(100);
            assertThat(won.wheel().status()).isEqualTo(WheelStatus.LOCKED);
            assertThat(promoCodeRepository.findByCode(won.reward().code()).orElseThrow().getOrigin())
                    .isEqualTo(PromoCodeOrigin.WHEEL_GOLD);
        }

        @Test
        @DisplayName("litige : suspendue, puis rendue avec sa durée ; expirée : reste expirée")
        void suspendAndResume() {
            UserEntity user = adult();
            String parcel = "s-" + UUID.randomUUID();
            WheelSeriesEntity gold = grant(user, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, parcel, WheelAudience.SENDER, 3);

            now = T0.plusDays(10);
            assertThat(series.suspend(List.of(WheelSeriesSource.PARCEL_DELIVERED), parcel)).isEqualTo(1);
            now = T0.plusDays(50);
            assertThat(goldOf(user).status()).isEqualTo(WheelStatus.SUSPENDED);
            assertThat(goldOf(user).chancesLeft()).isEqualTo(3);
            assertRefused(user, WheelKind.GOLD, 409, "wheel-suspended");

            assertThat(series.resume(List.of(WheelSeriesSource.PARCEL_DELIVERED), parcel)).isEqualTo(1);
            assertThat(series.resume(List.of(WheelSeriesSource.PARCEL_DELIVERED), parcel)).isZero();
            assertThat(reload(gold).getExpiresAt()).isEqualTo(T0.plusDays(70));
            assertThat(goldOf(user).status()).isEqualTo(WheelStatus.READY);

            now = T0.plusDays(70);
            assertThat(series.suspend(List.of(WheelSeriesSource.PARCEL_DELIVERED), parcel)).isZero();
            assertRefused(user, WheelKind.GOLD, 409, "wheel-not-ready");
            assertThat(goldOf(user).status()).isEqualTo(WheelStatus.LOCKED);
            assertThat(reload(gold).getStatus()).isEqualTo(WheelSeriesStatus.EXPIRED);
        }
    }

    // ── Concurrence ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("concurrence")
    class Concurrency {

        /** Lance les deux appels au même instant ; rend la réponse, ou l'exception levée. */
        private List<Object> together(Callable<?> a, Callable<?> b) throws Exception {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>();
                for (Callable<?> call : List.of(a, b)) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return call.call();
                    }));
                }
                start.countDown();
                List<Object> results = new ArrayList<>();
                for (Future<?> f : futures) {
                    try {
                        results.add(f.get(30, TimeUnit.SECONDS));
                    } catch (ExecutionException e) {
                        results.add(e.getCause());
                    }
                }
                return results;
            } finally {
                pool.shutdownNow();
            }
        }

        private void assertOneRefused(List<Object> results, String code) {
            assertThat(results).filteredOn(WheelSpinResponse.class::isInstance).hasSize(1);
            assertThat(results).filteredOn(YadonyBusinessException.class::isInstance).singleElement()
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo(code));
        }

        @RepeatedTest(5)
        @DisplayName("deux tours simultanés avec une chance : un seul joué")
        void twoSpinsOneChance() throws Exception {
            UserEntity user = adult();
            WheelSeriesEntity gold = grant(user, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED,
                    "c-" + UUID.randomUUID(), WheelAudience.SENDER, 1);

            List<Object> results = together(() -> spin(user, WheelKind.GOLD), () -> spin(user, WheelKind.GOLD));

            assertOneRefused(results, "wheel-not-ready");
            assertThat(count("reward_wheel_spins", user)).isEqualTo(1);
            assertThat(reload(gold).getChancesLeft()).isZero();
        }

        @RepeatedTest(5)
        @DisplayName("même clé deux fois en parallèle : même réponse, un tour, un code")
        void sameKeyInParallel() throws Exception {
            UserEntity user = adult();
            roll = WIN;
            UUID key = UUID.randomUUID();
            Callable<WheelSpinResponse> call = () -> spins.spin(user.getFirebaseUid(), WheelKind.NORMAL, key);

            List<Object> results = together(call, call);

            assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(WheelSpinResponse.class));
            assertThat(mapper.writeValueAsString(results.get(0))).isEqualTo(mapper.writeValueAsString(results.get(1)));
            assertThat(count("reward_wheel_spins", user)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from promo_codes where owner_user_id = ?", Long.class,
                    user.getId())).isEqualTo(1);
        }

        @RepeatedTest(5)
        @DisplayName("première série : deux lectures simultanées, une seule créée")
        void twoFirstReads() throws Exception {
            UserEntity user = adult();

            List<Object> results = together(() -> normalOf(user), () -> normalOf(user));

            assertThat(results).allSatisfy(r -> assertThat(((WheelStateResponse) r).chancesLeft()).isEqualTo(2));
            assertThat(count("reward_wheel_series", user)).isEqualTo(1);
        }

        @RepeatedTest(5)
        @DisplayName("majorité confirmée deux fois en parallèle : deux 204, une seule trace")
        void twoAgeConfirmations() throws Exception {
            UserEntity user = user(null);
            Callable<Integer> call = () -> mockMvc.perform(put("/me/wheels/age-confirmation")
                    .with(authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                            List.of(new SimpleGrantedAuthority("ROLE_SENDER")))))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"adult\":true}"))
                    .andReturn().getResponse().getStatus();

            assertThat(together(call, call)).containsExactly(204, 204);
            assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'WHEEL_AGE_CONFIRMED' "
                    + "and actor_id = ?", Long.class, user.getId())).isEqualTo(1);
        }

        @RepeatedTest(5)
        @DisplayName("deux séries, un seul gain permis dans le mois : deux tours gagnants simultanés, un seul gain")
        void capHoldsAcrossSeries() throws Exception {
            normal(2, 300, 1);
            UserEntity user = adult();
            normalOf(user);
            grant(user, WheelKind.NORMAL, WheelSeriesSource.PARCEL_SENT, "k-" + UUID.randomUUID(), WheelAudience.SENDER, 3);
            roll = WIN;

            List<Object> results = together(() -> spin(user, WheelKind.NORMAL), () -> spin(user, WheelKind.NORMAL));

            assertOneRefused(results, "wheel-monthly-cap");
            assertThat(count("reward_grants", user)).isEqualTo(1);
        }

        @RepeatedTest(5)
        @DisplayName("même objectif donné deux fois en parallèle : une série ; tour et annulation simultanés : cohérents")
        void parallelGrantsThenCancelDuringSpin() throws Exception {
            UserEntity user = adult();
            String parcel = "x-" + UUID.randomUUID();
            Callable<WheelSeriesEntity> call = () ->
                    grant(user, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, parcel, WheelAudience.SENDER, 1);
            List<Object> granted = together(call, call);
            assertThat(granted).allSatisfy(g -> assertThat(g).isInstanceOf(WheelSeriesEntity.class));
            assertThat(count("reward_wheel_series", user)).isEqualTo(1);

            List<Object> results = together(() -> spin(user, WheelKind.GOLD),
                    () -> series.cancelUnplayed(List.of(WheelSeriesSource.PARCEL_DELIVERED), parcel));

            boolean played = results.get(0) instanceof WheelSpinResponse;
            assertThat(results.get(1)).isEqualTo(played ? 0 : 1);
            assertThat(count("reward_wheel_spins", user)).isEqualTo(played ? 1 : 0);
        }
    }

    // ── Routes ───────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("routes de l'app")
    class Routes {

        private MockHttpServletRequestBuilder as(UserEntity user, MockHttpServletRequestBuilder request) {
            return request.with(authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                    List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER")))));
        }

        private MockHttpServletRequestBuilder spinRequest(UserEntity user, String wheel, String body) {
            return as(user, post("/me/wheels/" + wheel + "/spins")).contentType(MediaType.APPLICATION_JSON).content(body);
        }

        @Test
        @DisplayName("sans jeton : refusé partout")
        void anonymousRefused() throws Exception {
            for (MockHttpServletRequestBuilder request : List.of(get("/me/wheels"), get("/me/wheels/normal/rules"),
                    get("/me/rewards"), post("/me/wheels/normal/spins").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}"))) {
                mockMvc.perform(request).andExpect(r -> assertThat(r.getResponse().getStatus()).isIn(401, 403));
            }
        }

        @Test
        @DisplayName("GET /me/wheels : forme du contrat, nuls absents, dates en Z")
        void wheelsJson() throws Exception {
            UserEntity user = adult();
            mockMvc.perform(as(user, get("/me/wheels"))).andExpect(status().isOk()).andExpect(content().json("""
                    {"serverTime":"2026-12-23T10:00:00Z","reminderEnabled":false,"rewardsToUse":0,"hasRewards":false,
                     "modalAllowed":true,
                     "moments":[
                       {"moment":"APP_OPEN","content":"NORMAL","delaySeconds":3,"frequency":"DAILY"},
                       {"moment":"PARCEL_ACCEPTED","content":"NORMAL","delaySeconds":2,"frequency":"ALWAYS"},
                       {"moment":"KYC_VERIFIED","content":"NORMAL","delaySeconds":2,"frequency":"ALWAYS"},
                       {"moment":"TRIP_PUBLISHED","content":"OBJECTIVE","delaySeconds":1,"frequency":"DAILY"},
                       {"moment":"REQUEST_PUBLISHED","content":"OBJECTIVE","delaySeconds":1,"frequency":"DAILY"}],
                     "normal":{"status":"READY","chancesLeft":2,"chancesTotal":2,"seriesSource":"COOLDOWN",
                       "segments":[{"type":"FEE_CODE","percent":80},{"type":"NONE"},{"type":"NONE"},{"type":"NONE"},
                         {"type":"NONE"},{"type":"FEE_CODE","percent":20},{"type":"NONE"},{"type":"NONE"},
                         {"type":"NONE"},{"type":"NONE"}],
                       "objectives":[{"type":"ACCOUNT_COMPLETED","chances":3,"repeat":"ONCE","done":false},
                         {"type":"PARCEL_SENT","chances":3,"repeat":"EACH_PARCEL","done":false},
                         {"type":"TRIP_FIRST_PARCEL","chances":3,"repeat":"EACH_TRIP","done":false}]},
                     "gold":{"status":"LOCKED","chancesLeft":0,"chancesTotal":0,"segments":[],"objectives":[]}}""", true));
        }

        @Test
        @DisplayName("POST spins : forme du contrat, puis 409, 400 et 404 en problem+json")
        void spinJson() throws Exception {
            UserEntity user = adult();
            roll = WIN;
            String key = "{\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}";
            String first = mockMvc.perform(spinRequest(user, "normal", key)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.won").value(true))
                    .andExpect(jsonPath("$.segmentIndex").value(0))
                    .andExpect(jsonPath("$.segments.length()").value(10))
                    .andExpect(jsonPath("$.segments[0].percent").value(80))
                    .andExpect(jsonPath("$.prize.type").value("FEE_CODE"))
                    .andExpect(jsonPath("$.prize.percent").value(80))
                    .andExpect(jsonPath("$.prize.amount").doesNotExist())
                    .andExpect(jsonPath("$.reward.feePercent").value(80))
                    .andExpect(jsonPath("$.reward.expiresAt").value("2027-01-06T10:00:00Z"))
                    .andExpect(jsonPath("$.wheel.status").value("WAITING"))
                    .andExpect(jsonPath("$.wheel.nextAt").value("2026-12-23T15:00:00Z"))
                    .andReturn().getResponse().getContentAsString();
            String again = mockMvc.perform(spinRequest(user, "normal", key)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(again).isEqualTo(first);

            mockMvc.perform(spinRequest(user, "normal", "{\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("wheel-not-ready"));
            mockMvc.perform(spinRequest(user, "normal", "{}")).andExpect(status().is4xxClientError());
            mockMvc.perform(spinRequest(user, "silver", key)).andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("GET rules : chances, plafond, validité la plus courte, frais minimum et probabilités ; aucune écriture")
        void rulesJson() throws Exception {
            UserEntity user = adult();
            mockMvc.perform(as(user, get("/me/wheels/normal/rules"))).andExpect(status().isOk())
                    .andExpect(content().json("""
                            {"chances":2,"cooldownMinutes":300,"monthlyWinCap":2,"minAge":18,"codeValidityDays":14,
                             "chancesExpiryDays":30,"minimumFee":{"amount":1.00,"currency":"EUR"},
                             "odds":[{"type":"FEE_CODE","percent":80,"probabilityBp":600},
                               {"type":"FEE_CODE","percent":20,"probabilityBp":2000},
                               {"type":"NONE","probabilityBp":7400}]}""", true));
            assertThat(count("reward_wheel_series", user)).isZero();

            grant(user, WheelKind.GOLD, WheelSeriesSource.PARCEL_DELIVERED, "r-" + user.getId(), WheelAudience.TRAVELER, 3);
            mockMvc.perform(as(user, get("/me/wheels/gold/rules"))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.cooldownMinutes").doesNotExist())
                    .andExpect(jsonPath("$.codeValidityDays").value(30))
                    .andExpect(jsonPath("$.odds[0].percent").value(80))
                    .andExpect(jsonPath("$.odds[1].amount").value(1.0))
                    .andExpect(jsonPath("$.odds[1].currency").value("EUR"))
                    .andExpect(jsonPath("$.odds[2].type").value("NONE"))
                    .andExpect(jsonPath("$.odds[2].probabilityBp").value(7000));
        }

        private MockHttpServletRequestBuilder confirmAge(UserEntity user, String body) {
            return as(user, put("/me/wheels/age-confirmation")).contentType(MediaType.APPLICATION_JSON).content(body);
        }

        private long ageAudits(UserEntity user) {
            return jdbc.queryForObject("select count(*) from audit_log where action = 'WHEEL_AGE_CONFIRMED' "
                    + "and actor_id = ?", Long.class, user.getId());
        }

        @Test
        @DisplayName("majorité : « non » refusé et rien d'enregistré, « oui » ouvre la roue, deux fois sans effet de plus")
        void ageConfirmation() throws Exception {
            UserEntity user = user(null);
            mockMvc.perform(confirmAge(user, "{\"adult\":false}")).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("wheel-age-required"));
            mockMvc.perform(confirmAge(user, "{}")).andExpect(status().is4xxClientError());
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.AGE_REQUIRED);
            assertThat(ageAudits(user)).isZero();

            mockMvc.perform(confirmAge(user, "{\"adult\":true}")).andExpect(status().isNoContent());
            now = T0.plusDays(1);
            mockMvc.perform(confirmAge(user, "{\"adult\":true}")).andExpect(status().isNoContent());

            assertThat(ageAudits(user)).isEqualTo(1);
            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.READY);
            assertThat(spin(user, WheelKind.NORMAL).won()).isFalse();
        }

        @Test
        @DisplayName("majorité : une date de naissance de mineur l'emporte sur la confirmation ; elle ne vaut que 18 ans")
        void ageConfirmationLimits() throws Exception {
            UserEntity minor = user(LocalDate.of(2010, 1, 1));
            mockMvc.perform(confirmAge(minor, "{\"adult\":true}")).andExpect(status().isNoContent());
            assertThat(normalOf(minor).status()).isEqualTo(WheelStatus.CLOSED);
            assertRefused(minor, WheelKind.NORMAL, 403, "wheel-closed");

            UserEntity confirmed = user(null);
            mockMvc.perform(confirmAge(confirmed, "{\"adult\":true}")).andExpect(status().isNoContent());
            config.update(WheelSection.NORMAL, new WheelConfig(true, 2, 300, 2, 21, 30,
                    List.of(code(80, 14, 600, WheelAudience.ALL))), null);
            assertThat(normalOf(confirmed).status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(normalOf(user(null)).status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(normalOf(adult()).status()).isEqualTo(WheelStatus.READY);
        }

        @Test
        @DisplayName("roues fermées : récompenses à utiliser toujours comptées et listées")
        void rewardsSurviveClosedWheels() throws Exception {
            UserEntity user = adult();
            roll = WIN;
            spin(user, WheelKind.NORMAL);
            when(firebaseContact.getContact(any())).thenReturn(FirebaseContactService.Contact.EMPTY);

            assertThat(normalOf(user).status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(goldOf(user).status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(states.mine(user.getFirebaseUid()).rewardsToUse()).isEqualTo(1);
            assertThat(rewards(user, "?status=TO_USE").get("totalElements").asInt()).isEqualTo(1);
        }

        private ReferralInvitationEntity walletReward(UserEntity referrer) {
            ReferralInvitationEntity inv = new ReferralInvitationEntity();
            inv.setReferrerUserId(referrer.getId());
            inv.setRefereeUserId(adult().getId());
            inv.setStatus("REWARDED");
            inv.setRewardStatus(ReferralRewardStatus.CHOSEN);
            inv.setRewardChoice(ReferralRewardChoice.WALLET_CREDIT);
            inv.setRewardChosenAt(T0.minusDays(3));
            inv.setCreditAmountCents(500);
            return invitationRepository.saveAndFlush(inv);
        }

        private JsonNode rewards(UserEntity user, String query) throws Exception {
            return mapper.readTree(mockMvc.perform(as(user, get("/me/rewards" + query))).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
        }

        private JsonNode byCode(JsonNode page, String code) {
            for (JsonNode item : page.get("content")) {
                if (item.path("code").asText().equals(code)) {
                    return item;
                }
            }
            throw new AssertionError("Code absent : " + code + " dans " + page);
        }

        @Test
        @DisplayName("GET /me/rewards : roue, parrainage, bienvenue et solde réunis ; utilisé, rendu, expiré ; jamais ceux d'un autre")
        void rewardsUnionAndStatuses() throws Exception {
            UserEntity user = adult();
            UserEntity other = adult();
            roll = WIN;
            WheelSpinResponse won = spin(user, WheelKind.NORMAL);
            spin(other, WheelKind.NORMAL);
            walletReward(other);
            ReferralInvitationEntity wallet = walletReward(user);
            PromoCodeEntity referral = promoService.createPersonalCode(user.getId(), "MERCI-AISS",
                    PromoDiscount.pricePercent(new BigDecimal("0.05")), T0.plusDays(100), PromoCodeOrigin.REFERRAL_REWARD);
            PromoCodeEntity welcome = promoService.createPersonalCode(user.getId(), "BIENV",
                    PromoDiscount.commissionPercent(new BigDecimal("0.80")), T0.minusDays(1), PromoCodeOrigin.REFERRAL_WELCOME);
            promoService.createPersonalCode(user.getId(), "ADM",
                    PromoDiscount.commissionPercent(new BigDecimal("0.10")), T0.plusDays(9), PromoCodeOrigin.ADMIN);

            JsonNode all = rewards(user, "");
            assertThat(all.get("totalElements").asInt()).isEqualTo(4);
            JsonNode wheel = byCode(all, won.reward().code());
            assertThat(mapper.convertValue(wheel, java.util.Map.class)).isEqualTo(java.util.Map.of(
                    "id", won.reward().id().toString(), "origin", "WHEEL", "type", "FEE_CODE", "code", won.reward().code(),
                    "feePercent", 80, "obtainedAt", "2026-12-23T10:00:00Z", "expiresAt", "2027-01-06T10:00:00Z",
                    "status", "TO_USE"));
            JsonNode price = byCode(all, referral.getCode());
            assertThat(price.get("origin").asText()).isEqualTo("REFERRAL");
            assertThat(price.get("type").asText()).isEqualTo("PRICE_CODE");
            assertThat(price.get("pricePercent").asInt()).isEqualTo(5);
            assertThat(price.has("feePercent")).isFalse();
            assertThat(byCode(all, welcome.getCode()).get("status").asText()).isEqualTo("EXPIRED");
            JsonNode credit = rewards(user, "?status=USED").get("content").get(0);
            assertThat(credit.get("id").asText()).isEqualTo(wallet.getId().toString());
            assertThat(credit.get("type").asText()).isEqualTo("WALLET");
            assertThat(credit.get("amount").decimalValue()).isEqualByComparingTo("5");
            assertThat(credit.get("currency").asText()).isEqualTo("EUR");
            assertThat(credit.get("usedAt").asText()).isEqualTo("2026-12-20T10:00:00Z");
            assertThat(states.mine(user.getFirebaseUid()).rewardsToUse()).isEqualTo(2);

            // Utilisé, puis rendu après annulation : de nouveau à utiliser tant qu'il est valable.
            UUID bid = UUID.randomUUID();
            promoService.redeem(won.reward().code(), user.getId(), bid, new BigDecimal("0.01"));
            JsonNode used = byCode(rewards(user, "?status=USED"), won.reward().code());
            assertThat(used.get("status").asText()).isEqualTo("USED");
            assertThat(used.has("usedAt")).isTrue();
            promoService.releaseForBid(bid, "BID_CANCELLED");
            assertThat(byCode(rewards(user, "?status=TO_USE"), won.reward().code()).has("usedAt")).isFalse();
            now = T0.plusDays(15);
            assertThat(byCode(rewards(user, "?status=EXPIRED"), won.reward().code()).get("status").asText())
                    .isEqualTo("EXPIRED");

            assertThat(states.mine(user.getFirebaseUid()).hasRewards()).isTrue();

            // Désactivé par un admin ou une annulation : plus utilisable, donc plus à utiliser.
            PromoCodeEntity disabled = promoCodeRepository.findByCode(referral.getCode()).orElseThrow();
            disabled.setStatus(PromoCodeStatus.DISABLED);
            promoCodeRepository.saveAndFlush(disabled);
            assertThat(rewards(user, "?status=TO_USE").get("totalElements").asInt()).isZero();
            when(firebaseContact.getContact(any())).thenReturn(FirebaseContactService.Contact.EMPTY);
            assertThat(states.mine(user.getFirebaseUid()).normal().status()).isEqualTo(WheelStatus.CLOSED);
            assertThat(states.mine(user.getFirebaseUid()).rewardsToUse()).isZero();
            assertThat(states.mine(user.getFirebaseUid()).hasRewards()).isTrue();
        }

        @Test
        @DisplayName("GET /me/rewards : pages stables, taille bornée, statut inconnu refusé")
        void rewardsPages() throws Exception {
            UserEntity user = adult();
            for (int i = 0; i < 3; i++) {
                walletReward(user);
            }
            JsonNode first = rewards(user, "?page=0&size=2");
            JsonNode second = rewards(user, "?page=1&size=2");
            assertThat(first.get("content")).hasSize(2);
            assertThat(second.get("content")).hasSize(1);
            assertThat(first.get("totalPages").asInt()).isEqualTo(2);
            assertThat(second.get("last").asBoolean()).isTrue();
            assertThat(Set.of(first.get("content").get(0).get("id"), first.get("content").get(1).get("id"),
                    second.get("content").get(0).get("id"))).hasSize(3);
            assertThat(rewards(user, "?size=1000").get("size").asInt()).isEqualTo(50);
            JsonNode far = rewards(user, "?page=" + Integer.MAX_VALUE + "&size=50");
            assertThat(far.get("content")).isEmpty();
            assertThat(far.get("totalElements").asInt()).isEqualTo(3);
            mockMvc.perform(as(user, get("/me/rewards?status=NOPE"))).andExpect(status().isBadRequest());
        }
    }
}
