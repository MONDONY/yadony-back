package com.yadony.api.ratings;

import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * Un litige ouvert met en attente ({@code onHold}) les demandes d'avis qui couvrent le colis, dans les deux sens :
 * rien ne se publie tant qu'il dure. À sa résolution, les demandes sont libérées s'il ne reste aucun autre litige
 * ouvert sur un colis de la demande, puis la publication est retentée. Un litige ouvert avant la livraison est géré
 * à la naissance de la demande ({@link RatingRequestService}).
 *
 * <p>Jamais propagé : le litige est déjà commité, un échec est seulement journalisé.
 */
@Component
public class RatingDisputeListener {

    private static final Logger log = LoggerFactory.getLogger(RatingDisputeListener.class);
    private static final String STATUS_RESOLVED = "RESOLVED";

    private final RatingRequestRepository requestRepository;
    private final DisputeRepository disputeRepository;
    private final RatingPublicationService publicationService;

    public RatingDisputeListener(RatingRequestRepository requestRepository, DisputeRepository disputeRepository,
                                 RatingPublicationService publicationService) {
        this.requestRepository = requestRepository;
        this.disputeRepository = disputeRepository;
        this.publicationService = publicationService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDisputeOpened(DisputeOpenedEvent event) {
        try {
            List<RatingRequestEntity> requests = requestRepository.findAllByBidId(event.getBidId());
            if (requests.isEmpty()) {
                return;
            }
            requests.forEach(r -> r.setOnHold(true));
            requestRepository.saveAll(requests);
        } catch (Exception e) {
            log.error("Demandes d'avis non suspendues, bidId={}", event.getBidId(), e);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDisputeResolved(DisputeResolvedEvent event) {
        try {
            if (event.bidId() == null) {
                return;
            }
            List<RatingRequestEntity> released = requestRepository.findAllByBidId(event.bidId()).stream()
                    .filter(r -> r.getBidIds().stream().noneMatch(this::hasOpenDispute))
                    .toList();
            if (released.isEmpty()) {
                return;
            }
            released.forEach(r -> r.setOnHold(false));
            requestRepository.saveAll(released);
            released.forEach(publicationService::tryPublish);
        } catch (Exception e) {
            log.error("Demandes d'avis non libérées, bidId={}", event.bidId(), e);
        }
    }

    private boolean hasOpenDispute(java.util.UUID bidId) {
        return disputeRepository.existsByBidIdAndStatusNot(bidId, STATUS_RESOLVED);
    }
}
