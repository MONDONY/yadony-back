package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.tracking.declaration.DeclarationStage;
import com.yadony.api.tracking.declaration.HandoverDeclarationService;
import com.yadony.api.tracking.dto.ConfirmDeliveryRequest;
import com.yadony.api.tracking.dto.QrScanRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Un scan DEPART ou un code de retrait clôt la déclaration ouverte de la même étape ({@code SUPERSEDED}). */
@ExtendWith(MockitoExtension.class)
class TrackingServiceDeclarationSupersedeTest {

    @Mock BidRepository bidRepository;
    @Mock PaymentRepository paymentRepository;
    @Mock UserRepository userRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock TrackingEventRepository trackingEventRepository;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock StorageService storageService;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock BidRecipientLinkRepository recipientLinkRepository;
    @Mock ParcelTransitions parcelTransitions;
    @Mock HandoverDeclarationService declarations;

    TrackingService service;

    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private BidEntity bid;

    @BeforeEach
    void setUp() {
        service = new TrackingService(bidRepository, paymentRepository, userRepository, announcementRepository,
                trackingEventRepository, auditService, eventPublisher, storageService, notificationDispatcher,
                TestMessages.resolver(), recipientLinkRepository,
                new TrackingActorPolicy(new com.yadony.api.company.StoreRules(
                        org.mockito.Mockito.mock(com.yadony.api.company.CompanyMemberRepository.class),
                        org.mockito.Mockito.mock(com.yadony.api.company.StoreRepository.class),
                        com.yadony.api.company.CompanyProperties.defaults(false, false)),
                        org.mockito.Mockito.mock(com.yadony.api.company.StoreRepository.class)),
                parcelTransitions);
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(annId);
        bid.setSenderId(UUID.randomUUID());
        bid.setWeightKg(BigDecimal.ONE);
        bid.setQrToken("qt");
        AnnouncementEntity announcement = new AnnouncementEntity();
        ReflectionTestUtils.setField(announcement, "id", annId);
        announcement.setTravelerId(travelerId);
        UserEntity traveler = new UserEntity();
        ReflectionTestUtils.setField(traveler, "id", travelerId);
        traveler.setFirebaseUid("uid-traveler");

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid("uid-traveler")).thenReturn(Optional.of(traveler));
        lenient().when(trackingEventRepository.findFirstByBidIdAndEventTypeOrderByScannedAtAsc(
                bidId, TrackingEventType.DEPART)).thenReturn(Optional.empty());
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    @Test
    void recordScan_depart_supersedesOpenHandoverDeclaration_afterHandover() {
        bid.setStatus(BidStatus.ACCEPTED);
        when(parcelTransitions.markHandedOver(any())).thenReturn(event(TrackingEventType.DEPART));
        service.setHandoverDeclarations(declarations);

        TrackingService.ScanOutcome outcome = service.recordScan(depart(), "uid-traveler");

        assertThat(outcome.created()).isTrue();
        InOrder order = inOrder(parcelTransitions, declarations);
        order.verify(parcelTransitions).markHandedOver(any());
        order.verify(declarations).supersedeIfOpen(bidId, DeclarationStage.HANDOVER);
    }

    @Test
    void recordScan_withoutDeclarationService_stillRecordsTheHandover() {
        bid.setStatus(BidStatus.ACCEPTED);
        when(parcelTransitions.markHandedOver(any())).thenReturn(event(TrackingEventType.DEPART));

        assertThat(service.recordScan(depart(), "uid-traveler").created()).isTrue();
    }

    @Test
    void confirmDelivery_supersedesOpenDeliveryDeclaration_afterDelivery() {
        bid.setStatus(BidStatus.HANDED_OVER);
        bid.setConfirmationCode("123456");
        when(parcelTransitions.markDelivered(any())).thenReturn(event(TrackingEventType.ARRIVEE));
        service.setHandoverDeclarations(declarations);

        service.confirmDelivery(bidId, new ConfirmDeliveryRequest("123456", null, ScanMethod.MANUAL), "uid-traveler");

        InOrder order = inOrder(parcelTransitions, declarations);
        order.verify(parcelTransitions).markDelivered(any());
        order.verify(declarations).supersedeIfOpen(bidId, DeclarationStage.DELIVERY);
    }

    private QrScanRequest depart() {
        return new QrScanRequest(bidId, TrackingEventType.DEPART, null, null, null, null, null, ScanMethod.QR);
    }

    private TrackingEventEntity event(TrackingEventType type) {
        TrackingEventEntity e = new TrackingEventEntity();
        ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
        e.setBidId(bidId);
        e.setEventType(type);
        e.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
        return e;
    }
}
