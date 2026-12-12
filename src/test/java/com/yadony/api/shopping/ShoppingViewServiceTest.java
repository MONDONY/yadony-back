package com.yadony.api.shopping;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.auth.DeclaredPhoneLevel;
import com.yadony.api.auth.DeclaredPhoneResolver;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.dto.ShoppingView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Règles de visibilité de la fiche d'un colis achat en ligne : qui lit quoi, à quel statut, et la révélation unique. */
@DisplayName("Vue d'un colis achat en ligne : qui lit l'adresse, le nom sur le colis et le téléphone")
class ShoppingViewServiceTest {

    private static final String PHONE = "+221770001122";

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingOrderRepository orders = mock(ShoppingOrderRepository.class);
    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final FirebaseContactService firebaseContact = mock(FirebaseContactService.class);
    private final DeclaredPhoneResolver declaredPhone = mock(DeclaredPhoneResolver.class);
    private final StorageService storage = mock(StorageService.class);
    private final AuditService audit = mock(AuditService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final ShoppingViewService service = new ShoppingViewService(parcels, orders, announcements, users,
            firebaseContact, declaredPhone, storage, audit, transactionManager);

    private final UUID travelerId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private BidEntity bid;
    private ShoppingParcelEntity parcel;
    private UserEntity traveler;

    @BeforeEach
    void setUp() {
        bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setAnnouncementId(UUID.randomUUID());
        bid.setSenderId(senderId);
        bid.setStatus(BidStatus.ACCEPTED);

        parcel = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        ReflectionTestUtils.setField(parcel, "id", UUID.randomUUID());
        parcel.setConsentAt(LocalDateTime.now());
        parcel.setReceptionStreet("12 rue des Lilas");
        parcel.setReceptionCity("Paris");
        parcel.setReceptionRecipientName("Fatou Sylla");
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(parcel));
        when(orders.findByBidIdOrderByCreatedAtAsc(bid.getId())).thenReturn(List.of());

        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTravelerId(travelerId);
        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.of(trip));
        traveler = new UserEntity();
        traveler.setFirebaseUid("uid-traveler");
        when(users.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(firebaseContact.getContact("uid-traveler")).thenReturn(new FirebaseContactService.Contact(PHONE, null));
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(parcels.markAddressRevealed(eq(parcel.getId()), any())).thenReturn(1);
    }

    private ShoppingView view(boolean sender, boolean travelerCaller) {
        return service.viewFor(bid, sender, travelerCaller).orElseThrow();
    }

    @Test
    @DisplayName("sans fiche : rien")
    void noParcelNoView() {
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        assertThat(service.viewFor(bid, true, false)).isEmpty();
    }

    @Test
    @DisplayName("expéditeur d'un colis accepté : adresse, nom sur le colis et téléphone, révélation écrite et auditée")
    void senderOfAnAcceptedParcelReadsTheAddress() {
        ShoppingView view = view(true, false);

        assertThat(view.receptionAddress().street()).isEqualTo("12 rue des Lilas");
        assertThat(view.receptionAddress().recipientName()).isEqualTo("Fatou Sylla");
        assertThat(view.receptionAddress().phone()).isEqualTo(PHONE);
        verify(parcels).markAddressRevealed(eq(parcel.getId()), any());
        verify(audit).log(eq("BID"), eq(bid.getId()), eq("SHOPPING_ADDRESS_REVEALED"), eq(senderId), anyMap());
    }

    @Test
    @DisplayName("l'audit de la révélation ne porte ni adresse, ni nom, ni téléphone")
    void auditPayloadHoldsNoPersonalData() {
        view(true, false);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Map<String, Object>> payload = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(audit).log(anyString(), any(), anyString(), any(), payload.capture());
        assertThat(payload.getValue().toString()).doesNotContain("Lilas").doesNotContain("Sylla")
                .doesNotContain("Paris").doesNotContain(PHONE);
    }

