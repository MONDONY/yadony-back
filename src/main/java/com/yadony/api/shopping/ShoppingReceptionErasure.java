package com.yadony.api.shopping;

import com.yadony.api.auth.events.UserFinalizedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * RGPD : l'adresse, le nom et le numéro de réception d'un voyageur au compte supprimé quittent ses achats en ligne.
 * <ul>
 *   <li><b>Tout de suite</b>, à la finalisation, quand personne n'en a plus besoin : adresse jamais montrée au client,
 *       ou colis livré.</li>
 *   <li><b>Sinon {@code yadony.shopping.stray-pickup-days} jours plus tard</b> (balayage quotidien) : le client a pu
 *       commander, son carton arrive à cette adresse alors que le compte n'existe plus, et l'équipe doit pouvoir l'aider
 *       à le récupérer. Même délai que pour retirer un carton orphelin.</li>
 * </ul>
 * La finalisation passe avant son commit : l'annulation des trajets, qui part au commit, réécrit toutes les colonnes d'une
 * fiche ; elle la lit alors déjà vidée. Sans condition sur {@code yadony.shopping.enabled}, comme les autres tâches des
 * achats en ligne. Cron {@code yadony.shopping.address-erasure-cron} (« - » = jamais, profils de test).
 */
@Component
public class ShoppingReceptionErasure {

    private static final Logger log = LoggerFactory.getLogger(ShoppingReceptionErasure.class);

    private final ShoppingParcelRepository parcels;
    private final ShoppingProperties properties;

    public ShoppingReceptionErasure(ShoppingParcelRepository parcels, ShoppingProperties properties) {
        this.parcels = parcels;
        this.properties = properties;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onUserFinalized(UserFinalizedEvent event) {
        erase(LocalDateTime.now(ZoneOffset.UTC));
    }

    @Scheduled(cron = "${yadony.shopping.address-erasure-cron:0 45 3 * * *}", zone = "UTC")
    @Transactional
    public void eraseDue() {
        erase(LocalDateTime.now(ZoneOffset.UTC));
    }

    /** Effacements dus à l'instant {@code now}. */
    @Transactional
    public int eraseAt(LocalDateTime now) {
        return erase(now);
    }

    private int erase(LocalDateTime now) {
        int erased = parcels.eraseReceptionOfDeletedTravelers(now.minusDays(properties.strayPickupDays()));
        if (erased > 0) {
            log.info("Shopping: adresse de réception effacée sur {} colis de comptes supprimés", erased);
        }
        return erased;
    }
}
