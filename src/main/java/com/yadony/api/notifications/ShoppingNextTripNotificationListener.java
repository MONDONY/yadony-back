package com.yadony.api.notifications;

import com.yadony.api.common.i18n.LocalizedDate;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingParcelMovedEvent;
import com.yadony.api.shopping.events.ShoppingWaitChosenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Achat en ligne resté à quai (lot 5) : le client attend le prochain voyage ({@code SHOPPING_WAIT_CHOSEN}, au voyageur),
 * puis le voyageur a ajouté le colis à un voyage ({@code SHOPPING_NEXT_TRIP}, au client, avec la date de départ). Ni nom,
 * ni adresse, ni article dans le texte. Un envoi raté est journalisé, jamais propagé.
 */
@Component
public class ShoppingNextTripNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingNextTripNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingNextTripNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onWaitChosen(ShoppingWaitChosenEvent event) {
        notifySafely(event.bidId(), event.travelerId(), "SHOPPING_WAIT_CHOSEN", "notification.shopping-wait-chosen",
                m -> m.get("notification.shopping-wait-chosen.body"));
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMoved(ShoppingParcelMovedEvent event) {
        notifySafely(event.bidId(), event.senderId(), "SHOPPING_NEXT_TRIP", "notification.shopping-next-trip",
                m -> m.get("notification.shopping-next-trip.body", new LocalizedDate(event.departureDate())));
    }

    private void notifySafely(UUID bidId, UUID userId, String type, String key, Function<Messages, String> body) {
        if (userId == null) {
            return;
        }
        try {
            Messages m = dispatcher.messagesFor(userId);
            dispatcher.notifyUser(userId, m.get(key + ".title"), body.apply(m),
                    Map.of("type", type, "bidId", bidId.toString()));
        } catch (RuntimeException e) {
            log.warn("Push du colis {} non envoyé ({}) : {}", bidId, type, e.getClass().getSimpleName());
        }
    }
}
