package com.yadony.api.referral;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.referral.events.ReferralRewardAvailableEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Plafond de filleuls récompensés sur un vrai PostgreSQL (Flyway V442 : colonnes figées, statut CAPPED).
 *
 * <p>Deux filleuls du même parrain voient leur premier envoi livré en même temps alors qu'il ne reste
 * qu'une place : le verrou de la ligne du parrain sérialise le comptage, une récompense est
 * {@code AVAILABLE}, l'autre {@code CAPPED}. Sans ce verrou, les deux comptages voient la même place libre.
 * Classe à part de {@link ReferralRewardEndToEndIT} (H2, identifiants sans utilisateur) : ici les clés
 * étrangères sont réelles.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@RecordApplicationEvents
@DisplayName("Parrainage : plafond de récompenses sous concurrence (PostgreSQL)")
class ReferralRewardCapPostgresIT {

    private static final int ROUNDS = 5;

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

    @Autowired private DeliveryConfirmedReferralListener listener;
    @Autowired private ReferralInvitationRepository invitationRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CacheManager cacheManager;
    @Autowired private ApplicationEvents events;

    @MockitoBean private BidRepository bidRepository;
    @MockitoBean private NotificationDispatcher notificationDispatcher;

    @BeforeEach
    void capAtTwoRewards() {
        jdbc.update("UPDATE reward_settings SET max_rewarded_referees = 2");
        cacheManager.getCache("reward-settings").clear();
        when(bidRepository.countByStatusAndSenderId(eq(BidStatus.COMPLETED), any())).thenReturn(1L);
        when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
    }

    private UserEntity persistUser(String firstName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("reward-cap-it-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName("Test");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.PENDING);
        user.setRoles(Set.of(Role.SENDER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UUID invitation(UUID referrerId, UUID refereeId, String status, ReferralRewardStatus rewardStatus,
                            ReferralRewardChoice choice) {
        ReferralInvitationEntity inv = new ReferralInvitationEntity();
        inv.setReferrerUserId(referrerId);
        inv.setRefereeUserId(refereeId);
        inv.setStatus(status);
        inv.setRewardStatus(rewardStatus);
        inv.setRewardChoice(choice);
        return invitationRepository.saveAndFlush(inv).getId();
    }

    @Test
    @DisplayName("twoRefereesDeliveredTogether_oneSlotLeft_onlyOneRewarded : une AVAILABLE, une CAPPED, un seul événement")
    void twoRefereesDeliveredTogether_oneSlotLeft_onlyOneRewarded() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                UserEntity referrer = persistUser("Marc");
                UserEntity alreadyRewarded = persistUser("Ancien");
                UserEntity refereeA = persistUser("Awa");
                UserEntity refereeB = persistUser("Binta");
                // Une place sur deux déjà prise : il en reste une.
                invitation(referrer.getId(), alreadyRewarded.getId(), "REWARDED", ReferralRewardStatus.CHOSEN,
                        ReferralRewardChoice.WALLET_CREDIT);
                UUID invA = invitation(referrer.getId(), refereeA.getId(), "SIGNED_UP", ReferralRewardStatus.NONE, null);
                UUID invB = invitation(referrer.getId(), refereeB.getId(), "SIGNED_UP", ReferralRewardStatus.NONE, null);

                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> done = new ArrayList<>();
                for (UserEntity referee : List.of(refereeA, refereeB)) {
                    done.add(pool.submit(() -> {
                        start.await();
                        listener.onDeliveryConfirmed(
                                new DeliveryConfirmedEvent(UUID.randomUUID(), referee.getId(), UUID.randomUUID()));
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> f : done) {
                    f.get(30, TimeUnit.SECONDS);
                }

                ReferralInvitationEntity a = invitationRepository.findById(invA).orElseThrow();
                ReferralInvitationEntity b = invitationRepository.findById(invB).orElseThrow();
                assertThat(List.of(a.getRewardStatus(), b.getRewardStatus()))
                        .as("tour %d", round)
                        .containsExactlyInAnyOrder(ReferralRewardStatus.AVAILABLE, ReferralRewardStatus.CAPPED);
                assertThat(a.getStatus()).isEqualTo("FIRST_DELIVERY");
                assertThat(b.getStatus()).isEqualTo("FIRST_DELIVERY");

                ReferralInvitationEntity rewarded = a.getRewardStatus() == ReferralRewardStatus.AVAILABLE ? a : b;
                ReferralInvitationEntity capped = rewarded == a ? b : a;
                assertThat(rewarded.getRewardWalletAmount()).isEqualByComparingTo("5.00");
                assertThat(rewarded.getRewardValidityMonths()).isEqualTo(6);
                assertThat(capped.getRewardWalletAmount()).isNull();
                assertThat(capped.getRewardAvailableAt()).isNull();
                assertThat(events.stream(ReferralRewardAvailableEvent.class)
                        .filter(e -> e.referrerUserId().equals(referrer.getId())))
                        .hasSize(1);
                assertThat(invitationRepository.countByReferrerUserIdAndRewardStatusIn(referrer.getId(),
                        Set.of(ReferralRewardStatus.AVAILABLE, ReferralRewardStatus.CHOSEN))).isEqualTo(2);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
