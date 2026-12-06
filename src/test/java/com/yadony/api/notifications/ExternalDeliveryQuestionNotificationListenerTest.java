package com.yadony.api.notifications;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Un push par trajet et par destinataire : créateur et porteur, chacun dans sa langue, nombre de colis et ville. */
class ExternalDeliveryQuestionNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ExternalDeliveryQuestionNotificationListener listener =
            new ExternalDeliveryQuestionNotificationListener(dispatcher);
    private final UUID announcementId = UUID.randomUUID();
    private final UUID creator = UUID.randomUUID();
    private final UUID carrier = UUID.randomUUID();

    @Test
    void creatorAndCarrier_eachGetOnePushForTheTrip_inTheirLanguage_withTheTripForDeeplink() {
        when(dispatcher.messagesFor(creator)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(carrier)).thenReturn(TestMessages.en());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(announcementId, "Dakar",
                List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()), List.of(creator, carrier)));

        Map<String, String> data = Map.of("type", "EXTERNAL_DELIVERY_QUESTION",
                "announcementId", announcementId.toString(), "count", "3");
        verify(dispatcher).notifyUser(creator, "Colis à confirmer",
                "3 colis à confirmer pour votre trajet vers Dakar.", data);
        verify(dispatcher).notifyUser(carrier, "Parcels to confirm",
                "3 parcels to confirm for your trip to Dakar.", data);
        verify(dispatcher, times(2)).notifyUser(any(), anyString(), anyString(), anyMap());
        assertThat(NotificationDeeplink.of("EXTERNAL_DELIVERY_QUESTION", data))
                .contains("yadony://traveler/" + announcementId);
    }

    @Test
    void oneParcel_usesTheSingular() {
        when(dispatcher.messagesFor(creator)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(carrier)).thenReturn(TestMessages.en());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(announcementId, "Dakar", List.of(UUID.randomUUID()),
                List.of(creator, carrier)));

        verify(dispatcher).notifyUser(eq(creator), eq("Colis à confirmer"),
                eq("1 colis à confirmer pour votre trajet vers Dakar."), anyMap());
        verify(dispatcher).notifyUser(eq(carrier), eq("Parcels to confirm"),
                eq("1 parcel to confirm for your trip to Dakar."), anyMap());
    }

    @Test
    void withoutAnArrivalCity_theTripIsNotNamed() {
        when(dispatcher.messagesFor(creator)).thenReturn(TestMessages.fr());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(announcementId, null,
                List.of(UUID.randomUUID(), UUID.randomUUID()), List.of(creator)));

        verify(dispatcher).notifyUser(eq(creator), eq("Colis à confirmer"),
                eq("2 colis à confirmer pour votre trajet."), anyMap());
    }

    @Test
    void theTypeIsNeitherCriticalNorSilenced() {
        // Aucun SMS de repli : Yadony n'en envoie pas pour ces colis ; mais un réglage ne coupe pas la question.
        assertThat(NotificationTypes.isCritical(NotificationTypes.EXTERNAL_DELIVERY_QUESTION)).isFalse();
        assertThat(NotificationPrefsService.isAlwaysOn(NotificationTypes.EXTERNAL_DELIVERY_QUESTION)).isTrue();
        assertThat(NotificationCategory.fromType(NotificationTypes.EXTERNAL_DELIVERY_QUESTION))
                .isEqualTo(NotificationCategory.COLIS);
    }

    @Test
    void aFailedPush_isSwallowed_andTheNextRecipientStillGetsHis() {
        when(dispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("fcm")).when(dispatcher).notifyUser(eq(creator), anyString(), anyString(),
                anyMap());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(announcementId, "Dakar", List.of(UUID.randomUUID()),
                List.of(creator, carrier)));

        verify(dispatcher).notifyUser(eq(carrier), anyString(), anyString(), anyMap());
    }
}
