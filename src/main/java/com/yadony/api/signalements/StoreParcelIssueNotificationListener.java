package com.yadony.api.signalements;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.signalements.events.StoreParcelIssueReportedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Prévient la société et l'expéditeur d'un problème signalé au guichet d'un magasin, après le commit (un signalement
 * annulé n'envoie rien). Le texte porte le numéro du colis et le motif, jamais un nom ni un téléphone. Celui qui a
 * signalé n'est pas prévenu de son propre geste ; un destinataire en échec ne prive pas l'autre.
 */
@Component
public class StoreParcelIssueNotificationListener {

    static final String TYPE = "STORE_PARCEL_ISSUE";

    private static final Logger log = LoggerFactory.getLogger(StoreParcelIssueNotificationListener.class);

    private final NotificationDispatcher notifications;
    private final BidRepository bids;

    public StoreParcelIssueNotificationListener(NotificationDispatcher notifications, BidRepository bids) {
        this.notifications = notifications;
        this.bids = bids;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onReported(StoreParcelIssueReportedEvent event) {
        String trackingNumber = bids.findById(event.bidId()).map(b -> b.getTrackingNumber()).orElse(null);
        if (trackingNumber == null) {
            return;
        }
        notify(event, event.companyId(), "company", trackingNumber);
        notify(event, event.senderId(), "sender", trackingNumber);
    }

    private void notify(StoreParcelIssueReportedEvent event, UUID userId, String audience, String trackingNumber) {
        if (userId == null || userId.equals(event.reporterId())) {
            return;
        }
        try {
            Messages m = notifications.messagesFor(userId);
            String prefix = "notification.store-parcel-issue." + audience;
            notifications.notifyUser(userId, m.get(prefix + ".title"),
                    m.get(prefix + ".body", trackingNumber, m.get("notification.store-parcel-issue.reason."
                            + event.reason().name())),
                    Map.of("type", TYPE, "bidId", event.bidId().toString()));
        } catch (RuntimeException e) {
            // Un destinataire injoignable ne doit ni défaire le signalement ni priver l'autre de son message.
            log.warn("Notification du problème au guichet non envoyée (colis {}, {}) : {}", event.bidId(), audience,
                    e.getClass().getSimpleName());
        }
    }
}
