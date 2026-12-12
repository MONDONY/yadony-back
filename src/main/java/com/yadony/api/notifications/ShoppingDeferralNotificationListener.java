package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Report d'un achat au départ du trajet : push à l'expéditeur (son achat n'est pas arrivé à temps, il peut l'annuler
 * sans frais) et au voyageur (rien à faire, le colis ne compte plus dans son trajet), chacun dans sa langue. Ni
 * marchand, ni date, ni montant dans le texte. AFTER_COMMIT : un report annulé n'annonce rien ; l'échec d'un push
 * n'affecte ni le report enregistré ni l'autre push.
 */
@Component
public class ShoppingDeferralNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingDeferralNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingDeferralNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDeferred(ShoppingParcelDeferredEvent event) {
        if (event.senderId() != null) {
            notifySafely(event, event.senderId(), "notification.shopping-deferred.sender", "SHOPPING_DEFERRED");
        }
        if (event.travelerId() != null) {
            notifySafely(event, event.travelerId(), "notification.shopping-deferred.traveler",
                    "SHOPPING_DEFERRED_TRAVELER");
        }
    }

    private void notifySafely(ShoppingParcelDeferredEvent event, UUID userId, String key, String type) {
        try {
            Messages m = dispatcher.messagesFor(userId);
            dispatcher.notifyUser(userId, m.get(key + ".title"), m.get(key + ".body"),
                    Map.of("type", type, "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Push de report du colis {} non envoyé ({}) : {}", event.bidId(), type,
                    e.getClass().getSimpleName());
        }
    }
}
