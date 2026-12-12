package com.yadony.api.shopping;

import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Fin d'un colis, quel que soit le chemin, vue depuis {@code shopping/} : annulation à l'unité (expéditeur, voyageur,
 * équipe, système, suppression de compte) et refus d'une demande ({@link BidRejectedEvent}), refus du colis
 * ({@link ParcelRefusedEvent}), annulation du trajet ou après remise, par colis ({@link TripCancelledEvent}), expiration
 * au départ ({@link BidExpiredOnDepartureEvent}), livraison ({@link DeliveryConfirmedEvent}). Pour un achat en ligne,
 * {@link ShoppingParcelClosure#closeIfEnded} clôt la fiche et signale le carton resté chez le voyageur.
 *
 * <p>Après le commit : une annulation défaite ne clôt rien. Un colis ordinaire n'a pas de fiche : une seule lecture,
 * sans verrou ni transaction neuve. Une transaction neuve par colis ; l'échec d'un colis est journalisé (identifiant et
 * type d'erreur seuls) sans gêner les autres ni la fin déjà commitée. Sans condition sur le drapeau
 * {@code yadony.shopping.enabled} : un achat déjà accepté se clôt drapeau éteint. L'échéance du report pose le carton
 * dans sa propre transaction ; ce passage le trouve déjà signalé et ne double pas l'alerte.
 */
@Component
public class ShoppingBidClosedListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingBidClosedListener.class);

    private final ShoppingParcelRepository parcels;
    private final ShoppingParcelClosure closure;

    public ShoppingBidClosedListener(ShoppingParcelRepository parcels, ShoppingParcelClosure closure) {
        this.parcels = parcels;
        this.closure = closure;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidRejected(BidRejectedEvent event) {
        close(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onParcelRefused(ParcelRefusedEvent event) {
        close(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTripCancelled(TripCancelledEvent event) {
        if (event.getAffectedBidIds() != null) {
            event.getAffectedBidIds().forEach(this::close);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onExpiredOnDeparture(BidExpiredOnDepartureEvent event) {
        close(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDelivered(DeliveryConfirmedEvent event) {
        close(event.getBidId());
    }

    private void close(UUID bidId) {
        if (bidId == null) {
            return;
        }
        try {
            if (parcels.existsByBidId(bidId)) {
                closure.closeIfEnded(bidId);
            }
        } catch (RuntimeException e) {
            // Jamais le message de l'exception : une violation de contrainte cite la ligne (adresse, nom).
            log.error("Shopping: clôture de la fiche du colis {} impossible ({})", bidId, e.getClass().getSimpleName());
        }
    }
}
