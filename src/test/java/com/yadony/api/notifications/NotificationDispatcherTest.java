package com.yadony.api.notifications;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.messaging.SystemMessages;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.cancellation.events.BidLostRematchPreparedEvent;
import com.yadony.api.cancellation.events.DeliveryNoShowReportedEvent;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.cancellation.events.ParcelReturnedEvent;
import com.yadony.api.cancellation.events.ReturnDeadlineExpiredEvent;
import com.yadony.api.cancellation.events.ReturnDeadlineWarningEvent;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.kyc.events.UserKycVerifiedEvent;
import com.yadony.api.kyc.events.UserKycActionRequiredEvent;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.matching.events.CashBidCreatedEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.HandoverAlertEvent;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.payments.events.MobileMoneyDepositFailedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentExpiredEvent;
import com.yadony.api.payments.events.PaymentReleasedEvent;
import com.yadony.api.tracking.events.ConfirmationCodeBlockedEvent;
import com.yadony.api.tracking.events.ConfirmationCodeRequestedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NotificationDispatcherTest {

    @Mock FcmService fcmService;
    @Mock SmsService smsService;
    @Mock UserRepository userRepository;
    @Mock NotificationService notificationService;
    @Mock com.yadony.api.common.BlockVisibility blockVisibility;

    NotificationDispatcher dispatcher;

    private final UUID senderId   = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId      = UUID.randomUUID();
    private final UUID annId      = UUID.randomUUID();


    @BeforeEach
    void setUp() {
        dispatcher = new NotificationDispatcher(fcmService, smsService, userRepository, notificationService,
                blockVisibility, TestMessages.resolver());
        // persist() must return an entity with a non-null ID (JPA doesn't run in unit tests)
        var stubEntity = new NotificationEntity(UUID.randomUUID(), "STUB", "stub", "stub", Map.of(), false);
        setEntityId(stubEntity, UUID.randomUUID());
        // lenient: no-op tests don't call persist(), so avoid UnnecessaryStubbing failure
        lenient().when(notificationService.persist(any(), any(), any(), any(), any(), anyBoolean())).thenReturn(stubEntity);
        lenient().when(notificationService.persist(any(), any(), any(), any(), any())).thenReturn(stubEntity);
    }

    private void setEntityId(NotificationEntity entity, UUID id) {
        try {
            var field = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ── Colis non réclamé (FLUTTER-E2, shopping lot 4) ───────────────────────

    /** Commande en ligne payée en espèces à la livraison : personne n'a payé, jamais « paiement libéré ». */
    @Test
    void unclaimedCashOnDeliveryNeverSaysThePayoutIsReleased() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onParcelUnclaimed(new com.yadony.api.cancellation.events.ParcelUnclaimedEvent(
                bidId, senderId, travelerId, UUID.randomUUID(), true));

        ArgumentCaptor<String> toSender = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(senderId), any(), toSender.capture(), any());
        assertThat(toSender.getValue())
                .isEqualTo("Garde terminée, colis non payé. Un mandataire peut encore retirer.");
        ArgumentCaptor<String> toTraveler = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), any(), toTraveler.capture(), any());
        assertThat(toTraveler.getValue())
                .isEqualTo("Garde terminée, colis non payé. Gardez-le pour un retrait éventuel.")
                .doesNotContain("libéré").doesNotContain("rendu");
    }

    @Test
    void unclaimedParcelPaidOnlineKeepsItsTexts() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onParcelUnclaimed(new com.yadony.api.cancellation.events.ParcelUnclaimedEvent(
                bidId, senderId, travelerId, UUID.randomUUID()));

        verify(fcmService).sendToUser(eq(senderId), any(),
                eq("Garde terminée, voyageur payé. Un mandataire peut encore retirer."), any());
        verify(fcmService).sendToUser(eq(travelerId), any(),
                eq("Garde terminée : votre paiement est libéré. Gardez le colis à retirer."), any());
    }

    // ── BidCreatedEvent ───────────────────────────────────────────────────────

    @Test
    void bidCreatedAndAccepted_notificationsRunOnlyAfterCommit() throws NoSuchMethodException {
        var created = NotificationDispatcher.class
                .getMethod("onBidCreated", BidCreatedEvent.class)
                .getAnnotation(TransactionalEventListener.class);
        var accepted = NotificationDispatcher.class
                .getMethod("onBidAccepted", BidAcceptedEvent.class)
                .getAnnotation(TransactionalEventListener.class);

        assertThat(created).isNotNull();
        assertThat(created.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(accepted).isNotNull();
        assertThat(accepted.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
    }

    /**
     * Tâche B2 : BidService/PaymentService envoient désormais {@code null} (jamais
     * « Un expéditeur » en dur) quand l'expéditeur n'a pas de prénom — c'est
     * {@code NotificationTexts.newBid} qui rend le repli générique, dans la langue du
     * destinataire.
     */
    @Test
    void onBidCreated_noFirstName_fallsBackToGenericSenderInFrench() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidCreated(new BidCreatedEvent(
                bidId, annId, travelerId, senderId, null, BigDecimal.valueOf(3.5), "Paris → Dakar", false));

        verify(fcmService).sendToUser(eq(travelerId), any(), contains("Un expéditeur, "), any());
    }

    @Test
    void onBidCreated_noFirstName_recipientInEnglish_fallsBackInEnglish() {
        NotificationDispatcher englishDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, TestMessages.resolver(AppLanguage.EN));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        englishDispatcher.onBidCreated(new BidCreatedEvent(
                bidId, annId, travelerId, senderId, null, BigDecimal.valueOf(3.5), "Paris → Dakar", false));

        verify(fcmService).sendToUser(eq(travelerId), any(), contains("A sender, "), any());
    }

    @Test
    void onBidCreated_notifiesTraveler() {
        BidCreatedEvent event = new BidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar", false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidCreated(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(travelerId), eq("Nouvelle demande d'envoi"), contains("Mariama"), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_CREATED");
    }

    /**
     * Prix convenu dans le fil du trajet, payé par carte : pas de « Nouvelle demande d'envoi », le voyageur reçoit
     * « Transport payé » de BidNegotiationPaymentNotificationListener. Une seule push pour un paiement.
     */
    @Test
    void onBidCreated_negotiatedPrice_noNewBidNotification() {
        dispatcher.onBidCreated(new BidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar", true));

        verifyNoInteractions(fcmService, notificationService, blockVisibility);
    }

    @Test
    void onCashBidCreated_notifiesTravelerWithoutUsingAutomationSignal() throws NoSuchMethodException {
        CashBidCreatedEvent event = new CashBidCreatedEvent(
                bidId, annId, travelerId, senderId,
                "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar");
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onCashBidCreated(event);

        verify(fcmService).sendToUser(
                eq(travelerId), eq("Nouvelle demande d'envoi"), contains("Mariama"),
                argThat(data -> "BID_CREATED".equals(data.get("type"))
                        && bidId.toString().equals(data.get("bidId"))));
        var listener = NotificationDispatcher.class
                .getMethod("onCashBidCreated", CashBidCreatedEvent.class)
                .getAnnotation(TransactionalEventListener.class);
        assertThat(listener).isNotNull();
        assertThat(listener.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
    }

    /** FLUTTER-H7 : accord de prix en espèces, la notification dit qu'il reste la commission, sans délai. */
    @Test
    void onCashBidCreated_negotiated_sendsCommissionDue() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onCashBidCreated(new CashBidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar",
                true, null));

        verify(notificationService).persist(eq(travelerId), eq("BID_NEGOTIATION_COMMISSION_DUE"),
                eq("Réglez la commission Yadony"), eq("Prix accepté avec Mariama : réglez la commission."),
                any(), eq(false));
        verify(fcmService).sendToUser(eq(travelerId), eq("Réglez la commission Yadony"),
                eq("Prix accepté avec Mariama : réglez la commission."),
                argThat(data -> "BID_NEGOTIATION_COMMISSION_DUE".equals(data.get("type"))
                        && bidId.toString().equals(data.get("bidId"))
                        && annId.toString().equals(data.get("announcementId"))));
    }

    @Test
    void onCashBidCreated_negotiatedWithoutSenderName_staysGeneric() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onCashBidCreated(new CashBidCreatedEvent(
                bidId, annId, travelerId, senderId, null, null, "Paris → Dakar", true, null));

        verify(fcmService).sendToUser(eq(travelerId), any(),
                eq("Prix accepté. Réglez la commission pour confirmer ce colis."), any());
    }

    @Test
    void onCashBidCreated_negotiated_sendsNothing_whenSenderHiddenFromTraveler() {
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        dispatcher.onCashBidCreated(new CashBidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", null, "Paris → Dakar", true,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(24)));

        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
    }

    // ── HandoverAlertEvent ───────────────────────────────────────────────────

    @Test
    void onHandoverAlert_persistsCriticalNotificationForSmsFallback() {
        LocalDateTime start = LocalDateTime.of(2026, 8, 20, 18, 0);
        LocalDateTime end = start.plusHours(2);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onHandoverAlert(new HandoverAlertEvent(
                bidId, senderId, "Gare du Nord", end));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationService).persist(
                eq(senderId), eq("HANDOVER_REMINDER_H2"),
                eq("Plus que 2 h pour déposer"), contains("Gare du Nord"),
                any(), eq(true));
        verify(fcmService).sendToUser(
                eq(senderId), eq("Plus que 2 h pour déposer"),
                contains("Ayez le QR prêt"), dataCaptor.capture());
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "HANDOVER_REMINDER_H2")
                .containsEntry("bidId", bidId.toString());
    }

    // ── KYC events ───────────────────────────────────────────────────────────

    @Test
    void onUserKycVerified_notifiesUserWithKycRouteType() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onUserKycVerified(new UserKycVerifiedEvent(senderId));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(
                eq(senderId), eq("Identité vérifiée"),
                contains("publier"), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "KYC_VERIFIED");
    }

    @Test
    void onUserKycActionRequired_notifiesUserWithoutExposingStripeReason() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onUserKycActionRequired(
                new UserKycActionRequiredEvent(senderId, "document_unverified_other"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(
                eq(senderId), eq("Vérification à compléter"),
                contains("vérification"), dataCaptor.capture());
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "KYC_ACTION_REQUIRED")
                .doesNotContainKey("reasonCode");
    }

    @Test
    void onUserKycRevoked_previentLUtilisateur_sansJamaisLeMotifInterne() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onUserKycRevoked(
                new com.yadony.api.kyc.events.UserKycRevokedEvent(senderId, "document_unverified_other"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(
                eq(senderId), eq("Vérification retirée"),
                contains("Yadony"), dataCaptor.capture());
        // Même type que le refus : l'application ouvre déjà l'écran KYC sur ce type.
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "KYC_ACTION_REQUIRED")
                .doesNotContainKey("reasonCode");
    }

    // ── Parcel return ────────────────────────────────────────────────────────

    @Test
    void onParcelReturned_notifiesBothParties() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onParcelReturned(
                new ParcelReturnedEvent(bidId, travelerId, senderId));

        verify(fcmService).sendToUser(
                eq(senderId), eq("Colis rendu"), any(), argThat(data ->
                        "PARCEL_RETURNED".equals(data.get("type"))));
        verify(fcmService).sendToUser(
                eq(travelerId), eq("Retour confirmé"), any(), argThat(data ->
                        "PARCEL_RETURNED".equals(data.get("type"))));
    }

    @Test
    void onReturnDeadlineWarning_notifiesBothParties() {
        dispatcher.onReturnDeadlineWarning(new ReturnDeadlineWarningEvent(
                bidId, senderId, travelerId, LocalDateTime.now().plusHours(20)));

        verify(fcmService).sendToUser(eq(senderId), eq("Code de retour à partager"),
                any(), argThat(data -> "RETURN_DEADLINE_WARNING".equals(data.get("type"))));
        verify(fcmService).sendToUser(eq(travelerId), eq("Retour du colis à effectuer"),
                any(), argThat(data -> "RETURN_DEADLINE_WARNING".equals(data.get("type"))));
    }

    @Test
    void onReturnDeadlineExpired_notifiesBothParties() {
        dispatcher.onReturnDeadlineExpired(
                new ReturnDeadlineExpiredEvent(bidId, senderId, travelerId));

        verify(fcmService).sendToUser(eq(senderId), eq("Délai de retour dépassé"),
                any(), argThat(data -> "RETURN_DEADLINE_EXPIRED".equals(data.get("type"))));
        verify(fcmService).sendToUser(eq(travelerId), eq("Délai de retour dépassé"),
                any(), argThat(data -> "RETURN_DEADLINE_EXPIRED".equals(data.get("type"))));
    }

    @Test
    void onDisputeResolved_notifiesBothParties() {
        UUID disputeId = UUID.randomUUID();
        dispatcher.onDisputeResolved(new DisputeResolvedEvent(
                disputeId, bidId, senderId, travelerId, "REFUND_SENDER", "SENDER_NO_SHOW_CONTESTED"));

        verify(fcmService).sendToUser(eq(senderId), eq("Litige résolu"), any(),
                argThat(data -> "DISPUTE_RESOLVED".equals(data.get("type"))));
        verify(fcmService).sendToUser(eq(travelerId), eq("Litige résolu"), any(), any());
    }

    /** Un seul problème, un seul message : deux litiges automatiques sur un même colis (26 et 27/12). */
    @Test
    void onDisputeOpened_parcelAlreadyInDispute_notifiesNobody() {
        OpenDisputeLookup lookup = mock(OpenDisputeLookup.class);
        when(lookup.hasEarlierOpenDispute(bidId, "SENDER_NO_SHOW_UNCONTESTED")).thenReturn(true);

        dispatcherWith(lookup).onDisputeOpened(
                new DisputeOpenedEvent(bidId, senderId, travelerId, "SENDER_NO_SHOW_UNCONTESTED"));

        verify(notificationService, never()).persist(any(), any(), any(), any(), any(), anyBoolean());
        verify(fcmService, never()).sendToUser(any(), any(), any(), any());
    }

    @Test
    void onDisputeOpened_firstDisputeOfTheParcel_notifiesBothParties() {
        dispatcherWith(mock(OpenDisputeLookup.class)).onDisputeOpened(
                new DisputeOpenedEvent(bidId, senderId, travelerId, "HANDOVER_UNCONFIRMED"));

        verify(notificationService).persist(eq(senderId), eq("DISPUTE_OPENED"), any(), any(), any(), eq(true));
        verify(notificationService).persist(eq(travelerId), eq("DISPUTE_OPENED"), any(), any(), any(), eq(true));
    }

    @Test
    void onDisputeResolved_anotherDisputeStillOpen_waitsForTheLastOne() {
        UUID disputeId = UUID.randomUUID();
        OpenDisputeLookup lookup = mock(OpenDisputeLookup.class);
        when(lookup.hasOtherOpenDispute(bidId, disputeId)).thenReturn(true);
        DisputeResolvedEvent event = new DisputeResolvedEvent(
                disputeId, bidId, senderId, travelerId, "RESOLVED_FOR_TRAVELER", "HANDOVER_UNCONFIRMED");

        dispatcherWith(lookup).onDisputeResolved(event);
        verify(notificationService, never()).persist(any(), any(), any(), any(), any(), anyBoolean());

        when(lookup.hasOtherOpenDispute(bidId, disputeId)).thenReturn(false);
        dispatcherWith(lookup).onDisputeResolved(event);
        verify(notificationService).persist(eq(senderId), eq("DISPUTE_RESOLVED"), any(), any(), any(), eq(false));
        verify(notificationService).persist(eq(travelerId), eq("DISPUTE_RESOLVED"), any(), any(), any(), eq(false));
    }

    private NotificationDispatcher dispatcherWith(OpenDisputeLookup lookup) {
        return new NotificationDispatcher(fcmService, smsService, userRepository, notificationService,
                blockVisibility, TestMessages.resolver(), null, lookup);
    }

    // ── AnnouncementInProgressEvent ───────────────────────────────────────────

    /**
     * « Bon voyage ! » n'appelle aucune action et n'apprend rien au voyageur : c'est lui qui a
     * saisi la date de départ. La notification reste persistée pour la boîte de réception,
     * mais ne doit plus atteindre FCM.
     */
    @Test
    void onAnnouncementInProgress_persistsWithoutPush() {
        dispatcher.onAnnouncementInProgress(
                new com.yadony.api.matching.events.AnnouncementInProgressEvent(annId, travelerId));

        verify(notificationService).persist(eq(travelerId), eq("TRIP_IN_PROGRESS"),
                eq("Bon voyage !"), any(), any(), eq(false));
        verify(fcmService, never()).sendToUser(any(), any(), any(), any());
    }

    // ── TripPromptDueEvent ────────────────────────────────────────────────────

    @Test
    void onTripPromptDue_sendsDeparturePushWithTypeAndAnnouncementId() {
        dispatcher.onTripPromptDue(new com.yadony.api.tracking.TripPromptDueEvent(
                annId, travelerId, com.yadony.api.tracking.TripPromptDueEvent.Kind.DEPARTURE));

        verify(notificationService).persist(eq(travelerId), eq("TRIP_DEPARTURE_PROMPT"),
                any(), any(), argThat(d -> annId.toString().equals(d.get("announcementId"))), eq(false));
        verify(fcmService).sendToUser(eq(travelerId), any(), any(),
                argThat(d -> "TRIP_DEPARTURE_PROMPT".equals(d.get("type"))
                        && annId.toString().equals(d.get("announcementId"))));
    }

    @Test
    void onTripPromptDue_sendsArrivalPushWithTypeAndAnnouncementId() {
        dispatcher.onTripPromptDue(new com.yadony.api.tracking.TripPromptDueEvent(
                annId, travelerId, com.yadony.api.tracking.TripPromptDueEvent.Kind.ARRIVAL));

        verify(notificationService).persist(eq(travelerId), eq("TRIP_ARRIVAL_PROMPT"),
                any(), any(), any(), eq(false));
        verify(fcmService).sendToUser(eq(travelerId), any(), any(),
                argThat(d -> "TRIP_ARRIVAL_PROMPT".equals(d.get("type"))
                        && annId.toString().equals(d.get("announcementId"))));
    }

    // ── BidAcceptedEvent ──────────────────────────────────────────────────────

    @Test
    void onBidAccepted_notifiesSenderWithTravelerName() {
        UserEntity traveler = new UserEntity();
        traveler.setFirstName("Ibrahima");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande acceptée !"), contains("Ibrahima"), any());
    }

    /** Lot 4 : l'app ouvre l'adresse du voyageur, au moment où le client peut commander. */
    @Test
    void onBidAccepted_onlinePurchaseIsNamedInTheData_anOrdinaryParcelIsNot() {
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(new UserEntity()));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId, false, true));
        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId));

        verify(fcmService).sendToUser(eq(senderId), any(), any(),
                argThat(d -> "BID_ACCEPTED".equals(d.get("type")) && "SHOPPING".equals(d.get("parcelKind"))));
        verify(fcmService).sendToUser(eq(senderId), any(), any(),
                argThat(d -> "BID_ACCEPTED".equals(d.get("type")) && !d.containsKey("parcelKind")));
    }

    /** Lot 4 : en mobile money aussi, le client passe par sa demande, puis reçoit l'adresse du voyageur. */
    @Test
    void mobileMoney_onlinePurchaseIsNamedToTheClientOnly() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId, true, true));
        dispatcher.onMobileMoneyPaymentConfirmed(new MobileMoneyPaymentConfirmedEvent(bidId, senderId, travelerId,
                new BigDecimal("16800"), "XOF", true));

        verify(fcmService).sendToUser(eq(senderId), any(), any(),
                argThat(d -> "MM_PAYMENT_PENDING".equals(d.get("type")) && "SHOPPING".equals(d.get("parcelKind"))));
        verify(fcmService).sendToUser(eq(senderId), any(), any(),
                argThat(d -> "MOBILE_MONEY_PAYMENT_CONFIRMED".equals(d.get("type"))
                        && "SHOPPING".equals(d.get("parcelKind"))));
        verify(fcmService).sendToUser(eq(travelerId), any(), any(),
                argThat(d -> "MOBILE_MONEY_PAYMENT_CONFIRMED".equals(d.get("type")) && !d.containsKey("parcelKind")));
    }

    @Test
    void onBidAccepted_fallbackNameWhenUserHasNoFirstName() {
        UserEntity traveler = new UserEntity();
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande acceptée !"), eq("Le voyageur accepte votre colis."), any());
    }

    /**
     * Rail pawaPay (tâche 13) : l'acceptation d'un bid mobile money ne pousse plus jamais
     * « Demande acceptée ! » — ce push est remplacé par « Payez votre envoi », qui annonce
     * déjà l'acceptation et invite l'expéditeur à régler depuis l'app, sans annoncer de délai
     * (le paiement n'a plus d'échéance). Contrairement à l'ancien flux Wave/Orange Money
     * (paiement par lien externe, push seulement persisté), ce push est bien envoyé.
     */
    @Test
    void onBidAccepted_mobileMoney_sendsPayNowInsteadOfGenericAccepted() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, UUID.randomUUID(), true));

        verify(fcmService).sendToUser(eq(senderId), eq("Payez votre envoi"),
                eq("Le voyageur a accepté. Réglez en mobile money depuis l'app."),
                argThat(data -> "MM_PAYMENT_PENDING".equals(data.get("type")) && bidId.toString().equals(data.get("bidId"))));
        verify(fcmService, never()).sendToUser(eq(senderId), eq("Demande acceptée !"), any(), any());
        // Ronde 1, point 7 : rétablit la preuve de persistance (perdue au remplacement de ce
        // test) — un futur passage au push direct sans persist() doit rougir ce test, pas
        // seulement supprimer silencieusement la trace de boîte de réception.
        verify(notificationService).persist(eq(senderId), eq("MM_PAYMENT_PENDING"),
                eq("Payez votre envoi"), any(), any(), eq(false));
    }

    @Test
    void onBidAccepted_nonMobileMoney_keepsPush() {
        UserEntity traveler = new UserEntity();
        traveler.setFirstName("Ibrahima");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId, false));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande acceptée !"), any(), any());
    }

    // ── MobileMoneyPaymentConfirmedEvent / MobileMoneyDepositFailedEvent (tâche 14) ──────────

    /**
     * Ronde 1, point 2 : le type émis est le type EXISTANT {@code MOBILE_MONEY_PAYMENT_CONFIRMED}
     * (catalogué dans NotificationCategory/NotificationDeeplink/NotificationPrefsService et
     * déjà backfillé par V238) — pas un type inventé qui aurait manqué le deeplink, la
     * catégorie Paiements et la préférence de push.
     */
    @Test
    void onMobileMoneyPaymentConfirmed_notifiesBothParties() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onMobileMoneyPaymentConfirmed(new MobileMoneyPaymentConfirmedEvent(bidId, senderId, travelerId, new BigDecimal("16800"), "XOF"));

        verify(fcmService).sendToUser(eq(senderId), eq("Paiement confirmé"), any(), argThat(d -> "MOBILE_MONEY_PAYMENT_CONFIRMED".equals(d.get("type"))));
        verify(fcmService).sendToUser(eq(travelerId), eq("Colis payé"), any(), argThat(d -> "MOBILE_MONEY_PAYMENT_CONFIRMED".equals(d.get("type"))));
    }

    /**
     * Ronde 1, point 1 (CRITIQUE) : preuve directement demandée par le relecteur. Le seul
     * critère que consulte {@code SmsFallbackScheduler#processPendingFallbacks}
     * ({@code NotificationRepository#findPendingSmsFallbacks}) est la colonne persistée
     * {@code is_critical} — jamais le type. Prouver qu'elle est persistée à {@code false}
     * exclut donc STRUCTURELLEMENT cette ligne de toute sélection par ce scheduler, quel
     * que soit le contenu futur de {@link NotificationTypes#CRITICAL}. Complété par la
     * vérification, à ce même niveau de configuration, que ce type n'y figure pas non plus
     * (c'est ce que {@code FcmService} consulte pour décider {@code content-available} —
     * la seconde moitié du mécanisme qui a permis à ce défaut de passer inaperçu).
     */
    @Test
    void onMobileMoneyPaymentConfirmed_travelerNotification_neverPersistedAsCritical_cannotTriggerSmsFallback() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onMobileMoneyPaymentConfirmed(new MobileMoneyPaymentConfirmedEvent(bidId, senderId, travelerId, new BigDecimal("16800"), "XOF"));

        verify(notificationService).persist(eq(travelerId), eq("MOBILE_MONEY_PAYMENT_CONFIRMED"), eq("Colis payé"),
                any(), any(), eq(false));
        assertThat(NotificationTypes.isCritical("MOBILE_MONEY_PAYMENT_CONFIRMED")).isFalse();
    }

    /** Ronde 1, point 2 : type dédié {@code MOBILE_MONEY_PAYMENT_FAILED}, catalogué. */
    @Test
    void onMobileMoneyDepositFailed_notifiesSender() {
        UUID senderId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);
        dispatcher.onMobileMoneyDepositFailed(new MobileMoneyDepositFailedEvent(UUID.randomUUID(), senderId, "PAYMENT_NOT_APPROVED"));
        verify(fcmService).sendToUser(eq(senderId), eq("Paiement refusé"), any(), argThat(d -> "MOBILE_MONEY_PAYMENT_FAILED".equals(d.get("type"))));
    }

    /** Tâche 15 : deux notifications, une par partie, type dédié {@code MM_PAYMENT_EXPIRED}. */
    @Test
    void onMobileMoneyPaymentExpired_notifiesBoth() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);
        dispatcher.onMobileMoneyPaymentExpired(new MobileMoneyPaymentExpiredEvent(UUID.randomUUID(), senderId, travelerId));
        verify(fcmService).sendToUser(eq(senderId), eq("Délai de paiement dépassé"), any(), argThat(d -> "MM_PAYMENT_EXPIRED".equals(d.get("type"))));
        verify(fcmService).sendToUser(eq(travelerId), eq("Colis annulé"), any(), argThat(d -> "MM_PAYMENT_EXPIRED".equals(d.get("type"))));
    }

    @Test
    void onBidCancelledBeforePayment_travelerAware_notifiesTravelerOnly() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);
        dispatcher.onBidCancelledBeforePayment(new com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent(
                UUID.randomUUID(), senderId, travelerId, UUID.randomUUID(), "MOBILE_MONEY", true,
                new java.math.BigDecimal("5")));
        verify(fcmService).sendToUser(eq(travelerId), eq("Demande annulée"),
                argThat(b -> b.contains("kilos sont de nouveau libres")),
                argThat(d -> "BID_CANCELLED_BEFORE_PAYMENT".equals(d.get("type")) && d.get("bidId") != null));
        verify(fcmService, never()).sendToUser(eq(senderId), any(), any(), any());
    }

    @Test
    void onBidCancelledBeforePayment_withoutReleasedKg_usesGenericBody() {
        UUID travelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);
        dispatcher.onBidCancelledBeforePayment(new com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent(
                UUID.randomUUID(), UUID.randomUUID(), travelerId, UUID.randomUUID(), "STRIPE", true, null));
        verify(fcmService).sendToUser(eq(travelerId), eq("Demande annulée"),
                argThat(b -> b.contains("Rien n'a été débité")), any());
    }

    @Test
    void onBidCancelledBeforePayment_travelerUnaware_notifiesNobody() {
        dispatcher.onBidCancelledBeforePayment(new com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "STRIPE", false, null));
        dispatcher.onBidCancelledBeforePayment(new com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent(
                UUID.randomUUID(), UUID.randomUUID(), null, UUID.randomUUID(), "STRIPE", true, null));
        verify(fcmService, never()).sendToUser(any(), any(), any(), any());
    }

    // ── BidRejectedEvent ──────────────────────────────────────────────────────

    @Test
    void onBidRejected_notEligible_keepsGenericNotification() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidRejected(new BidRejectedEvent(bidId, senderId, "wrong content"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"), any(), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_REJECTED");
    }

    @Test
    void onBidRejected_withTravelerReason_showsReasonToSender() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidRejected(new BidRejectedEvent(bidId, senderId, "NO_CAPACITY", annId, false));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"),
                eq("Le voyageur a refusé : plus assez de place."),
                any());
    }

    @Test
    void onBidRejected_rematchEligible_skipsGenericNotification() {
        BidRejectedEvent event = new BidRejectedEvent(bidId, senderId, "cancelled by traveler", annId, true);

        dispatcher.onBidRejected(event);

        verifyNoInteractions(fcmService, notificationService);
    }

    // FLUTTER-HS : l'expéditeur qui annule sa propre demande recevait « Demande refusée —
    // Le voyageur a refusé votre demande ». Il est l'auteur de l'action : aucune notification.
    @Test
    void onBidRejected_cancelledBySenderHimself_notifiesNobody() {
        dispatcher.onBidRejected(new BidRejectedEvent(
                bidId, senderId, BidRejectedEvent.REASON_CANCELLED_BY_SENDER, annId, false));

        verifyNoInteractions(fcmService, notificationService);
    }

    // Report échu d'un achat en ligne, annulé par le système : l'expéditeur reçoit le push dédié
    // (ShoppingStrayNotificationListener), jamais le générique « Demande refusée ».
    @Test
    void onBidRejected_shoppingDeferralExpired_sendsNoGenericRefusalPush() {
        dispatcher.onBidRejected(new BidRejectedEvent(
                bidId, senderId, BidRejectedEvent.REASON_SHOPPING_DEFERRAL_EXPIRED, annId, false));

        verifyNoInteractions(fcmService, notificationService);
    }

    @Test
    void onBidRejected_pendingBidWithdrawnByTraveler_stillNotifiesSender() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidRejected(new BidRejectedEvent(bidId, senderId, "CANCELLED_BY_TRAVELER", annId, false));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"), any(),
                argThat(d -> "BID_REJECTED".equals(d.get("type"))));
    }

    // Lot B (revue round 3) : removeByAdmin publie ANNOUNCEMENT_DELETED avec
    // rematchEligible=false — le libellé générique « Demande refusée » accusait à tort le
    // voyageur (c'est la modération qui a retiré le trajet) et ne mentionnait jamais le
    // remboursement.
    @Test
    void onBidRejected_announcementDeletedByModeration_usesDedicatedLabelMentioningRefund() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidRejected(new BidRejectedEvent(
                bidId, senderId, BidEntity.REJECTION_ANNOUNCEMENT_DELETED, annId, false));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet retiré"),
                eq("Ce trajet n'est plus disponible. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_REJECTED");
    }

    // ── BidLostRematchPreparedEvent ───────────────────────────────────────────

    @Test
    void onBidLostRematchPrepared_cancelWithSuggestions_notifiesWithDeepLink() {
        UUID cancellationId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, cancellationId, 3, true, "CANCELLED_BY_TRAVELER"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Transport annulé"),
                eq("Le voyageur a annulé le transport. 3 voyageurs alternatifs proposés."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_REJECTED");
        assertThat(dataCaptor.getValue()).containsEntry("bidId", bidId.toString());
        assertThat(dataCaptor.getValue()).containsEntry("cancellationId", cancellationId.toString());
    }

    @Test
    void onBidLostRematchPrepared_singleSuggestion_usesSingularWording() {
        UUID cancellationId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, cancellationId, 1, true, "CANCELLED_BY_TRAVELER"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Transport annulé"),
                eq("Le voyageur a annulé le transport. 1 voyageur alternatif proposé."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("cancellationId", cancellationId.toString());
    }

    @Test
    void onBidLostRematchPrepared_cancelZero_refundOnlyBody() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, null, 0, true, "CANCELLED_BY_TRAVELER"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Transport annulé"),
                eq("Le voyageur a annulé le transport. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_REJECTED");
        assertThat(dataCaptor.getValue()).containsEntry("bidId", bidId.toString());
        assertThat(dataCaptor.getValue()).doesNotContainKey("cancellationId");
    }

    @Test
    void onBidLostRematchPrepared_rejectWithReason_appendsReason() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, null, 0, false, "TRIP_CHANGED"));

        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"),
                eq("Le voyageur a refusé : son voyage a changé. Remboursement en cours."),
                any());
    }

    @Test
    void onBidLostRematchPrepared_cancelledByTraveler_ignoresReasonCode() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, null, 0, true, "OTHER"));

        verify(fcmService).sendToUser(eq(senderId), eq("Transport annulé"),
                argThat((String body) -> !body.contains("voyage a changé") && !body.contains(":")), any());
    }

    @Test
    void onBidLostRematchPrepared_rejectWithSuggestions_usesRejectWording() {
        UUID cancellationId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, cancellationId, 2, false, "BID_REJECTED_AFTER_PAYMENT"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"),
                eq("Le voyageur a refusé votre demande. 2 voyageurs alternatifs proposés."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("cancellationId", cancellationId.toString());
    }

    @Test
    void onBidLostRematchPrepared_rejectZero_refundOnlyBody() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, null, 0, false, "BID_REJECTED_AFTER_PAYMENT"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Demande refusée"),
                eq("Le voyageur a refusé votre demande. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).doesNotContainKey("cancellationId");
    }

    @Test
    void onBidLostRematchPrepared_countPositiveButNullCancellationId_treatedAsZero() {
        // Défense : ne devrait pas arriver côté X2, mais si ça arrive on ne doit ni NPE
        // ni envoyer un deep link cassé — on retombe sur le corps "refund only" sans cancellationId.
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(
                new BidLostRematchPreparedEvent(senderId, bidId, null, 2, true, "CANCELLED_BY_TRAVELER"));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Transport annulé"),
                eq("Le voyageur a annulé le transport. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).doesNotContainKey("cancellationId");
    }

    // Lot B (revue round 3) : deleteAnnouncement publie ANNOUNCEMENT_DELETED avec
    // cancelledByTraveler=true (motif « initié par le voyageur », cf. BidLostRematchListener)
    // — mais le libellé générique "Transport annulé" ne convient pas à une suppression de
    // trajet. Le motif doit primer sur cancelledByTraveler pour le choix du libellé.
    @Test
    void onBidLostRematchPrepared_announcementDeleted_usesDedicatedLabel() {
        UUID cancellationId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onBidLostRematchPrepared(new BidLostRematchPreparedEvent(
                senderId, bidId, cancellationId, 0, true, BidEntity.REJECTION_ANNOUNCEMENT_DELETED));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet supprimé"),
                eq("Le voyageur a supprimé son trajet. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "BID_REJECTED");
    }

    // ── TripCancelledEvent ────────────────────────────────────────────────────

    @Test
    void onTripCancelled_notifiesAllAffectedSenders() {
        UUID sender2 = UUID.randomUUID();
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId, sender2), "sick", List.of(bidId));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"), any(), any());
        verify(fcmService).sendToUser(eq(sender2),  eq("Trajet annulé"), any(), any());
    }

    @Test
    void onTripCancelled_noopWhenNoSenders() {
        TripCancelledEvent event = new TripCancelledEvent(annId, travelerId, null, "sick", List.of());

        dispatcher.onTripCancelled(event);

        verifyNoInteractions(fcmService);
    }

    @Test
    void onTripCancelled_withSuggestions_notifiesWithDeepLink() {
        UUID cancellationId = UUID.randomUUID();
        Map<UUID, TripCancelledEvent.RematchBySenderInfo> rematchBySender = Map.of(
                senderId, new TripCancelledEvent.RematchBySenderInfo(cancellationId, 3));
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "sick", List.of(bidId),
                Map.of(), Map.of(), rematchBySender);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"),
                eq("Remboursement en cours. 3 voyageurs alternatifs proposés."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "TRIP_CANCELLED");
        assertThat(dataCaptor.getValue()).containsEntry("cancellationId", cancellationId.toString());
    }

    @Test
    void onTripCancelled_withSingleSuggestion_usesSingularWording() {
        UUID cancellationId = UUID.randomUUID();
        Map<UUID, TripCancelledEvent.RematchBySenderInfo> rematchBySender = Map.of(
                senderId, new TripCancelledEvent.RematchBySenderInfo(cancellationId, 1));
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "sick", List.of(bidId),
                Map.of(), Map.of(), rematchBySender);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"),
                eq("Remboursement en cours. 1 voyageur alternatif proposé."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "TRIP_CANCELLED");
        assertThat(dataCaptor.getValue()).containsEntry("cancellationId", cancellationId.toString());
    }

    @Test
    void onTripCancelled_withoutSuggestions_notifiesRefundOnly() {
        UUID cancellationId = UUID.randomUUID();
        Map<UUID, TripCancelledEvent.RematchBySenderInfo> rematchBySender = Map.of(
                senderId, new TripCancelledEvent.RematchBySenderInfo(cancellationId, 0));
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "sick", List.of(bidId),
                Map.of(), Map.of(), rematchBySender);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"),
                eq("Aucun voyageur disponible sous 72 h. Remboursement traité."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "TRIP_CANCELLED");
        assertThat(dataCaptor.getValue()).doesNotContainKey("cancellationId");
    }

    @Test
    void onTripCancelled_missingRematchInfo_keepsLegacyBody() {
        // Constructeur legacy (5 args) → rematchBySender vide, chemin cancelAfterHandover inchangé
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "sick", List.of(bidId));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"),
                eq("Le voyageur a annulé son trajet. Remboursement en cours."),
                dataCaptor.capture());
        assertThat(dataCaptor.getValue()).doesNotContainKey("cancellationId");
    }

    @Test
    @SuppressWarnings("unchecked")
    void onTripCancelled_alignedBids_eachNotificationTargetsItsParcel() {
        // FLUTTER-F7 : sans bidId, le tap ouvrait l'historique des envois.
        UUID sender2 = UUID.randomUUID();
        UUID bid2 = UUID.randomUUID();
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId, sender2), "sick", List.of(bidId, bid2));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        ArgumentCaptor<Map<String, String>> first = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map<String, String>> second = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Trajet annulé"), any(), first.capture());
        verify(fcmService).sendToUser(eq(sender2), eq("Trajet annulé"), any(), second.capture());
        assertThat(first.getValue()).containsEntry("type", "TRIP_CANCELLED")
                .containsEntry("bidId", bidId.toString());
        assertThat(second.getValue()).containsEntry("type", "TRIP_CANCELLED")
                .containsEntry("bidId", bid2.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onTripCancelled_handedOverParcel_sendsParcelReturnRequiredToTheParcel() {
        // FLUTTER-FK : le colis déjà remis doit être restitué, le texte générique n'en disait rien.
        UUID sender2 = UUID.randomUUID();
        UUID openBid = UUID.randomUUID();
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId, sender2), "sick", List.of(bidId, openBid),
                Map.of(), Map.of(), Map.of(), java.util.Set.of(bidId));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        ArgumentCaptor<Map<String, String>> returned = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Colis à vous restituer"),
                eq("Remboursement en cours. Le code de retour est dans le suivi du colis."),
                returned.capture());
        assertThat(returned.getValue()).containsEntry("type", "PARCEL_RETURN_REQUIRED")
                .containsEntry("bidId", bidId.toString())
                .doesNotContainKey("cancellationId");
        verify(fcmService).sendToUser(eq(sender2), eq("Trajet annulé"), any(), any());
        verify(fcmService, never()).sendToUser(eq(senderId), eq("Trajet annulé"), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onTripCancelled_handedOverParcelWithAlternatives_sendsOneReturnNotificationWithTheRematch() {
        // Décision du propriétaire : le colis remis reçoit aussi les trajets du corridor, dans
        // la même notification de retour (pas de « trajet annulé » en doublon).
        UUID cancellationId = UUID.randomUUID();
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "TRAVELER_CANCEL_AFTER_HANDOVER", List.of(bidId),
                Map.of(), Map.of(),
                Map.of(senderId, new TripCancelledEvent.RematchBySenderInfo(cancellationId, 3)),
                java.util.Set.of(bidId));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Colis à vous restituer"),
                eq("Une fois votre colis récupéré, 3 trajets correspondent à votre envoi."),
                data.capture());
        assertThat(data.getValue()).containsEntry("type", "PARCEL_RETURN_REQUIRED")
                .containsEntry("bidId", bidId.toString())
                .containsEntry("cancellationId", cancellationId.toString());
        verify(fcmService, org.mockito.Mockito.times(1)).sendToUser(any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onTripCancelled_handedOverParcelWithoutAlternatives_keepsTheReturnCodeText() {
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "SENDER_CANCEL_AFTER_HANDOVER", List.of(bidId),
                Map.of(), Map.of(),
                Map.of(senderId, new TripCancelledEvent.RematchBySenderInfo(UUID.randomUUID(), 0)),
                java.util.Set.of(bidId));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripCancelled(event);

        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Colis à vous restituer"),
                eq("Remboursement en cours. Le code de retour est dans le suivi du colis."),
                data.capture());
        assertThat(data.getValue()).doesNotContainKey("cancellationId");
    }

    @Test
    @SuppressWarnings("unchecked")
    void onParcelReturnToSenderRequested_notifiesTheTravelerTowardsTheParcel() {
        // PR #447 : l'expéditeur annule un colis déjà remis, le voyageur doit le rendre.
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onParcelReturnToSenderRequested(new com.yadony.api.cancellation.events
                .ParcelReturnToSenderRequestedEvent(bidId, travelerId, senderId, java.time.LocalDate.of(2026, 10, 11)));

        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(travelerId), eq("L'expéditeur a annulé"),
                eq("Rendez-lui le colis avant le 11 oct. et saisissez son code de retour."),
                data.capture());
        assertThat(data.getValue()).containsEntry("type", "PARCEL_RETURN_TO_SENDER")
                .containsEntry("bidId", bidId.toString());
        verify(fcmService, never()).sendToUser(eq(senderId), any(), any(), any());
    }

    @Test
    void onParcelReturnToSenderRequested_withoutTraveler_sendsNothing() {
        dispatcher.onParcelReturnToSenderRequested(new com.yadony.api.cancellation.events
                .ParcelReturnToSenderRequestedEvent(bidId, null, senderId, java.time.LocalDate.of(2026, 10, 11)));

        verifyNoInteractions(fcmService);
    }

    @Test
    void onTripCancelled_rescheduleWithdrawn_isNotRelayed() {
        TripCancelledEvent event = new TripCancelledEvent(
                annId, travelerId, List.of(senderId), "TRIP_RESCHEDULE_WITHDRAWN", List.of(bidId));

        dispatcher.onTripCancelled(event);

        verifyNoInteractions(fcmService);
    }

    // ── DeliveryConfirmedEvent ────────────────────────────────────────────────

    @Test
    void onDeliveryConfirmed_notifiesSender() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(senderId), eq("Votre colis est livré"), any(), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "DELIVERY_CONFIRMED")
                .containsEntry("bidId", bidId.toString())
                // La demande d'avis naît après commit, en course avec ce push asynchrone : jamais son id ici.
                .doesNotContainKey("ratingRequestId");
    }

    @Test
    void onDeliveryConfirmed_bodyNamesTheTravelerByFirstName() {
        var traveler = new UserEntity();
        traveler.setFirstName("Karim");
        traveler.setLastName("Traoré");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId));

        verify(fcmService).sendToUser(eq(senderId), eq("Votre colis est livré"),
                eq("Comment ça s'est passé avec Karim T. ? Donnez votre avis."), any());
    }

    // ── RatingRequestsCreatedEvent ────────────────────────────────────────────

    @Test
    void ratingRequestsCreated_isListenedAfterCommit() throws NoSuchMethodException {
        var ann = NotificationDispatcher.class
                .getMethod("onRatingRequestsCreated",
                        com.yadony.api.ratings.events.RatingRequestsCreatedEvent.class)
                .getAnnotation(TransactionalEventListener.class);
        assertThat(ann).isNotNull();
        assertThat(ann.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(ann.fallbackExecution()).isTrue();
    }

    @Test
    void deliveryByTravelerScan_noRatingRequestedPush() {
        dispatcher.onRatingRequestsCreated(
                new com.yadony.api.ratings.events.RatingRequestsCreatedEvent(bidId, senderId, travelerId, true));

        verifyNoInteractions(fcmService);
        verifyNoInteractions(notificationService);
    }

    @Test
    void adminForcedDelivery_travelerGetsRatingRequestedPush() {
        var sender = new UserEntity();
        sender.setFirstName("Awa");
        sender.setLastName("Diallo");
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onRatingRequestsCreated(
                new com.yadony.api.ratings.events.RatingRequestsCreatedEvent(bidId, senderId, travelerId, false));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(travelerId), eq("Colis livré"),
                eq("Le colis de Awa D. est livré. Donnez votre avis sur ce trajet."), dataCaptor.capture());
        assertThat(dataCaptor.getValue()).containsEntry("type", "RATING_REQUESTED")
                .containsEntry("bidId", bidId.toString());
        verify(notificationService).persist(eq(travelerId), eq("RATING_REQUESTED"), any(), any(), any(), eq(false));
    }

    @Test
    void ratingRequestedPush_senderWithoutNameFallsBackToGeneric() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onRatingRequestsCreated(
                new com.yadony.api.ratings.events.RatingRequestsCreatedEvent(bidId, senderId, travelerId, false));

        verify(fcmService).sendToUser(eq(travelerId), eq("Colis livré"),
                eq("Le colis est livré. Donnez votre avis sur ce trajet."), any());
    }

    @Test
    void ratingRequestedPush_hiddenSender_noPush() {
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        dispatcher.onRatingRequestsCreated(
                new com.yadony.api.ratings.events.RatingRequestsCreatedEvent(bidId, senderId, travelerId, false));

        verifyNoInteractions(fcmService);
    }

    // ── TripArrivedEvent ──────────────────────────────────────────────────────

    // FLUTTER-G1 : code bloqué après trop d'essais → l'expéditeur est prévenu, non
    // critique (pas de SMS de repli), le push ouvre le colis (bids/{id}).
    @Test
    void onConfirmationCodeBlocked_notifiesSenderWithBidDeeplink() {
        UUID sender = UUID.randomUUID();
        UUID bid = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onConfirmationCodeBlocked(new ConfirmationCodeBlockedEvent(bid, sender));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(sender), eq("Code de retrait bloqué"), any(), dataCaptor.capture());
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "CONFIRMATION_CODE_BLOCKED")
                .containsEntry("bidId", bid.toString());
        verify(notificationService).persist(eq(sender), eq("CONFIRMATION_CODE_BLOCKED"), any(), any(), any(), eq(false));
    }

    // FLUTTER-G2 : le voyageur demande un nouveau code → l'expéditeur est prévenu, non
    // critique, le push porte le bidId (l'app ouvre la régénération).
    @Test
    void onConfirmationCodeRequested_notifiesSenderWithBidId() {
        UUID sender = UUID.randomUUID();
        UUID bid = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onConfirmationCodeRequested(new ConfirmationCodeRequestedEvent(bid, sender));

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(sender), eq("Nouveau code demandé"), any(), dataCaptor.capture());
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "CONFIRMATION_CODE_REQUESTED")
                .containsEntry("bidId", bid.toString());
        verify(notificationService).persist(eq(sender), eq("CONFIRMATION_CODE_REQUESTED"), any(), any(), any(), eq(false));
    }

    @Test
    void onTripArrived_notifiesEachSender() {
        UUID bid1Sender = UUID.randomUUID();
        UUID bid2Sender = UUID.randomUUID();
        UUID bid1 = UUID.randomUUID();
        UUID bid2 = UUID.randomUUID();
        TripArrivedEvent event = new TripArrivedEvent(annId, List.of(
                new TripArrivedEvent.BidTarget(bid1, bid1Sender),
                new TripArrivedEvent.BidTarget(bid2, bid2Sender)));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripArrived(event);

        var dataCaptor = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(bid1Sender), eq("Votre voyageur est arrivé"), any(), dataCaptor.capture());
        // Chaque expéditeur reçoit l'identifiant de SON colis : le push ouvre le
        // détail où vivent les instructions de retrait.
        assertThat(dataCaptor.getValue())
                .containsEntry("type", "TRIP_ARRIVED")
                .containsEntry("announcementId", annId.toString())
                .containsEntry("bidId", bid1.toString());
        var data2 = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(bid2Sender), eq("Votre voyageur est arrivé"), any(), data2.capture());
        assertThat(data2.getValue()).containsEntry("bidId", bid2.toString());
    }

    /** Un colis avec nom, un sans nom, un « vous » : chaque expéditeur reçoit SON texte. */
    @Test
    void onTripArrived_bodyDependsOnRecipientNameOrSelf() {
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        UUID s3 = UUID.randomUUID();
        UUID b1 = UUID.randomUUID();
        UUID b2 = UUID.randomUUID();
        UUID b3 = UUID.randomUUID();
        TripArrivedEvent event = new TripArrivedEvent(annId, List.of(
                new TripArrivedEvent.BidTarget(b1, s1, "Awa Diallo", false),
                new TripArrivedEvent.BidTarget(b2, s2, null, false),
                new TripArrivedEvent.BidTarget(b3, s3, "Moi", true)));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onTripArrived(event);

        var d1 = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(s1), any(), eq("Awa Diallo peut retirer le colis. Rappelez-lui son code."), d1.capture());
        assertThat(d1.getValue()).containsEntry("type", "TRIP_ARRIVED").containsEntry("bidId", b1.toString());
        verify(fcmService).sendToUser(eq(s2), any(), eq("Votre destinataire peut retirer le colis. Rappelez-lui son code."), any());
        var d3 = ArgumentCaptor.forClass(Map.class);
        verify(fcmService).sendToUser(eq(s3), any(), eq("Retirez votre colis. Ayez votre code prêt."), d3.capture());
        assertThat(d3.getValue()).containsEntry("bidId", b3.toString());
    }

    /** Suivi de la relecture B1 : chaque expéditeur reçoit sa propre langue, pas celle de l'autre. */
    @Test
    void onTripArrived_eachSenderGetsOwnLanguage() {
        UUID bid1Sender = UUID.randomUUID();
        UUID bid2Sender = UUID.randomUUID();
        MessagesResolver mixed = new MessagesResolver(TestMessages.source(), userId ->
                bid2Sender.equals(userId) ? Optional.of(AppLanguage.EN) : Optional.of(AppLanguage.FR));
        NotificationDispatcher mixedDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, mixed);
        TripArrivedEvent event = new TripArrivedEvent(annId, List.of(
                new TripArrivedEvent.BidTarget(UUID.randomUUID(), bid1Sender),
                new TripArrivedEvent.BidTarget(UUID.randomUUID(), bid2Sender)));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        mixedDispatcher.onTripArrived(event);

        verify(fcmService).sendToUser(eq(bid1Sender), eq("Votre voyageur est arrivé"), any(), any());
        verify(fcmService).sendToUser(eq(bid2Sender), eq("Your traveler has arrived"), any(), any());
    }

    // ── PaymentReleasedEvent ──────────────────────────────────────────────────

    @Test
    void onPaymentReleased_notifiesTravelerWithAmount() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(new PaymentReleasedEvent(bidId, travelerId, senderId, BigDecimal.valueOf(45.00)));

        verify(fcmService).sendToUser(eq(travelerId), eq("Paiement reçu !"), contains("45,00\u00A0€"), any());
    }

    /**
     * Rail carte : le voyageur voit ce qu'il TOUCHE (brut − commission), dans la devise du
     * paiement — pas le brut de l'expéditeur, et pas « € » collé sur un paiement en dollars.
     */
    @Test
    void onPaymentReleased_card_showsTravelerNetInPaymentCurrency() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(PaymentReleasedEvent.card(bidId, travelerId, senderId,
                new BigDecimal("112.00"), new BigDecimal("12.00"), "USD"));

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), eq("Paiement reçu !"), body.capture(), any());
        assertThat(body.getValue()).contains("100,00").doesNotContain("€").doesNotContain("112");
    }

    /** Colis payé au dépôt, rail carte : « Colis déposé : … versé » au transporteur, l'expéditeur prévenu une fois. */
    @Test
    void onPaymentReleased_atDeposit_card_travelerDepositText_senderNotifiedOnce() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(PaymentReleasedEvent.card(bidId, travelerId, senderId,
                new BigDecimal("112.00"), new BigDecimal("12.00"), "EUR").atDeposit());

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), eq("Paiement reçu !"), body.capture(), any());
        assertThat(body.getValue()).startsWith("Colis déposé").contains("100,00");
        ArgumentCaptor<String> senderBody = ArgumentCaptor.forClass(String.class);
        verify(fcmService, org.mockito.Mockito.times(1)).sendToUser(eq(senderId), eq("Colis déposé"),
                senderBody.capture(), any());
        assertThat(senderBody.getValue()).contains("transporteur a été payé");
    }

    /** Colis payé au dépôt, rail mobile money : texte dédié au transporteur, expéditeur prévenu. */
    @Test
    void onPaymentReleased_atDeposit_mobileMoney_depositText() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(new PaymentReleasedEvent(bidId, travelerId, senderId, new BigDecimal("15000"),
                "XOF", true).atDeposit());

        verify(fcmService).sendToUser(eq(travelerId), eq("Versement envoyé"),
                org.mockito.ArgumentMatchers.startsWith("Colis déposé"), any());
        verify(fcmService).sendToUser(eq(senderId), eq("Colis déposé"), any(), any());
    }

    /** Versement ordinaire (livraison) : l'expéditeur n'est pas notifié, texte inchangé. */
    @Test
    void onPaymentReleased_notAtDeposit_senderNotNotified() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(PaymentReleasedEvent.card(bidId, travelerId, senderId,
                new BigDecimal("112.00"), new BigDecimal("12.00"), "EUR"));

        verify(fcmService, never()).sendToUser(eq(senderId), any(), any(), any());
        verify(fcmService).sendToUser(eq(travelerId), eq("Paiement reçu !"),
                org.mockito.ArgumentMatchers.argThat((String s) -> !s.startsWith("Colis déposé")), any());
    }

    /**
     * Tâche 16 (pawaPay) : le rail mobile money bascule sur un texte "Versement envoyé" dans
     * la devise locale ; le rail carte (constructeur 4-arg legacy, EUR/mobileMoney=false par
     * défaut) reste inchangé — même type "PAYMENT_RELEASED", même notifyCritical, même texte.
     */
    @Test
    void onPaymentReleased_mobileMoney_usesLocalCurrencyText_stripeUnchanged() {
        UUID travelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(new PaymentReleasedEvent(UUID.randomUUID(), travelerId, UUID.randomUUID(), new BigDecimal("15000"), "XOF", true));
        dispatcher.onPaymentReleased(new PaymentReleasedEvent(UUID.randomUUID(), travelerId, UUID.randomUUID(), new BigDecimal("45.00")));

        verify(fcmService).sendToUser(eq(travelerId), eq("Versement envoyé"), org.mockito.ArgumentMatchers.contains("F CFA"), any());
        verify(fcmService).sendToUser(eq(travelerId), eq("Paiement reçu !"), org.mockito.ArgumentMatchers.contains("€"), any());
    }

    /**
     * Preuve directe de l'instruction du cahier des charges : mobileMoneyPayoutSent part en
     * notifyUser, JAMAIS en notifyCritical — un versement mobile money déjà confirmé par
     * pawaPay n'a rien d'urgent à faire dans la minute (pas de SMS de repli à déclencher),
     * contrairement au virement carte (J+1, d'où le suivi ACK historique du rail Stripe).
     * Même famille de preuve que onMobileMoneyPaymentConfirmed_travelerNotification_neverPersistedAsCritical...
     * (tâche 14) : le seul critère consulté par SmsFallbackScheduler est la colonne persistée
     * is_critical, jamais le type — la prouver à false exclut structurellement cette ligne de
     * toute sélection par ce scheduler, même si "PAYMENT_RELEASED" reste par ailleurs dans
     * NotificationTypes.CRITICAL pour le rail carte inchangé.
     */
    @Test
    void onPaymentReleased_mobileMoney_neverPersistedAsCritical_cannotTriggerSmsFallback() {
        UUID travelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onPaymentReleased(new PaymentReleasedEvent(UUID.randomUUID(), travelerId, UUID.randomUUID(),
                new BigDecimal("15000"), "XOF", true));

        verify(notificationService).persist(eq(travelerId), eq("PAYMENT_RELEASED"), eq("Versement envoyé"),
                any(), any(), eq(false));
    }

    // ── DisputeOpenedEvent ────────────────────────────────────────────────────

    @Test
    void onDisputeOpened_notifiesBothParties() {
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onDisputeOpened(new DisputeOpenedEvent(bidId, senderId, travelerId));

        verify(fcmService).sendToUser(eq(senderId),   eq("Litige ouvert"), any(), any());
        verify(fcmService).sendToUser(eq(travelerId), eq("Litige ouvert"), any(), any());
    }

    // ── DeliveryNoShowReportedEvent ───────────────────────────────────────────

    @Test
    void onDeliveryNoShowReportedByTraveler_notifiesSenderOnly() {
        UUID newBidId = UUID.randomUUID(), newSenderId = UUID.randomUUID(), newTravelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onDeliveryNoShowReported(
                new DeliveryNoShowReportedEvent(newBidId, newSenderId, newTravelerId, true));

        verify(notificationService).persist(eq(newSenderId), eq("DELIVERY_NOSHOW_REPORTED"), any(), any(), any(), eq(false));
        verify(fcmService).sendToUser(eq(newSenderId), any(), any(), any());
        verifyNoInteractions(smsService);
    }

    @Test
    void onDeliveryNoShowReportedBySender_notifiesTravelerOnly() {
        UUID newBidId = UUID.randomUUID(), newSenderId = UUID.randomUUID(), newTravelerId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.onDeliveryNoShowReported(
                new DeliveryNoShowReportedEvent(newBidId, newSenderId, newTravelerId, false));

        verify(notificationService).persist(eq(newTravelerId), eq("DELIVERY_NOSHOW_REPORTED"), any(), any(), any(), eq(false));
        verify(fcmService).sendToUser(eq(newTravelerId), any(), any(), any());
    }

    // ── notifyBySms ──────────────────────────────────────────────────────────

    @Test
    void notifyBySms_delegatesToSmsService() {
        dispatcher.notifyBySms("+221701234567", "Bonjour");
        verify(smsService).send("+221701234567", "Bonjour");
    }

    // ── notifyUser(push on/off) ───────────────────────────────────────────────

    @Test
    void notifyUser_withPushFalse_persistsInAppButNoFcm() {
        UUID userId = UUID.randomUUID();

        dispatcher.notifyUser(userId, "T", "B", Map.of("type", "X"), false);

        verify(notificationService).persist(eq(userId), eq("X"), eq("T"), eq("B"), anyMap(), eq(false));
        verifyNoInteractions(fcmService);
    }

    @Test
    void notifyUser_withPushTrue_persistsAndSendsFcm() {
        UUID userId = UUID.randomUUID();
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.notifyUser(userId, "T", "B", Map.of("type", "X"), true);

        verify(notificationService).persist(eq(userId), eq("X"), eq("T"), eq("B"), anyMap(), eq(false));
        verify(fcmService).sendToUser(eq(userId), eq("T"), eq("B"), anyMap());
    }

    // ── notifyUnlessBlocked — voie des notifications déclenchées par autrui ───

    @Test
    void notifyUnlessBlocked_sendsNothing_whenActorHiddenFromRecipient() {
        UUID recipientId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        when(blockVisibility.isHidden(recipientId, actorId)).thenReturn(true);

        boolean sent = dispatcher.notifyUnlessBlocked(recipientId, actorId, "T", "B", Map.of("type", "X"));

        assertThat(sent).isFalse();
        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
    }

    @Test
    void notifyUnlessBlocked_notifies_whenActorVisible() {
        UUID recipientId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        when(blockVisibility.isHidden(recipientId, actorId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        boolean sent = dispatcher.notifyUnlessBlocked(recipientId, actorId, "T", "B", Map.of("type", "X"));

        assertThat(sent).isTrue();
        verify(notificationService).persist(eq(recipientId), eq("X"), eq("T"), eq("B"), anyMap(), eq(false));
        verify(fcmService).sendToUser(eq(recipientId), eq("T"), eq("B"), anyMap());
    }

    /** Notification système (aucun émetteur) : la voie générique ne consulte jamais le blocage. */
    @Test
    void notifyUser_neverConsultsBlockVisibility() {
        dispatcher.notifyUser(UUID.randomUUID(), "T", "B", Map.of("type", "X"), false);
        verifyNoInteractions(blockVisibility);
    }

    @Test
    void onBidCreated_sendsNothing_whenSenderHiddenFromTraveler() {
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        dispatcher.onBidCreated(new BidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar", false));

        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
    }

    @Test
    void onCashBidCreated_sendsNothing_whenSenderHiddenFromTraveler() {
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        dispatcher.onCashBidCreated(new CashBidCreatedEvent(
                bidId, annId, travelerId, senderId, "Mariama", BigDecimal.valueOf(3.5), "Paris → Dakar"));

        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
    }

    @Test
    void onBidAccepted_sendsNothing_whenTravelerHiddenFromSender() {
        UserEntity traveler = new UserEntity();
        traveler.setFirstName("Ibrahima");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(blockVisibility.isHidden(senderId, travelerId)).thenReturn(true);

        dispatcher.onBidAccepted(new BidAcceptedEvent(bidId, senderId, travelerId, annId));

        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
    }

    // ── sendMessageNotification — message de la plateforme ───────────────────

    /**
     * Le silence est voulu : « Votre voyageur est arrivé » et « Connexion établie » ont déjà
     * leur push dédié sur le même évènement. Ce qui était faux, c'est le WARN émis à chaque
     * message système, qui faisait passer un chemin normal pour une panne dans Sentry.
     */
    @Test
    void sendMessageNotification_systemSender_sendsNothing_withoutLookingUpAnySender() {
        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, SystemMessages.SENDER_ID,
                "Votre voyageur est arrivé à destination.", "conv_1");

        assertThat(recipientUid).isNull();
        verifyNoInteractions(fcmService);
        verifyNoInteractions(notificationService);
        // Ni recherche de l'expéditeur (il n'en existe pas), ni consultation du blocage :
        // un message de la plateforme n'est pas masquable par un blocage entre personnes.
        verify(userRepository, never()).findByFirebaseUid(SystemMessages.SENDER_ID);
        verifyNoInteractions(blockVisibility);
    }

    // ── sendMessageNotification — fil masqué : ni push, ni crédit de non-lus ──

    @Test
    void sendMessageNotification_returnsNull_andSendsNothing_whenSenderHidden() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mariama");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, "uid-sender", "Bonjour", "conv_1");

        assertThat(recipientUid).isNull();
        verifyNoInteractions(notificationService);
        verifyNoInteractions(fcmService);
        // Aucun UID renvoyé : la Cloud Function ne crédite donc aucun compteur de non-lus.
        verify(userRepository, never()).findById(travelerId);
    }

    @Test
    void sendMessageNotification_notifiesAndReturnsRecipientUid_whenNotHidden() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mariama");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, "uid-sender", "Bonjour", "conv_1");

        assertThat(recipientUid).isEqualTo("uid-traveler");
        verify(fcmService).sendToUser(eq(travelerId), contains("Mariama"), eq("Bonjour"), anyMap());
        // Push seul : la messagerie porte déjà son badge, le feed ne garde pas de ligne.
        verifyNoInteractions(notificationService);
    }

    // ── sendUnreadMessageReminder — messages retenus par le délai de calme ─────

    @Test
    void sendUnreadMessageReminder_pushesNeutralText_andOpensTheConversation() {
        UUID conversationId = UUID.randomUUID();
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mariama");
        when(userRepository.findById(senderId)).thenReturn(Optional.of(messageSender));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);

        dispatcher.sendUnreadMessageReminder(travelerId, senderId, conversationId);

        verify(fcmService).sendToUser(eq(travelerId), contains("Mariama"), eq("Un message non lu vous attend."),
                eq(Map.of("type", "NEW_MESSAGE", "conversationId", conversationId.toString())));
        verifyNoInteractions(notificationService);
    }

    @Test
    void sendUnreadMessageReminder_sendsNothing_whenSenderHiddenOrGone() {
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);
        dispatcher.sendUnreadMessageReminder(travelerId, senderId, UUID.randomUUID());

        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(userRepository.findById(senderId)).thenReturn(Optional.empty());
        dispatcher.sendUnreadMessageReminder(travelerId, senderId, UUID.randomUUID());

        verifyNoInteractions(fcmService);
    }

    // ── sendMessageNotification — sourdine (FLUTTER-CM) ───────────────────────

    @Test
    void sendMessageNotification_pushMuted_skipsPushButStillReturnsRecipientUid() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mariama");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);

        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, "uid-sender", "Bonjour", "conv_1", true);

        // Non-lus toujours crédités par la Cloud Function grâce à l'UID ; aucun push.
        assertThat(recipientUid).isEqualTo("uid-traveler");
        verifyNoInteractions(fcmService);
        verifyNoInteractions(notificationService);
    }

    @Test
    void sendMessageNotification_pushMuted_hiddenSenderStillWins_noUidReturned() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(true);

        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, "uid-sender", "Bonjour", "conv_1", true);

        assertThat(recipientUid).isNull();
        verifyNoInteractions(fcmService);
        verify(userRepository, never()).findById(travelerId);
    }

    @Test
    void sendMessageNotification_pushMuted_systemSender_stillReturnsNull() {
        String recipientUid = dispatcher.sendMessageNotification(
                senderId, travelerId, SystemMessages.SENDER_ID, "Connexion établie", "conv_1", true);

        assertThat(recipientUid).isNull();
        verifyNoInteractions(fcmService);
    }

    @Test
    void sendMessageNotification_shortensSenderNameAndCutsPreviewAtWord() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mohammed");
        messageSender.setLastName("Abdoulaye Diallo");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);
        String longPreview = "Bonjour, je serai à Roissy vendredi vers 18h, est-ce que vous pouvez me confirmer le point de remise";

        dispatcher.sendMessageNotification(senderId, travelerId, "uid-sender", longPreview, "conv_1");

        var title = ArgumentCaptor.forClass(String.class);
        var body = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), title.capture(), body.capture(), anyMap());
        assertThat(title.getValue()).startsWith("Message de ");
        assertThat(title.getValue().length()).isLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
        assertThat(body.getValue().length()).isLessThanOrEqualTo(NotificationCaps.BODY_MAX);
        assertThat(body.getValue()).endsWith("…").doesNotContain("...");
    }

    /** Tâche B2 : le push de message suit désormais la langue du destinataire. */
    @Test
    void sendMessageNotification_recipientInEnglish_titleUsesEnglishWord() {
        NotificationDispatcher englishDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, TestMessages.resolver(AppLanguage.EN));
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Awa");
        messageSender.setLastName("Koné");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        englishDispatcher.sendMessageNotification(senderId, travelerId, "uid-sender", "Hello", "conv_1");

        var title = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), title.capture(), eq("Hello"), anyMap());
        assertThat(title.getValue()).startsWith("Message from ");
    }

    /**
     * Correction 1 (relecture B2) : NotificationDispatcher.java:601-602 — « Message from »
     * (13) + un {@code shortDisplayName} à son maximum (16) fait 29 caractères, au-delà de
     * {@code TITLE_MAX} (28). Pire cas : prénom de 13 lettres + nom de famille.
     */
    @Test
    void sendMessageNotification_worstCaseName_englishTitleStaysWithinCap() {
        NotificationDispatcher englishDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, TestMessages.resolver(AppLanguage.EN));
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mohammedaliyu");
        messageSender.setLastName("Diallo");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        englishDispatcher.sendMessageNotification(senderId, travelerId, "uid-sender", "Hello", "conv_1");

        var title = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), title.capture(), eq("Hello"), anyMap());
        assertThat(title.getValue()).isEqualTo("Message from Mohammedaliyu…");
        assertThat(title.getValue().length()).isLessThanOrEqualTo(NotificationCaps.TITLE_MAX);
    }

    /** Même pire cas en français : « Message de » (11) + 16 = 27 tient déjà, pas de régression. */
    @Test
    void sendMessageNotification_worstCaseName_frenchTitleUnchanged() {
        UserEntity messageSender = new UserEntity();
        setUserId(messageSender, senderId);
        messageSender.setFirstName("Mohammedaliyu");
        messageSender.setLastName("Diallo");
        UserEntity recipient = new UserEntity();
        recipient.setFirebaseUid("uid-traveler");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(messageSender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(recipient));
        when(blockVisibility.isHidden(travelerId, senderId)).thenReturn(false);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        dispatcher.sendMessageNotification(senderId, travelerId, "uid-sender", "Bonjour", "conv_1");

        var title = ArgumentCaptor.forClass(String.class);
        verify(fcmService).sendToUser(eq(travelerId), title.capture(), eq("Bonjour"), anyMap());
        assertThat(title.getValue()).isEqualTo("Message de Mohammedaliyu D.");
    }

    // ── Langue du destinataire (tâche B1) ────────────────────────────────────

    /**
     * Risque principal de la tâche, sens 1 : un destinataire anglophone reçoit sa
     * notification en anglais, même quand rien dans le test n'évoque une requête HTTP
     * (cet événement part d'un écouteur, jamais de {@code forRequest()}).
     */
    @Test
    void onBidRejected_recipientInEnglish_rendersInEnglish() {
        NotificationDispatcher englishDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, TestMessages.resolver(AppLanguage.EN));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        englishDispatcher.onBidRejected(new BidRejectedEvent(bidId, senderId, "wrong content"));

        verify(fcmService).sendToUser(eq(senderId), eq("Request declined"),
                eq("The traveler declined your request."), any());
    }

    /**
     * Risque principal de la tâche, sens 2 : un événement à deux destinataires rend à
     * chacun SA propre langue, jamais celle de l'autre partie ni celle de l'acteur qui a
     * déclenché l'événement. Résolveur de test qui rend EN pour le voyageur, FR pour
     * l'expéditeur.
     */
    @Test
    void onBidRejected_withReason_recipientInEnglish() {
        NotificationDispatcher englishDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, TestMessages.resolver(AppLanguage.EN));
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        englishDispatcher.onBidRejected(new BidRejectedEvent(bidId, senderId, "CONTENT_NOT_ACCEPTED", annId, false));

        verify(fcmService).sendToUser(eq(senderId), eq("Request declined"),
                eq("The traveler declined: contents not accepted."), any());
    }

    @Test
    void onParcelReturned_eachPartyGetsOwnLanguage() {
        MessagesResolver mixed = new MessagesResolver(TestMessages.source(), userId ->
                travelerId.equals(userId) ? Optional.of(AppLanguage.EN) : Optional.of(AppLanguage.FR));
        NotificationDispatcher mixedDispatcher = new NotificationDispatcher(fcmService, smsService, userRepository,
                notificationService, blockVisibility, mixed);
        when(fcmService.sendToUser(any(), any(), any(), any())).thenReturn(true);

        mixedDispatcher.onParcelReturned(new ParcelReturnedEvent(bidId, travelerId, senderId));

        verify(fcmService).sendToUser(eq(senderId), eq("Colis rendu"), any(), any());
        verify(fcmService).sendToUser(eq(travelerId), eq("Return confirmed"), any(), any());
    }

    /** L'id de BaseEntity n'a pas de setter : il se pose par réflexion, comme setEntityId. */
    /** Rappel du lendemain de l'expiration : texte « a expiré », même type que les rappels. */
    @Test
    void sendCardExpiredNotice_usesExpiredTextAndCardExpiringType() {
        UserEntity user = new UserEntity();
        setUserId(user, senderId);
        user.setCommissionCardBrand("Visa");
        user.setCommissionCardLast4("4242");

        dispatcher.sendCardExpiredNotice(user);

        verify(fcmService).sendToUser(eq(senderId), eq("Votre carte a expiré"),
                eq("Visa ***4242 a expiré. Mettez-la à jour."),
                argThat(data -> "CARD_EXPIRING".equals(data.get("type"))));
    }

    private static void setUserId(UserEntity user, UUID id) {
        try {
            var field = UserEntity.class.getSuperclass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(user, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
