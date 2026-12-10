package com.yadony.api.ratings;

import com.yadony.api.ratings.events.RatingRequestsCreatedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.UUID;

/** Crée les demandes d'avis quand un colis est livré (scan, déclaration confirmée ou décision admin). */
@Component
public class RatingRequestListener {

    private static final Logger log = LoggerFactory.getLogger(RatingRequestListener.class);

    private final RatingRequestService service;
    private final ApplicationEventPublisher publisher;

    public RatingRequestListener(RatingRequestService service, ApplicationEventPublisher publisher) {
        this.service = service;
        this.publisher = publisher;
    }

    /**
     * Sans transaction propre : le service ouvre la sienne (lecture du colis comprise), une seule connexion par
     * livraison au lieu de trois.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        try {
            List<RatingRequestEntity> requests;
            try {
                requests = service.recordDelivery(event.getBidId());
            } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
                // Deux colis de la même paire livrés en même temps : l'autre a créé la demande entre-temps (index
                // unique) ou tient le verrou de ligne. Le service tourne dans sa propre transaction : on la
                // rejoue, elle relit et complète.
                log.info("Demande d'avis en conflit, nouvel essai : bidId={}", event.getBidId());
                requests = service.recordDelivery(event.getBidId());
            }
            if (travelerRequestIsPending(requests, event.getTravelerId())) {
                // recordDelivery a déjà commité (transaction propre) : les écouteurs d'autres packages, qui
                // attendent le commit de celle-ci, voient les demandes. Publié une seule fois, même après rejeu.
                // Seulement si la demande du voyageur (voyageur vers expéditeur) est à donner : déjà DONE (avis
                // déjà posé pour ce trajet) ou en pause pour litige, l'inviter à noter serait du bruit.
                publisher.publishEvent(new RatingRequestsCreatedEvent(event.getBidId(), event.getSenderId(),
                        event.getTravelerId(), event.isConfirmedByTraveler()));
            }
        } catch (Exception e) {
            // Jamais propagé : la livraison est déjà commitée. Le rattrapage des demandes perdues revient à
            // l'ordonnanceur du cycle de vie (RatingLifecycleScheduler).
            log.error("Demande d'avis non créée, bidId={}", event.getBidId(), e);
        }
    }

    private static boolean travelerRequestIsPending(List<RatingRequestEntity> requests, UUID travelerId) {
        return requests.stream().anyMatch(r -> travelerId.equals(r.getRaterId())
                && r.getStatus() == RatingRequestStatus.PENDING && !r.isOnHold());
    }
}
