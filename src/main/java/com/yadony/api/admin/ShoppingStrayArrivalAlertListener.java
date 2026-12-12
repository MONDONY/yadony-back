package com.yadony.api.admin;

import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import com.yadony.api.common.stripe.AdminAlertService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Achat en ligne resté ou arrivé chez le voyageur alors que le colis est annulé, refusé ou échu ({@link
 * ShoppingStrayArrivalEvent}) : alerte administrateur {@code SHOPPING_STRAY_<colis>} (WARN, Telegram compris), une
 * ouverte par colis, après le commit. L'objet est à rendre à l'expéditeur : l'équipe suit le retrait dans le délai
 * {@code yadony.shopping.stray-pickup-days}. Aucun argent ne bouge, aucune donnée personnelle dans l'alerte (identifiants
 * seuls). Ne lève jamais : une panne d'alerte ne doit pas défaire la déclaration déjà commitée.
 */
@Component
public class ShoppingStrayArrivalAlertListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingStrayArrivalAlertListener.class);

    /** Préfixe (15) + UUID du colis (36) = 51, sous la limite de 60 de {@code admin_alerts.type}. */
    public static final String ALERT_PREFIX = AdminAlertService.PREFIXE_CARTON_ORPHELIN;

    private final AdminAlertEscalator alerts;

    public ShoppingStrayArrivalAlertListener(AdminAlertEscalator alerts) {
        this.alerts = alerts;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStrayArrival(ShoppingStrayArrivalEvent event) {
        try {
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("bidId", event.bidId().toString());
            context.put("senderId", String.valueOf(event.senderId()));
            context.put("travelerId", String.valueOf(event.travelerId()));
            alerts.raiseOnce(ALERT_PREFIX + event.bidId(), "WARN",
                    "Colis achat en ligne " + event.bidId() + " : l'achat est chez le voyageur alors que le colis "
                            + "ne partira plus (annulé, refusé ou échu). L'objet est à rendre à l'expéditeur dans le "
                            + "délai de retrait : à suivre avec les deux.",
                    context);
        } catch (RuntimeException e) {
            log.error("Alerte {}{} non levée", ALERT_PREFIX, event.bidId(), e);
        }
    }
}
