package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.PayoutTrigger;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import com.yadony.api.tracking.events.ParcelDepartedEvent;
import com.yadony.api.tracking.events.ParcelDepositedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Effets partagés de la remise et de la livraison (scan, code, et plus tard déclaration et décision admin). */
@ExtendWith(MockitoExtension.class)
class ParcelTransitionsTest {

    @Mock BidRepository bidRepository;
    @Mock UserRepository userRepository;
    @Mock TrackingEventRepository trackingEventRepository;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock NotificationDispatcher notificationDispatcher;

    ParcelTransitions transitions;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        transitions = new ParcelTransitions(bidRepository, userRepository, trackingEventRepository,
                auditService, eventPublisher, notificationDispatcher, TestMessages.resolver());
        lenient().when(notificationDispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
        lenient().when(trackingEventRepository.save(any())).thenAnswer(inv -> {
            TrackingEventEntity e = inv.getArgument(0);
            setId(e, UUID.randomUUID());
            return e;
        });
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    // ── markHandedOver ───────────────────────────────────────────────────────

    @Test
    void markHandedOver_fromAccepted_setsHandedOver_generatesCode_publishesParcelDeparted() {
        BidEntity bid = bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY);
        List<HandoverScan> handovers = new ArrayList<>();
        transitions.setHandoverBlockers(List.of(new HandoverBlocker() {
            @Override public Optional<String> blockingCode(UUID id) { return Optional.empty(); }
            @Override public void onHandover(HandoverScan scan) { handovers.add(scan); }
        }));

        TrackingEventEntity event = transitions.markHandedOver(handover(bid, ScanMethod.QR, null, null));

        assertThat(event.getEventType()).isEqualTo(TrackingEventType.DEPART);
        assertThat(event.getBidId()).isEqualTo(bidId);
        assertThat(event.getScanMethod()).isEqualTo(ScanMethod.QR);
        assertThat(event.getGpsLabel()).isEqualTo("Paris");
        assertThat(event.getOfflineTimestamp()).isNull();
        assertThat(bid.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        assertThat(bid.getConfirmationCode()).hasSize(6);
        assertThat(bid.getConfirmationCodeAttempts()).isZero();
        assertThat(bid.getConfirmationCodeExpiry()).isNotNull();
        assertThat(handovers).singleElement().satisfies(h -> {
            assertThat(h.trackingEventId()).isEqualTo(event.getId());
            assertThat(h.scanMethod()).isEqualTo("QR");
            assertThat(h.travelerId()).isEqualTo(travelerId);
        });

        InOrder order = inOrder(trackingEventRepository, auditService, notificationDispatcher, eventPublisher,
                bidRepository);
        order.verify(trackingEventRepository).save(event);
        order.verify(trackingEventRepository).flush();
        order.verify(auditService).log("TRACKING_EVENT", event.getId(), "SCAN_DEPART", travelerId, Map.of(
                "bidId", bidId.toString(), "eventType", "DEPART", "offline", "false"));
        order.verify(notificationDispatcher).notifyUser(eq(senderId), any(), any(),
                eq(Map.of("type", "CONFIRMATION_CODE_READY", "bidId", bidId.toString())));
        order.verify(auditService).log("TRACKING_CONFIRMATION_CODE", bidId, "CODE_GENERATED", travelerId,
                Map.of("bidId", bidId.toString()));
        order.verify(eventPublisher).publishEvent(new ParcelDepartedEvent(bidId, false));
        order.verify(bidRepository).save(bid);
        verify(eventPublisher, never()).publishEvent(any(ParcelDepositedEvent.class));
    }

    @Test
    void markHandedOver_depositPayout_publishesParcelDeposited() {
        BidEntity bid = bid(BidStatus.ACCEPTED, PayoutTrigger.DEPOSIT);
        LocalDateTime offline = LocalDateTime.now(ZoneOffset.UTC).minusHours(1);

        TrackingEventEntity event = transitions.markHandedOver(handover(bid, ScanMethod.QR, offline, null));

        assertThat(event.getOfflineTimestamp()).isEqualTo(offline);
        assertThat(event.getSyncedAt()).isNotNull();
        InOrder order = inOrder(eventPublisher, auditService, bidRepository);
        order.verify(eventPublisher).publishEvent(new ParcelDepartedEvent(bidId, false));
        order.verify(auditService).log("BID", bidId, "PARCEL_DEPOSITED", travelerId, Map.of(
                "bidId", bidId.toString(),
                "trackingEventId", String.valueOf(event.getId()),
                "offline", "true"));
        order.verify(eventPublisher).publishEvent(new ParcelDepositedEvent(bidId, senderId, travelerId));
        order.verify(bidRepository).save(bid);
    }

    @Test
    void markHandedOver_existingCode_keepsCode_noParcelDeparted() {
        BidEntity bid = bid(BidStatus.ACCEPTED, PayoutTrigger.DEPOSIT);
        bid.setConfirmationCode("123456");

        transitions.markHandedOver(handover(bid, ScanMethod.MANUAL, null, null));

        assertThat(bid.getConfirmationCode()).isEqualTo("123456");
        assertThat(bid.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        verify(eventPublisher, never()).publishEvent(any(ParcelDepartedEvent.class));
        verify(notificationDispatcher, never()).notifyUser(any(), any(), any(), anyMap());
        // Un code déjà présent ne retient pas le versement au dépôt.
        verify(eventPublisher).publishEvent(new ParcelDepositedEvent(bidId, senderId, travelerId));
        verify(bidRepository).save(bid);
    }

    @Test
    void markHandedOver_declarationMethod_recordsScanMethodDeclaration() {
        BidEntity bid = bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY);
        List<HandoverScan> handovers = new ArrayList<>();
        transitions.setHandoverBlockers(List.of(new HandoverBlocker() {
            @Override public Optional<String> blockingCode(UUID id) { return Optional.empty(); }
            @Override public void onHandover(HandoverScan scan) { handovers.add(scan); }
        }));

        TrackingEventEntity event = transitions.markHandedOver(handover(bid, ScanMethod.DECLARATION, null, "ADMIN"));

        assertThat(event.getScanMethod()).isEqualTo(ScanMethod.DECLARATION);
        assertThat(handovers).singleElement().extracting(HandoverScan::scanMethod).isEqualTo("DECLARATION");
        verify(auditService).log("TRACKING_EVENT", event.getId(), "SCAN_DEPART", travelerId, Map.of(
                "bidId", bidId.toString(), "eventType", "DEPART", "offline", "false", "source", "ADMIN"));
        verify(eventPublisher).publishEvent(new ParcelDepartedEvent(bidId, false));
    }

    // ── markDelivered ────────────────────────────────────────────────────────

    @Test
    void markDelivered_setsCompleted_clearsCode_publishesDeliveryConfirmedOnce() {
        BidEntity bid = bid(BidStatus.IN_TRANSIT, PayoutTrigger.DELIVERY);
        bid.setConfirmationCode("654321");
        bid.setConfirmationCodeExpiry(LocalDateTime.now(ZoneOffset.UTC).plusDays(3));
        bid.setConfirmationCodeAttempts(2);
        bid.setConfirmationCodePublicEnabled(true);
        UUID actorId = UUID.randomUUID();

        TrackingEventEntity event = transitions.markDelivered(new ParcelTransitions.DeliveryInput(bid, travelerId,
                actorId, ScanMethod.QR, "tracking/" + bidId + "/a.jpg", new BigDecimal("14.7"),
                new BigDecimal("-17.4"), "  Dakar  ", "DELIVERY_CONFIRMED"));

        assertThat(bid.getStatus()).isEqualTo(BidStatus.COMPLETED);
        assertThat(bid.getConfirmationCode()).isNull();
        assertThat(bid.getConfirmationCodeExpiry()).isNull();
        assertThat(bid.getConfirmationCodeAttempts()).isZero();
        assertThat(bid.isConfirmationCodePublicEnabled()).isFalse();
        assertThat(event.getEventType()).isEqualTo(TrackingEventType.ARRIVEE);
        assertThat(event.getScanMethod()).isEqualTo(ScanMethod.QR);
        assertThat(event.getPhotoUrl()).isEqualTo("tracking/" + bidId + "/a.jpg");
        assertThat(event.getGpsLabel()).isEqualTo("Dakar");

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        InOrder order = inOrder(bidRepository, trackingEventRepository, eventPublisher, auditService);
        order.verify(bidRepository).save(bid);
        order.verify(trackingEventRepository).save(event);
        order.verify(eventPublisher, times(1)).publishEvent(published.capture());
        order.verify(auditService).log("TRACKING_DELIVERY_CONFIRMED", event.getId(), "DELIVERY_CONFIRMED",
                actorId, Map.of("bidId", bidId.toString()));
        assertThat(published.getValue()).isInstanceOfSatisfying(DeliveryConfirmedEvent.class, e -> {
            assertThat(e.getBidId()).isEqualTo(bidId);
            assertThat(e.getSenderId()).isEqualTo(senderId);
            assertThat(e.getTravelerId()).isEqualTo(travelerId);
        });
    }

    @Test
    void markHandedOver_atDepartureStore_byDelegatedScanner_tagsStep_storeEvent_payoutToTripTraveler() {
        BidEntity bid = bid(BidStatus.ACCEPTED, PayoutTrigger.DEPOSIT);
        UUID keeperId = UUID.randomUUID();
        UUID storeId = UUID.randomUUID();

        TrackingEventEntity event = transitions.markHandedOver(new ParcelTransitions.HandoverInput(bid,
                announcement(LocalDate.now(ZoneOffset.UTC).plusDays(2)), keeperId, ScanMethod.QR, null, null, null,
                null, null, null, keeperId, storeId, true, true));

        assertThat(event.getActorId()).isEqualTo(keeperId);
        assertThat(event.getStoreId()).isEqualTo(storeId);
        verify(eventPublisher).publishEvent(new ParcelDepartedEvent(bidId, true));
        // Le scanneur (porteur ou magasinier) signe les audits ; le versement au dépôt va au voyageur du trajet.
        verify(auditService).log(eq("BID"), eq(bidId), eq("PARCEL_DEPOSITED"), eq(keeperId), anyMap());
        verify(eventPublisher).publishEvent(new ParcelDepositedEvent(bidId, senderId, travelerId));
    }

    @Test
    void markHandedOver_withoutStoreFields_leavesStepActorAndStoreEmpty() {
        TrackingEventEntity event = transitions.markHandedOver(
                handover(bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY), ScanMethod.QR, null, null));

        assertThat(event.getActorId()).isNull();
        assertThat(event.getStoreId()).isNull();
    }

