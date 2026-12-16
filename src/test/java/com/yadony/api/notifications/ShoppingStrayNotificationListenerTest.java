package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.ShoppingProperties;
import com.yadony.api.shopping.events.ShoppingDeferralExpiredEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Report échu (annulation et remboursement, aux deux) et carton arrivé après l'annulation (à l'expéditeur, avec le
 * délai de retrait).
 */
class ShoppingStrayNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingProperties properties = new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true);
    private final ShoppingStrayNotificationListener listener =
            new ShoppingStrayNotificationListener(dispatcher, properties);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    @Test
    void expiredDeferral_bothAreToldInTheirOwnLanguage() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.en());

        listener.onDeferralExpired(new ShoppingDeferralExpiredEvent(bidId, senderId, travelerId));

        // Aucune promesse de remboursement à qui a payé en espèces : seul un paiement en ligne est remboursé.
        verify(dispatcher).notifyUser(senderId, "Achat annulé",
                "Votre achat n'a pas pu être remis au voyageur dans les délais : votre demande est annulée. Si vous "
                        + "avez payé le transport par carte ou Mobile Money, vous allez être remboursé intégralement.",
                Map.of("type", "SHOPPING_DEFERRAL_EXPIRED", "bidId", bidId.toString()));
        verify(dispatcher).notifyUser(travelerId, "Parcel cancelled",
                "A purchase postponed for too long is cancelled. If you received the item, the Yadony team will "
                        + "contact you to hand it back.",
                Map.of("type", "SHOPPING_DEFERRAL_EXPIRED_TRAVELER", "bidId", bidId.toString()));
    }

    @Test
    void expiredDeferral_englishSenderIsToldTheRefundIsOnItsWay() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());

        listener.onDeferralExpired(new ShoppingDeferralExpiredEvent(bidId, senderId, null));

        verify(dispatcher).notifyUser(senderId, "Purchase cancelled",
                "Your purchase could not be handed to the traveler in time: your request is cancelled. If you paid "
                        + "for transport by card or Mobile Money, you will be refunded in full.",
                Map.of("type", "SHOPPING_DEFERRAL_EXPIRED", "bidId", bidId.toString()));
    }

    @Test
    void expiredDeferral_frenchTravelerIsNotToldAboutARefund() {
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());

        listener.onDeferralExpired(new ShoppingDeferralExpiredEvent(bidId, null, travelerId));

        verify(dispatcher).notifyUser(travelerId, "Colis annulé",
                "Un achat reporté depuis trop longtemps est annulé. Si vous avez reçu l'objet, l'équipe Yadony vous "
                        + "contactera pour le lui rendre.",
                Map.of("type", "SHOPPING_DEFERRAL_EXPIRED_TRAVELER", "bidId", bidId.toString()));
    }

    @Test
    void receptionNotAllowed_saysAcceptedWithoutClaimingAPayment() {
        assertThat(TestMessages.fr().get("problem.shopping-reception-not-allowed.detail"))
                .isEqualTo("Le colis doit être accepté avant que vous confirmiez sa réception.");
        assertThat(TestMessages.en().get("problem.shopping-reception-not-allowed.detail"))
                .isEqualTo("The parcel must be accepted before you confirm its reception.");
    }

    @Test
    void strayArrival_senderIsToldTheDeadlineAndNoAddress() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());

        listener.onStrayArrival(new ShoppingStrayArrivalEvent(bidId, senderId, travelerId));

        // Un seul texte pour tous les cas (déclaré par le voyageur, ou achat reçu avant l'annulation, le refus ou
        // l'échéance) : l'achat est chez le voyageur et le colis ne partira pas.
        verify(dispatcher).notifyUser(senderId, "Votre achat est chez le voyageur",
                "Le voyageur a reçu votre achat, mais le colis ne partira pas avec lui. Vous avez 30 jours pour le "
                        + "faire récupérer : l'équipe Yadony vous aide à organiser la remise. Passé ce délai, elle "
                        + "décidera de la suite.",
                Map.of("type", "SHOPPING_STRAY_ARRIVAL", "bidId", bidId.toString()));
        verify(dispatcher, never()).notifyUser(org.mockito.ArgumentMatchers.eq(travelerId), anyString(), anyString(),
                anyMap());
    }

    @Test
    void strayArrival_delayFollowsTheSetting() {
        ShoppingStrayNotificationListener other = new ShoppingStrayNotificationListener(dispatcher,
                new ShoppingProperties(true, 2, 60, 15, 10, 25, true, true));
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());

        other.onStrayArrival(new ShoppingStrayArrivalEvent(bidId, senderId, travelerId));

        verify(dispatcher).notifyUser(org.mockito.ArgumentMatchers.eq(senderId), anyString(),
                org.mockito.ArgumentMatchers.contains("15 days"), anyMap());
    }

    @Test
    void textsExistInBothLanguagesWithoutEmDash() {
        for (Messages messages : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            for (String key : new String[] {"notification.shopping-deferral-expired.sender",
                    "notification.shopping-deferral-expired.traveler", "notification.shopping-stray-arrival"}) {
                String text = messages.get(key + ".title") + messages.get(key + ".body", 30);
                assertThat(text).doesNotContain("—").doesNotContain("–")
                        .doesNotContain("notification.shopping-");
            }
        }
    }

    @Test
    void aFailingPushDoesNotPreventTheOtherOne_andNobodyIsNotifiedWithoutAnId() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("push down")).when(dispatcher)
                .notifyUser(org.mockito.ArgumentMatchers.eq(senderId), anyString(), anyString(), anyMap());

        listener.onDeferralExpired(new ShoppingDeferralExpiredEvent(bidId, senderId, travelerId));

        verify(dispatcher).notifyUser(org.mockito.ArgumentMatchers.eq(travelerId), anyString(), anyString(), anyMap());

        org.mockito.Mockito.clearInvocations(dispatcher);
        listener.onDeferralExpired(new ShoppingDeferralExpiredEvent(bidId, null, null));
        listener.onStrayArrival(new ShoppingStrayArrivalEvent(bidId, null, travelerId));
        verify(dispatcher, never()).notifyUser(any(UUID.class), anyString(), anyString(), anyMap());
    }
}
