package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Première commande de l'expéditeur d'un colis achat en ligne : push au voyageur, dans sa langue, pour qu'il attende
 * l'achat chez lui. Ni montant, ni numéro de commande, ni marchand dans le texte. AFTER_COMMIT : une commande annulée
 * n'annonce rien ; un échec du push n'affecte jamais la commande déjà enregistrée.
 */
@Component
public class ShoppingOrderNotificationListener {

    /** Type écrit en entier pour NotificationPrefsClassificationTest. */
    static final String TYPE = "SHOPPING_FIRST_ORDER";

    private static final Logger log = LoggerFactory.getLogger(ShoppingOrderNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingOrderNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onFirstOrder(ShoppingFirstOrderRecordedEvent event) {
        if (event.travelerId() == null) {
            return;
        }
        try {
            Messages m = dispatcher.messagesFor(event.travelerId());
            dispatcher.notifyUser(event.travelerId(), m.get("notification.shopping-first-order.title"),
                    m.get("notification.shopping-first-order.body"),
                    Map.of("type", "SHOPPING_FIRST_ORDER", "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Push de première commande du colis {} non envoyé : {}", event.bidId(),
                    e.getClass().getSimpleName());
        }
    }
}
