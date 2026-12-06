package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.externalparcels.events.ExternalDeliveryQuestionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;

/**
 * Question « Avez-vous livré le colis de X ? » d'un colis hors Yadony arrivé : push au créateur du trajet et au porteur,
 * dans leur langue, avec l'identifiant du trajet (le lien ouvre l'écran du trajet, d'où la liste « à confirmer » pose la
 * question). AFTER_COMMIT : l'instant du push est déjà écrit, rien n'est annoncé si la transaction de la tâche échoue.
 * Pas de SMS de repli ({@link NotificationTypes#isCritical} est faux) : Yadony n'envoie aucun SMS pour ces colis.
 */
@Component
public class ExternalDeliveryQuestionNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(ExternalDeliveryQuestionNotificationListener.class);

    private final NotificationDispatcher dispatcher;

    public ExternalDeliveryQuestionNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onQuestion(ExternalDeliveryQuestionEvent event) {
        for (UUID userId : event.recipientUserIds()) {
            notify(event, userId);
        }
    }

    private void notify(ExternalDeliveryQuestionEvent event, UUID userId) {
        try {
            Messages m = dispatcher.messagesFor(userId);
            NotificationText text = NotificationTexts.externalDeliveryQuestion(m, event.senderFirstName(),
                    event.trackingNumber());
            dispatcher.notifyUser(userId, text.title(), text.body(), Map.of(
                    "type", NotificationTypes.EXTERNAL_DELIVERY_QUESTION,
                    "announcementId", event.announcementId().toString(),
                    "externalParcelId", event.parcelId().toString()));
        } catch (RuntimeException e) {
            log.warn("Push de la question de livraison du colis hors Yadony {} non envoyé : {}", event.parcelId(),
                    e.getClass().getSimpleName());
        }
    }
}
