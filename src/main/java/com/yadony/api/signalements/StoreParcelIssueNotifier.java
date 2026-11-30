package com.yadony.api.signalements;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.notifications.NotificationDispatcher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

/**
 * Envoi d'une notification de problème au guichet à un seul destinataire, dans sa propre transaction : une
 * persistance en échec condamne cette transaction seulement, jamais celle de l'autre destinataire. Bean distinct de
 * l'écouteur pour que le proxy transactionnel s'applique.
 */
@Component
public class StoreParcelIssueNotifier {

    static final String TYPE = "STORE_PARCEL_ISSUE";

    private final NotificationDispatcher notifications;

    public StoreParcelIssueNotifier(NotificationDispatcher notifications) {
        this.notifications = notifications;
    }

    /** @param audience {@code company} ou {@code sender}, suffixe des clés de message */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void send(UUID userId, String audience, String trackingNumber, UUID bidId, ReportReason reason) {
        Messages m = notifications.messagesFor(userId);
        String prefix = "notification.store-parcel-issue." + audience;
        notifications.notifyUser(userId, m.get(prefix + ".title"),
                m.get(prefix + ".body", trackingNumber,
                        m.get("notification.store-parcel-issue.reason." + reason.name())),
                Map.of("type", TYPE, "bidId", bidId.toString()));
    }
}