    @Test
    @DisplayName("déjà révélée : pas de seconde écriture ni de second audit")
    void alreadyRevealedIsNotWrittenAgain() {
        parcel.setAddressRevealedAt(LocalDateTime.now().minusDays(1));

        assertThat(view(true, false).receptionAddress()).isNotNull();

        verify(parcels, never()).markAddressRevealed(any(), any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("révélation perdue face à une lecture simultanée : adresse servie, pas de second audit")
    void lostRaceDoesNotAuditTwice() {
        when(parcels.markAddressRevealed(eq(parcel.getId()), any())).thenReturn(0);

        assertThat(view(true, false).receptionAddress()).isNotNull();

        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("expéditeur : pas d'adresse tant que le colis n'est pas accepté, ni une fois terminé")
    void senderReadsNothingOutsideTheAcceptedWindow() {
        for (BidStatus status : List.of(BidStatus.NEGOTIATING, BidStatus.PENDING, BidStatus.AWAITING_PAYMENT,
                BidStatus.PAYMENT_ESCROWED, BidStatus.COMPLETED, BidStatus.CANCELLED, BidStatus.PARCEL_REFUSED,
                BidStatus.REJECTED, BidStatus.EXPIRED, BidStatus.NO_SHOW)) {
            bid.setStatus(status);

            assertThat(view(true, false).receptionAddress()).as(status.name()).isNull();
        }
        verify(parcels, never()).markAddressRevealed(any(), any());
        verifyNoInteractions(audit, firebaseContact);
    }

    @Test
    @DisplayName("expéditeur : adresse à chaque statut de la fenêtre acceptée")
    void senderReadsTheAddressInEveryAcceptedStatus() {
        for (BidStatus status : List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT,
                BidStatus.ARRIVED)) {
            bid.setStatus(status);

            assertThat(view(true, false).receptionAddress()).as(status.name()).isNotNull();
        }
    }

    @Test
    @DisplayName("voyageur : toujours son adresse, sans téléphone ni révélation")
    void travelerAlwaysReadsOwnAddress() {
        for (BidStatus status : List.of(BidStatus.NEGOTIATING, BidStatus.ACCEPTED, BidStatus.COMPLETED,
                BidStatus.CANCELLED)) {
            bid.setStatus(status);

            ShoppingView.ReceptionAddress address = view(false, true).receptionAddress();
            assertThat(address.street()).as(status.name()).isEqualTo("12 rue des Lilas");
            assertThat(address.phone()).isNull();
        }
        verify(parcels, never()).markAddressRevealed(any(), any());
        verifyNoInteractions(audit, firebaseContact);
    }

    @Test
    @DisplayName("ni expéditeur ni voyageur : résumé seul, sans adresse, commande ni réception")
    void strangerReadsTheSummaryOnly() {
        ShoppingView view = view(false, false);

        assertThat(view.merchantName()).isEqualTo("Zara");
        assertThat(view.consentGiven()).isTrue();
        assertThat(view.receptionAddress()).isNull();
        assertThat(view.orders()).isEmpty();
        assertThat(view.reception()).isNull();
        verifyNoInteractions(orders, audit, firebaseContact, storage);
    }

    @Test
    @DisplayName("sans accord de réception ou sans rue : aucune adresse, même pour le voyageur")
    void noConsentNoAddress() {
        parcel.setConsentAt(null);
        assertThat(view(false, true).receptionAddress()).isNull();
        assertThat(view(false, true).consentGiven()).isFalse();

        parcel.setConsentAt(LocalDateTime.now());
        parcel.setReceptionStreet(null);
        assertThat(view(true, false).receptionAddress()).isNull();
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("téléphone masqué par le voyageur : adresse servie, téléphone absent")
    void hiddenPhoneIsNotServed() {
        traveler.setHidePhoneNumber(true);

        ShoppingView.ReceptionAddress address = view(true, false).receptionAddress();

        assertThat(address.street()).isEqualTo("12 rue des Lilas");
        assertThat(address.phone()).isNull();
        verifyNoInteractions(firebaseContact);
    }

    @Test
    @DisplayName("sans numéro vérifié, le numéro déclaré du voyageur est servi")
    void declaredPhoneIsTheFallback() {
        var contact = new FirebaseContactService.Contact(null, null, "+221770009900");
        when(firebaseContact.getContact("uid-traveler")).thenReturn(contact);
        when(declaredPhone.resolve(traveler, contact))
                .thenReturn(new DeclaredPhoneResolver.Resolved("+221770009900", DeclaredPhoneLevel.DECLARED));

        assertThat(view(true, false).receptionAddress().phone()).isEqualTo("+221770009900");
    }

    @Test
    @DisplayName("contact Firebase introuvable, trajet ou voyageur disparu : adresse servie, téléphone absent")
    void missingContactGivesNoPhone() {
        when(firebaseContact.getContact("uid-traveler")).thenReturn(null);
        assertThat(view(true, false).receptionAddress().phone()).isNull();

        when(users.findById(travelerId)).thenReturn(Optional.empty());
        assertThat(view(true, false).receptionAddress().phone()).isNull();

        when(announcements.findById(bid.getAnnouncementId())).thenReturn(Optional.empty());
        assertThat(view(true, false).receptionAddress().phone()).isNull();
    }

    @Test
    @DisplayName("commandes et réception : URL signées d'une heure, rien d'une capture ou de photos purgées")
    void ordersAndReceptionUseSignedUrls() {
        ShoppingOrderEntity kept = new ShoppingOrderEntity(bid.getId(), "ZA-1", new BigDecimal("39.90"), "EUR");
        kept.setCaptureKey("bids/cap.jpg");
        ShoppingOrderEntity purged = new ShoppingOrderEntity(bid.getId(), "ZA-2", new BigDecimal("10"), "EUR");
        purged.setCaptureKey("bids/old.jpg");
        purged.setCapturePurgedAt(LocalDateTime.now());
        ShoppingOrderEntity noCapture = new ShoppingOrderEntity(bid.getId(), "ZA-3", new BigDecimal("5"), "EUR");
        when(orders.findByBidIdOrderByCreatedAtAsc(bid.getId())).thenReturn(List.of(kept, purged, noCapture));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "signed:" + call.getArgument(0));
        parcel.setReceivedAt(LocalDateTime.now());
        parcel.setReceivedWeightKg(new BigDecimal("1.5"));
        parcel.setReceivedConform(true);
        parcel.setReceivedPhotoKeys("tracking/a.jpg, tracking/b.jpg,,");

        ShoppingView view = view(false, true);

        assertThat(view.orders()).extracting(ShoppingView.OrderView::captureUrl)
                .containsExactly("signed:bids/cap.jpg", null, null);
        assertThat(view.reception().photoUrls()).containsExactly("signed:tracking/a.jpg", "signed:tracking/b.jpg");
        verify(storage).generatePresignedUrl("tracking/a.jpg", Duration.ofHours(1));
        verify(storage).generatePresignedUrl("bids/cap.jpg", Duration.ofHours(1));
        verify(storage, never()).generatePresignedUrl(eq("bids/old.jpg"), any());

        parcel.setPhotosPurgedAt(LocalDateTime.now());
        assertThat(view(false, true).reception().photoUrls()).isEmpty();
    }

    @Test
    @DisplayName("réception : absente tant que rien n'est déclaré, présente dès qu'un problème est signalé")
    void receptionAppearsWhenSomethingIsDeclared() {
        assertThat(view(false, true).reception()).isNull();

        parcel.setProblemReason("DAMAGED");
        parcel.setProblemComment("Boîte écrasée");

        ShoppingView.ReceptionView reception = view(true, false).reception();
        assertThat(reception.problemReason()).isEqualTo("DAMAGED");
        assertThat(reception.problemComment()).isEqualTo("Boîte écrasée");
        assertThat(reception.photoUrls()).isEmpty();
    }

    // ── Robustesse de la première révélation ─────────────────────────────────

    @Test
    @DisplayName("audit en échec : la lecture n'échoue pas, aucune adresse n'est servie, WARN avec le seul identifiant")
    void failingAuditServesNoAddress() {
        doThrow(new IllegalStateException("audit_log indisponible rue des Lilas"))
                .when(audit).log(eq("BID"), eq(bid.getId()), eq("SHOPPING_ADDRESS_REVEALED"), any(), anyMap());
        Logger logger = (Logger) LoggerFactory.getLogger(ShoppingViewService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ShoppingView view = view(true, false);

            assertThat(view.receptionAddress()).isNull();
            assertThat(view.merchantName()).isEqualTo("Zara");
            assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement().satisfies(event -> {
                assertThat(event.getFormattedMessage()).contains(bid.getId().toString())
                        .doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain(PHONE);
                assertThat(event.getThrowableProxy()).as("pas de trace : le message d'erreur peut citer une donnée")
                        .isNull();
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("mise à jour de la révélation en échec : même issue, pas d'adresse ni d'erreur")
    void failingUpdateServesNoAddress() {
        when(parcels.markAddressRevealed(eq(parcel.getId()), any())).thenThrow(new IllegalStateException("base"));

        assertThat(view(true, false).receptionAddress()).isNull();

        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("transaction indisponible : même issue, pas d'adresse ni d'erreur")
    void unavailableTransactionServesNoAddress() {
        when(transactionManager.getTransaction(any())).thenThrow(new IllegalStateException("pool épuisé"));

        assertThat(view(true, false).receptionAddress()).isNull();

        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("révélation dans une transaction en écriture : l'entité gérée porte l'horodatage posé en base")
    void joinedWriteTransactionKeepsTheManagedEntityInSync() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        try {
            assertThat(view(true, false).receptionAddress()).isNotNull();
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        }

        assertThat(parcel.getAddressRevealedAt()).isNotNull();
        verifyNoInteractions(transactionManager);
    }

    @Test
    @DisplayName("révélation dans une transaction en écriture : l'horodatage est posé sur l'entité gérée AVANT l'audit")
    void joinedWriteTransactionSetsTheTimestampBeforeTheAudit() {
        java.util.concurrent.atomic.AtomicReference<LocalDateTime> seenByAudit =
                new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(call -> {
            seenByAudit.set(parcel.getAddressRevealedAt());
            return null;
        }).when(audit).log(eq("BID"), eq(bid.getId()), eq("SHOPPING_ADDRESS_REVEALED"), any(), anyMap());
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        try {
            view(true, false);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        }

        assertThat(seenByAudit.get()).as("l'audit voit déjà l'horodatage sur l'entité gérée").isNotNull();
    }
}
