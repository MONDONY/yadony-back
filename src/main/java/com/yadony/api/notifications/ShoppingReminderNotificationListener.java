package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.events.ShoppingReminderEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Rappels J-2 et J-1 d'un achat que le voyageur n'a pas encore reçu : push à l'expéditeur (il suit sa livraison) et au
 * voyageur (il confirme la réception depuis le colis), chacun dans sa langue. Ni marchand, ni date, ni montant dans le
 * texte. AFTER_COMMIT : un rappel annulé n'annonce rien ; l'échec d'un push n'affecte ni la réservation du rappel ni
 * l'autre push.
 */
@Component
public class ShoppingReminderNotificationListener {

    static final String TYPE = "SHOPPING_REMINDER";

    private static final Logger log = LoggerFactory.getLogger(ShoppingReminderNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ShoppingReminderNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReminder(ShoppingReminderEvent event) {
        String when = switch (event.daysBefore()) {
            case 1 -> "d1";
            case 2 -> "d2";
            default -> null;
        };
        if (when == null) {
            return;
        }
        if (event.senderId() != null) {
            notifySafely(event, event.senderId(), "notification.shopping-reminder.sender." + when);
        }
        if (event.travelerId() != null) {
            notifySafely(event, event.travelerId(), "notification.shopping-reminder.traveler." + when);
        }
    }

    private void notifySafely(ShoppingReminderEvent event, UUID userId, String key) {
        try {
            Messages m = dispatcher.messagesFor(userId);
            dispatcher.notifyUser(userId, m.get(key + ".title"), m.get(key + ".body"),
                    Map.of("type", TYPE, "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            log.warn("Rappel du colis {} non envoyé : {}", event.bidId(), e.getClass().getSimpleName());
        }
    }
}
