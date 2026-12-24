package com.yadony.api.admin;

import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Problème signalé par le voyageur à la réception d'un achat en ligne ({@link ShoppingProblemReportedEvent}) : alerte
 * administrateur {@code SHOPPING_PROBLEM_<colis>} (WARN, Telegram compris), une ouverte par colis, après le commit. L'app
 * et l'assistant disent au voyageur que l'équipe est prévenue : c'est ici qu'elle l'est. Une réception conforme ensuite
 * ({@link ShoppingParcelReceivedEvent}) ferme l'alerte ; un colis refusé ou annulé aussi, l'alerte « carton à rendre »
 * ({@link ShoppingStrayArrivalAlertListener}) prenant le relais. Identifiants et motif codé seulement : ni commentaire, ni adresse,
 * ni nom. Ne lève jamais : une panne d'alerte ne doit pas défaire la réception déjà commitée.
 */
@Component
public class ShoppingProblemAlertListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingProblemAlertListener.class);

    /** Préfixe (17) + UUID du colis (36) = 53, sous la limite de 60 de {@code admin_alerts.type}. */
    public static final String ALERT_PREFIX = AdminAlertService.PREFIXE_PROBLEME_ACHAT;

    private static final Map<String, String> REASONS = Map.of(
            "FORBIDDEN_CONTENT", "contenu interdit",
            "MISSING_OR_DIFFERENT", "article manquant ou différent",
            "DAMAGED", "article abîmé");

    private final AdminAlertEscalator alerts;

    public ShoppingProblemAlertListener(AdminAlertEscalator alerts) {
        this.alerts = alerts;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onProblem(ShoppingProblemReportedEvent event) {
        try {
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("bidId", event.bidId().toString());
            context.put("senderId", String.valueOf(event.senderId()));
            context.put("travelerId", String.valueOf(event.travelerId()));
            context.put("reason", String.valueOf(event.reason()));
            alerts.raiseOnce(ALERT_PREFIX + event.bidId(), "WARN",
                    "Colis achat en ligne " + event.bidId() + " : le voyageur signale un problème à la réception ("
                            + REASONS.getOrDefault(String.valueOf(event.reason()), "autre motif")
                            + "). Motif, mot et photos dans l'onglet Achat en ligne de la fiche.",
                    context);
        } catch (RuntimeException e) {
            log.error("Alerte {}{} non levée", ALERT_PREFIX, event.bidId(), e);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReceived(ShoppingParcelReceivedEvent event) {
        closeAlert(event.bidId());
    }

    /** Colis terminé avec l'achat chez le voyageur (refus, annulation, report échu) : une seule alerte reste à traiter. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStrayArrival(ShoppingStrayArrivalEvent event) {
        closeAlert(event.bidId());
    }

    private void closeAlert(UUID bidId) {
        try {
            alerts.resolveOpen(ALERT_PREFIX + bidId);
        } catch (RuntimeException e) {
            log.error("Alerte {}{} non fermée", ALERT_PREFIX, bidId, e);
        }
    }
}
