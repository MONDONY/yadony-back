package com.yadony.api.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.CompanyProperties;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.reception.BidRecipientLinkRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import com.yadony.api.tracking.dto.TrackingSearchResponse;
import com.yadony.api.tracking.dto.TripScanHistoryEntryDto;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Ce que lisent le porteur et le magasinier (spec §8, point tranché 6) : ni montant, ni paiement, ni téléphone,
 * personnes en prénom + initiale. Le créateur lit exactement ce qu'il lisait avant.
 */
@ExtendWith(MockitoExtension.class)
class TrackingReadMaskTest {

    @Mock BidRepository bidRepository;
    @Mock PaymentRepository paymentRepository;
    @Mock UserRepository userRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock TrackingEventRepository trackingEventRepository;
    @Mock AuditService auditService;
    @Mock org.springframework.context.ApplicationEventPublisher eventPublisher;
    @Mock StorageService storageService;
    @Mock NotificationDispatcher notificationDispatcher;
    @Mock BidRecipientLinkRepository recipientLinkRepository;
    @Mock CompanyMemberRepository memberRepository;
    @Mock StoreRepository storeRepository;

    private static final String RECIPIENT_PHONE = "+2250700112233";

    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final UUID creatorId = UUID.randomUUID();
    private final UUID carrierId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID annId = UUID.randomUUID();
    private final UUID storeId = UUID.randomUUID();
    private final LocalDateTime scannedAt = LocalDateTime.of(2026, 11, 30, 10, 0);

    private TrackingService service;

