package com.yadony.api.activation;

import com.yadony.api.alerts.CorridorAlertRepository;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserBlockJpaRepository;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.city.CityRepository;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ActivationRepositoryIT {

    /**
     * Code pays réservé (ISO 3166 « usage privé ») : la base H2 est partagée entre classes, une demande vers le Sénégal
     * laissée par une autre classe faussait les comptes selon l'ordre d'exécution.
     */
    private static final String TEST_COUNTRY = "ZZ";

    @Autowired ActivationRepository repository;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PackageRequestRepository packageRequestRepository;
    @Autowired BidRepository bidRepository;
    @Autowired CorridorAlertRepository corridorAlertRepository;
    @Autowired NegotiationThreadRepository negotiationThreadRepository;
    @Autowired CityRepository cityRepository;
    @Autowired UserBlockJpaRepository userBlockRepository;
    @Autowired JdbcTemplate jdbc;
    ActivationTestData data;

    @BeforeEach
    void setUp() {
        data = new ActivationTestData(userRepository, announcementRepository, packageRequestRepository,
                bidRepository, corridorAlertRepository, negotiationThreadRepository, cityRepository)
                .withBlocks(userBlockRepository);
    }

    private UUID verifiedUser() {
        return data.user(KycStatus.VERIFIED, null, 0);
    }

    @Test
    void hasFirstAction_isZero_forFreshUser() {
        assertThat(repository.hasFirstAction(verifiedUser())).isZero();
    }

    @Test
    void hasFirstAction_isOne_forEachKindOfAction() {
        UUID traveler = verifiedUser();
        data.announcement(traveler, "Paris", "Dakar", "SN", LocalDate.now().plusDays(3), AnnouncementStatus.ACTIVE);
        UUID sender = verifiedUser();
        UUID request = data.packageRequest(sender, "Paris", "Abidjan", LocalDate.now().plusDays(5), PackageRequestStatus.OPEN);
        UUID alerter = verifiedUser();
        data.corridorAlert(alerter);
        UUID bidder = verifiedUser();
        data.bid(bidder, data.announcement(verifiedUser(), "Lyon", "Bamako", "ML",
                LocalDate.now().plusDays(4), AnnouncementStatus.ACTIVE));
        UUID negotiator = verifiedUser();
        data.negotiationThread(negotiator, request);

        assertThat(repository.hasFirstAction(traveler)).isEqualTo(1);
        assertThat(repository.hasFirstAction(sender)).isEqualTo(1);
        assertThat(repository.hasFirstAction(alerter)).isEqualTo(1);
        assertThat(repository.hasFirstAction(bidder)).isEqualTo(1);
        assertThat(repository.hasFirstAction(negotiator)).isEqualTo(1);
    }

    @Test
    void hasFirstAction_ignoresSoftDeletedAndDrafts() {
        UUID u = verifiedUser();
        data.announcement(u, "Paris", "Dakar", "SN", LocalDate.now().plusDays(3), AnnouncementStatus.DRAFT);
        data.softDeleteAnnouncement(
                data.announcement(u, "Paris", "Dakar", "SN", LocalDate.now().plusDays(3), AnnouncementStatus.ACTIVE));
        assertThat(repository.hasFirstAction(u)).isZero();
    }

    @Test
    void tripsTowards_matchesCountryCode_orCityCountry_withinWindow_excludingOwnTrips() {
        UUID me = verifiedUser();
        UUID other = verifiedUser();
        data.city("Yamoussoukro-test", "CI");
        UUID first = data.announcement(other, "Paris", "Abidjan", "CI", LocalDate.now().plusDays(2), AnnouncementStatus.ACTIVE);
        data.announcement(other, "Lyon", "Yamoussoukro-test", null, LocalDate.now().plusDays(10), AnnouncementStatus.ACTIVE);
        data.announcement(other, "Paris", "Abidjan", "CI", LocalDate.now().plusDays(40), AnnouncementStatus.ACTIVE);
        data.announcement(me, "Paris", "Abidjan", "CI", LocalDate.now().plusDays(2), AnnouncementStatus.ACTIVE);
        data.announcement(other, "Paris", "Dakar", "SN", LocalDate.now().plusDays(2), AnnouncementStatus.ACTIVE);
        data.announcement(other, "Paris", "Abidjan", "CI", LocalDate.now().plusDays(3), AnnouncementStatus.CANCELLED);

        LocalDate from = LocalDate.now();
        LocalDate to = from.plusDays(15);
        assertThat(repository.countTripsTowards("CI", from, to, me)).isEqualTo(2);
        var rows = repository.findTripsTowards("CI", from, to, me, 3);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getDepartureDate()).isBefore(rows.get(1).getDepartureDate());
        assertThat(UUID.fromString(rows.get(0).getId())).isEqualTo(first);
        assertThat(rows.get(0).getAvailableKg().doubleValue()).isEqualTo(10.0);
        assertThat(rows.get(0).getCurrency()).isNotBlank();
    }

    @Test
    void tripsTowards_respectsLimit() {
        UUID me = verifiedUser();
        UUID other = verifiedUser();
        for (int i = 1; i <= 4; i++) {
            data.announcement(other, "Paris", "Abidjan", "CI", LocalDate.now().plusDays(i), AnnouncementStatus.ACTIVE);
        }
        LocalDate from = LocalDate.now();
        assertThat(repository.findTripsTowards("CI", from, from.plusDays(15), me, 3)).hasSize(3);
        assertThat(repository.countTripsTowards("CI", from, from.plusDays(15), me)).isEqualTo(4);
    }

    @Test
    void packagesTowards_resolveCountryThroughCities_openOnly() {
        UUID me = verifiedUser();
        UUID other = verifiedUser();
        data.city("Thies-test", TEST_COUNTRY);
        UUID open = data.packageRequest(other, "Paris", "Thies-test", LocalDate.now().plusDays(4), PackageRequestStatus.OPEN);
        data.packageRequest(other, "Paris", "Thies-test", LocalDate.now().plusDays(6), PackageRequestStatus.NEGOTIATING);
        data.packageRequest(other, "Paris", "Thies-test", LocalDate.now().plusDays(6), PackageRequestStatus.CANCELLED);
        data.packageRequest(me, "Paris", "Thies-test", LocalDate.now().plusDays(6), PackageRequestStatus.OPEN);

        LocalDate from = LocalDate.now();
        LocalDate to = from.plusDays(15);
        assertThat(repository.countPackagesTowards(TEST_COUNTRY, from, to, me)).isEqualTo(2);
        var rows = repository.findPackagesTowards(TEST_COUNTRY, from, to, me, 3);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getWeightKg().doubleValue()).isEqualTo(2.0);
        assertThat(UUID.fromString(rows.get(0).getId())).isEqualTo(open);
    }

    @Test
    void packagesTowards_includeFlexibleDateRequests_sortedLast() {
        UUID me = verifiedUser();
        UUID other = verifiedUser();
        data.city("Thies-flex", TEST_COUNTRY);
        UUID flexible = data.packageRequest(other, "Paris", "Thies-flex", null, PackageRequestStatus.OPEN);
        UUID dated = data.packageRequest(other, "Paris", "Thies-flex", LocalDate.now().plusDays(4), PackageRequestStatus.OPEN);

        LocalDate from = LocalDate.now();
        LocalDate to = from.plusDays(15);
        assertThat(repository.countPackagesTowards(TEST_COUNTRY, from, to, me)).isEqualTo(2);
        var rows = repository.findPackagesTowards(TEST_COUNTRY, from, to, me, 3);
        // « Date flexible » : compte dans la fenêtre, mais passe après les demandes datées.
        assertThat(rows).extracting(r -> UUID.fromString(r.getId())).containsExactly(dated, flexible);
        assertThat(rows.get(1).getDesiredDate()).isNull();
    }

    @Test
    void candidates_firstAndSecondReminders() {
        Instant now = Instant.now();
        UUID due1 = data.user(KycStatus.VERIFIED, now.minus(30, ChronoUnit.HOURS), 0);
        UUID notYet = data.user(KycStatus.VERIFIED, now.minus(10, ChronoUnit.HOURS), 0);
        UUID due2 = data.user(KycStatus.VERIFIED, now.minus(80, ChronoUnit.HOURS), 1);
        data.reminded(due2, 1, now.minus(56, ChronoUnit.HOURS));
        UUID secondTooEarly = data.user(KycStatus.VERIFIED, now.minus(50, ChronoUnit.HOURS), 1);
        data.reminded(secondTooEarly, 1, now.minus(26, ChronoUnit.HOURS));
        UUID done = data.user(KycStatus.VERIFIED, now.minus(100, ChronoUnit.HOURS), 2);
        UUID notVerified = data.user(KycStatus.PENDING, now.minus(100, ChronoUnit.HOURS), 0);
        UUID noDate = data.user(KycStatus.VERIFIED, null, 0);

        var ids = repository.findFirstActionReminderCandidates(now.minus(24, ChronoUnit.HOURS),
                now.minus(72, ChronoUnit.HOURS), now.minus(48, ChronoUnit.HOURS));

        assertThat(ids).contains(due1, due2).doesNotContain(notYet, secondTooEarly, done, notVerified, noDate);
    }

    /** Compte non vérifié créé il y a {@code age}, avec ce compteur de relances. */
    private UUID unverifiedUser(java.time.Duration age, int reminderCount) {
        UUID id = data.user(KycStatus.NOT_STARTED, null, reminderCount);
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(age)), id);
        return id;
    }

    private java.util.List<UUID> unverifiedCandidates(Instant now) {
        return repository.findUnverifiedFirstActionReminderCandidates(now.minus(24, ChronoUnit.HOURS),
                now.minus(72, ChronoUnit.HOURS), now.minus(48, ChronoUnit.HOURS), now.minus(7, ChronoUnit.DAYS));
    }

    @Test
    void unverifiedCandidates_firstAndSecondReminders_withinAgeBound() {
        Instant now = Instant.now();
        UUID due1 = unverifiedUser(java.time.Duration.ofHours(30), 0);
        UUID notYet = unverifiedUser(java.time.Duration.ofHours(10), 0);
        UUID tooOld = unverifiedUser(java.time.Duration.ofDays(20), 0);
        UUID due2 = unverifiedUser(java.time.Duration.ofHours(80), 1);
        data.reminded(due2, 1, now.minus(56, ChronoUnit.HOURS));
        UUID secondTooEarly = unverifiedUser(java.time.Duration.ofHours(80), 1);
        data.reminded(secondTooEarly, 1, now.minus(26, ChronoUnit.HOURS));
        UUID finished = unverifiedUser(java.time.Duration.ofHours(100), 2);

        assertThat(unverifiedCandidates(now)).contains(due1, due2)
                .doesNotContain(notYet, tooOld, secondTooEarly, finished);
    }

    @Test
    void unverifiedCandidates_excludeVerifiedActedAndKycReminderFlow() {
        Instant now = Instant.now();
        UUID verified = verifiedUser();
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(now.minus(30, ChronoUnit.HOURS)), verified);
        UUID acted = unverifiedUser(java.time.Duration.ofHours(30), 0);
        data.corridorAlert(acted);
        UUID inKycFlow = unverifiedUser(java.time.Duration.ofHours(30), 0);
        jdbc.update("UPDATE users SET kyc_reminder_anchor_at = ? WHERE id = ?",
                java.sql.Timestamp.from(now.minus(30, ChronoUnit.HOURS)), inKycFlow);

        assertThat(unverifiedCandidates(now)).doesNotContain(verified, acted, inKycFlow);
    }

    @Test
    void candidates_excludeUserWithFirstAction() {
        Instant now = Instant.now();
        UUID acted = data.user(KycStatus.VERIFIED, now.minus(30, ChronoUnit.HOURS), 0);
        data.corridorAlert(acted);
        var ids = repository.findFirstActionReminderCandidates(now.minus(24, ChronoUnit.HOURS),
                now.minus(72, ChronoUnit.HOURS), now.minus(48, ChronoUnit.HOURS));
        assertThat(ids).doesNotContain(acted);
    }

    @Test
    void candidates_secondReminderWaits48hAfterTheFirst_evenForOldKyc() {
        Instant now = Instant.now();
        UUID justReminded = data.user(KycStatus.VERIFIED, now.minus(10, ChronoUnit.DAYS), 0);
        data.reminded(justReminded, 1, now.minus(1, ChronoUnit.HOURS));
        UUID remindedLongAgo = data.user(KycStatus.VERIFIED, now.minus(10, ChronoUnit.DAYS), 0);
        data.reminded(remindedLongAgo, 1, now.minus(49, ChronoUnit.HOURS));

        var ids = repository.findFirstActionReminderCandidates(now.minus(24, ChronoUnit.HOURS),
                now.minus(72, ChronoUnit.HOURS), now.minus(48, ChronoUnit.HOURS));

        assertThat(ids).contains(remindedLongAgo).doesNotContain(justReminded);
    }

    @Test
    void opportunities_excludeBlockedUsers_bothWays() {
        UUID me = verifiedUser();
        UUID iBlocked = verifiedUser();
        UUID blockedMe = verifiedUser();
        UUID neutral = verifiedUser();
        LocalDate from = LocalDate.now();
        LocalDate to = from.plusDays(15);
        // Des trajets et demandes déjà committés par d'autres tests de la suite comptent aussi : on mesure
        // l'écart apporté par les données de ce test, pas un total absolu.
        long tripsBefore = repository.countTripsTowards("SN", from, to, me);
        long packagesBefore = repository.countPackagesTowards("SN", from, to, me);
        data.block(me, iBlocked);
        data.block(blockedMe, me);
        data.city("Kaolack-test", "SN");
        for (UUID owner : new UUID[] {iBlocked, blockedMe, neutral}) {
            data.announcement(owner, "Paris", "Dakar", "SN", LocalDate.now().plusDays(3), AnnouncementStatus.ACTIVE);
            data.packageRequest(owner, "Paris", "Kaolack-test", LocalDate.now().plusDays(3), PackageRequestStatus.OPEN);
        }

        assertThat(repository.countTripsTowards("SN", from, to, me)).isEqualTo(tripsBefore + 1);
        assertThat(repository.findTripsTowards("SN", from, to, me, 100_000)).hasSize((int) tripsBefore + 1);
        assertThat(repository.countPackagesTowards("SN", from, to, me)).isEqualTo(packagesBefore + 1);
        assertThat(repository.findPackagesTowards("SN", from, to, me, 100_000)).hasSize((int) packagesBefore + 1);
    }
}
