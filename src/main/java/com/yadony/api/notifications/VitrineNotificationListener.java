package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.vitrine.VitrinePosterRejectReason;
import com.yadony.api.vitrine.events.VitrinePosterReviewedEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Annonce au GP Pro la décision de l'équipe sur son affiche de vitrine, dans sa langue, avec le motif lisible d'un
 * refus. AFTER_COMMIT : une décision annulée n'annonce rien. L'app ouvre « Ma vitrine » au toucher.
 */
@Component
public class VitrineNotificationListener {

    private final NotificationDispatcher dispatcher;

    public VitrineNotificationListener(NotificationDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Async
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onReviewed(VitrinePosterReviewedEvent event) {
        Messages m = dispatcher.messagesFor(event.userId());
        // Types écrits en entier : NotificationPrefsClassificationTest les lit dans le source.
        if (event.approved()) {
            NotificationText text = NotificationTexts.vitrinePosterApproved(m);
            dispatcher.notifyUser(event.userId(), text.title(), text.body(),
                    Map.of("type", "VITRINE_POSTER_APPROVED"));
            return;
        }
        VitrinePosterRejectReason reason = event.reason() == null ? VitrinePosterRejectReason.OTHER : event.reason();
        NotificationText text = NotificationTexts.vitrinePosterRejected(m,
                m.get("vitrine.poster.reject-reason." + reason.name()));
        dispatcher.notifyUser(event.userId(), text.title(), text.body(), Map.of("type", "VITRINE_POSTER_REJECTED"));
    }
}
