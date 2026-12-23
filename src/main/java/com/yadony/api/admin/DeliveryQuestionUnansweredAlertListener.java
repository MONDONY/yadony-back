package com.yadony.api.admin;

import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.tracking.declaration.events.DeliveryQuestionUnansweredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;

/**
 * Voyageur resté muet à « Avez-vous livré ? » ({@link DeliveryQuestionUnansweredEvent}) : alerte administrateur
 * {@code DELIVERY_UNANSWERED_<colis>}, une ouverte par colis, après le commit. Affichée en avertissement dans l'admin
 * (quelqu'un est à appeler), sans bruit dans Sentry. Identifiants seuls, aucune donnée personnelle. Ne lève jamais :
 * une panne d'alerte ne doit pas défaire l'arrêt des relances.
 */
@Component
public class DeliveryQuestionUnansweredAlertListener {

    private static final Logger log = LoggerFactory.getLogger(DeliveryQuestionUnansweredAlertListener.class);

    /** Préfixe (20) + UUID du colis (36) = 56, sous la limite de 60 de {@code admin_alerts.type}. */
    static final String ALERT_PREFIX = AdminAlertService.PREFIXE_LIVRAISON_SANS_REPONSE;

    private final AdminAlertEscalator alerts;

    public DeliveryQuestionUnansweredAlertListener(AdminAlertEscalator alerts) {
        this.alerts = alerts;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUnanswered(DeliveryQuestionUnansweredEvent event) {
        try {
            alerts.raiseOnce(ALERT_PREFIX + event.bidId(), "WARN",
                    "Colis " + event.bidId() + " : le jour d'arrivée est passé et le voyageur n'a jamais répondu à "
                            + "« Avez-vous livré ce colis ? », malgré plusieurs rappels. Plus aucune relance ne partira : "
                            + "à appeler, lui et l'expéditeur.",
                    Map.of("bidId", String.valueOf(event.bidId()), "senderId", String.valueOf(event.senderId()),
                            "travelerId", String.valueOf(event.travelerId())));
        } catch (RuntimeException e) {
            log.error("Alerte {}{} non levée", ALERT_PREFIX, event.bidId(), e);
        }
    }
}
