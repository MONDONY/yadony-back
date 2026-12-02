package com.yadony.api.gppro;

import com.yadony.api.gppro.events.CompanyProofAcceptedEvent;
import com.yadony.api.gppro.events.CompanyProofRefusedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Annonce à la société la décision sur son justificatif, après validation : une décision annulée n'annonce rien.
 * Transaction à elle, en écriture : la ligne {@code notifications} doit réellement être enregistrée.
 */
@Component
class CompanyProofNotificationListener {

    private final CompanyProofNotifications notifications;

    CompanyProofNotificationListener(CompanyProofNotifications notifications) {
        this.notifications = notifications;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onAccepted(CompanyProofAcceptedEvent event) {
        notifications.accepted(event.userId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onRefused(CompanyProofRefusedEvent event) {
        notifications.refused(event.userId());
    }
}
