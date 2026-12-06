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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Push « Avez-vous livré le colis de X ? » : créateur et porteur, chacun dans sa langue, prénom seul. */
class ExternalDeliveryQuestionNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ExternalDeliveryQuestionNotificationListener listener =
            new ExternalDeliveryQuestionNotificationListener(dispatcher);
    private final UUID parcelId = UUID.randomUUID();
    private final UUID announcementId = UUID.randomUUID();
    private final UUID creator = UUID.randomUUID();
    private final UUID carrier = UUID.randomUUID();

    @Test
    void creatorAndCarrier_eachGetTheQuestionInTheirLanguage_withTheTripForDeeplink() {
        when(dispatcher.messagesFor(creator)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(carrier)).thenReturn(TestMessages.en());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(parcelId, announcementId, "DON-ABCD1234", "Awa",
                List.of(creator, carrier)));

        Map<String, String> data = Map.of("type", "EXTERNAL_DELIVERY_QUESTION",
                "announcementId", announcementId.toString(), "externalParcelId", parcelId.toString());
        verify(dispatcher).notifyUser(creator, "Colis livré ?", "Avez-vous livré le colis de Awa ?", data);
        verify(dispatcher).notifyUser(carrier, "Parcel delivered?", "Did you deliver Awa's parcel?", data);
        assertThat(NotificationDeeplink.of("EXTERNAL_DELIVERY_QUESTION", data))
                .contains("yadony://traveler/" + announcementId);
    }

    @Test
    void withoutAFirstName_theTrackingNumberNamesTheParcel() {
        when(dispatcher.messagesFor(creator)).thenReturn(TestMessages.fr());

        listener.onQuestion(new ExternalDeliveryQuestionEvent(parcelId, announcementId, "DON-ABCD1234", null,
                List.of(creator)));

        verify(dispatcher).notifyUser(eq(creator), eq("Colis livré ?"), eq("Avez-vous livré le colis DON-ABCD1234 ?"),
                anyMap());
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

        listener.onQuestion(new ExternalDeliveryQuestionEvent(parcelId, announcementId, "DON-ABCD1234", "Awa",
                List.of(creator, carrier)));

        verify(dispatcher).notifyUser(eq(carrier), anyString(), anyString(), anyMap());
    }
}
