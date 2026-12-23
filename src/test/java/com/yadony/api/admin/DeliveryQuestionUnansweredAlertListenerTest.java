package com.yadony.api.admin;

import com.yadony.api.tracking.declaration.events.DeliveryQuestionUnansweredEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DeliveryQuestionUnansweredAlertListenerTest {

    @Mock AdminAlertEscalator alerts;
    @InjectMocks DeliveryQuestionUnansweredAlertListener listener;

    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    @Test
    void raisesOneAlertPerParcel_withIdentifiersOnly() {
        listener.onUnanswered(new DeliveryQuestionUnansweredEvent(bidId, senderId, travelerId));

        verify(alerts).raiseOnce(eq("DELIVERY_UNANSWERED_" + bidId), eq("WARN"), contains(bidId.toString()),
                eq(Map.of("bidId", bidId.toString(), "senderId", senderId.toString(),
                        "travelerId", travelerId.toString())));
    }

    @Test
    void alertType_fitsTheColumn() {
        assertThat("DELIVERY_UNANSWERED_" + bidId).hasSizeLessThanOrEqualTo(AdminAlertEscalator.TYPE_MAX_LENGTH);
    }

    @Test
    void failureToRaise_isSwallowed() {
        when(alerts.raiseOnce(anyString(), anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("base indisponible"));

        assertThatCode(() -> listener.onUnanswered(new DeliveryQuestionUnansweredEvent(bidId, senderId, travelerId)))
                .doesNotThrowAnyException();
    }
}
