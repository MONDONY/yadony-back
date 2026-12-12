package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.shopping.ShoppingProperties;
import com.yadony.api.shopping.events.ShoppingDeferralExpiredEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Fin d'un colis achat en ligne qui n'est pas parti :
 * <ul>
 *   <li>report échu, annulé et remboursé par le système : push à l'expéditeur (remboursé) et au voyageur (rien à
 *       faire, sauf rendre l'objet s'il l'a reçu), chacun dans sa langue ;</li>
 *   <li>achat chez le voyageur alors que le colis ne partira plus (annulé, refusé, échu) : push à l'expéditeur, qui a
 *       {@code yadony.shopping.stray-pickup-days} jours pour le récupérer. Le texte ne porte aucune adresse : l'échange
 *       passe par la messagerie.</li>
 * </ul>
 * AFTER_COMMIT : une annulation défaite n'annonce rien ; l'échec d'un push n'affecte ni l'annulation ni l'autre push.
 */
@Component
public class ShoppingStrayNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingStrayNotificationListener.class);

    private final NotificationDispatcher dispatcher;
    private final ShoppingProperties properties;

    public ShoppingStrayNotificationListener(NotificationDispatcher dispatcher, ShoppingProperties properties) {
        this.dispatcher = dispatcher;
        this.properties = properties;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onDeferralExpired(ShoppingDeferralExpiredEvent event) {
        if (event.senderId() != null) {
            notifySafely(event.bidId(), event.senderId(), "notification.shopping-deferral-expired.sender",
                    "SHOPPING_DEFERRAL_EXPIRED");
        }
        if (event.travelerId() != null) {
            notifySafely(event.bidId(), event.travelerId(), "notification.shopping-deferral-expired.traveler",
                    "SHOPPING_DEFERRAL_EXPIRED_TRAVELER");
        }
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStrayArrival(ShoppingStrayArrivalEvent event) {
        if (event.senderId() != null) {
            notifySafely(event.bidId(), event.senderId(), "notification.shopping-stray-arrival",
                    "SHOPPING_STRAY_ARRIVAL", properties.strayPickupDays());
        }
    }

    private void notifySafely(UUID bidId, UUID userId, String key, String type, Object... args) {
        try {
            Messages m = dispatcher.messagesFor(userId);
            dispatcher.notifyUser(userId, m.get(key + ".title"), m.get(key + ".body", args),
                    Map.of("type", type, "bidId", bidId.toString()));
        } catch (RuntimeException e) {
            log.warn("Push du colis {} non envoyé ({}) : {}", bidId, type, e.getClass().getSimpleName());
        }
    }
}
