package com.yadony.api.shopping;

import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.UUID;

/**
 * Départ du trajet ({@link AnnouncementInProgressEvent}, publié quand le trajet passe {@code IN_PROGRESS}, à l'heure
 * ou en avance) : un colis achat en ligne accepté que le voyageur n'a pas encore reçu est <b>reporté</b>. Il reste
 * {@code ACCEPTED} (ni expiré, ni annulé, ni absent) et s'annule sans frais ; les tâches automatiques l'ignorent. Le
 * report lui-même est écrit par {@link ShoppingDeferralService}, qui sert aussi au rattrapage horaire
 * ({@link ShoppingDeferralCatchUpJob}) : un colis que ce listener a raté (échec, arrêt entre le commit du départ et
 * lui) est repris à l'heure suivante.
 *
 * <p>Un colis par transaction ({@code REQUIRES_NEW}, dans le service) : l'échec d'un colis n'empêche ni les autres ni
 * le départ déjà validé. Les demandes pas encore conclues ({@code PENDING}, {@code PAYMENT_ESCROWED},
 * {@code NEGOTIATING}, {@code AWAITING_PAYMENT}) gardent la règle d'expiration au départ. Sans condition sur le
 * drapeau {@code yadony.shopping.enabled} : un achat déjà accepté doit être reporté même si le drapeau est éteint
 * ensuite.
 */
@Component
public class ShoppingDepartureListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingDepartureListener.class);

    private final BidRepository bids;
    private final ShoppingDeferralService deferral;

    public ShoppingDepartureListener(BidRepository bids, ShoppingDeferralService deferral) {
        this.bids = bids;
        this.deferral = deferral;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTripDeparted(AnnouncementInProgressEvent event) {
        List<UUID> accepted = bids.findAcceptedShoppingBidIds(event.getAnnouncementId());
        for (UUID bidId : accepted) {
            try {
                deferral.deferIfNeeded(bidId, event.getAnnouncementId());
            } catch (RuntimeException e) {
                // Jamais d'exception vers le départ déjà validé : les autres colis sont reportés, celui-ci le sera
                // par le rattrapage horaire. Identifiants et type d'erreur seuls : le message d'une violation de
                // contrainte cite la ligne entière (adresse, nom).
                log.error("Shopping: report du colis {} au départ du trajet {} impossible ({})", bidId,
                        event.getAnnouncementId(), e.getClass().getSimpleName());
            }
        }
    }
}
