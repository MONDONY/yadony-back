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
    private final UUID arrivalStoreId = UUID.randomUUID();
    private final LocalDateTime scannedAt = LocalDateTime.of(2026, 11, 30, 10, 0);

    private TrackingService service;

    @BeforeEach
    void setUp() {
        service = new TrackingService(bidRepository, paymentRepository, userRepository, announcementRepository,
                trackingEventRepository, auditService, eventPublisher, storageService, notificationDispatcher,
                TestMessages.resolver(), recipientLinkRepository, new TrackingActorPolicy(new com.yadony.api.company.StoreRules(memberRepository, storeRepository, CompanyProperties.defaults(false, true)), storeRepository));

        AnnouncementEntity ann = new AnnouncementEntity();
        ReflectionTestUtils.setField(ann, "id", annId);
        ann.setTravelerId(creatorId);
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Abidjan");
        ann.setArrivalInstructions("Retrait au magasin");
        ann.setPricePerKg(new BigDecimal("8.00"));
        ann.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(2));
        ann.setDepartureStoreId(storeId);
        ann.setArrivalStoreId(arrivalStoreId);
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

    /** Magasinier ACCEPTED du magasin {@code store} de la société créatrice du trajet. */
    private void stubKeeper(String uid, UUID store, String storeName) {
        UserEntity keeper = stubUser(uid, UUID.randomUUID());
        CompanyMemberEntity link = new CompanyMemberEntity(creatorId, keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, store);
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        lenient().when(memberRepository.findByMemberIdAndRoleAndStatus(keeper.getId(), CompanyMemberRole.STOREKEEPER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(List.of(link));
        StoreEntity entity = new StoreEntity(creatorId, storeName, "1 rue X", "Paris", "FR",
                new BigDecimal("48.000000"), new BigDecimal("2.000000"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(entity, "id", store);
        lenient().when(storeRepository.findAllById(anyCollection())).thenReturn(List.of(entity));
    }

    @Test
    void carrier_read_has_no_amount_no_phone_initials_only() throws Exception {
        TrackingSearchResponse search = service.searchByTrackingNumber("DON-ABC123", "uid-carrier");
        assertThat(search.paymentStatus()).isNull();
        assertThat(search.trackingNumber()).isEqualTo("DON-ABC123");
        assertThat(search.arrivalInstructions()).isEqualTo("Retrait au magasin");
        assertNoSensitiveData(search);

        // le porteur (voyageur) ne voit aucun nom de personne (spec §8, écran 32)
        List<TripScanHistoryEntryDto> history = service.getTripScanHistory(annId, "uid-carrier");
        assertThat(history).hasSize(1);
        assertThat(history.get(0).recipientName()).isNull();
        assertThat(history.get(0).donNumber()).isEqualTo("DON-ABC123");
        assertNoSensitiveData(history);
        assertThat(json.writeValueAsString(history)).doesNotContain("Aminata");

        assertThat(service.getEvents(bidId, "uid-carrier")).hasSize(1);
        assertNoSensitiveData(service.getEvents(bidId, "uid-carrier"));
    }

    @Test
    void departure_storekeeper_read_has_no_recipient_name() throws Exception {
        stubKeeper("uid-keeper-dep", storeId, "Paris 18e");

        TrackingSearchResponse search = service.searchByTrackingNumber("DON-ABC123", "uid-keeper-dep");
        assertThat(search.paymentStatus()).isNull();
        assertNoSensitiveData(search);
        List<TripScanHistoryEntryDto> history = service.getTripScanHistory(annId, "uid-keeper-dep");
        assertThat(history.get(0).recipientName()).isNull();
        assertThat(json.writeValueAsString(history)).doesNotContain("Aminata");
        assertNoSensitiveData(history);
        assertNoSensitiveData(service.getEvents(bidId, "uid-keeper-dep"));
    }

    @Test
    void arrival_storekeeper_read_has_recipient_initials_only() throws Exception {
        stubKeeper("uid-keeper-arr", arrivalStoreId, "Abidjan Cocody");

        TrackingSearchResponse search = service.searchByTrackingNumber("DON-ABC123", "uid-keeper-arr");
        assertThat(search.paymentStatus()).isNull();
        assertNoSensitiveData(search);
        List<TripScanHistoryEntryDto> history = service.getTripScanHistory(annId, "uid-keeper-arr");
        assertThat(history.get(0).recipientName()).isEqualTo("Aminata K.");
        assertNoSensitiveData(history);
        assertNoSensitiveData(service.getEvents(bidId, "uid-keeper-arr"));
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

    // ── Revue finale, point 3 : GPS et photos des étapes des autres lieux ──────────────────────────────────────

    private TrackingEventEntity located(TrackingEventType type, UUID store, String photoKey) {
        TrackingEventEntity e = new TrackingEventEntity();
        ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
        e.setBidId(bidId);
        e.setEventType(type);
        e.setScannedAt(scannedAt);
        e.setStoreId(store);
        e.setGpsLat(new BigDecimal("5.359952"));
        e.setGpsLon(new BigDecimal("-4.008256"));
        e.setGpsLabel("Rue du destinataire");
        e.setPhotoUrl(photoKey);
        return e;
    }

    private void stubLocatedEvents() {
        when(trackingEventRepository.findByBidIdOrderByScannedAtAsc(bidId)).thenReturn(List.of(
                located(TrackingEventType.DEPART, storeId, "tracking/" + bidId + "/depart.jpg"),
                located(TrackingEventType.STORE_ARRIVAL, arrivalStoreId, "tracking/" + bidId + "/store.jpg"),
                located(TrackingEventType.ARRIVEE, null, "tracking/" + bidId + "/arrivee.jpg")));
        lenient().when(storageService.generatePresignedUrl(any(), any()))
                .thenAnswer(inv -> "https://r2/" + inv.getArgument(0));
    }

    @Test
    void departure_storekeeper_gets_gps_and_photo_of_own_store_steps_only() {
        stubKeeper("uid-keeper-dep", storeId, "Paris 18e");
        stubLocatedEvents();

        List<com.yadony.api.tracking.dto.TrackingEventResponse> events = service.getEvents(bidId, "uid-keeper-dep");

        assertThat(events).hasSize(3);
        assertThat(events.get(0).gpsLat()).isNotNull();
        assertThat(events.get(0).photoUrl()).contains("depart.jpg");
        for (var other : events.subList(1, 3)) {
            assertThat(other.gpsLat()).as(other.step()).isNull();
            assertThat(other.gpsLon()).as(other.step()).isNull();
            assertThat(other.gpsLabel()).as(other.step()).isNull();
            assertThat(other.photoUrl()).as(other.step()).isNull();
        }
    }

    @Test
    void arrival_storekeeper_gets_gps_and_photo_of_store_arrival_only_never_of_recipient_delivery() {
        stubKeeper("uid-keeper-arr", arrivalStoreId, "Abidjan Cocody");
        stubLocatedEvents();

        List<com.yadony.api.tracking.dto.TrackingEventResponse> events = service.getEvents(bidId, "uid-keeper-arr");

        assertThat(events.get(1).gpsLat()).isNotNull();
        assertThat(events.get(1).photoUrl()).contains("store.jpg");
        assertThat(events.get(0).gpsLat()).isNull();
        assertThat(events.get(0).photoUrl()).isNull();
        assertThat(events.get(2).gpsLat()).isNull();
        assertThat(events.get(2).gpsLabel()).isNull();
        assertThat(events.get(2).photoUrl()).isNull();
    }

    @Test
    void carrier_and_creator_keep_gps_and_photos_of_every_step() {
        stubLocatedEvents();
        for (String uid : List.of("uid-carrier", "uid-creator")) {
            List<com.yadony.api.tracking.dto.TrackingEventResponse> events = service.getEvents(bidId, uid);
            assertThat(events).as(uid).allSatisfy(e -> {
                assertThat(e.gpsLat()).isNotNull();
                assertThat(e.gpsLabel()).isNotNull();
                assertThat(e.photoUrl()).isNotNull();
            });
        }
    }

    // ── Revue finale, point 6 : magasinier sans KYC vérifié ─────────────────────────────────────────────────

    @Test
    void storekeeper_without_verified_kyc_reads_nothing() {
        stubKeeper("uid-keeper-arr", arrivalStoreId, "Abidjan Cocody");
        userRepository.findByFirebaseUid("uid-keeper-arr").orElseThrow().setKycStatus(KycStatus.PENDING);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getEvents(bidId, "uid-keeper-arr"))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getTripScanHistory(annId, "uid-keeper-arr"))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
    }

    // ── Correctifs app, points b et e : refus lisibles pour un magasinier ─────────────────────────────────────

    private final UUID otherStoreId = UUID.randomUUID();

    /** Noms des deux magasins du trajet, lus pour {@code expectedStoreName}. */
    private void stubTripStoreNames() {
        for (Object[] s : new Object[][] {{storeId, "Paris 18e"}, {arrivalStoreId, "Abidjan Cocody"}}) {
            StoreEntity entity = new StoreEntity(creatorId, (String) s[1], "1 rue X", "Paris", "FR",
                    new BigDecimal("48.000000"), new BigDecimal("2.000000"), "+33100000000", "Europe/Paris", "{}");
            ReflectionTestUtils.setField(entity, "id", s[0]);
            lenient().when(storeRepository.findById((UUID) s[0])).thenReturn(Optional.of(entity));
        }
    }

    private static com.yadony.api.common.YadonyBusinessException refusal(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(call);
        assertThat(t).isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        return (com.yadony.api.common.YadonyBusinessException) t;
    }

    private void bidStatus(BidStatus status) {
        bidRepository.findById(bidId).orElseThrow().setStatus(status);
    }

    @Test
    void keeper_of_another_store_of_the_same_company_gets_wrong_store_with_the_expected_store_of_the_right_side() {
        stubKeeper("uid-keeper-other", otherStoreId, "Dakar Plateau");
        stubTripStoreNames();

        // Colis pas encore remis au voyageur : attendu au magasin de départ.
        for (var e : List.of(refusal(() -> service.getEvents(bidId, "uid-keeper-other")),
                refusal(() -> service.searchByTrackingNumber("DON-ABC123", "uid-keeper-other")))) {
            assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("wrong-store");
            assertThat(e.getProperties()).containsEntry("expectedStoreName", "Paris 18e");
            assertThat(e.getProperties().toString()).doesNotContain("+33100000000");
        }

        // En route : attendu au magasin d'arrivée.
        bidStatus(BidStatus.IN_TRANSIT);
        for (var e : List.of(refusal(() -> service.getEvents(bidId, "uid-keeper-other")),
                refusal(() -> service.searchByTrackingNumber("DON-ABC123", "uid-keeper-other")))) {
            assertThat(e.getErrorCode()).isEqualTo("wrong-store");
            assertThat(e.getProperties()).containsEntry("expectedStoreName", "Abidjan Cocody");
        }
    }

    @Test
    void keeper_of_another_company_gets_the_generic_refusal_and_learns_nothing() {
        UserEntity keeper = stubUser("uid-keeper-rival", UUID.randomUUID());
        UUID rivalCompany = UUID.randomUUID();
        CompanyMemberEntity link = new CompanyMemberEntity(rivalCompany, keeper.getId(), OffsetDateTime.now(),
                CompanyMemberRole.STOREKEEPER, otherStoreId);
        link.moveTo(CompanyMemberStatus.ACCEPTED, OffsetDateTime.now());
        lenient().when(memberRepository.findByMemberIdAndRoleAndStatus(keeper.getId(), CompanyMemberRole.STOREKEEPER,
                CompanyMemberStatus.ACCEPTED)).thenReturn(List.of(link));
        StoreEntity rivalStore = new StoreEntity(rivalCompany, "Rival", "1 rue Y", "Paris", "FR",
                new BigDecimal("48.000000"), new BigDecimal("2.000000"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(rivalStore, "id", otherStoreId);
        lenient().when(storeRepository.findAllById(anyCollection())).thenReturn(List.of(rivalStore));
        stubTripStoreNames();

        var events = refusal(() -> service.getEvents(bidId, "uid-keeper-rival"));
        assertThat(events.getErrorCode()).isEqualTo("forbidden");
        assertThat(events.getProperties()).isEmpty();
        var search = refusal(() -> service.searchByTrackingNumber("DON-ABC123", "uid-keeper-rival"));
        assertThat(search.getErrorCode()).isEqualTo("tracking/forbidden");
        assertThat(search.getProperties()).isEmpty();
    }

    @Test
    void unverified_keeper_of_the_parcel_store_gets_storekeeper_kyc_required() {
        stubKeeper("uid-keeper-arr", arrivalStoreId, "Abidjan Cocody");
        userRepository.findByFirebaseUid("uid-keeper-arr").orElseThrow().setKycStatus(KycStatus.PENDING);

        for (var e : List.of(refusal(() -> service.getEvents(bidId, "uid-keeper-arr")),
                refusal(() -> service.searchByTrackingNumber("DON-ABC123", "uid-keeper-arr")))) {
            assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN);
            assertThat(e.getErrorCode()).isEqualTo("storekeeper-kyc-required");
        }
    }

    @Test
    void stores_flag_off_keeps_the_generic_refusal() {
        service = new TrackingService(bidRepository, paymentRepository, userRepository, announcementRepository,
                trackingEventRepository, auditService, eventPublisher, storageService, notificationDispatcher,
                TestMessages.resolver(), recipientLinkRepository, new TrackingActorPolicy(
                        new com.yadony.api.company.StoreRules(memberRepository, storeRepository,
                                CompanyProperties.defaults(false, false)), storeRepository));
        stubKeeper("uid-keeper-other", otherStoreId, "Dakar Plateau");
        stubTripStoreNames();

        assertThat(refusal(() -> service.getEvents(bidId, "uid-keeper-other")).getErrorCode())
                .isEqualTo("forbidden");
        assertThat(refusal(() -> service.searchByTrackingNumber("DON-ABC123", "uid-keeper-other")).getErrorCode())
                .isEqualTo("tracking/forbidden");
    }
}
