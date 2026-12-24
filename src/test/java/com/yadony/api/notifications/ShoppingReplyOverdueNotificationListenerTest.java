package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingReplyOverdueEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Demande d'achat en ligne sans accord après 24 h : le client seul est prévenu, et sa demande s'ouvre. */
class ShoppingReplyOverdueNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingReplyOverdueNotificationListener listener =
            new ShoppingReplyOverdueNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final ShoppingReplyOverdueEvent event =
            new ShoppingReplyOverdueEvent(bidId, senderId, UUID.randomUUID());

    @Test
    void theClientIsToldInHisLanguage_neverThatTheTravelerDidNotAnswer() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());

        listener.onReplyOverdue(event);

        verify(dispatcher).notifyUser(senderId, "Toujours pas d'accord",
                "Le voyageur n'a pas encore accepté. Vous pouvez en choisir un autre.",
                Map.of("type", "SHOPPING_REPLY_OVERDUE", "bidId", bidId.toString()));
    }

    @Test
    void textsExistInBothLanguages() {
        for (Messages m : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            String text = m.get("notification.shopping-reply-overdue.title")
                    + m.get("notification.shopping-reply-overdue.body");
            assertThat(text).doesNotContain("notification.").doesNotContain("—").doesNotContainIgnoringCase("répondu")
                    .doesNotContainIgnoringCase("answered");
        }
    }

    @Test
    void theNotificationFollowsTheNegotiationSwitchAndOpensTheRequest() {
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("SHOPPING_REPLY_OVERDUE"))
                .isEqualTo("pushActivityNegotiations");
        assertThat(NotificationDeeplink.of("SHOPPING_REPLY_OVERDUE", Map.of("bidId", bidId.toString())))
                .hasValueSatisfying(link -> assertThat(link).endsWith("bids/" + bidId + "/negotiation"));
    }

    @Test
    void aFailedPushNeverPropagates() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());
        doThrow(new IllegalStateException("fcm")).when(dispatcher)
                .notifyUser(any(), anyString(), anyString(), anyMap());

        assertThatCode(() -> listener.onReplyOverdue(event)).doesNotThrowAnyException();
    }
}
