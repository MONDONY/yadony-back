package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.externalparcels.events.ExternalParcelStepEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Étape d'un colis hors Yadony : push à chaque compte rattaché au colis (expéditeur, destinataire), dans sa langue.
 * Seuls les ids non nuls reçoivent (le rattachement vient plus tard, tâche 8). AFTER_COMMIT : une étape annulée
 * n'annonce rien. Aucun deeplink : l'app n'a pas encore d'écran du colis hors Yadony pour ses parties
 * ({@code traveler/{trajet}} est l'écran du voyageur, pas le leur) ; la ligne ouvre l'écran générique.
 */
@Component
public class ExternalParcelStepNotificationListener {

    /** Expéditeur rattaché : suivi de ses envois. Types écrits en entier pour NotificationPrefsClassificationTest. */
    static final String SENDER_TYPE = "EXTERNAL_PARCEL_UPDATE";
    /** Destinataire rattaché : colis qu'il attend. */
    static final String RECIPIENT_TYPE = "EXTERNAL_PARCEL_RECIPIENT_UPDATE";

    private static final Logger log = LoggerFactory.getLogger(ExternalParcelStepNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ExternalParcelStepNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStep(ExternalParcelStepEvent event) {
        notify(event, event.senderUserId(), Map.of("type", "EXTERNAL_PARCEL_UPDATE",
                "externalParcelId", event.parcelId().toString(), "step", event.step()));
        if (event.recipientUserId() != null && !event.recipientUserId().equals(event.senderUserId())) {
            notify(event, event.recipientUserId(), Map.of("type", "EXTERNAL_PARCEL_RECIPIENT_UPDATE",
                    "externalParcelId", event.parcelId().toString(), "step", event.step()));
        }
    }

    private void notify(ExternalParcelStepEvent event, UUID userId, Map<String, String> data) {
        if (userId == null) {
            return;
        }
        try {
            Messages m = dispatcher.messagesFor(userId);
            String prefix = "notification.external-parcel-" + event.step();
            dispatcher.notifyUser(userId, m.get(prefix + ".title"), m.get(prefix + ".body", event.trackingNumber()),
                    data);
        } catch (RuntimeException e) {
            log.warn("Push d'étape du colis hors Yadony {} non envoyé : {}", event.parcelId(),
                    e.getClass().getSimpleName());
        }
    }
}
