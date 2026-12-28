package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.tracking.AbsenceReportLookup;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import com.yadony.api.tracking.declaration.events.DeliveryQuestionUnansweredEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tâche des relances (§ 5.7). Le runner est exercé avec le vrai {@link HandoverDeclarationService} (dépôts mockés) :
 * on vérifie ce qui est écrit et publié, pas seulement les délégations.
 */
@ExtendWith(MockitoExtension.class)
class DeclarationReminderRunnerTest {

    /** 1er décembre 2026, 10:00 UTC = 11:00 à Paris : hors pause de nuit. */
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    @Mock HandoverDeclarationRepository declarations;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock TrackingEventRepository trackingEvents;
    @Mock ParcelTransitions parcelTransitions;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock AbsenceReportLookup absenceReportLookup;
    @Mock DeclarationDisputeLookup disputeLookup;
    @Mock PlatformTransactionManager transactionManager;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();
    private final UUID declId = UUID.randomUUID();

    private BidEntity bid;
    private AnnouncementEntity announcement;
    private DeclarationReminderRunner runner;

    @BeforeEach
    void setUp() {
        bid = bid(bidId);
        bid.setHandoverDeadline(NOW_UTC.plusMinutes(90));
        announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setTravelerId(travelerId);
        announcement.setTimezone("Europe/Paris");
        announcement.setArrivalCity("Dakar");
        announcement.setArrivalCountryCode("SN");
        announcement.setDepartureDate(LocalDate.of(2026, 12, 2));
        announcement.setDepartureTime(LocalTime.of(10, 0));

        lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        lenient().when(announcementRepository.findById(annId)).thenReturn(Optional.of(announcement));
        lenient().when(announcementRepository.findTimezoneByCityName("Dakar", "SN"))
                .thenReturn(Optional.of("Africa/Dakar"));
        lenient().when(userRepository.findById(senderId)).thenReturn(Optional.of(user(senderId, "Awa Diallo")));
        lenient().when(userRepository.findById(travelerId)).thenReturn(Optional.of(user(travelerId, "Moussa Traoré")));
        lenient().when(declarations.findBidIdById(declId)).thenReturn(Optional.of(bidId));
        lenient().when(declarations.save(any())).thenAnswer(inv -> {
            HandoverDeclarationEntity d = inv.getArgument(0);
            if (d.getId() == null) {
                ReflectionTestUtils.setField(d, "id", declId);
            }
            return d;
        });
        lenient().when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
        runner = runnerFor(realService(NOW));
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    // ── Question à l'expéditeur ──────────────────────────────────────────────

    @Test
    void askSendersDue_twoHoursBeforeDeadline_createsAskedDeclaration() {
        when(declarations.findHandoverAskCandidates(NOW_UTC.plusHours(2), NOW_UTC.minusHours(24))).thenReturn(List.of(bidId));

        runner.askSendersDue(NOW);

        HandoverDeclarationEntity saved = savedDeclaration();
        assertThat(saved.getStage()).isEqualTo(DeclarationStage.HANDOVER);
        assertThat(saved.getDeclaredBy()).isEqualTo(DeclarationParty.SENDER);
        assertThat(saved.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        verify(bidRepository).lockForUpdate(bidId);
    }

    /**
     * Doublon du 24/12 : « Colis remis ? » partait 2 h avant la date limite, en même temps que le rappel « Plus que
     * 2 h pour déposer ». La question est posée dans l'app tout de suite, sa notification attend la date limite.
     */
    @Test
    void askSendersDue_beforeDeadline_asksInTheAppButNotifiesOnlyAtTheDeadline() {
        when(declarations.findHandoverAskCandidates(NOW_UTC.plusHours(2), NOW_UTC.minusHours(24)))
                .thenReturn(List.of(bidId));

        runner.askSendersDue(NOW);

        HandoverDeclarationEntity saved = savedDeclaration();
        assertThat(saved.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(saved.getReminderCount()).isZero();
        assertThat(saved.getNextReminderAt()).isEqualTo(NOW_UTC.plusMinutes(90));
        verify(notificationDispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void askSendersDue_deadlineAlreadyPassed_sendsFirstQuestionImmediately() {
        bid.setHandoverDeadline(NOW_UTC.minusMinutes(5));
        when(declarations.findHandoverAskCandidates(NOW_UTC.plusHours(2), NOW_UTC.minusHours(24)))
                .thenReturn(List.of(bidId));

        runner.askSendersDue(NOW);

        HandoverDeclarationEntity saved = savedDeclaration();
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(), body.capture(),
                eq(Map.of("type", "HANDOVER_CONFIRMATION_PENDING", "bidId", bidId.toString())));
        assertThat(body.getValue()).contains("Avez-vous remis votre colis à Moussa");
        assertThat(saved.getReminderCount()).isEqualTo(1);
        assertThat(saved.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(2));
    }

    @Test
    void askSendersDue_atNight_createsTheQuestionButWaitsForSevenLocal() {
        Instant night = Instant.parse("2026-12-01T22:15:00Z"); // 23:15 à Paris
        bid.setHandoverDeadline(LocalDateTime.ofInstant(night, ZoneOffset.UTC).plusHours(1));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runnerFor(realService(night)).askSendersDue(night);

        HandoverDeclarationEntity saved = savedDeclaration();
        assertThat(saved.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(saved.getReminderCount()).isZero();
        assertThat(saved.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 6, 0));
        verifyNoInteractions(notificationDispatcher);
    }

    /**
     * Correctif du 23/12 : la question repartait toutes les 2 h, puis toutes les heures, sans fin (194 e-mails à la
     * même personne en trois semaines). Elle part une fois, puis trois rappels, puis plus rien.
     */
    @Test
    void cadence_questionThenThreeRemindersThenSilence() {
        Instant start = Instant.parse("2026-12-01T06:00:00Z"); // 07:00 à Paris
        bid.setHandoverDeadline(LocalDateTime.ofInstant(start, ZoneOffset.UTC).plusHours(1));
        DeclarationReminderRunner cadence = runnerFor(realService(start));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));

        cadence.askSendersDue(start); // la question est posée, sa notification attend la date limite
        HandoverDeclarationEntity d = savedDeclaration();
        when(declarations.findById(declId)).thenReturn(Optional.of(d));
        java.util.List<LocalDateTime> next = new java.util.ArrayList<>();
        next.add(d.getNextReminderAt());
        for (int i = 0; i < 10 && d.getNextReminderAt() != null; i++) {
            cadence.remind(declId, d.getNextReminderAt().toInstant(ZoneOffset.UTC));
            next.add(d.getNextReminderAt());
        }

        // Envois à 07:00 UTC (la question, à la date limite), 09:00, 13:00 et le lendemain 07:00 ; un jour de
        // silence, puis rien.
        assertThat(next).containsExactly(LocalDateTime.of(2026, 12, 1, 7, 0),
                LocalDateTime.of(2026, 12, 1, 9, 0), LocalDateTime.of(2026, 12, 1, 13, 0),
                LocalDateTime.of(2026, 12, 2, 7, 0), LocalDateTime.of(2026, 12, 3, 7, 0), null);
        verify(notificationDispatcher, times(4)).notifyUser(eq(senderId), anyString(), anyString(), anyMap());
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.ASKED);
    }

    @Test
    void askSendersDue_departAlreadyScanned_doesNothing() {
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));
        when(trackingEvents.existsByBidIdAndEventType(bidId, TrackingEventType.DEPART)).thenReturn(true);

