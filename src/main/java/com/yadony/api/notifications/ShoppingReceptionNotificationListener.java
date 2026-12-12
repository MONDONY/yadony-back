package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Réception de l'achat par le voyageur d'un colis achat en ligne : push à l'expéditeur, dans sa langue, « achat
 * reçu » ou « problème signalé ». Ni poids, ni motif, ni commentaire dans le texte : l'expéditeur ouvre le colis pour
 * les lire. AFTER_COMMIT : une réception annulée n'annonce rien ; un échec du push n'affecte jamais la réception déjà
 * enregistrée.
 */
@Component
public class ShoppingReceptionNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingReceptionNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingReceptionNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReceived(ShoppingParcelReceivedEvent event) {
        if (event.senderId() == null) {
            return;
        }
        try {
            Messages m = dispatcher.messagesFor(event.senderId());
            dispatcher.notifyUser(event.senderId(), m.get("notification.shopping-received.title"),
                    m.get("notification.shopping-received.body"),
                    Map.of("type", "SHOPPING_RECEIVED", "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Push de réception du colis {} non envoyé : {}", event.bidId(), e.getClass().getSimpleName());
        }
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onProblem(ShoppingProblemReportedEvent event) {
        if (event.senderId() == null) {
            return;
        }
        try {
            Messages m = dispatcher.messagesFor(event.senderId());
            dispatcher.notifyUser(event.senderId(), m.get("notification.shopping-problem.title"),
                    m.get("notification.shopping-problem.body"),
                    Map.of("type", "SHOPPING_PROBLEM", "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Push de problème du colis {} non envoyé : {}", event.bidId(), e.getClass().getSimpleName());
        }
    }
}
