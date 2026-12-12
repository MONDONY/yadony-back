package com.yadony.api.tracking;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.tracking.dto.ConfirmDeliveryRequest;
import com.yadony.api.tracking.dto.QrScanRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ScanMethod#DECLARATION} et {@link ScanMethod#SHOPPING_RECEPTION} ne sont posées que par le serveur : une app
 * qui les envoie reçoit un 422.
 */
@ExtendWith(MockitoExtension.class)
class TrackingServiceScanMethodGuardTest {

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

    TrackingService service;

    private final UUID bidId = UUID.randomUUID();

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
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    @Test
    void recordScan_declarationMethodSentByClient_isRefusedBeforeAnyRead() {
        QrScanRequest request = new QrScanRequest(bidId, TrackingEventType.DEPART, null, null, null, null, null,
                ScanMethod.DECLARATION);

        Throwable thrown = catchThrowable(() -> service.recordScan(request, "uid-traveler"));

        assertInvalidScanMethod(thrown);
        verifyNoInteractions(bidRepository, trackingEventRepository, auditService, eventPublisher, parcelTransitions);
    }

    @Test
    void confirmDelivery_declarationMethodSentByClient_isRefusedBeforeAnyRead() {
        ConfirmDeliveryRequest request = new ConfirmDeliveryRequest("123456", null, ScanMethod.DECLARATION);

        Throwable thrown = catchThrowable(() -> service.confirmDelivery(bidId, request, "uid-traveler"));

        assertInvalidScanMethod(thrown);
        verifyNoInteractions(bidRepository, trackingEventRepository, auditService, eventPublisher, parcelTransitions);
    }

    @Test
    void recordScan_shoppingReceptionMethodSentByClient_isRefusedBeforeAnyRead() {
        QrScanRequest request = new QrScanRequest(bidId, TrackingEventType.DEPART, null, null, null, null, null,
                ScanMethod.SHOPPING_RECEPTION);

        Throwable thrown = catchThrowable(() -> service.recordScan(request, "uid-traveler"));

        assertInvalidScanMethod(thrown);
        verifyNoInteractions(bidRepository, trackingEventRepository, auditService, eventPublisher, parcelTransitions);
    }

    @Test
    void confirmDelivery_shoppingReceptionMethodSentByClient_isRefusedBeforeAnyRead() {
        ConfirmDeliveryRequest request = new ConfirmDeliveryRequest("123456", null, ScanMethod.SHOPPING_RECEPTION);

        Throwable thrown = catchThrowable(() -> service.confirmDelivery(bidId, request, "uid-traveler"));

        assertInvalidScanMethod(thrown);
        verifyNoInteractions(bidRepository, trackingEventRepository, auditService, eventPublisher, parcelTransitions);
    }

    private static void assertInvalidScanMethod(Throwable thrown) {
        assertThat(thrown).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo("invalid-scan-method");
            assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        });
    }
}
