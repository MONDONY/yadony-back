package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingReplyOverdueEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Demande d'achat en ligne sans accord du voyageur après 24 h : push au client seul, dans sa langue, qui ouvre sa
 * demande. Le texte ne dit jamais « n'a pas répondu » : le voyageur a pu écrire dans la conversation.
 */
@Component
public class ShoppingReplyOverdueNotificationListener {

    static final String TYPE = "SHOPPING_REPLY_OVERDUE";

    private static final Logger log = LoggerFactory.getLogger(ShoppingReplyOverdueNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingReplyOverdueNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReplyOverdue(ShoppingReplyOverdueEvent event) {
        try {
            Messages m = dispatcher.messagesFor(event.senderId());
            dispatcher.notifyUser(event.senderId(), m.get("notification.shopping-reply-overdue.title"),
                    m.get("notification.shopping-reply-overdue.body"),
                    Map.of("type", TYPE, "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Relance de la demande {} non envoyée : {}", event.bidId(), e.getClass().getSimpleName());
        }
    }
}
