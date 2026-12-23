package com.yadony.api.tracking.declaration;

import com.yadony.api.admin.AdminAlertRepository;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationScope;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.cancellation.DeliveryNoShowTypes;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.notifications.NotificationDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * La tâche des relances avec le VRAI gestionnaire de transactions (contexte Spring, profil test, H2) : un colis qui
 * ne peut pas être interrogé (signalement d'absence ouvert) est ignoré sans ERROR dans les journaux. Le service
 * déclaré {@code @Transactional} rejoint la transaction {@code REQUIRES_NEW} du runner : sans {@code noRollbackFor},
 * l'exception métier marquait la transaction partagée rollback-only et le commit levait
 * {@code UnexpectedRollbackException}, journalisée en ERROR (donc un événement Sentry par colis, toutes les 15 min).
 */
@SpringBootTest
@ActiveProfiles("test")
class DeclarationReminderRollbackIT {

    @Autowired DeclarationReminderRunner runner;
    @Autowired HandoverDeclarationRepository declarations;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired CancellationRepository cancellationRepository;
    @Autowired AdminAlertRepository adminAlerts;
    @MockBean NotificationDispatcher notificationDispatcher;

    private ListAppender<ILoggingEvent> logs;
    private Logger runnerLogger;

    @BeforeEach
    void captureLogs() {
        when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
        runnerLogger = (Logger) LoggerFactory.getLogger(DeclarationReminderRunner.class);
        logs = new ListAppender<>();
        logs.start();
        runnerLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        runnerLogger.detachAppender(logs);
        TestMessages.clearRequest();
    }

    @Test
    void handoverQuestion_withOpenAbsenceReport_isSkippedWithoutErrorOrRollbackNoise() {
        UserEntity sender = user("Awa", Role.SENDER);
        UserEntity traveler = user("Moussa", Role.TRAVELER);
        AnnouncementEntity announcement = announcement(traveler, LocalDate.now().plusDays(2), null);
        BidEntity bid = bid(announcement, sender, BidStatus.ACCEPTED);
        bid.setHandoverDeadline(LocalDateTime.now(ZoneOffset.UTC).plusHours(1));
        bidRepository.save(bid);
        absence(bid, CancellationScope.HANDOVER, CancellationReason.SENDER_NO_SHOW.name());

        runner.askSendersDue(Instant.now());

        assertThat(errorsAbout(bid)).isEmpty();
        assertThat(declarations.findOpenByBidIdAndStage(bid.getId(), DeclarationStage.HANDOVER)).isEmpty();
    }

    @Test
    void handoverQuestion_withoutAbsenceReport_createsTheDeclarationInARealTransaction() {
        UserEntity sender = user("Awa", Role.SENDER);
        UserEntity traveler = user("Moussa", Role.TRAVELER);
        AnnouncementEntity announcement = announcement(traveler, LocalDate.now().plusDays(2), null);
        BidEntity bid = bid(announcement, sender, BidStatus.ACCEPTED);
        bid.setHandoverDeadline(LocalDateTime.now(ZoneOffset.UTC).plusHours(1));
        bidRepository.save(bid);

        // Une heure de la journée hors pause de nuit à Paris : la question part dans le même passage.
        runner.askSendersDue(Instant.now());

        assertThat(errorsAbout(bid)).isEmpty();
        assertThat(declarations.findOpenByBidIdAndStage(bid.getId(), DeclarationStage.HANDOVER)).isPresent()
                .get().extracting(HandoverDeclarationEntity::getStatus).isEqualTo(DeclarationStatus.ASKED);
    }

    @Test
    void deliveryQuestion_withOpenRecipientAbsenceReport_isSkippedWithoutErrorOrRollbackNoise() {
        UserEntity sender = user("Awa", Role.SENDER);
        UserEntity traveler = user("Moussa", Role.TRAVELER);
        AnnouncementEntity announcement = announcement(traveler, LocalDate.now().minusDays(5), LocalDate.now().minusDays(3));
        BidEntity bid = bid(announcement, sender, BidStatus.IN_TRANSIT);
        absence(bid, CancellationScope.DELIVERY, DeliveryNoShowTypes.REASON_RECIPIENT_NO_SHOW);

        runner.askTravelersDeliveryDue(Instant.now());

        assertThat(errorsAbout(bid)).isEmpty();
        assertThat(declarations.findOpenByBidIdAndStage(bid.getId(), DeclarationStage.DELIVERY)).isEmpty();
    }

    @Test
    void deliveryQuestion_withoutAbsenceReport_createsTheDeclarationInARealTransaction() {
        UserEntity sender = user("Awa", Role.SENDER);
        UserEntity traveler = user("Moussa", Role.TRAVELER);
        AnnouncementEntity announcement = announcement(traveler, LocalDate.now().minusDays(5), LocalDate.now().minusDays(3));
        BidEntity bid = bid(announcement, sender, BidStatus.IN_TRANSIT);

        runner.askTravelersDeliveryDue(Instant.now());

        assertThat(errorsAbout(bid)).isEmpty();
        assertThat(declarations.findOpenByBidIdAndStage(bid.getId(), DeclarationStage.DELIVERY)).isPresent();
    }

    /**
     * Déclaration déjà relancée sans fin par l'ancien rythme (60 envois) : au premier passage après le correctif, plus
     * rien ne part au voyageur, la question reste posée et l'équipe reçoit une seule alerte, même si la tâche repasse.
     */
    @Test
    void deliveryQuestion_neverAnswered_stopsForGood_andRaisesOneAdminAlert() {
        UserEntity sender = user("Awa", Role.SENDER);
        UserEntity traveler = user("Moussa", Role.TRAVELER);
        AnnouncementEntity announcement = announcement(traveler, LocalDate.now().minusDays(9), LocalDate.now().minusDays(8));
        BidEntity bid = bid(announcement, sender, BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity asked = new HandoverDeclarationEntity();
        asked.setBidId(bid.getId());
        asked.setAnnouncementId(announcement.getId());
        asked.setStage(DeclarationStage.DELIVERY);
        asked.setDeclaredBy(DeclarationParty.TRAVELER);
        asked.setStatus(DeclarationStatus.ASKED);
        asked.setReminderCount(60);
        asked.setNextReminderAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        UUID declarationId = declarations.saveAndFlush(asked).getId();

        runner.remindDue(Instant.now());
        runner.askTravelersDeliveryDue(Instant.now());
        runner.remindDue(Instant.now().plus(Duration.ofDays(3)));

        assertThat(errorsAbout(bid)).isEmpty();
        verify(notificationDispatcher, never()).notifyUser(eq(traveler.getId()), any(), any(), any());
        HandoverDeclarationEntity after = declarations.findById(declarationId).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(after.getNextReminderAt()).isNull();
        assertThat(adminAlerts.findByTypeAndResolved("DELIVERY_UNANSWERED_" + bid.getId(), false)).hasSize(1);
    }

    /** Événements ERROR du runner qui concernent ce colis (la base de test est partagée avec d'autres tests). */
    private List<ILoggingEvent> errorsAbout(BidEntity bid) {
        return logs.list.stream()
                .filter(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
                .filter(e -> e.getFormattedMessage().contains(bid.getId().toString()))
                .toList();
    }

    private void absence(BidEntity bid, CancellationScope scope, String reason) {
        CancellationEntity c = new CancellationEntity();
        c.setBidId(bid.getId());
        c.setCancelledBy(UUID.randomUUID());
        c.setReason(reason);
        c.setScope(scope);
        c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
        c.setContestationDeadline(OffsetDateTime.now().plusHours(22));
        cancellationRepository.saveAndFlush(c);
    }

    private UserEntity user(String firstName, Role role) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-reminder-" + UUID.randomUUID());
        u.setFirstName(firstName);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.PENDING);
        Set<Role> roles = new HashSet<>();
        roles.add(role);
        u.setRoles(roles);
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private AnnouncementEntity announcement(UserEntity traveler, LocalDate departure, LocalDate arrival) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(departure);
        a.setArrivalDate(arrival);
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.save(a);
    }

    private BidEntity bid(AnnouncementEntity announcement, UserEntity sender, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(status);
        bid.setRecipientName("Fatou Diop");
        bid.setRecipientPhone("+221 77 123 45 67");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        bid.setTrackingNumber("DON-" + suffix);
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setConfirmationCode("123456");
        return bidRepository.save(bid);
    }
}
