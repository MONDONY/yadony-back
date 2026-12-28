package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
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
import com.yadony.api.tracking.ScanMethod;
import com.yadony.api.tracking.declaration.events.DeclarationChangedEvent;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Déclarations de remise (§ 5.1) : expéditeur déclare, voyageur confirme ou dément. */
@ExtendWith(MockitoExtension.class)
class HandoverDeclarationServiceHandoverTest {

    /** 1er décembre 2026, 10:00 UTC = 11:00 à Paris : hors pause de nuit. */
    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    @Mock HandoverDeclarationRepository declarations;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock ParcelTransitions parcelTransitions;
    @Mock com.yadony.api.tracking.TrackingEventRepository trackingEvents;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock AbsenceReportLookup absenceReportLookup;
    @Mock DeclarationDisputeLookup disputeLookup;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();
    private final UUID declId = UUID.randomUUID();

    private HandoverDeclarationService service;
    private BidEntity bid;
    private UserEntity sender;
    private UserEntity traveler;

    @BeforeEach
    void setUp() {
        service = newService(true);
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(annId);
        bid.setSenderId(senderId);
        bid.setWeightKg(BigDecimal.valueOf(5));
        bid.setStatus(BidStatus.ACCEPTED);
        AnnouncementEntity announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setTravelerId(travelerId);
        sender = user(senderId, "uid-sender", "Awa Diallo");
        traveler = user(travelerId, "uid-traveler", "Moussa Traoré");

        lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        lenient().when(announcementRepository.findById(annId)).thenReturn(Optional.of(announcement));
        lenient().when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        lenient().when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));
        lenient().when(bidRepository.findPartiesById(bidId)).thenReturn(Optional.of(new BidRepository.BidParties() {
            @Override public UUID getSenderId() { return senderId; }
            @Override public UUID getTravelerId() { return travelerId; }
        }));
        lenient().when(declarations.findBidIdById(declId)).thenReturn(Optional.of(bidId));
        lenient().when(declarations.save(any())).thenAnswer(inv -> {
            HandoverDeclarationEntity d = inv.getArgument(0);
            if (d.getId() == null) {
                ReflectionTestUtils.setField(d, "id", declId);
            }
            return d;
        });
        lenient().when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    // ── Déclaration de l'expéditeur ──────────────────────────────────────────

    @Test
    void declareHandedOver_byStranger_isForbidden() {
        UserEntity stranger = user(UUID.randomUUID(), "uid-stranger", "X");
        when(userRepository.findByFirebaseUid("uid-stranger")).thenReturn(Optional.of(stranger));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-stranger"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("forbidden");
        verify(bidRepository, never()).lockForUpdate(any());
        verify(declarations, never()).save(any());
    }

    @Test
    void declareHandedOver_byTraveler_isForbidden() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-traveler"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void declareHandedOver_whenAbsenceReportOpen_isRejected_absenceReportOpen() {
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.HANDOVER)).thenReturn(true);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("absence-report-open");
        verify(declarations, never()).save(any());
    }

    @Test
    void declareHandedOver_whenBidNotAccepted_isRejected() {
        bid.setStatus(BidStatus.HANDED_OVER);
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-sender"));
        assertThat(ex.getErrorCode()).isEqualTo("bid-not-accepted");
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getTitle()).isEqualTo("Colis plus en attente de remise");
        assertThat(ex.getMessage()).isEqualTo("Ce colis n'est plus en attente de remise.");
    }

    /**
     * Recette du 01/12 (D-7) : sur une demande jamais acceptée, le refus disait « Ce colis n'est plus en attente de
     * remise » sous un titre anglais. Même code, message qui dit la vraie raison.
     */
    @Test
    void declareHandedOver_onARequestNeverAccepted_saysItWasNotAccepted() {
        for (BidStatus status : new BidStatus[]{BidStatus.PENDING, BidStatus.AWAITING_PAYMENT,
                BidStatus.PAYMENT_ESCROWED, BidStatus.REJECTED, BidStatus.EXPIRED}) {
            bid.setStatus(status);
            YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                    () -> service.declareHandedOver(bidId, "uid-sender"));
            assertThat(ex.getErrorCode()).as(status.name()).isEqualTo("bid-not-accepted");
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(ex.getTitle()).as(status.name()).isEqualTo("Demande non acceptée");
            assertThat(ex.getMessage()).as(status.name()).contains("n'a pas été acceptée par le voyageur");
        }
        bid.setStatus(BidStatus.CANCELLED);
        YadonyBusinessException cancelled = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-sender"));
        assertThat(cancelled.getTitle()).isEqualTo("Colis plus en attente de remise");
        verify(declarations, never()).save(any());
    }

    @Test
    void declareHandedOver_createsPending_notifiesTraveler_publishesChanged() {
        HandoverDeclarationEntity d = service.declareHandedOver(bidId, "uid-sender");

        InOrder order = inOrder(bidRepository, declarations);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(bidRepository).findById(bidId);
        order.verify(declarations).save(d);

        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.PENDING);
        assertThat(d.getStage()).isEqualTo(DeclarationStage.HANDOVER);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.SENDER);
        assertThat(d.getDeclarerId()).isEqualTo(senderId);
        assertThat(d.getDeclaredAt()).isEqualTo(NOW_UTC);
        // La notification ci-dessous compte pour la première : sans cela, la tâche la renvoyait au passage suivant.
        assertThat(d.getReminderCount()).isEqualTo(1);
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(2));
        assertThat(d.getAnnouncementId()).isEqualTo(annId);

        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(),
                eq("Awa D. dit vous avoir donné son colis. Confirmez dans l'app."),
                eq(Map.of("type", "HANDOVER_CONFIRMATION_PENDING", "bidId", bidId.toString())));
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.PENDING, senderId));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("HANDOVER_DECLARED"), eq(senderId),
                anyMap());
    }

    @Test
    void declareHandedOver_duringNight_firstReminderAt0700Local() {
        // 23:30 UTC le 1er décembre = 00:30 Paris → relance à 07:00 Paris = 06:00 UTC.
        service = newService(true, Instant.parse("2026-12-01T23:30:00Z"));
        HandoverDeclarationEntity d = service.declareHandedOver(bidId, "uid-sender");
        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 2, 6, 0));
    }

    @Test
    void declareHandedOver_twice_isIdempotent_returnsSameDeclaration() {
        HandoverDeclarationEntity existing = declaration(DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(existing));

        HandoverDeclarationEntity d = service.declareHandedOver(bidId, "uid-sender");

        assertThat(d).isSameAs(existing);
        verify(declarations, never()).save(any());
        verify(notificationDispatcher, never()).notifyUser(any(), any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void declareHandedOver_answeringAskedQuestion_turnsItPending() {
        HandoverDeclarationEntity asked = declaration(DeclarationStatus.ASKED);
        asked.setReminderCount(3);
        // Un « Pas encore » antérieur.
        asked.setRespondedAt(NOW_UTC.minusHours(1));
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(asked));

        HandoverDeclarationEntity d = service.declareHandedOver(bidId, "uid-sender");

        assertThat(d).isSameAs(asked);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.PENDING);
        assertThat(d.getReminderCount()).isEqualTo(1);
        assertThat(d.getDeclarerId()).isEqualTo(senderId);
        // Le report ne passe pas pour une réponse du voyageur.
        assertThat(d.getRespondedAt()).isNull();
        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(), anyString(), anyMap());
    }

    @Test
    void declareHandedOver_whenFlagOff_isNotFound() {
        service = newService(false);
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "uid-sender"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        verifyNoInteractions(bidRepository, declarations);
    }

    @Test
    void declareHandedOver_unknownUser_isUnauthorized() {
        when(userRepository.findByFirebaseUid("ghost")).thenReturn(Optional.empty());
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(bidId, "ghost"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void declareHandedOver_unknownBid_isNotFound() {
        UUID other = UUID.randomUUID();
        when(bidRepository.findPartiesById(other)).thenReturn(Optional.empty());
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareHandedOver(other, "uid-sender"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── Question posée par la tâche ──────────────────────────────────────────

    @Test
    void askSender_createsAsked_withImmediateReminder() {
        HandoverDeclarationEntity d = service.askSender(bidId);

        verify(bidRepository).lockForUpdate(bidId);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.SENDER);
        assertThat(d.getDeclarerId()).isNull();
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC);
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.ASKED, null));
        verify(notificationDispatcher, never()).notifyUser(any(), any(), any(), any());
    }

    /** Avant la date limite, l'expéditeur a déjà le rappel « Plus que 2 h pour déposer ». */
    @Test
    void askSender_beforeTheDeadline_waitsForTheDeadlineToNotify() {
        bid.setHandoverDeadline(NOW_UTC.plusHours(1));

        assertThat(service.askSender(bidId).getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(1));
    }

    @Test
    void askSender_whenOpenExists_isIdempotent() {
        HandoverDeclarationEntity existing = declaration(DeclarationStatus.ASKED);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(existing));
        assertThat(service.askSender(bidId)).isSameAs(existing);
        verify(declarations, never()).save(any());
    }

    @Test
    void answerNotYet_keepsAsked_schedulesNextReminder() {
        HandoverDeclarationEntity asked = declaration(DeclarationStatus.ASKED);
        asked.setReminderCount(3);
        when(declarations.findById(declId)).thenReturn(Optional.of(asked));

        service.answerNotYet(declId, "uid-sender");

        verify(bidRepository).lockForUpdate(bidId);
        assertThat(asked.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(asked.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(2));
        // Report noté : la liste « à confirmer » rendra snoozedUntil = nextReminderAt.
        assertThat(asked.getRespondedAt()).isEqualTo(NOW_UTC);
        // Il a répondu : la question repart avec ses trois rappels devant elle.
        assertThat(asked.getReminderCount()).isEqualTo(1);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("HANDOVER_NOT_YET"), eq(senderId),
                anyMap());
    }

    @Test
    void answerNotYet_onPendingDeclaration_isConflict() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.answerNotYet(declId, "uid-sender"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-open");
    }

    @Test
    void unknownDeclaration_isNotFound() {
        UUID other = UUID.randomUUID();
        when(declarations.findBidIdById(other)).thenReturn(Optional.empty());
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(other, "uid-traveler", null));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-found");
    }

    // ── Réponse du voyageur ──────────────────────────────────────────────────

    @Test
    void confirmHandover_callsMarkHandedOverWithDeclarationMethod_andConfirms() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        String key = "tracking/" + bidId + "/1700000000_DEPART.jpg";

        HandoverDeclarationEntity d = service.confirmHandover(declId, "uid-traveler", key);

        InOrder order = inOrder(bidRepository, parcelTransitions);
        order.verify(bidRepository).lockForUpdate(bidId);
        ArgumentCaptor<ParcelTransitions.HandoverInput> input = ArgumentCaptor.forClass(ParcelTransitions.HandoverInput.class);
        order.verify(parcelTransitions).markHandedOver(input.capture());
        assertThat(input.getValue().bid()).isSameAs(bid);
        assertThat(input.getValue().travelerId()).isEqualTo(travelerId);
        assertThat(input.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(input.getValue().photoKey()).isEqualTo(key);
        assertThat(input.getValue().auditSource()).isEqualTo("DECLARATION");

        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(d.getRespondedAt()).isEqualTo(NOW_UTC);
        assertThat(d.getResponsePhotoKey()).isEqualTo(key);
        assertThat(d.getNextReminderAt()).isNull();
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.CONFIRMED, travelerId));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("HANDOVER_CONFIRMED"), eq(travelerId),
                anyMap());
    }

    /**
     * Revue finale, Important 2 : après une escalade {@code HANDOVER_UNCONFIRMED} (déclaration CONTESTED, litige
     * ouvert), l'expéditeur déclare et le voyageur confirme. L'accord des deux parties est la preuve : la déclaration
     * escaladée est close et son litige retiré, sans quoi le colis passait HANDED_OVER avec un litige ouvert.
     */
    @Test
    void confirmHandover_afterUnconfirmedEscalation_closesTheContestedDeclarationAndWithdrawsItsDispute() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        HandoverDeclarationEntity escalated = declaration(DeclarationStatus.CONTESTED);
        UUID escalatedId = UUID.randomUUID();
        ReflectionTestUtils.setField(escalated, "id", escalatedId);
        escalated.setDisputeType(DisputeTypes.HANDOVER_UNCONFIRMED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(escalated));

        service.confirmHandover(declId, "uid-traveler", null);

        verify(parcelTransitions).markHandedOver(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(escalated.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.HANDOVER_UNCONFIRMED, travelerId));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(escalatedId), eq("DECLARATION_SUPERSEDED"), eq(null),
                anyMap());
    }

    @Test
    void confirmHandover_withoutPhoto_isAccepted() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));

        HandoverDeclarationEntity d = service.confirmHandover(declId, "uid-traveler", "  ");

        ArgumentCaptor<ParcelTransitions.HandoverInput> input = ArgumentCaptor.forClass(ParcelTransitions.HandoverInput.class);
        verify(parcelTransitions).markHandedOver(input.capture());
        assertThat(input.getValue().photoKey()).isNull();
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(d.getResponsePhotoKey()).isNull();
    }

    @Test
    void confirmHandover_withForeignPhotoKey_isRejected() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(declId, "uid-traveler", "https://evil.example/x.jpg"));
        assertThat(ex.getErrorCode()).isEqualTo("invalid-photo-url");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmHandover_bySender_isForbidden() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(declId, "uid-sender", null));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void confirmHandover_whenAlreadyConfirmed_isConflict() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.CONFIRMED)));
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(declId, "uid-traveler", null));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmHandover_whenHandoverBlocked_isRejectedByTheSharedGuard() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        YadonyBusinessException blocked = YadonyBusinessException.localized(HttpStatus.CONFLICT,
                "supplement-pending", "problem.handover-blocked.pending-request");
        org.mockito.Mockito.doThrow(blocked).when(parcelTransitions).assertHandoverNotBlocked(bid);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(declId, "uid-traveler", null));

        assertThat(ex).isSameAs(blocked);
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmHandover_whenAbsenceReportOpened_isRejected() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.HANDOVER)).thenReturn(true);
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmHandover(declId, "uid-traveler", null));
        assertThat(ex.getErrorCode()).isEqualTo("absence-report-open");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void denyHandover_opensDisputeHandoverDenied_andNotifiesSender() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        HandoverDeclarationEntity d = service.denyHandover(declId, "uid-traveler");

        verify(bidRepository).lockForUpdate(bidId);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.DENIED);
        assertThat(d.getRespondedAt()).isEqualTo(NOW_UTC);
        assertThat(d.getNextReminderAt()).isNull();
        assertThat(d.getDisputeType()).isEqualTo(DisputeTypes.HANDOVER_DENIED);
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, org.mockito.Mockito.times(2)).publishEvent(events.capture());
        DisputeOpenedEvent dispute = events.getAllValues().stream()
                .filter(DisputeOpenedEvent.class::isInstance).map(DisputeOpenedEvent.class::cast)
                .findFirst().orElseThrow();
        assertThat(dispute.getBidId()).isEqualTo(bidId);
        assertThat(dispute.getSenderId()).isEqualTo(senderId);
        assertThat(dispute.getTravelerId()).isEqualTo(travelerId);
        assertThat(dispute.getType()).isEqualTo(DisputeTypes.HANDOVER_DENIED);
        assertThat(events.getAllValues()).contains(new DeclarationChangedEvent(declId, bidId,
                DeclarationStage.HANDOVER, DeclarationStatus.DENIED, travelerId));
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(),
                eq("Moussa T. dit ne pas avoir reçu votre colis. Litige ouvert."),
                eq(Map.of("type", "HANDOVER_CONFIRMATION_PENDING", "bidId", bidId.toString())));
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void withdrawHandover_fromDenied_withdrawsAndClosesDispute() {
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        when(declarations.findById(declId)).thenReturn(Optional.of(denied));

        service.withdrawHandover(declId, "uid-sender");

        verify(bidRepository).lockForUpdate(bidId);
        assertThat(denied.getStatus()).isEqualTo(DeclarationStatus.WITHDRAWN);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.HANDOVER_DENIED, senderId));
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.WITHDRAWN, senderId));
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void withdrawHandover_datesTheWithdrawalNotTheDenial() {
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        denied.setRespondedAt(NOW_UTC.minusDays(3));
        when(declarations.findById(declId)).thenReturn(Optional.of(denied));

        service.withdrawHandover(declId, "uid-sender");

        assertThat(denied.getRespondedAt()).isEqualTo(NOW_UTC);
    }

    @Test
    void withdrawHandover_fromPending_isConflict() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.withdrawHandover(declId, "uid-sender"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void correctToReceived_fromDenied_confirmsAndClosesDispute() {
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        when(declarations.findById(declId)).thenReturn(Optional.of(denied));

        service.correctToReceived(declId, "uid-traveler", null);

        ArgumentCaptor<ParcelTransitions.HandoverInput> input = ArgumentCaptor.forClass(ParcelTransitions.HandoverInput.class);
        verify(parcelTransitions).markHandedOver(input.capture());
        assertThat(input.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(denied.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.HANDOVER_DENIED, travelerId));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("HANDOVER_CORRECTED_TO_RECEIVED"),
                eq(travelerId), anyMap());
    }

    // ── Scan arrivé entre-temps ──────────────────────────────────────────────

    @Test
    void supersedeIfOpen_marksSuperseded_noEffect() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        pending.setNextReminderAt(NOW_UTC);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(pending));
        service = newService(false); // actif même drapeau éteint

        service.supersedeIfOpen(bidId, DeclarationStage.HANDOVER);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        assertThat(pending.getNextReminderAt()).isNull();
        verify(declarations).save(pending);
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.SUPERSEDED, null));
        verifyNoInteractions(parcelTransitions, notificationDispatcher);
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void supersedeIfOpen_onDenied_publishesWithdrawnEvent() {
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        denied.setDisputeType(DisputeTypes.HANDOVER_DENIED);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER)).thenReturn(Optional.of(denied));

        service.supersedeIfOpen(bidId, DeclarationStage.HANDOVER);

        assertThat(denied.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.HANDOVER_DENIED, travelerId));
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.HANDOVER,
                DeclarationStatus.SUPERSEDED, null));
        verifyNoInteractions(parcelTransitions);
    }

    @Test
    void supersedeIfOpen_onDeniedDelivery_withdrawsNothing_noDisputeBeforeContest() {
        // Un démenti de livraison n'ouvre pas de litige (c'est la contestation du voyageur qui le fait).
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        denied.setStage(DeclarationStage.DELIVERY);
        denied.setDeclaredBy(DeclarationParty.TRAVELER);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(denied));

        service.supersedeIfOpen(bidId, DeclarationStage.DELIVERY);

        assertThat(denied.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
    }

    @Test
    void supersedeIfOpen_onPending_publishesNoWithdrawnEvent() {
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.HANDOVER))
                .thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));

        service.supersedeIfOpen(bidId, DeclarationStage.HANDOVER);

        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
    }

    @Test
    void supersedeIfOpen_withoutOpenDeclaration_doesNothing() {
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.empty());
        service.supersedeIfOpen(bidId, DeclarationStage.DELIVERY);
        verify(declarations, never()).save(any());
        verifyNoInteractions(eventPublisher, auditService);
    }

    // ── Avis de démenti acquitté (écran 5) ───────────────────────────────────

    @Test
    void acknowledgeNotice_bySender_setsNoticeAcknowledgedAt_underTheBidLock_andAudits() {
        HandoverDeclarationEntity d = declaration(DeclarationStatus.DENIED);
        when(declarations.findById(declId)).thenReturn(Optional.of(d));

        service.acknowledgeNotice(declId, "uid-sender");

        InOrder order = inOrder(bidRepository, declarations);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(declarations).save(d);
        assertThat(d.getNoticeAcknowledgedAt()).isEqualTo(NOW_UTC);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.DENIED);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("HANDOVER_NOTICE_ACKNOWLEDGED"),
                eq(senderId), anyMap());
        // Le statut ne change pas : ni message dans la conversation, ni nouvel événement.
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void acknowledgeNotice_onContestedHandover_isAccepted() {
        HandoverDeclarationEntity d = declaration(DeclarationStatus.CONTESTED);
        when(declarations.findById(declId)).thenReturn(Optional.of(d));

        service.acknowledgeNotice(declId, "uid-sender");

        assertThat(d.getNoticeAcknowledgedAt()).isEqualTo(NOW_UTC);
    }

    @Test
    void acknowledgeNotice_alreadyAcknowledged_isANoop() {
        HandoverDeclarationEntity d = declaration(DeclarationStatus.DENIED);
        LocalDateTime first = NOW_UTC.minusHours(3);
        d.setNoticeAcknowledgedAt(first);
        when(declarations.findById(declId)).thenReturn(Optional.of(d));

        service.acknowledgeNotice(declId, "uid-sender");

        assertThat(d.getNoticeAcknowledgedAt()).isEqualTo(first);
        verify(declarations, never()).save(any());
        verifyNoInteractions(auditService);
    }

    @Test
    void acknowledgeNotice_byTraveler_isForbidden_beforeAnyLock() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.acknowledgeNotice(declId, "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
        verify(declarations, never()).save(any());
    }

    @Test
    void acknowledgeNotice_onAnotherStatusOrStage_is409() {
        for (DeclarationStatus status : new DeclarationStatus[]{DeclarationStatus.ASKED, DeclarationStatus.PENDING,
                DeclarationStatus.CONFIRMED, DeclarationStatus.WITHDRAWN}) {
            when(declarations.findById(declId)).thenReturn(Optional.of(declaration(status)));
            YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                    () -> service.acknowledgeNotice(declId, "uid-sender"));
            assertThat(ex.getStatus()).as("statut %s", status).isEqualTo(HttpStatus.CONFLICT);
            assertThat(ex.getErrorCode()).isEqualTo("declaration-not-open");
        }
        HandoverDeclarationEntity delivery = declaration(DeclarationStatus.DENIED);
        delivery.setStage(DeclarationStage.DELIVERY);
        when(declarations.findById(declId)).thenReturn(Optional.of(delivery));
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.acknowledgeNotice(declId, "uid-sender"));
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-open");
        verify(declarations, never()).save(any());
    }

    @Test
    void acknowledgeNotice_declarationGoneUnderTheLock_is404() {
        when(declarations.findById(declId)).thenReturn(Optional.empty());

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.acknowledgeNotice(declId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-found");
    }

    @Test
    void acknowledgeNotice_whenFlagOff_is404FeatureDisabled() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> newService(false).acknowledgeNotice(declId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
    }

    // ── Aides ────────────────────────────────────────────────────────────────

    private HandoverDeclarationService newService(boolean enabled) {
        return newService(enabled, NOW);
    }

    private HandoverDeclarationService newService(boolean enabled, Instant now) {
        DeclarationProperties props = new DeclarationProperties(enabled, Duration.ofHours(2), null, null,
                null, LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
        return new HandoverDeclarationService(declarations, bidRepository, announcementRepository, userRepository,
                parcelTransitions, trackingEvents, auditService, eventPublisher, notificationDispatcher, props,
                List.of(absenceReportLookup), List.of(disputeLookup), Clock.fixed(now, ZoneOffset.UTC));
    }

    private HandoverDeclarationEntity declaration(DeclarationStatus status) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", declId);
        d.setBidId(bidId);
        d.setAnnouncementId(annId);
        d.setStage(DeclarationStage.HANDOVER);
        d.setDeclaredBy(DeclarationParty.SENDER);
        d.setStatus(status);
        if (status != DeclarationStatus.ASKED) {
            d.setDeclarerId(senderId);
        }
        return d;
    }

    private static UserEntity user(UUID id, String uid, String name) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirebaseUid(uid);
        u.setFirstName(name);
        return u;
    }
}
