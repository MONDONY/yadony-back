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
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Déclarations de livraison (§ 5.2) : voyageur déclare, expéditeur confirme, dément, ou se tait 48 h. */
@ExtendWith(MockitoExtension.class)
class HandoverDeclarationServiceDeliveryTest {

    /** 1er décembre 2026, 10:00 UTC = 10:00 à Dakar : hors pause de nuit. */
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
    private AnnouncementEntity announcement;
    private UserEntity sender;
    private UserEntity traveler;

    @BeforeEach
    void setUp() {
        service = newService(NOW);
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(annId);
        bid.setSenderId(senderId);
        bid.setWeightKg(BigDecimal.valueOf(5));
        bid.setStatus(BidStatus.IN_TRANSIT);
        announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setTravelerId(travelerId);
        announcement.setTimezone("Europe/Paris");
        announcement.setArrivalCity("Dakar");
        announcement.setArrivalCountryCode("SN");
        sender = user(senderId, "uid-sender", "Awa Diallo");
        traveler = user(travelerId, "uid-traveler", "Moussa Traoré");

        lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        // Remise prouvée par défaut (déclaration acceptée par les deux parties) : les tests du silence à 48 h lisent la
        // règle de l'app de l'expéditeur ; la preuve de remise a ses propres tests.
        lenient().when(bidRepository.isHandoverProven(bidId)).thenReturn(true);
        lenient().when(announcementRepository.findById(annId)).thenReturn(Optional.of(announcement));
        lenient().when(announcementRepository.findTimezoneByCityName("Dakar", "SN"))
                .thenReturn(Optional.of("Africa/Dakar"));
        lenient().when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        lenient().when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));
        lenient().when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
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

    // ── Déclaration du voyageur ──────────────────────────────────────────────

    @Test
    void declareDelivered_beforeDeparture_isRejectedTripNotDeparted() {
        doThrow(YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                ParcelTransitions.TRIP_NOT_DEPARTED, "problem.trip-not-departed"))
                .when(parcelTransitions).assertTripDeparted(bid, announcement, traveler);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getErrorCode()).isEqualTo(ParcelTransitions.TRIP_NOT_DEPARTED);
        verify(declarations, never()).save(any());
        verifyNoInteractions(notificationDispatcher);
    }

    @Test
    void declareDelivered_setsAutoConfirmAt48hAndFirstReminderAt24h() {
        HandoverDeclarationEntity d = service.declareDelivered(bidId, "uid-traveler",
                "tracking/" + bidId + "/1_delivery.jpg");

        assertThat(d.getStage()).isEqualTo(DeclarationStage.DELIVERY);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.TRAVELER);
        assertThat(d.getDeclarerId()).isEqualTo(travelerId);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.PENDING);
        assertThat(d.getDeclaredAt()).isEqualTo(NOW_UTC);
        assertThat(d.getAutoConfirmAt()).isEqualTo(NOW_UTC.plusHours(48));
        assertThat(d.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(24));
        assertThat(d.getReminderCount()).isZero();
        assertThat(d.getDeclarationPhotoKey()).isEqualTo("tracking/" + bidId + "/1_delivery.jpg");
        InOrder order = inOrder(bidRepository, parcelTransitions, declarations);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(parcelTransitions).assertTripDeparted(bid, announcement, traveler);
        order.verify(declarations).save(d);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_DECLARED"), eq(travelerId),
                anyMap());
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.DELIVERY,
                DeclarationStatus.PENDING, travelerId));
        verify(notificationDispatcher).notifyUser(eq(senderId), anyString(), anyString(), anyMap());
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void declareDelivered_atNight_remindsAfterTheArrivalCityQuietHours_butAutoConfirmsAtExactly48h() {
        // 22:30 UTC = 22:30 à Dakar (pause) mais 23:30 à Paris : la relance des 24 h tombe la nuit à
        // l'arrivée et part à 07:00 heure de Dakar, pas 07:00 heure de Paris (fuseau du trajet).
        Instant late = Instant.parse("2026-12-01T22:30:00Z");
        LocalDateTime lateUtc = LocalDateTime.ofInstant(late, ZoneOffset.UTC);

        HandoverDeclarationEntity d = newService(late).declareDelivered(bidId, "uid-traveler", null);

        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 3, 7, 0));
        assertThat(d.getAutoConfirmAt()).isEqualTo(lateUtc.plusHours(48));
    }

    @Test
    void declareDelivered_withoutArrivalCity_usesTheTripZone() {
        announcement.setArrivalCity(null);
        announcement.setArrivalCountryCode(null);
        Instant late = Instant.parse("2026-12-01T22:30:00Z");

        HandoverDeclarationEntity d = newService(late).declareDelivered(bidId, "uid-traveler", null);

        // 07:00 à Paris le 3 décembre = 06:00 UTC.
        assertThat(d.getNextReminderAt()).isEqualTo(LocalDateTime.of(2026, 12, 3, 6, 0));
    }

    @Test
    void declareDelivered_whenRecipientNoShowOpen_isRejected_absenceReportOpen() {
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.DELIVERY)).thenReturn(true);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("absence-report-open");
        verify(declarations, never()).save(any());
    }

    @Test
    void declareDelivered_bySender_isForbidden_beforeAnyLock() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-sender", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void declareDelivered_onParcelNotYetHandedOver_isRejected() {
        bid.setStatus(BidStatus.ACCEPTED);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("bid-not-deliverable");
        verify(declarations, never()).save(any());
    }

    @Test
    void declareDelivered_onCompletedParcel_isConflict() {
        bid.setStatus(BidStatus.COMPLETED);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("parcel-already-delivered");
    }

    @Test
    void declareDelivered_whenAlreadyPending_returnsItUnchanged() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(pending));

        assertThat(service.declareDelivered(bidId, "uid-traveler", null)).isSameAs(pending);
        verify(declarations, never()).save(any());
        verifyNoInteractions(notificationDispatcher);
    }

    @Test
    void declareDelivered_answersAnAskedQuestion_reusingTheDeclaration() {
        HandoverDeclarationEntity asked = declaration(DeclarationStatus.ASKED);
        asked.setReminderCount(3);
        // Un « Pas encore » antérieur.
        asked.setRespondedAt(NOW_UTC.minusHours(1));
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(asked));

        HandoverDeclarationEntity d = service.declareDelivered(bidId, "uid-traveler", null);

        assertThat(d).isSameAs(asked);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.PENDING);
        assertThat(d.getReminderCount()).isZero();
        assertThat(d.getAutoConfirmAt()).isEqualTo(NOW_UTC.plusHours(48));
        // Le report ne passe pas pour une réponse de l'expéditeur.
        assertThat(d.getRespondedAt()).isNull();
    }

    @Test
    void answerDeliveryNotYet_keepsTheQuestionAsked_andSchedulesTheNextReminder() {
        HandoverDeclarationEntity asked = declaration(DeclarationStatus.ASKED);
        asked.setReminderCount(3);
        when(declarations.findById(declId)).thenReturn(Optional.of(asked));

        service.answerDeliveryNotYet(declId, "uid-traveler");

        assertThat(asked.getStatus()).isEqualTo(DeclarationStatus.ASKED);
        assertThat(asked.getNextReminderAt()).isEqualTo(NOW_UTC.plusHours(24));
        assertThat(asked.getReminderCount()).isEqualTo(1);
        assertThat(asked.getRespondedAt()).isEqualTo(NOW_UTC);
        verify(bidRepository).lockForUpdate(bidId);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_NOT_YET"), eq(travelerId),
                anyMap());
    }

    @Test
    void answerDeliveryNotYet_onHandoverDeclaration_isConflict() {
        HandoverDeclarationEntity handover = declaration(DeclarationStatus.ASKED);
        handover.setStage(DeclarationStage.HANDOVER);
        when(declarations.findById(declId)).thenReturn(Optional.of(handover));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.answerDeliveryNotYet(declId, "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
    }

    // ── Réponse de l'expéditeur ──────────────────────────────────────────────

    @Test
    void confirmDelivery_bySender_marksDelivered_auditDeliveryConfirmedBySender() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        pending.setDeclarationPhotoKey("tracking/" + bidId + "/1_delivery.jpg");
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        HandoverDeclarationEntity d = service.confirmDelivery(declId, "uid-sender");

        ArgumentCaptor<ParcelTransitions.DeliveryInput> in = ArgumentCaptor.forClass(ParcelTransitions.DeliveryInput.class);
        InOrder order = inOrder(bidRepository, parcelTransitions);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(parcelTransitions).markDelivered(in.capture());
        assertThat(in.getValue().bid()).isSameAs(bid);
        assertThat(in.getValue().travelerId()).isEqualTo(travelerId);
        assertThat(in.getValue().actorId()).isEqualTo(senderId);
        assertThat(in.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(in.getValue().photoKey()).isEqualTo("tracking/" + bidId + "/1_delivery.jpg");
        assertThat(in.getValue().auditAction()).isEqualTo("DELIVERY_CONFIRMED_BY_SENDER");
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(d.getRespondedAt()).isEqualTo(NOW_UTC);
        assertThat(d.getNextReminderAt()).isNull();
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_CONFIRMED_BY_SENDER"),
                eq(senderId), anyMap());
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.DELIVERY,
                DeclarationStatus.CONFIRMED, senderId));
    }

    @Test
    void confirmDelivery_byTraveler_isForbidden() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmDelivery(declId, "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void confirmDelivery_afterTheCodeWasEntered_isConflict_andNeverMarksDeliveredTwice() {
        // Le code a gagné la course : la déclaration a été close (SUPERSEDED) et le colis est COMPLETED.
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.SUPERSEDED)));
        bid.setStatus(BidStatus.COMPLETED);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmDelivery(declId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void confirmDelivery_onPendingDeclarationButCompletedParcel_isConflict_noSecondPayout() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));
        bid.setStatus(BidStatus.COMPLETED);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmDelivery(declId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("parcel-already-delivered");
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void senderReceived_withoutDeclaration_marksDelivered() {
        HandoverDeclarationEntity d = service.senderReceived(bidId, "uid-sender");

        ArgumentCaptor<ParcelTransitions.DeliveryInput> in = ArgumentCaptor.forClass(ParcelTransitions.DeliveryInput.class);
        InOrder order = inOrder(bidRepository, parcelTransitions);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(parcelTransitions).assertTripDeparted(bid, announcement, sender);
        order.verify(parcelTransitions).markDelivered(in.capture());
        assertThat(in.getValue().travelerId()).isEqualTo(travelerId);
        assertThat(in.getValue().actorId()).isEqualTo(senderId);
        assertThat(in.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(in.getValue().photoKey()).isNull();
        assertThat(in.getValue().auditAction()).isEqualTo("DELIVERY_CONFIRMED_BY_SENDER");
        // Trace de la réception : une déclaration de livraison faite et confirmée par l'expéditeur.
        assertThat(d.getStage()).isEqualTo(DeclarationStage.DELIVERY);
        assertThat(d.getDeclaredBy()).isEqualTo(DeclarationParty.SENDER);
        assertThat(d.getDeclarerId()).isEqualTo(senderId);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(d.getNextReminderAt()).isNull();
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_CONFIRMED_BY_SENDER"),
                eq(senderId), anyMap());
    }

    @Test
    void senderReceived_withOpenDeclaration_confirmsIt() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(pending));

        HandoverDeclarationEntity d = service.senderReceived(bidId, "uid-sender");

        assertThat(d).isSameAs(pending);
        assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        assertThat(d.getDeclarerId()).isEqualTo(travelerId);
        verify(parcelTransitions).markDelivered(any());
    }

    @Test
    void senderReceived_onCompletedParcel_isConflict() {
        bid.setStatus(BidStatus.COMPLETED);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.senderReceived(bidId, "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void denyDelivery_thenContest_opensDeliveryDeniedContested() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.denyDelivery(declId, "uid-sender");

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.DENIED);
        assertThat(pending.getRespondedAt()).isEqualTo(NOW_UTC);
        assertThat(pending.getNextReminderAt()).isNull();
        verify(notificationDispatcher).notifyUser(eq(travelerId), anyString(), anyString(), anyMap());
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_DENIED"), eq(senderId),
                anyMap());
        // Le démenti seul n'ouvre pas de litige : c'est la contestation du voyageur qui le fait.
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
        assertThat(pending.getDisputeType()).isNull();

        service.contestDeliveryDenial(declId, "uid-traveler");

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(pending.getDisputeType()).isEqualTo(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        assertDisputeOpened(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_DENIAL_CONTESTED"),
                eq(travelerId), anyMap());
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void denyDelivery_thenWithdraw_leavesParcelStatusUnchanged() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.denyDelivery(declId, "uid-sender");
        service.withdrawDelivery(declId, "uid-traveler");

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.WITHDRAWN);
        assertThat(bid.getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_WITHDRAWN"), eq(travelerId),
                anyMap());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
        verify(parcelTransitions, never()).markDelivered(any());
        verify(bidRepository, never()).save(any());
    }

    @Test
    void withdrawDelivery_datesTheWithdrawalNotTheDenial() {
        bid.setStatus(BidStatus.IN_TRANSIT);
        HandoverDeclarationEntity denied = declaration(DeclarationStatus.DENIED);
        denied.setRespondedAt(NOW_UTC.minusDays(3));
        when(declarations.findById(declId)).thenReturn(Optional.of(denied));

        service.withdrawDelivery(declId, "uid-traveler");

        assertThat(denied.getStatus()).isEqualTo(DeclarationStatus.WITHDRAWN);
        assertThat(denied.getRespondedAt()).isEqualTo(NOW_UTC);
    }

    @Test
    void contestDeliveryDenial_onPendingDeclaration_isConflict() {
        when(declarations.findById(declId)).thenReturn(Optional.of(declaration(DeclarationStatus.PENDING)));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.contestDeliveryDenial(declId, "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void denyDelivery_byTraveler_isForbidden() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.denyDelivery(declId, "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── Validation automatique à 48 h ────────────────────────────────────────

    @Test
    void autoConfirm_senderAppSeen_autoConfirms_auditDeliveryAutoConfirmed() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        ArgumentCaptor<ParcelTransitions.DeliveryInput> in = ArgumentCaptor.forClass(ParcelTransitions.DeliveryInput.class);
        InOrder order = inOrder(bidRepository, parcelTransitions);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(parcelTransitions).markDelivered(in.capture());
        assertThat(in.getValue().travelerId()).isEqualTo(travelerId);
        assertThat(in.getValue().actorId()).isNull();
        assertThat(in.getValue().method()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(in.getValue().auditAction()).isEqualTo("DELIVERY_AUTO_CONFIRMED");
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.AUTO_CONFIRMED);
        assertThat(pending.getNextReminderAt()).isNull();
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_AUTO_CONFIRMED"), eq(null),
                anyMap());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    /** Remise attestée par le seul voyageur : le silence de l'expéditeur ne paie pas, l'admin tranche. */
    @Test
    void autoConfirm_handoverNotProven_opensDeliveryUnconfirmedDispute_noPayout() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        when(bidRepository.isHandoverProven(bidId)).thenReturn(false);
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        verify(parcelTransitions, never()).markDelivered(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertDisputeOpened(DisputeTypes.DELIVERY_UNCONFIRMED);
        assertThat(bid.getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
    }

    /** Espèces : aucun séquestre à protéger, la validation d'office reste celle d'avant. */
    @Test
    void autoConfirm_cashParcel_handoverNotProven_stillAutoConfirms() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        verify(bidRepository, never()).isHandoverProven(any());
        verify(parcelTransitions).markDelivered(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.AUTO_CONFIRMED);
    }

    @Test
    void autoConfirm_senderAppNeverSeen_opensDeliveryUnconfirmedDispute_noPayout() {
        sender.setPendingConfirmationsSeenAt(null);
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(pending.getNextReminderAt()).isNull();
        assertDisputeOpened(DisputeTypes.DELIVERY_UNCONFIRMED);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DELIVERY_UNCONFIRMED"), eq(null),
                anyMap());
        verify(parcelTransitions, never()).markDelivered(any());
        assertThat(bid.getStatus()).isEqualTo(BidStatus.IN_TRANSIT);
    }

    @Test
    void autoConfirm_onAlreadyConfirmed_isNoOp() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity confirmed = duePending();
        confirmed.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(declId)).thenReturn(Optional.of(confirmed));

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(confirmed.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
        verify(parcelTransitions, never()).markDelivered(any());
        verify(declarations, never()).save(any());
        verifyNoInteractions(eventPublisher, auditService);
    }

    @Test
    void autoConfirm_beforeTheDeadline_isNoOp() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        pending.setAutoConfirmAt(NOW_UTC.plusMinutes(1));
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.PENDING);
        verify(parcelTransitions, never()).markDelivered(any());
    }

    @Test
    void autoConfirm_onCompletedParcel_closesTheDeclaration_withoutSecondPayout() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        bid.setStatus(BidStatus.COMPLETED);

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(parcelTransitions, never()).markDelivered(any());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    @Test
    void autoConfirm_whenFeatureDisabled_isNoOp() {
        HandoverDeclarationService off = new HandoverDeclarationService(declarations, bidRepository,
                announcementRepository, userRepository, parcelTransitions, trackingEvents, auditService,
                eventPublisher, notificationDispatcher, properties(false), List.of(absenceReportLookup),
                List.of(disputeLookup), Clock.fixed(NOW, ZoneOffset.UTC));

        off.autoConfirmOrEscalate(declId, NOW);

        verifyNoInteractions(bidRepository, declarations, parcelTransitions, eventPublisher);
    }

    // ── Code saisi après une contestation ou une escalade ────────────────────

    @Test
    void supersedeIfOpen_onContestedDelivery_publishesWithdrawnEvent() {
        HandoverDeclarationEntity contested = declaration(DeclarationStatus.CONTESTED);
        contested.setDisputeType(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested));

        service.supersedeIfOpen(bidId, DeclarationStage.DELIVERY);

        assertThat(contested.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(declarations).save(contested);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.DELIVERY_DENIED_CONTESTED, travelerId));
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(declId, bidId, DeclarationStage.DELIVERY,
                DeclarationStatus.SUPERSEDED, null));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId), eq("DECLARATION_SUPERSEDED"), eq(null),
                anyMap());
    }

    @Test
    void supersedeIfOpen_onEscalatedUnconfirmedDelivery_publishesWithdrawnEventWithDeliveryUnconfirmedType() {
        HandoverDeclarationEntity escalated = declaration(DeclarationStatus.CONTESTED);
        escalated.setDisputeType(DisputeTypes.DELIVERY_UNCONFIRMED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(escalated));

        service.supersedeIfOpen(bidId, DeclarationStage.DELIVERY);

        assertThat(escalated.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.DELIVERY_UNCONFIRMED, travelerId));
    }

    @Test
    void autoConfirm_escalation_storesTheDeliveryUnconfirmedDisputeType() {
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(pending.getDisputeType()).isEqualTo(DisputeTypes.DELIVERY_UNCONFIRMED);
    }

    @Test
    void supersedeIfOpen_onContestedHandover_withdrawsHandoverUnconfirmed() {
        HandoverDeclarationEntity contested = declaration(DeclarationStatus.CONTESTED);
        contested.setStage(DeclarationStage.HANDOVER);
        contested.setDisputeType(DisputeTypes.HANDOVER_UNCONFIRMED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.HANDOVER, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested));

        service.supersedeIfOpen(bidId, DeclarationStage.HANDOVER);

        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.HANDOVER_UNCONFIRMED, travelerId));
    }

    @Test
    void supersedeIfOpen_onPendingDelivery_withdrawsNothing() {
        HandoverDeclarationEntity pending = declaration(DeclarationStatus.PENDING);
        when(declarations.findOpenByBidIdAndStage(bidId, DeclarationStage.DELIVERY)).thenReturn(Optional.of(pending));

        service.supersedeIfOpen(bidId, DeclarationStage.DELIVERY);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
    }

    // ── Litige de livraison ouvert (CONTESTED) ───────────────────────────────

    @Test
    void declareDelivered_whileDeliveryDisputeContested_isConflict() {
        HandoverDeclarationEntity contested = contested(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("delivery-dispute-open");
        verify(declarations, never()).save(any());
        verifyNoInteractions(notificationDispatcher);
    }

    // ── Litige de livraison déjà tranché par l'admin (recette du 01/12, M-1) ─

    /**
     * M-1 : après un « Classer sans suite » (ou « Trancher pour l'expéditeur ») sur un litige de livraison, le voyageur
     * redéclarait (200) et était versé d'office au bout de 48 h de silence. La redéclaration est refusée.
     */
    @Test
    void declareDelivered_afterAdminDecidedDeliveryDispute_isConflict_deliveryDisputeDecided() {
        when(disputeLookup.hasAdminDecidedDispute(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES)).thenReturn(true);

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.declareDelivered(bidId, "uid-traveler", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("delivery-dispute-decided");
        assertThat(ex.getMessage()).contains("déjà tranché");
        verify(declarations, never()).save(any());
        verifyNoInteractions(notificationDispatcher);
    }

    /**
     * M-1, défense en profondeur : une déclaration restée en attente alors que l'admin a tranché un litige de livraison
     * (données d'avant le correctif) n'est jamais validée d'office, même si l'app de l'expéditeur a lu sa liste : litige
     * {@code DELIVERY_UNCONFIRMED} pour l'admin, aucun versement.
     */
    @Test
    void autoConfirm_afterAdminDecidedDeliveryDispute_escalatesInsteadOfPaying() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        when(disputeLookup.hasAdminDecidedDispute(bidId, DisputeTypes.DELIVERY_DECLARATION_TYPES)).thenReturn(true);

        service.autoConfirmOrEscalate(declId, NOW);

        verify(parcelTransitions, never()).markDelivered(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertThat(pending.getDisputeType()).isEqualTo(DisputeTypes.DELIVERY_UNCONFIRMED);
        assertDisputeOpened(DisputeTypes.DELIVERY_UNCONFIRMED);
        verify(auditService, never()).log(any(), any(), eq("DELIVERY_AUTO_CONFIRMED"), any(), anyMap());
    }

    /** L'expéditeur peut toujours dire « Reçu » de lui-même : c'est sa propre confirmation, pas un silence. */
    @Test
    void senderReceived_afterAdminDecidedDeliveryDispute_stillDelivers() {
        lenient().when(disputeLookup.hasAdminDecidedDispute(any(), any())).thenReturn(true);

        service.senderReceived(bidId, "uid-sender");

        verify(parcelTransitions).markDelivered(any());
    }

    @Test
    void senderReceived_withContestedDelivery_closesTheDispute() {
        HandoverDeclarationEntity contested = contested(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested));

        service.senderReceived(bidId, "uid-sender");

        verify(parcelTransitions).markDelivered(any());
        assertThat(contested.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(eventPublisher).publishEvent(new DeclarationDisputeWithdrawnEvent(bidId,
                DisputeTypes.DELIVERY_DENIED_CONTESTED, travelerId));
    }

    @Test
    void autoConfirm_whileDeliveryDisputeContested_doesNotPay() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        when(declarations.findByBidIdAndStageAndStatus(bidId, DeclarationStage.DELIVERY, DeclarationStatus.CONTESTED))
                .thenReturn(List.of(contested(DisputeTypes.DELIVERY_DENIED_CONTESTED)));

        service.autoConfirmOrEscalate(declId, NOW);

        verify(parcelTransitions, never()).markDelivered(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.CONTESTED);
        assertDisputeOpened(DisputeTypes.DELIVERY_UNCONFIRMED);
    }

    /**
     * Revue finale, Important 3 (§ 5.5) : un signalement d'absence du destinataire ouvert pendant les 48 h laisse
     * l'argent au parcours d'absence. Ni versement d'office ni litige {@code DELIVERY_UNCONFIRMED} : ce litige en plus
     * bloquait à vie le versement « colis non réclamé », et sa résolution par l'admin close le signalement d'absence.
     */
    @Test
    void autoConfirm_absenceReportOpenedDuring48h_closesWithoutPaymentNorDispute() {
        sender.setPendingConfirmationsSeenAt(NOW_UTC.minusDays(3));
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.DELIVERY)).thenReturn(true);

        service.autoConfirmOrEscalate(declId, NOW);

        verify(parcelTransitions, never()).markDelivered(any());
        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        assertThat(pending.getDisputeType()).isNull();
        assertThat(pending.getNextReminderAt()).isNull();
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(declId),
                eq("DELIVERY_AUTO_CONFIRM_SKIPPED_ABSENCE_REPORT"), eq(null), anyMap());
    }

    /** Le signalement d'absence prime aussi sur l'app jamais vue : pas de litige, le parcours d'absence décide. */
    @Test
    void autoConfirm_absenceReportOpen_andSenderAppNeverSeen_stillOpensNoDispute() {
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        when(absenceReportLookup.hasOpenAbsenceReport(bidId, DeclarationStage.DELIVERY)).thenReturn(true);

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(parcelTransitions, never()).markDelivered(any());
        verify(eventPublisher, never()).publishEvent(any(DisputeOpenedEvent.class));
    }

    /**
     * Revue finale, Mineur 3 : litige de déclaration tranché par {@code /resolve} ; ses déclarations CONTESTED ou
     * DENIED sont closes sans « retirer » un litige déjà résolu, sinon {@code delivery-dispute-open} à vie.
     */
    @Test
    void closeAfterDisputeResolved_closesTheDeclarationsOfThatDispute_withoutWithdrawingIt() {
        HandoverDeclarationEntity contested = contested(DisputeTypes.DELIVERY_DENIED_CONTESTED);
        contested.setNextReminderAt(NOW_UTC.plusHours(1));
        when(declarations.findByBidIdAndDisputeTypeAndStatusIn(bidId, DisputeTypes.DELIVERY_DENIED_CONTESTED,
                List.of(DeclarationStatus.CONTESTED, DeclarationStatus.DENIED))).thenReturn(List.of(contested));
        UUID disputeId = UUID.randomUUID();

        service.closeAfterDisputeResolved(bidId, DisputeTypes.DELIVERY_DENIED_CONTESTED, disputeId);

        InOrder order = inOrder(bidRepository, declarations);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(declarations).save(contested);
        assertThat(contested.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        assertThat(contested.getNextReminderAt()).isNull();
        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
        verify(eventPublisher).publishEvent(new DeclarationChangedEvent(contested.getId(), bidId,
                DeclarationStage.DELIVERY, DeclarationStatus.SUPERSEDED, null));
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(contested.getId()),
                eq("DECLARATION_CLOSED_BY_DISPUTE_RESOLUTION"), eq(null), anyMap());
    }

    @Test
    void autoConfirm_onCancelledParcel_closesOnlyThisDeclaration_notOlderDisputes() {
        HandoverDeclarationEntity pending = duePending();
        when(declarations.findById(declId)).thenReturn(Optional.of(pending));
        bid.setStatus(BidStatus.CANCELLED);

        service.autoConfirmOrEscalate(declId, NOW);

        assertThat(pending.getStatus()).isEqualTo(DeclarationStatus.SUPERSEDED);
        verify(declarations, never()).findByBidIdAndStageAndStatus(any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any(DeclarationDisputeWithdrawnEvent.class));
        verify(parcelTransitions, never()).markDelivered(any());
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    private HandoverDeclarationEntity contested(String disputeType) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", UUID.randomUUID());
        d.setBidId(bidId);
        d.setAnnouncementId(annId);
        d.setStage(DeclarationStage.DELIVERY);
        d.setDeclaredBy(DeclarationParty.TRAVELER);
        d.setDeclarerId(travelerId);
        d.setStatus(DeclarationStatus.CONTESTED);
        d.setDisputeType(disputeType);
        return d;
    }

    private void assertDisputeOpened(String type) {
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(events.capture());
        List<DisputeOpenedEvent> disputes = events.getAllValues().stream()
                .filter(DisputeOpenedEvent.class::isInstance).map(DisputeOpenedEvent.class::cast).toList();
        assertThat(disputes).hasSize(1);
        DisputeOpenedEvent dispute = disputes.get(0);
        assertThat(dispute.getBidId()).isEqualTo(bidId);
        assertThat(dispute.getSenderId()).isEqualTo(senderId);
        assertThat(dispute.getTravelerId()).isEqualTo(travelerId);
        assertThat(dispute.getType()).isEqualTo(type);
    }

    private HandoverDeclarationEntity duePending() {
        HandoverDeclarationEntity d = declaration(DeclarationStatus.PENDING);
        d.setDeclaredAt(NOW_UTC.minusHours(48));
        d.setAutoConfirmAt(NOW_UTC);
        d.setNextReminderAt(NOW_UTC.plusHours(5));
        return d;
    }

    private HandoverDeclarationService newService(Instant now) {
        return new HandoverDeclarationService(declarations, bidRepository, announcementRepository, userRepository,
                parcelTransitions, trackingEvents, auditService, eventPublisher, notificationDispatcher,
                properties(true), List.of(absenceReportLookup), List.of(disputeLookup),
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private static DeclarationProperties properties(boolean enabled) {
        return new DeclarationProperties(enabled, Duration.ofHours(2), null, null,
                null, LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
    }

    private HandoverDeclarationEntity declaration(DeclarationStatus status) {
        HandoverDeclarationEntity d = new HandoverDeclarationEntity();
        ReflectionTestUtils.setField(d, "id", declId);
        d.setBidId(bidId);
        d.setAnnouncementId(annId);
        d.setStage(DeclarationStage.DELIVERY);
        d.setDeclaredBy(DeclarationParty.TRAVELER);
        d.setStatus(status);
        if (status != DeclarationStatus.ASKED) {
            d.setDeclarerId(travelerId);
            d.setDeclaredAt(NOW_UTC.minusHours(1));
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
