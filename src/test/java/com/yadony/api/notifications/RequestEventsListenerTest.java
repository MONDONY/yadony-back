package com.yadony.api.notifications;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.requests.event.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RequestEventsListenerTest {

    @Mock private NotificationDispatcher dispatcher;
    @InjectMocks private RequestEventsListener listener;

    /**
     * Le dispatcher est mocké : sans stub, {@code messagesFor} rend {@code null} et
     * {@code NotificationTexts} lève une NPE. Français par défaut, comme un utilisateur
     * sans préférence enregistrée — les chaînes françaises vérifiées ci-dessous ne changent
     * pas.
     */
    @BeforeEach
    void stubMessages() {
        lenient().when(dispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
    }

    @Test
    void onNegotiationStarted_notifiesSender() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var event = new NegotiationStartedEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, travelerId,
            new BigDecimal("30")
        );

        listener.onNegotiationStarted(event);

        // Voie « déclenchée par autrui » : rien ne part si le voyageur est masqué.
        verify(dispatcher).notifyUnlessBlocked(eq(senderId), eq(travelerId),
            contains("proposition"), anyString(), anyMap());
        verify(dispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void onNegotiationAwaitingPayment_asksSenderForGrossInThreadCurrency() {
        UUID senderId = UUID.randomUUID();
        // Net 10 000 F CFA, brut 11 200 F CFA : l'expéditeur paie le brut, en francs CFA.
        var event = new NegotiationAwaitingPaymentEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, UUID.randomUUID(),
            new BigDecimal("10000"), UUID.randomUUID(), "XOF", new BigDecimal("11200"), null
        );

        listener.onNegotiationAwaitingPayment(event);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).notifyUser(eq(senderId), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("11\u00A0200\u00A0F CFA").doesNotContain("€");
    }

    @Test
    void onNegotiationStarted_senderSeesGrossInThreadCurrency() {
        UUID senderId = UUID.randomUUID();
        var event = new NegotiationStartedEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, UUID.randomUUID(),
            new BigDecimal("5000"), "XAF", new BigDecimal("5600"), null
        );

        listener.onNegotiationStarted(event);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).notifyUnlessBlocked(eq(senderId), any(), anyString(), body.capture(), anyMap());
        assertThat(body.getValue()).contains("5\u00A0600\u00A0FCFA").doesNotContain("€");
    }

    /** Trajet proche : une ancienne app n'a pas l'avertissement, la notification nomme donc les villes du trajet. */
    @Test
    void otherCityTrip_isNamedInEveryNotificationToTheSender() {
        UUID senderId = UUID.randomUUID();
        UUID id = UUID.randomUUID();

        listener.onNegotiationStarted(new NegotiationStartedEvent(id, id, senderId, UUID.randomUUID(),
            new BigDecimal("30"), "EUR", new BigDecimal("33"), "Paris → Dakar"));
        listener.onNegotiationAwaitingPayment(new NegotiationAwaitingPaymentEvent(id, id, senderId, UUID.randomUUID(),
            new BigDecimal("30"), id, "EUR", new BigDecimal("33"), "Paris → Dakar"));
        listener.onNegotiationTripChanged(new com.yadony.api.requests.event.NegotiationTripChangedEvent(
            id, id, senderId, UUID.randomUUID(), id, "Paris → Dakar"));

        ArgumentCaptor<String> started = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).notifyUnlessBlocked(eq(senderId), any(), anyString(), started.capture(), anyMap());
        ArgumentCaptor<String> others = ArgumentCaptor.forClass(String.class);
        verify(dispatcher, org.mockito.Mockito.times(2))
            .notifyUser(eq(senderId), anyString(), others.capture(), anyMap());
        assertThat(started.getValue()).contains("33").contains("Paris vers Dakar");
        assertThat(others.getAllValues()).allSatisfy(b -> assertThat(b).contains("Paris vers Dakar"));
    }

    @Test
    void onNegotiationCounterPosted_notifiesToUser() {
        UUID toUserId = UUID.randomUUID();
        UUID fromUserId = UUID.randomUUID();
        var event = new NegotiationCounterPostedEvent(
            UUID.randomUUID(), UUID.randomUUID(), fromUserId, toUserId,
            new BigDecimal("25"), 2
        );

        listener.onNegotiationCounterPosted(event);

        verify(dispatcher).notifyUnlessBlocked(eq(toUserId), eq(fromUserId),
            contains("contre-proposition"), anyString(), anyMap());
    }

    @Test
    void onNegotiationNudgeSent_goesThroughTheBlockAwarePath() {
        UUID toUserId = UUID.randomUUID();
        UUID fromUserId = UUID.randomUUID();
        var event = new NegotiationNudgeSentEvent(
            UUID.randomUUID(), UUID.randomUUID(), fromUserId, toUserId, "Fatou"
        );

        listener.onNegotiationNudgeSent(event);

        verify(dispatcher).notifyUnlessBlocked(eq(toUserId), eq(fromUserId),
            anyString(), contains("Fatou"), anyMap());
        verify(dispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void onPackageRequestAccepted_notifiesBothParties() {
        UUID travelerId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        var event = new PackageRequestAcceptedEvent(
            UUID.randomUUID(), UUID.randomUUID(),
            senderId, travelerId, new BigDecimal("30"), null,
            new BigDecimal("5"), "test colis", "vetements", "pi_test_123",
            "Fatou Diop", "+221771234567",
            java.time.LocalDateTime.now(), "1.2.3.4",
            com.yadony.api.payments.cash.PaymentMethod.STRIPE
        , java.util.List.of(), null, null, null);

        listener.onPackageRequestAccepted(event);

        // Le voyageur garde son push : nouvelle information, et une action suit (préparer le
        // retrait). L'expéditeur vient de confirmer ce paiement dans l'application, son écran
        // de succès le lui a déjà dit — in-app suffit.
        verify(dispatcher).notifyUser(eq(travelerId), contains("Paiement reçu"), anyString(), anyMap());
        verify(dispatcher).notifyUser(eq(senderId), contains("finalisée"), anyString(), anyMap(), eq(false));
        verify(dispatcher, never()).notifyUser(eq(senderId), anyString(), anyString(), anyMap());
    }

    @Test
    void onPackageRequestAccepted_gridThread_senderToldTheRailsTotal() {
        UUID senderId = UUID.randomUUID();
        // Fil à grille : taux enregistré informatif (1,40 / 20), total réel porté par l'événement
        // (code promo déduit, calculé au scellement comme par les rails).
        var event = new PackageRequestAcceptedEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, UUID.randomUUID(), new BigDecimal("20.00"),
            null, new BigDecimal("5"), "test colis", "vetements", null, "Fatou Diop", "+221771234567",
            java.time.LocalDateTime.now(), "1.2.3.4", com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY,
            java.util.List.of(), null, "WELCOME5", new BigDecimal("0.070000"), "EUR", UUID.randomUUID(),
            new BigDecimal("21.00"));

        listener.onPackageRequestAccepted(event);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(dispatcher).notifyUser(eq(senderId), anyString(), body.capture(), anyMap(), eq(false));
        assertThat(body.getValue())
            .contains(NotificationTexts.amount(new BigDecimal("21.00"), "EUR"))
            .doesNotContain(NotificationTexts.amount(new BigDecimal("21.40"), "EUR"));
    }

    @Test
    void onNegotiationAwaitingTrip_notifiesTraveler() {
        UUID travelerId = UUID.randomUUID();
        var event = new com.yadony.api.requests.event.NegotiationAwaitingTripEvent(
            UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), travelerId, new BigDecimal("30")
        );

        listener.onNegotiationAwaitingTrip(event);

        verify(dispatcher).notifyUser(eq(travelerId), contains("acceptée"), anyString(), anyMap());
    }

    @Test
    void onNegotiationAwaitingPayment_notifiesSender() {
        UUID senderId = UUID.randomUUID();
        var event = new com.yadony.api.requests.event.NegotiationAwaitingPaymentEvent(
            UUID.randomUUID(), UUID.randomUUID(),
            senderId, UUID.randomUUID(), new BigDecimal("30"), UUID.randomUUID()
        );

        listener.onNegotiationAwaitingPayment(event);

        verify(dispatcher).notifyUser(eq(senderId), eq("Paiement requis"), anyString(), anyMap());
    }

    @Test
    void onNegotiationCommissionPending_notifiesTravelerWithDeadline() {
        UUID travelerId = UUID.randomUUID();
        UUID threadId = UUID.randomUUID();
        UUID packageRequestId = UUID.randomUUID();
        var expiresAt = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(120);
        var event = new NegotiationCommissionPendingEvent(
            threadId, packageRequestId, travelerId, UUID.randomUUID(),
            new BigDecimal("4.20"), "EUR", expiresAt
        );

        listener.onNegotiationCommissionPending(event);

        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, String>> dataCaptor =
            (ArgumentCaptor<java.util.Map<String, String>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(java.util.Map.class);
        verify(dispatcher).notifyUser(eq(travelerId), contains("Confirmez"),
            bodyCaptor.capture(), dataCaptor.capture());
        // Message mentionnant la commission, sans tiret cadratin (règle copie FR).
        assertThat(bodyCaptor.getValue()).contains("commission").doesNotContain("—");
        assertThat(dataCaptor.getValue())
            .containsEntry("type", "negotiation_commission_pending")
            .containsEntry("threadId", threadId.toString())
            .containsEntry("packageRequestId", packageRequestId.toString());
    }

    @Test
    void onNegotiationCommissionDeclined_notifiesSenderOnly() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        UUID threadId = UUID.randomUUID();
        var event = new NegotiationCommissionDeclinedEvent(
            threadId, UUID.randomUUID(), senderId, travelerId
        );

        listener.onNegotiationCommissionDeclined(event);

        verify(dispatcher).notifyUser(eq(senderId), anyString(), contains("reste ouverte"), anyMap());
        verify(dispatcher, never()).notifyUser(eq(travelerId), anyString(), anyString(), anyMap());
    }

    @Test
    void onNegotiationCommissionExpired_notifiesBothPartiesInAppOnly() {
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var event = new NegotiationCommissionExpiredEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, travelerId
        );

        listener.onNegotiationCommissionExpired(event);

        verify(dispatcher).notifyUser(eq(travelerId), anyString(), anyString(), anyMap(), eq(false));
        // L'expéditeur doit apprendre que sa demande repart à d'autres voyageurs :
        // titre et corps le disent tous les deux (« ouverte »).
        verify(dispatcher).notifyUser(eq(senderId), contains("ouverte"), contains("ouverte"),
            anyMap(), eq(false));
        verify(dispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void onPackageRequestExpired_notifiesSender() {
        UUID senderId = UUID.randomUUID();
        var event = new PackageRequestExpiredEvent(UUID.randomUUID(), senderId);

        listener.onPackageRequestExpired(event);

        verify(dispatcher).notifyUser(eq(senderId), contains("expiré"), anyString(), anyMap());
    }

    @Test
    void onPackageRequestInvitationSent_pushesTravelerUnlessBlocked() {
        UUID requestId = UUID.randomUUID();
        UUID announcementId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        var event = new PackageRequestInvitationSentEvent(UUID.randomUUID(), requestId, announcementId,
                senderId, travelerId, "Awa Koné", "Divo", "Annemasse");

        listener.onPackageRequestInvitationSent(event);

        verify(dispatcher).notifyUnlessBlocked(eq(travelerId), eq(senderId), eq("Un expéditeur vous invite"),
                contains("Divo vers Annemasse"),
                eq(Map.of("type", "SENDER_INVITE",
                        "requestId", requestId.toString(),
                        "announcementId", announcementId.toString())));
    }

    @Test
    void onNegotiationExpired_notifiesTraveler_evenWithNullSender() {
        UUID travelerId = UUID.randomUUID();
        var event = new NegotiationExpiredEvent(
            UUID.randomUUID(), UUID.randomUUID(), null, travelerId
        );

        listener.onNegotiationExpired(event);

        // In-app seulement : une expiration est l'absence d'événement, il n'y a rien à faire.
        verify(dispatcher).notifyUser(eq(travelerId), anyString(), anyString(), anyMap(), eq(false));
        verify(dispatcher).messagesFor(travelerId);
        verifyNoMoreInteractions(dispatcher);
    }

    @Test
    void onNegotiationExpired_notifiesBothParties_whenSenderPresent() {
        UUID travelerId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        var event = new NegotiationExpiredEvent(
            UUID.randomUUID(), UUID.randomUUID(), senderId, travelerId
        );

        listener.onNegotiationExpired(event);

        verify(dispatcher).notifyUser(eq(travelerId), anyString(), anyString(), anyMap(), eq(false));
        verify(dispatcher).notifyUser(eq(senderId), anyString(), anyString(), anyMap(), eq(false));
        verify(dispatcher, never()).notifyUser(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void depositPending_notifiesSenderToPay_andTravelerThatPaymentIsInProgress() {
        UUID threadId = UUID.randomUUID(), requestId = UUID.randomUUID(), senderId = UUID.randomUUID(), travelerId = UUID.randomUUID();
        listener.onNegotiationDepositPending(new NegotiationDepositPendingEvent(threadId, requestId, senderId, travelerId,
                new BigDecimal("33000"), "XOF", java.time.LocalDateTime.now().plusMinutes(30)));

        verify(dispatcher).notifyUser(eq(senderId), eq("Payez votre envoi"), contains("33"), argThat(m -> "negotiation_deposit_pending".equals(m.get("type"))));
        verify(dispatcher).notifyUser(eq(travelerId), any(), any(), argThat(m -> "negotiation_deposit_pending".equals(m.get("type"))));
    }

    @Test
    void depositReverted_notifiesSender() {
        UUID senderId = UUID.randomUUID();
        listener.onNegotiationDepositReverted(new NegotiationDepositRevertedEvent(UUID.randomUUID(), UUID.randomUUID(), senderId, UUID.randomUUID(), "deposit-failed"));
        verify(dispatcher).notifyUser(eq(senderId), eq("Paiement non reçu"), any(), argThat(m -> "negotiation_deposit_reverted".equals(m.get("type"))));
    }

    @Test
    void onPackageRequestCreated_logsButDoesNotDispatch() {
        var event = new PackageRequestCreatedEvent(
            UUID.randomUUID(), UUID.randomUUID(),
            "Paris", "Dakar", LocalDate.now().plusDays(7)
        );

        listener.onPackageRequestCreated(event);

        verifyNoInteractions(dispatcher);
    }

    @Test
    void onPackageRequestRemovedByAdmin_previentLExpediteurAvecLeSeulMotifPublic() {
        UUID senderId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();

        listener.onPackageRequestRemovedByAdmin(
            new PackageRequestRemovedByAdminEvent(requestId, senderId, "PROHIBITED_ITEM"));

        verify(dispatcher).notifyUser(eq(senderId), eq("Demande retirée par Yadony"),
            eq("Votre demande est retirée : objet interdit au transport."),
            eq(Map.of("type", "PACKAGE_REQUEST_REMOVED", "packageRequestId", requestId.toString())));
    }

    @Test
    void onPackageRequestRemovedByAdmin_enAnglaisPourUnExpediteurAnglophone() {
        UUID senderId = UUID.randomUUID();
        when(dispatcher.messagesFor(senderId)).thenReturn(com.yadony.api.common.i18n.TestMessages.en());

        listener.onPackageRequestRemovedByAdmin(
            new PackageRequestRemovedByAdminEvent(UUID.randomUUID(), senderId, "DUPLICATE"));

        verify(dispatcher).notifyUser(eq(senderId), eq("Request removed by Yadony"),
            eq("Your request was removed: duplicate request."), anyMap());
    }
}
