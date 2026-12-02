package com.yadony.api.tracking.declaration;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.tracking.AbsenceReportLookup;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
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
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** « J'ai tout reçu » (tout ou rien) et photo ajoutée après coup. */
@ExtendWith(MockitoExtension.class)
class HandoverDeclarationServiceConfirmAllTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @Mock HandoverDeclarationRepository declarations;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock ParcelTransitions parcelTransitions;
    @Mock TrackingEventRepository trackingEvents;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock AbsenceReportLookup absenceReportLookup;
    @Mock DeclarationDisputeLookup disputeLookup;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();

    private HandoverDeclarationService service;
    private Parcel p1;
    private Parcel p2;

    /** Un colis, sa déclaration et ses parties. */
    private final class Parcel {
        final UUID bidId = UUID.randomUUID();
        final UUID declId = UUID.randomUUID();
        final BidEntity bid = new BidEntity();
        final HandoverDeclarationEntity decl = new HandoverDeclarationEntity();

        Parcel(UUID announcementId) {
            ReflectionTestUtils.setField(bid, "id", bidId);
            bid.setAnnouncementId(announcementId);
            bid.setSenderId(senderId);
            bid.setWeightKg(BigDecimal.valueOf(3));
            bid.setStatus(BidStatus.ACCEPTED);
            ReflectionTestUtils.setField(decl, "id", declId);
            decl.setBidId(bidId);
            decl.setAnnouncementId(announcementId);
            decl.setStage(DeclarationStage.HANDOVER);
            decl.setDeclaredBy(DeclarationParty.SENDER);
            decl.setDeclarerId(senderId);
            decl.setStatus(DeclarationStatus.PENDING);
            lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
            lenient().when(declarations.findBidIdById(declId)).thenReturn(Optional.of(bidId));
            lenient().when(bidRepository.findPartiesById(bidId)).thenReturn(Optional.of(parties(travelerId)));
        }
    }

    @BeforeEach
    void setUp() {
        UserEntity traveler = user(travelerId, "uid-traveler");
        lenient().when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));
        lenient().when(userRepository.findByFirebaseUid("uid-sender"))
                .thenReturn(Optional.of(user(senderId, "uid-sender")));
        AnnouncementEntity announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setTravelerId(travelerId);
        lenient().when(announcementRepository.findById(annId)).thenReturn(Optional.of(announcement));
        lenient().when(declarations.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = newService(true);
        p1 = new Parcel(annId);
        p2 = new Parcel(annId);
    }

    // ── confirmAll ───────────────────────────────────────────────────────────

    @Test
    void confirmAll_allPending_confirmsEveryOne_andCallsMarkHandedOverForEach() {
        when(declarations.findByIdIn(any())).thenReturn(List.of(p2.decl, p1.decl));

        List<HandoverDeclarationEntity> result = service.confirmAll(annId, List.of(p1.declId, p2.declId),
                "uid-traveler");

        assertThat(result).containsExactly(p1.decl, p2.decl);
        assertThat(result).allSatisfy(d -> {
            assertThat(d.getStatus()).isEqualTo(DeclarationStatus.CONFIRMED);
            assertThat(d.getRespondedAt()).isNotNull();
            assertThat(d.getNextReminderAt()).isNull();
        });
        ArgumentCaptor<ParcelTransitions.HandoverInput> inputs = ArgumentCaptor
                .forClass(ParcelTransitions.HandoverInput.class);
        verify(parcelTransitions, org.mockito.Mockito.times(2)).markHandedOver(inputs.capture());
        assertThat(inputs.getAllValues()).allSatisfy(in -> {
            assertThat(in.method()).isEqualTo(ScanMethod.DECLARATION);
            assertThat(in.travelerId()).isEqualTo(travelerId);
            assertThat(in.photoKey()).isNull();
            assertThat(in.auditSource()).isEqualTo("DECLARATION");
        });
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(p1.declId), eq("HANDOVER_CONFIRMED"),
                eq(travelerId), anyMap());
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(p2.declId), eq("HANDOVER_CONFIRMED"),
                eq(travelerId), anyMap());
    }

    @Test
    void confirmAll_locksParcelsInAscendingBidIdOrder_beforeAnyHandover() {
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));
        List<UUID> ascending = new ArrayList<>(List.of(p1.bidId, p2.bidId));
        ascending.sort(Comparator.naturalOrder());

        // Liste donnée dans l'ordre inverse : le verrou suit l'ordre des identifiants, pas celui de la requête.
        List<UUID> requested = p1.bidId.equals(ascending.get(0))
                ? List.of(p2.declId, p1.declId) : List.of(p1.declId, p2.declId);
        service.confirmAll(annId, requested, "uid-traveler");

        InOrder order = inOrder(bidRepository, parcelTransitions);
        order.verify(bidRepository).lockForUpdate(ascending.get(0));
        order.verify(bidRepository).lockForUpdate(ascending.get(1));
        order.verify(parcelTransitions, org.mockito.Mockito.times(2)).markHandedOver(any());
    }

    @Test
    void confirmAll_oneAlreadySuperseded_rejectsWithDeclarationListStale_andConfirmsNone() {
        p2.decl.setStatus(DeclarationStatus.SUPERSEDED);
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-stale");
        verify(parcelTransitions, never()).markHandedOver(any());
        verify(declarations, never()).save(any());
        assertThat(p1.decl.getStatus()).isEqualTo(DeclarationStatus.PENDING);
    }

    @Test
    void confirmAll_oneBidNoLongerAccepted_isStale_andConfirmsNone() {
        p2.bid.setStatus(BidStatus.HANDED_OVER);
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-stale");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_deliveryStageDeclaration_isStale() {
        p2.decl.setStage(DeclarationStage.DELIVERY);
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-stale");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_declarationNoLongerFound_isStale() {
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-stale");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_laterParcelBlocked_failsBeforeAnyHandover() {
        YadonyBusinessException blocked = YadonyBusinessException.localized(HttpStatus.CONFLICT,
                "supplement-pending", "problem.handover-blocked.pending-request");
        // Le garde de remise ne refuse que le colis le plus tardif dans l'ordre des verrous.
        Parcel last = p1.bidId.compareTo(p2.bidId) > 0 ? p1 : p2;
        lenient().doThrow(blocked).when(parcelTransitions).assertHandoverNotBlocked(last.bid);
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex).isSameAs(blocked);
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_declarationFromAnotherAnnouncement_isForbidden() {
        p2.decl.setAnnouncementId(UUID.randomUUID());
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl, p2.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("forbidden");
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_declarationOfAnotherTraveler_isForbidden_beforeAnyLock() {
        when(bidRepository.findPartiesById(p2.bidId)).thenReturn(Optional.of(parties(UUID.randomUUID())));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, p2.declId), "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
        verify(parcelTransitions, never()).markHandedOver(any());
    }

    @Test
    void confirmAll_bySender_isForbidden() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId), "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void confirmAll_unknownDeclaration_isNotFound() {
        UUID unknown = UUID.randomUUID();
        when(declarations.findBidIdById(unknown)).thenReturn(Optional.empty());

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId, unknown), "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-found");
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void confirmAll_emptyList_isRejected() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(), "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-empty");
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void confirmAll_nullList_isRejected() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, null, "uid-traveler"));

        assertThat(ex.getErrorCode()).isEqualTo("declaration-list-empty");
    }

    @Test
    void confirmAll_whenFlagOff_isNotFound() {
        service = newService(false);
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.confirmAll(annId, List.of(p1.declId), "uid-traveler"));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
    }

    @Test
    void confirmAll_duplicateIds_areConfirmedOnce() {
        when(declarations.findByIdIn(any())).thenReturn(List.of(p1.decl));

        List<HandoverDeclarationEntity> result = service.confirmAll(annId, List.of(p1.declId, p1.declId),
                "uid-traveler");

        assertThat(result).containsExactly(p1.decl);
        verify(parcelTransitions, org.mockito.Mockito.times(1)).markHandedOver(any());
    }

    // ── attachPhoto ──────────────────────────────────────────────────────────

    @Test
    void attachPhoto_onConfirmedDeclaration_setsPhotoOnDepartEvent() {
        p1.decl.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));
        TrackingEventEntity depart = new TrackingEventEntity();
        when(trackingEvents.findFirstByBidIdAndEventTypeOrderByScannedAtAsc(p1.bidId, TrackingEventType.DEPART))
                .thenReturn(Optional.of(depart));
        String key = "tracking/" + p1.bidId + "/1700000000_DEPART.jpg";

        service.attachPhoto(p1.declId, key, "uid-traveler");

        InOrder order = inOrder(bidRepository, declarations);
        order.verify(bidRepository).lockForUpdate(p1.bidId);
        order.verify(declarations).save(p1.decl);
        assertThat(p1.decl.getResponsePhotoKey()).isEqualTo(key);
        assertThat(depart.getPhotoUrl()).isEqualTo(key);
        verify(trackingEvents).save(depart);
        verify(auditService).log(eq("HANDOVER_DECLARATION"), eq(p1.declId), eq("HANDOVER_PHOTO_ATTACHED"),
                eq(travelerId), anyMap());
    }

    @Test
    void attachPhoto_whenDepartEventAlreadyHasPhoto_keepsIt() {
        p1.decl.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));
        TrackingEventEntity depart = new TrackingEventEntity();
        depart.setPhotoUrl("tracking/" + p1.bidId + "/scan.jpg");
        when(trackingEvents.findFirstByBidIdAndEventTypeOrderByScannedAtAsc(p1.bidId, TrackingEventType.DEPART))
                .thenReturn(Optional.of(depart));
        String key = "tracking/" + p1.bidId + "/later.jpg";

        service.attachPhoto(p1.declId, key, "uid-traveler");

        assertThat(depart.getPhotoUrl()).isEqualTo("tracking/" + p1.bidId + "/scan.jpg");
        assertThat(p1.decl.getResponsePhotoKey()).isEqualTo(key);
        verify(trackingEvents, never()).save(any());
    }

    @Test
    void attachPhoto_withoutDepartEvent_stillRecordsKeyOnDeclaration() {
        p1.decl.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));
        when(trackingEvents.findFirstByBidIdAndEventTypeOrderByScannedAtAsc(p1.bidId, TrackingEventType.DEPART))
                .thenReturn(Optional.empty());
        String key = "tracking/" + p1.bidId + "/x.jpg";

        service.attachPhoto(p1.declId, key, "uid-traveler");

        assertThat(p1.decl.getResponsePhotoKey()).isEqualTo(key);
        verify(trackingEvents, never()).save(any());
    }

    @Test
    void attachPhoto_foreignKeyPrefix_isRejected() {
        p1.decl.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.attachPhoto(p1.declId, "tracking/" + UUID.randomUUID() + "/x.jpg", "uid-traveler"));

        assertThat(ex.getErrorCode()).isEqualTo("invalid-photo-url");
        assertThat(p1.decl.getResponsePhotoKey()).isNull();
        verify(declarations, never()).save(any());
    }

    @Test
    void attachPhoto_blankKey_isRejected() {
        p1.decl.setStatus(DeclarationStatus.CONFIRMED);
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.attachPhoto(p1.declId, "  ", "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(ex.getErrorCode()).isEqualTo("invalid-photo-url");
    }

    @Test
    void attachPhoto_onPendingDeclaration_isConflict() {
        when(declarations.findById(p1.declId)).thenReturn(Optional.of(p1.decl));

        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.attachPhoto(p1.declId, "tracking/" + p1.bidId + "/x.jpg", "uid-traveler"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("declaration-not-open");
    }

    @Test
    void attachPhoto_bySender_isForbidden_beforeAnyLock() {
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.attachPhoto(p1.declId, "tracking/" + p1.bidId + "/x.jpg", "uid-sender"));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void attachPhoto_whenFlagOff_isNotFound() {
        service = newService(false);
        YadonyBusinessException ex = catchThrowableOfType(YadonyBusinessException.class,
                () -> service.attachPhoto(p1.declId, "tracking/" + p1.bidId + "/x.jpg", "uid-traveler"));
        assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    private HandoverDeclarationService newService(boolean enabled) {
        DeclarationProperties props = new DeclarationProperties(enabled, Duration.ofHours(2), Duration.ofHours(2), 5,
                Duration.ofHours(1), LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
                List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");
        return new HandoverDeclarationService(declarations, bidRepository, announcementRepository, userRepository,
                parcelTransitions, trackingEvents, auditService, eventPublisher, notificationDispatcher, props,
                List.of(absenceReportLookup), List.of(disputeLookup), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static BidRepository.BidParties parties(UUID travelerId) {
        UUID sender = UUID.randomUUID();
        return new BidRepository.BidParties() {
            @Override public UUID getSenderId() { return sender; }
            @Override public UUID getTravelerId() { return travelerId; }
        };
    }

    private static UserEntity user(UUID id, String uid) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirebaseUid(uid);
        u.setFirstName("X");
        return u;
    }
}