    @Test
    void markDelivered_withStepActorAndStore_tagsArrivalStep() {
        BidEntity bid = bid(BidStatus.IN_TRANSIT, PayoutTrigger.DELIVERY);
        bid.setConfirmationCode("654321");
        UUID keeperId = UUID.randomUUID();
        UUID storeId = UUID.randomUUID();

        TrackingEventEntity event = transitions.markDelivered(new ParcelTransitions.DeliveryInput(bid, travelerId,
                keeperId, ScanMethod.QR, null, null, null, null, "DELIVERY_CONFIRMED", keeperId, storeId));

        assertThat(event.getActorId()).isEqualTo(keeperId);
        assertThat(event.getStoreId()).isEqualTo(storeId);
        ArgumentCaptor<DeliveryConfirmedEvent> delivered = ArgumentCaptor.forClass(DeliveryConfirmedEvent.class);
        verify(eventPublisher).publishEvent(delivered.capture());
        assertThat(delivered.getValue().getTravelerId()).isEqualTo(travelerId);
    }

    private boolean deliveredByTraveler(ScanMethod method, UUID actorId, UUID stepActorId) {
        BidEntity bid = bid(BidStatus.IN_TRANSIT, PayoutTrigger.DELIVERY);
        transitions.markDelivered(new ParcelTransitions.DeliveryInput(bid, travelerId, actorId, method, null, null,
                null, null, "DELIVERY_CONFIRMED", stepActorId, null));
        ArgumentCaptor<DeliveryConfirmedEvent> delivered = ArgumentCaptor.forClass(DeliveryConfirmedEvent.class);
        verify(eventPublisher).publishEvent(delivered.capture());
        return delivered.getValue().isConfirmedByTraveler();
    }