        runner.askSendersDue(NOW);

        verify(declarations, never()).save(any());
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void askSendersDue_deadlineMoreThanTwoHoursAway_doesNothing() {
        bid.setHandoverDeadline(NOW_UTC.plusHours(3));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askSendersDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askSendersDue_tripAlreadyDeparted_doesNothing() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 30));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askSendersDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askSendersDue_bidVanishedOrWithoutAnnouncement_doesNothing() {
        UUID ghost = UUID.randomUUID();
        BidEntity orphan = bid(UUID.randomUUID());
        orphan.setAnnouncementId(UUID.randomUUID());
        orphan.setHandoverDeadline(NOW_UTC.plusHours(1));
        when(bidRepository.findById(ghost)).thenReturn(Optional.empty());
        when(bidRepository.findById(orphan.getId())).thenReturn(Optional.of(orphan));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(ghost, orphan.getId()));

        runner.askSendersDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askSendersDue_absenceReportOpen_isSkippedWithoutError() {
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId));
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.HANDOVER)).thenReturn(true);

        runner.askSendersDue(NOW);

        verify(declarations, never()).save(any());
    }

    // ── Relances ─────────────────────────────────────────────────────────────

    @Test
    void remind_firstNotification_isNotFlaggedAsAReminder() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        d.setReminderCount(0);

        runner.remind(declId, NOW);

        // Pas de drapeau : c'est la seule notification de la question qui part aussi par e-mail.
        assertThat(sentTo(senderId)).doesNotContainKey("reminder");
        assertThat(d.getReminderCount()).isEqualTo(1);
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(2));
    }

    @Test
    void remind_followingNotifications_areFlaggedAsReminders() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        d.setReminderCount(1);

        runner.remind(declId, NOW);

        assertThat(sentTo(travelerId)).isEqualTo(Map.of("type", "HANDOVER_CONFIRMATION_PENDING",
                "bidId", bidId.toString(), "reminder", "true"));
        assertThat(d.getReminderCount()).isEqualTo(2);
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(4));
    }

    /** Quatre envois restés sans réponse, ou une déclaration relancée sans fin par l'ancien rythme (60 envois). */
    @ParameterizedTest
    @ValueSource(ints = {4, 60})
    void remind_deliveryQuestionNeverAnswered_stopsAndTellsTheTeam(int alreadySent) {
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED);
        d.setReminderCount(alreadySent);

        runner.remind(declId, NOW);

        verify(notificationDispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
        // La question reste posée dans l'app : seule la relance s'arrête.
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(d.getNextReminderAt()).isNull();
        verify(eventPublisher).publishEvent(new DeliveryQuestionUnansweredEvent(bidId, senderId, travelerId));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_QUESTION_UNANSWERED"), isNull(),
                anyMap());
    }

    /** Remise : pas d'alerte ici, le litige « remise non confirmée » s'ouvre 24 h après le départ. */
    @ParameterizedTest
    @EnumSource(value = DeclarationStatus.class, names = {"ASKED", "PENDING"})
    void remind_handoverNeverAnswered_stopsSilently(DeclarationStatus status) {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, status);
        d.setReminderCount(4);

        runner.remind(declId, NOW);

        verify(notificationDispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
        assertThat(d.getStatus()).isEqualTo(status);
        assertThat(d.getNextReminderAt()).isNull();
        verify(eventPublisher, never()).publishEvent(any(DeliveryQuestionUnansweredEvent.class));
    }

    @Test
    void remind_askedQuestionAfterNotYet_endsTheSnooze_cadenceUnchanged() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        d.setReminderCount(1);
        d.setRespondedAt(NOW_UTC.minusHours(2));

        runner.remind(declId, NOW);

        // Question reposée : plus de report, la fenêtre de l'app peut revenir ; rythme identique.
        assertThat(d.getRespondedAt()).isNull();
        assertThat(d.getReminderCount()).isEqualTo(2);
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(4));
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(), anyString(), anyMap());
    }

    @Test
    void remind_pendingDeclaration_keepsItsRespondedAt() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        LocalDateTime responded = NOW_UTC.minusHours(3);
        d.setRespondedAt(responded);

        runner.remind(declId, NOW);

        assertThat(d.getRespondedAt()).isEqualTo(responded);
    }

    @Test
    void remind_at2315Paris_nextReminderAt0700() {
        Instant late = Instant.parse("2026-12-01T22:15:00Z"); // 23:15 à Paris
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        d.setNextReminderAt(LocalDateTime.ofInstant(late, ZoneOffset.UTC).minusMinutes(5));

        runner.remind(declId, late);

        // 23:15 + 2 h tombe dans la pause : 07:00 à Paris le 2 décembre = 06:00 UTC.
        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 6, 0));
        assertThat(d.getReminderCount()).isEqualTo(1);
    }

    @Test
    void remind_supersededDeclaration_sendsNothing() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.SUPERSEDED);

        runner.remind(declId, NOW);

        verifyNoInteractions(notificationDispatcher);
        verify(declarations, never()).save(any());
        assertThat(d.getReminderCount()).isZero();
    }

    @Test
    void remind_bidNoLongerAccepted_closesTheDeclarationAndSendsNothing() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        bid.setStatus(BidStatus.CANCELLED);

        runner.remind(declId, NOW);

        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        assertThat(d.getNextReminderAt()).isNull();
        verify(notificationDispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void remind_payloadTypeIsHandoverConfirmationPending() {
        declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);

        runner.remind(declId, NOW);

        Map<String, String> data = sentTo(senderId);
        assertThat(data).containsEntry("type", "HANDOVER_CONFIRMATION_PENDING")
                .containsEntry("bidId", bidId.toString());
    }

    @Test
    void remind_askedHandover_asksTheSenderWhetherHeHandedOver() {
        declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);

        runner.remind(declId, NOW);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("Avez-vous remis votre colis à Moussa");
    }

    @Test
    void remind_pendingHandover_tellsTheTravelerTheSenderSaysHeHandedOver() {
        declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);

        runner.remind(declId, NOW);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("Awa").contains("vous avoir donné");
    }

    @Test
    void remind_pendingDelivery_remindsTheSenderAt24hThen44hThenStops() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        d.setDeclaredAt(NOW_UTC.minusHours(24));
        d.setReminderCount(0);

        runner.remind(declId, NOW);

        // « X dit avoir livré » est déjà parti (e-mail compris) à la déclaration : ceci est un rappel.
        assertThat(sentTo(senderId)).containsEntry("type", "HANDOVER_CONFIRMATION_PENDING")
                .containsEntry("reminder", "true");
        assertThat(d.getReminderCount()).isEqualTo(1);
        // 44 h après la déclaration = 06:00 UTC le 2 décembre = 06:00 à Dakar : pause de nuit, donc 07:00.
        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 7, 0));

        d.setNextReminderAt(NOW_UTC.minusMinutes(1));
        runner.remind(declId, NOW);

        assertThat(d.getReminderCount()).isEqualTo(2);
        assertThat(d.getNextReminderAt()).isNull();
    }

    @Test
    void remind_pendingDeliveryReminderInTheNight_goesAtSevenLocal() {
        bid.setStatus(BidStatus.ARRIVED);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        d.setDeclaredAt(LocalDateTime.of(2026, 11, 30, 3, 30)); // +44 h = 1er décembre 23:30 à Dakar
        d.setReminderCount(0);

        runner.remind(declId, NOW);

        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 7, 0));
    }

    @Test
    void remind_pendingDeliveryWithoutDeclaredAt_fallsBackOnNow() {
        bid.setStatus(BidStatus.ARRIVED);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        d.setDeclaredAt(null);
        d.setReminderCount(0);

        runner.remind(declId, NOW);

        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(44).withHour(7).withMinute(0));
    }

    @Test
    void remind_askedDelivery_asksTheTravelerWhetherHeDelivered() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.ASKED);

        runner.remind(declId, NOW);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("Avez-vous livré le colis de Awa");
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(24));
    }

    @Test
    void remind_notYetDue_sendsNothing() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        d.setNextReminderAt(NOW_UTC.plusMinutes(5));

        runner.remind(declId, NOW);

        verifyNoInteractions(notificationDispatcher);
        assertThat(d.getReminderCount()).isZero();
    }

    @Test
    void remind_deniedDeclaration_dropsItsReminderWithoutSending() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);

        runner.remind(declId, NOW);

        assertThat(d.getNextReminderAt()).isNull();
        verifyNoInteractions(notificationDispatcher);
    }

    @Test
    void remind_unknownDeclarationOrNoReminderPlanned_doesNothing() {
        UUID unknown = UUID.randomUUID();
        when(declarations.findBidIdById(unknown)).thenReturn(Optional.empty());
        runner.remind(unknown, NOW);

        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        d.setNextReminderAt(null);
        runner.remind(declId, NOW);

        verifyNoInteractions(notificationDispatcher);
    }

    @Test
    void remindDue_remindsEachDueDeclaration() {
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        when(declarations.findDueReminders(NOW_UTC)).thenReturn(List.of(d));

        runner.remindDue(NOW);

        assertThat(d.getReminderCount()).isEqualTo(1);
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(), anyString(), anyMap());
    }

    // ── Litige de remise non confirmée ───────────────────────────────────────

    @Test
    void escalate_tripDeparted25hAgo_noDepart_opensHandoverUnconfirmedOnce() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 30));
        announcement.setDepartureTime(LocalTime.of(10, 0)); // 09:00 UTC le 30 : parti depuis 25 h
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        HandoverDeclarationEntity d = savedDeclaration();
        assertThat(d.getStage()).isEqualTo(DeclarationStage.HANDOVER);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.SENDER);
        // Aucune partie n'a déclaré : l'admin affiche une relance automatique (recette du 01/12, D-6).
        assertThat(d.noPartyDeclared()).isTrue();
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(d.getDisputeType()).isEqualTo(DisputeTypes.HANDOVER_UNCONFIRMED);
        ArgumentCaptor<DisputeOpenedEvent> event = ArgumentCaptor.forClass(DisputeOpenedEvent.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue().getType()).isEqualTo(DisputeTypes.HANDOVER_UNCONFIRMED);
        assertThat(event.getValue().getBidId()).isEqualTo(bidId);
        assertThat(event.getValue().getSenderId()).isEqualTo(senderId);
        assertThat(event.getValue().getTravelerId()).isEqualTo(travelerId);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), any(), eq("HANDOVER_UNCONFIRMED_ESCALATED"), any(), anyMap());

        // Deuxième passage : la déclaration CONTESTED existe, aucun second litige.
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(d));
        runner.escalateUnconfirmedHandovers(NOW);
        verify(eventPublisher, times(1)).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_tripDeparted23hAgo_doesNothing() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 30));
        announcement.setDepartureTime(LocalTime.of(12, 0)); // 11:00 UTC le 30 : parti depuis 23 h
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        verify(declarations, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_openPendingDeclaration_becomesContestedWithTheDisputeType() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(d));
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(d.getDisputeType()).isEqualTo(DisputeTypes.HANDOVER_UNCONFIRMED);
        assertThat(d.getNextReminderAt()).isNull();
        verify(eventPublisher).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_deniedByTheTraveler_doesNotOpenASecondDispute() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        HandoverDeclarationEntity d = declaration(DeclarationStage.HANDOVER, DeclarationStatus.DENIED);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(d));
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.DENIED);
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_absenceReportOpen_leavesTheDecisionToTheAbsencePath() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.HANDOVER)).thenReturn(true);
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_departScannedOrBidNoLongerAccepted_doesNothing() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));
        when(trackingEvents.existsByBidIdAndEventType(bidId, TrackingEventType.DEPART)).thenReturn(true);
        runner.escalateUnconfirmedHandovers(NOW);

        bid.setStatus(BidStatus.CANCELLED);
        runner.escalateUnconfirmedHandovers(NOW);

        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    /**
     * Recette du 01/12 (M-1) : un litige {@code HANDOVER_UNCONFIRMED} déjà tranché par l'admin (« Classer sans suite »)
     * n'est pas rouvert à neuf au passage suivant. Depuis V408 la base accepte un second litige de ce type : la
     * règle « une seule fois » est tenue ici.
     */
    @Test
    void escalate_handoverUnconfirmedAlreadyDecidedByAdmin_opensNoNewDispute() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        when(disputeLookup.hasAdminDecidedDispute(bidId, List.of(DisputeTypes.HANDOVER_UNCONFIRMED))).thenReturn(true);
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        runner.escalateUnconfirmedHandovers(NOW);

        verify(declarations, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void escalate_flagOff_doesNothing() {
        announcement.setDepartureDate(LocalDate.of(2026, 11, 29));
        DeclarationReminderRunner off = runnerFor(realService(NOW, properties(false)), properties(false));
        when(declarations.findHandoverEscalationCandidates(any())).thenReturn(List.of(bidId));

        off.escalateUnconfirmedHandovers(NOW);

        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    // ── Validation d'office à 48 h ───────────────────────────────────────────

    @Test
    void autoConfirmDue_delegatesToAutoConfirmOrEscalate() {
        HandoverDeclarationService service = mock(HandoverDeclarationService.class);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        when(declarations.findDueAutoConfirm(NOW_UTC)).thenReturn(List.of(d));

        runnerFor(service).autoConfirmDue(NOW);

        verify(service).autoConfirmOrEscalate(declId, NOW);
    }

    // ── Question de livraison au voyageur ────────────────────────────────────

    @Test
    void askTravelersDeliveryDue_afterArrivalDate_createsAskedDelivery() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement.setArrivalDate(LocalDate.of(2026, 11, 30));
        when(declarations.findDeliveryAskCandidates(LocalDate.of(2026, 12, 1), NOW_UTC.minusHours(24))).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        HandoverDeclarationEntity d = savedDeclaration();
        assertThat(d.getStage()).isEqualTo(DeclarationStage.DELIVERY);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.TRAVELER);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        // La question part tout de suite et compte pour la première notification ; premier rappel le lendemain.
        assertThat(d.getReminderCount()).isEqualTo(1);
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(24));
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("Avez-vous livré le colis de Awa");
    }

    @Test
    void askTravelersDeliveryDue_arrivalDayNotOverInArrivalZone_doesNothing() {
        bid.setStatus(BidStatus.ARRIVED);
        announcement.setArrivalDate(LocalDate.of(2026, 12, 1)); // fin de journée à Dakar : 2 décembre 00:00 UTC
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askTravelersDeliveryDue_boatUsesTheLatestArrivalDate() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement.setArrivalDate(LocalDate.of(2026, 11, 25));
        announcement.setArrivalDateMax(LocalDate.of(2026, 12, 3));
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askTravelersDeliveryDue_withoutArrivalDate_usesTheDepartureDate() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement.setArrivalDate(null);
        announcement.setDepartureDate(LocalDate.of(2026, 11, 30));
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        assertThat(savedDeclaration().getStatus()).isEqualTo(DeclarationStatus.ASKED);
    }

    @Test
    void askTravelersDeliveryDue_recipientAbsenceOpenOrParcelNotEnRoute_isSkippedWithoutError() {
        announcement.setArrivalDate(LocalDate.of(2026, 11, 30));
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));
        bid.setStatus(BidStatus.IN_TRANSIT);
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.DELIVERY)).thenReturn(true);
        runner.askTravelersDeliveryDue(NOW);

        bid.setStatus(BidStatus.COMPLETED);
        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
    }

    @Test
    void askTravelersDeliveryDue_deliveryDisputeOpen_doesNothing() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement.setArrivalDate(LocalDate.of(2026, 11, 30));
        HandoverDeclarationEntity contested = declaration(DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested));
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
    }

    /** Recette du 01/12 (M-1) : après un litige de livraison tranché par l'admin, « Oui, livré » serait refusé. */
    @Test
    void askTravelersDeliveryDue_deliveryDisputeDecidedByAdmin_asksNothing() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement.setArrivalDate(LocalDate.of(2026, 11, 30));
        when(disputeLookup.hasAdminDecidedDispute(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES)).thenReturn(true);
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
        verify(notificationDispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void askTravelersDeliveryDue_openDeclarationAlreadyThere_isKeptAsIs() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity d = declaration(DeclarationStage.DELIVERY, DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(d));
        when(declarations.findDeliveryAskCandidates(any(), any())).thenReturn(List.of(bidId));

        runner.askTravelersDeliveryDue(NOW);

        verify(declarations, never()).save(any());
    }

    // ── Un colis en échec ne bloque pas le lot ───────────────────────────────

    @Test
    void oneFailingBid_doesNotStopTheBatch() {
        HandoverDeclarationService service = mock(HandoverDeclarationService.class);
        BidEntity second = bid(UUID.randomUUID());
        second.setHandoverDeadline(NOW_UTC.plusHours(1));
        when(bidRepository.findById(second.getId())).thenReturn(Optional.of(second));
        when(declarations.findHandoverAskCandidates(any(), any())).thenReturn(List.of(bidId, second.getId()));
        doThrow(new IllegalStateException("boom")).when(service).askSender(bidId);

        runnerFor(service).askSendersDue(NOW);

        verify(service).askSender(bidId);
        verify(service).askSender(second.getId());
    }

    @Test
    void oneFailingDeclaration_doesNotStopTheRemindersBatch() {
        HandoverDeclarationEntity broken = declaration(DeclarationStage.HANDOVER, DeclarationStatus.ASKED);
        UUID otherId = UUID.randomUUID();
        UUID otherBid = UUID.randomUUID();
        HandoverDeclarationEntity other = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(other, "id", otherId);
        when(declarations.findBidIdById(otherId)).thenReturn(Optional.of(otherBid));
        when(declarations.findDueReminders(NOW_UTC)).thenReturn(List.of(other, broken));
        when(declarations.findById(otherId)).thenThrow(new IllegalStateException("boom"));

        runner.remindDue(NOW);

        assertThat(broken.getReminderCount()).isEqualTo(1);
    }

    // ── Tâche planifiée ──────────────────────────────────────────────────────

    @Test
    void flagOff_runDoesNothing() {
        DeclarationReminderRunner runnerMock = mock(DeclarationReminderRunner.class);

        new DeclarationReminderScheduler(runnerMock, properties(false)).runAt(NOW);

        verifyNoInteractions(runnerMock);
    }

    @Test
    void scheduler_runsEveryStep_andAFailingStepDoesNotStopTheNext() {
        DeclarationReminderRunner runnerMock = mock(DeclarationReminderRunner.class);
        doThrow(new IllegalStateException("boom")).when(runnerMock).autoConfirmDue(NOW);

        new DeclarationReminderScheduler(runnerMock, properties(true)).runAt(NOW);

        verify(runnerMock).autoConfirmDue(NOW);
        verify(runnerMock).escalateUnconfirmedHandovers(NOW);
        verify(runnerMock).askSendersDue(NOW);
        verify(runnerMock).askTravelersDeliveryDue(NOW);
        verify(runnerMock).remindDue(NOW);
    }

    @Test
    void scheduler_runUsesTheCurrentInstant() {
        DeclarationReminderRunner runnerMock = mock(DeclarationReminderRunner.class);

        new DeclarationReminderScheduler(runnerMock, properties(true)).run();

        verify(runnerMock).remindDue(any(Instant.class));
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private DeclarationReminderRunner runnerFor(HandoverDeclarationService service) {
        return runnerFor(service, properties(true));
    }

    private DeclarationReminderRunner runnerFor(HandoverDeclarationService service, DeclarationProperties props) {
        return new DeclarationReminderRunner(declarations, bidRepository, announcementRepository, trackingEvents,
                userRepository, notificationDispatcher, service, props, transactionManager);
    }

    private HandoverDeclarationService realService(Instant now) {
        return realService(now, properties(true));
    }

    private HandoverDeclarationService realService(Instant now, DeclarationProperties props) {
        return new HandoverDeclarationService(declarations, bidRepository, announcementRepository, userRepository,
                parcelTransitions, trackingEvents, auditService, eventPublisher, notificationDispatcher, props,
                List.of(absenceReportLookup), List.of(disputeLookup), Clock.fixed(now, ZoneOffset.UTC));
    }

    private static DeclarationProperties properties(boolean enabled) {
        return new DeclarationProperties(enabled, Duration.ofHours(2),
                List.of(Duration.ofHours(2), Duration.ofHours(4), Duration.ofHours(18)),
                List.of(Duration.ofHours(24), Duration.ofHours(24), Duration.ofHours(24)),
                Duration.ofHours(24), LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
    }

    private BidEntity bid(UUID id) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", id);
        b.setAnnouncementId(annId);
        b.setSenderId(senderId);
        b.setWeightKg(BigDecimal.valueOf(5));
        b.setStatus(BidStatus.ACCEPTED);
        return b;
    }

    /** Déclaration stubbée, relance échue (une minute de retard). */
    private HandoverDeclarationEntity declaration(DeclarationStage stage, DeclarationStatus status) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", declId);
        d.setBidId(bidId);
        d.setAnnouncementId(annId);
        d.setStage(stage);
        d.setDeclaredBy(stage == DeclarationStage.HANDOVER ? DeclarationParty.SENDER : DeclarationParty.TRAVELER);
        d.setStatus(status);
        d.setReminderCount(0);
        d.setNextReminderAt(NOW_UTC.minusMinutes(1));
        if (status == DeclarationStatus.PENDING) {
            d.setDeclarerId(d.getDeclaredBy() == DeclarationParty.SENDER ? senderId : travelerId);
            d.setDeclaredAt(NOW_UTC.minusHours(1));
        }
        lenient().when(declarations.findById(declId)).thenReturn(Optional.of(d));
        return d;
    }

    private HandoverDeclarationEntity savedDeclaration() {
        ArgumentCaptor<HandoverDeclarationEntity> captor = ArgumentCaptor.forClass(HandoverDeclarationEntity.class);
        verify(declarations, atLeastOnce()).save(captor.capture());
        return captor.getValue();
    }

    /** Données de la notification envoyée à cet utilisateur. */
    private Map<String, String> sentTo(UUID userId) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        verify(notificationDispatcher).notifyUser(eq(userId), anyString(), anyString(), data.capture());
        return data.getValue();
    }

    private static UserEntity user(UUID id, String name) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirstName(name);
        return u;
    }
}
