package com.yadony.api.ratings;

import com.yadony.api.matching.BidRepository;
import com.yadony.api.ratings.events.RatingRequestsCreatedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Crée les demandes d'avis quand un colis est livré (scan, déclaration confirmée ou décision admin). */
@Component
public class RatingRequestListener {

    private static final Logger log = LoggerFactory.getLogger(RatingRequestListener.class);

    private final RatingRequestService service;
    private final BidRepository bidRepository;
    private final ApplicationEventPublisher publisher;

    public RatingRequestListener(RatingRequestService service, BidRepository bidRepository,
                                 ApplicationEventPublisher publisher) {
        this.service = service;
        this.bidRepository = bidRepository;
        this.publisher = publisher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        var bid = bidRepository.findById(event.getBidId()).orElse(null);
        if (bid == null) {
            return;
        }
        // DeliveredAtListener écoute le même événement, sans ordre garanti : sa date peut ne pas être posée.
        LocalDateTime deliveredAt = bid.getDeliveredAt() != null
                ? bid.getDeliveredAt() : LocalDateTime.now(ZoneOffset.UTC);
        try {
            List<RatingRequestEntity> requests;
            try {
                requests = service.recordDelivery(event.getBidId(), deliveredAt);
            } catch (DataIntegrityViolationException | PessimisticLockingFailureException e) {
                // Deux colis de la même paire livrés en même temps : l'autre a créé la demande entre-temps (index
                // unique) ou tient le verrou de ligne. Le service tourne dans sa propre transaction : on la
                // rejoue, elle relit et complète.
                log.info("Demande d'avis en conflit, nouvel essai : bidId={}", event.getBidId());
                requests = service.recordDelivery(event.getBidId(), deliveredAt);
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