    @BeforeEach
    void setUp() {
        service = new TrackingService(bidRepository, paymentRepository, userRepository, announcementRepository,
                trackingEventRepository, auditService, eventPublisher, storageService, notificationDispatcher,
                TestMessages.resolver(), recipientLinkRepository);
        service.setTrackingActorPolicy(new TrackingActorPolicy(memberRepository, storeRepository,
                CompanyProperties.defaults(false, true)));

        AnnouncementEntity ann = new AnnouncementEntity();
        ReflectionTestUtils.setField(ann, "id", annId);
        ann.setTravelerId(creatorId);
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Abidjan");
        ann.setArrivalInstructions("Retrait au magasin");
        ann.setPricePerKg(new BigDecimal("8.00"));
        ann.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(2));
        ann.setDepartureStoreId(storeId);
        ReflectionTestUtils.setField(ann, "carrierId", carrierId);

        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", bidId);
        bid.setAnnouncementId(annId);
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("5.00"));
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setTrackingNumber("DON-ABC123");
        bid.setRecipientName("Aminata Traoré Koné");
        bid.setRecipientPhone(RECIPIENT_PHONE);

        PaymentEntity payment = new PaymentEntity();
        payment.setStatus(PaymentStatus.ESCROW);

        TrackingEventEntity event = new TrackingEventEntity();
        ReflectionTestUtils.setField(event, "id", UUID.randomUUID());
        event.setBidId(bidId);
        event.setEventType(TrackingEventType.DEPART);
        event.setScannedAt(scannedAt);

        lenient().when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        lenient().when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        lenient().when(bidRepository.findByTrackingNumber("DON-ABC123")).thenReturn(Optional.of(bid));
        lenient().when(bidRepository.findByAnnouncementId(annId)).thenReturn(List.of(bid));
        lenient().when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(payment));
        lenient().when(trackingEventRepository.findByBidIdOrderByScannedAtAsc(bidId)).thenReturn(List.of(event));
        lenient().when(trackingEventRepository.findByBidIdInOrderByScannedAtDesc(List.of(bidId)))
                .thenReturn(List.of(event));
        lenient().when(recipientLinkRepository.findByBidIdIn(any())).thenReturn(List.of());
        stubUser("uid-creator", creatorId);
        stubUser("uid-carrier", carrierId);
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    private UserEntity stubUser(String uid, UUID id) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", id);
        u.setFirebaseUid(uid);
        u.setKycStatus(KycStatus.VERIFIED);
        lenient().when(userRepository.findByFirebaseUid(uid)).thenReturn(Optional.of(u));
        return u;
    }

    private void assertNoSensitiveData(Object dto) throws Exception {
        String body = json.writeValueAsString(dto);
        assertThat(body).doesNotContain(RECIPIENT_PHONE).doesNotContain("0700112233")
                .doesNotContain("ESCROW").doesNotContain("Traoré").doesNotContain("Koné").doesNotContain("8.00");
    }

    @Test
    void carrier_read_has_no_amount_no_phone_initials_only() throws Exception {
        TrackingSearchResponse search = service.searchByTrackingNumber("DON-ABC123", "uid-carrier");
        assertThat(search.paymentStatus()).isNull();
        assertThat(search.trackingNumber()).isEqualTo("DON-ABC123");
        assertThat(search.arrivalInstructions()).isEqualTo("Retrait au magasin");
        assertNoSensitiveData(search);

        List<TripScanHistoryEntryDto> history = service.getTripScanHistory(annId, "uid-carrier");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).recipientName()).isEqualTo("Aminata K.");
        assertNoSensitiveData(history);

        assertThat(service.getEvents(bidId, "uid-carrier")).hasSize(1);
        assertNoSensitiveData(service.getEvents(bidId, "uid-carrier"));

        // même lecture pour le magasinier du magasin de départ
        UserEntity keeper = stubUser("uid-keeper", UUID.randomUUID());
        CompanyMemberEntity link = new CompanyMemberEntity(creatorId, keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, storeId);
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        when(memberRepository.findByMemberIdAndRoleAndStatus(keeper.getId(), CompanyMemberRole.STOREKEEPER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(List.of(link));
        StoreEntity store = new StoreEntity(creatorId, "Paris 18e", "1 rue X", "Paris", "FR",
                new BigDecimal("48.000000"), new BigDecimal("2.000000"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(store, "id", storeId);
        when(storeRepository.findAllById(anyCollection())).thenReturn(List.of(store));

        TrackingSearchResponse keeperSearch = service.searchByTrackingNumber("DON-ABC123", "uid-keeper");
        assertThat(keeperSearch.paymentStatus()).isNull();
        assertNoSensitiveData(keeperSearch);
        List<TripScanHistoryEntryDto> keeperHistory = service.getTripScanHistory(annId, "uid-keeper");
        assertThat(keeperHistory.get(0).recipientName()).isEqualTo("Aminata K.");
        assertNoSensitiveData(keeperHistory);
    }

    @Test
    void creator_read_unchanged() throws Exception {
        TrackingSearchResponse search = service.searchByTrackingNumber("DON-ABC123", "uid-creator");
        TrackingSearchResponse expected = new TrackingSearchResponse("DON-ABC123", bidId, "Paris", "Abidjan",
                "PAYMENT_SECURED", TestMessages.fr().get("tracking.step.payment-secured"), "ESCROW",
                "Retrait au magasin", null, "DELIVERY");
        // les événements DEPART font passer l'étape à DEPARTED, comme avant
        expected = new TrackingSearchResponse(expected.trackingNumber(), expected.bidId(), expected.departureCity(),
                expected.arrivalCity(), "DEPARTED", TestMessages.fr().get("tracking.step.departed"),
                expected.paymentStatus(), expected.arrivalInstructions(), expected.transportMode(),
                expected.payoutTrigger());
        assertThat(json.writeValueAsString(search)).isEqualTo(json.writeValueAsString(expected));

        List<TripScanHistoryEntryDto> history = service.getTripScanHistory(annId, "uid-creator");
        assertThat(json.writeValueAsString(history)).isEqualTo(json.writeValueAsString(List.of(
                new TripScanHistoryEntryDto("DON-ABC123", "Aminata Traoré Koné", "DEPART", scannedAt, null))));
    }
}