    @Test
    void markDelivered_qrScanByTraveler_eventCarriesConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(ScanMethod.QR, travelerId, null)).isTrue();
    }

    @Test
    void markDelivered_qrScanByTravelerSigningTheStep_isConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(ScanMethod.QR, travelerId, travelerId)).isTrue();
    }

    @Test
    void markDelivered_manualScanByTraveler_isConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(ScanMethod.MANUAL, travelerId, null)).isTrue();
    }

    @Test
    void markDelivered_declaration_isNotConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(ScanMethod.DECLARATION, travelerId, null)).isFalse();
    }

    @Test
    void markDelivered_noMethod_isNotConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(null, travelerId, null)).isFalse();
    }

    @Test
    void markDelivered_scanByAnotherActor_isNotConfirmedByTraveler() {
        UUID keeperId = UUID.randomUUID();
        org.assertj.core.api.Assertions.assertThat(deliveredByTraveler(ScanMethod.QR, keeperId, keeperId)).isFalse();
    }

    @Test
    void markDelivered_scanByTravelerOnStepSignedByKeeper_isNotConfirmedByTraveler() {
        org.assertj.core.api.Assertions.assertThat(
                deliveredByTraveler(ScanMethod.QR, travelerId, UUID.randomUUID())).isFalse();
    }

    // ── assertTripDeparted ───────────────────────────────────────────────────

    @Test
    void assertTripDeparted_departedTrip_passes() {
        AnnouncementEntity ann = announcement(LocalDate.now(ZoneOffset.UTC).minusDays(2));

        transitions.assertTripDeparted(bid(BidStatus.HANDED_OVER, PayoutTrigger.DELIVERY), ann, traveler());

        verify(auditService, never()).log(any(), any(), any(), any(), anyMap());
    }

    @Test
    void assertTripDeparted_beforeDeparture_isRefusedAndAudited() {
        AnnouncementEntity ann = announcement(LocalDate.now(ZoneOffset.UTC).plusDays(2));

        Throwable thrown = catchThrowable(() -> transitions.assertTripDeparted(
                bid(BidStatus.HANDED_OVER, PayoutTrigger.DELIVERY), ann, traveler()));

        assertThat(thrown).isInstanceOfSatisfying(YadonyBusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ParcelTransitions.TRIP_NOT_DEPARTED));
        verify(auditService).log("TRACKING_EVENT", bidId, "DELIVERY_REFUSED_TRIP_NOT_DEPARTED", travelerId,
                Map.of("bidId", bidId.toString(), "bidStatus", "HANDED_OVER"));
    }

    // ── Gardes partagées (scan et déclaration) ───────────────────────────────

    @Test
    void assertHandoverNotBlocked_blockerWithoutMessageKey_isConflictWithItsCode() {
        HandoverBlocker blocker = org.mockito.Mockito.mock(HandoverBlocker.class);
        when(blocker.blockingCode(bidId)).thenReturn(Optional.of("supplement-pending"));
        transitions.setHandoverBlockers(List.of(blocker));

        Throwable thrown = catchThrowable(() -> transitions.assertHandoverNotBlocked(
                bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY)));

        assertThat(thrown).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
            assertThat(e.getErrorCode()).isEqualTo("supplement-pending");
            assertThat(e.getProperties()).containsEntry("bidId", bidId.toString());
        });
    }

    @Test
    void assertHandoverNotBlocked_blockerWithMessageKey_isConflictWithResolvedDetail() {
        HandoverBlocker blocker = org.mockito.Mockito.mock(HandoverBlocker.class);
        when(blocker.blockingCode(bidId)).thenReturn(Optional.of("sender-no-show-pending"));
        when(blocker.messageKey()).thenReturn("problem.handover-blocked.pending-request.detail");
        transitions.setHandoverBlockers(List.of(blocker));

        Throwable thrown = catchThrowable(() -> transitions.assertHandoverNotBlocked(
                bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY)));

        assertThat(thrown).isInstanceOfSatisfying(YadonyBusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("sender-no-show-pending"));
    }

    @Test
    void assertHandoverNotBlocked_notAcceptedOrNoBlocker_passes() {
        HandoverBlocker blocker = org.mockito.Mockito.mock(HandoverBlocker.class);
        transitions.setHandoverBlockers(List.of(blocker));
        transitions.assertHandoverNotBlocked(bid(BidStatus.HANDED_OVER, PayoutTrigger.DELIVERY));
        verify(blocker, never()).blockingCode(any());

        when(blocker.blockingCode(bidId)).thenReturn(Optional.empty());
        transitions.assertHandoverNotBlocked(bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY));
    }

    @Test
    void validatedPhotoKey_acceptsOwnKey_nullsBlank_rejectsUrlsTraversalAndForeignKeys() {
        BidEntity b = bid(BidStatus.ACCEPTED, PayoutTrigger.DELIVERY);
        String own = "tracking/" + bidId + "/1700000000_DEPART.jpg";
        assertThat(ParcelTransitions.validatedPhotoKey(b, own)).isEqualTo(own);
        assertThat(ParcelTransitions.validatedPhotoKey(b, null)).isNull();
        assertThat(ParcelTransitions.validatedPhotoKey(b, "  ")).isNull();
        for (String bad : List.of("https://evil.example/x.jpg", "http://x/y.jpg",
                "tracking/" + bidId + "/../other.jpg", "tracking/" + UUID.randomUUID() + "/x.jpg")) {
            assertThat(catchThrowable(() -> ParcelTransitions.validatedPhotoKey(b, bad)))
                    .as(bad)
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("invalid-photo-url"));
        }
    }

    // ── Gabarits ─────────────────────────────────────────────────────────────

    private ParcelTransitions.HandoverInput handover(BidEntity bid, ScanMethod method, LocalDateTime offline,
                                                     String auditSource) {
        return new ParcelTransitions.HandoverInput(bid, announcement(LocalDate.now(ZoneOffset.UTC).plusDays(2)),
                travelerId, method, null, new BigDecimal("48.85"), new BigDecimal("2.35"), "Paris", offline,
                auditSource);
    }

    private BidEntity bid(BidStatus status, PayoutTrigger trigger) {
        BidEntity b = new BidEntity();
        setId(b, bidId);
        b.setAnnouncementId(annId);
        b.setSenderId(senderId);
        b.setWeightKg(BigDecimal.valueOf(5));
        b.setStatus(status);
        org.springframework.test.util.ReflectionTestUtils.setField(b, "payoutTrigger", trigger);
        b.setQrToken("qt");
        return b;
    }

    private AnnouncementEntity announcement(LocalDate departure) {
        AnnouncementEntity a = new AnnouncementEntity();
        setId(a, annId);
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setPricePerKg(BigDecimal.valueOf(5));
        a.setDepartureDate(departure);
        a.setDepartureTime(LocalTime.of(6, 0));
        return a;
    }

    private UserEntity traveler() {
        UserEntity u = new UserEntity();
        setId(u, travelerId);
        u.setFirebaseUid("uid-traveler");
        return u;
    }

    private static void setId(Object entity, UUID id) {
        try {
            Class<?> clazz = entity.getClass();
            while (clazz != null) {
                try {
                    Field f = clazz.getDeclaredField("id");
                    f.setAccessible(true);
                    f.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
            throw new IllegalStateException("id introuvable sur " + entity.getClass().getName());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
