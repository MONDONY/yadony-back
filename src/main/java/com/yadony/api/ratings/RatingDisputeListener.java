package com.yadony.api.ratings;

import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Un litige ouvert met en attente ({@code onHold}) les demandes d'avis qui couvrent le colis, dans les deux sens :
 * rien ne se publie tant qu'il dure. À sa résolution, les demandes sont libérées s'il ne reste aucun autre litige
 * ouvert sur un colis de la demande, puis la publication est retentée. Un litige ouvert avant la livraison est géré
 * à la naissance de la demande ({@link RatingRequestService}).
 *
 * <p>Jamais propagé : le litige est déjà commité, un échec est seulement journalisé. Les transactions sont ouvertes à
 * la main (chacune {@code REQUIRES_NEW}) pour que leur commit soit lui aussi dans le {@code try} : la levée de
 * {@code onHold} est commitée seule, puis chaque publication a sa propre transaction (un échec n'annule ni la levée
 * ni les autres publications, et la publication d'une demande voit le miroir déjà libéré).
 */
@Component
public class RatingDisputeListener {

    private static final Logger log = LoggerFactory.getLogger(RatingDisputeListener.class);

    private final RatingRequestRepository requestRepository;
    private final DisputeRepository disputeRepository;
    private final RatingPublicationService publicationService;
    private final TransactionTemplate tx;

    public RatingDisputeListener(RatingRequestRepository requestRepository, DisputeRepository disputeRepository,
                                 RatingPublicationService publicationService,
                                 PlatformTransactionManager transactionManager) {
        this.requestRepository = requestRepository;
        this.disputeRepository = disputeRepository;
        this.publicationService = publicationService;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDisputeOpened(DisputeOpenedEvent event) {
        try {
            tx.executeWithoutResult(status -> {
                List<RatingRequestEntity> requests = requestRepository.findAllByBidId(event.getBidId());
                if (requests.isEmpty()) {
                    return;
                }
                requests.forEach(r -> r.setOnHold(true));
                requestRepository.saveAll(requests);
            });
        } catch (Exception e) {
            log.error("Demandes d'avis non suspendues, bidId={}", event.getBidId(), e);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDisputeResolved(DisputeResolvedEvent event) {
        if (event.bidId() == null) {
            return;
        }
        List<UUID> releasedIds;
        try {
            releasedIds = tx.execute(status -> release(event.bidId()));
        } catch (Exception e) {
            log.error("Demandes d'avis non libérées, bidId={}", event.bidId(), e);
            return;
        }
        if (releasedIds == null) {
            return;
        }
        for (UUID requestId : releasedIds) {
            try {
                tx.executeWithoutResult(status -> requestRepository.findById(requestId)
                        .ifPresent(publicationService::tryPublish));
            } catch (Exception e) {
                log.error("Publication de l'avis non tentée après litige, requestId={}", requestId, e);
            }
        }
    }

    /** Lève {@code onHold} des demandes du colis sans autre litige ouvert ; renvoie leurs identifiants. */
    private List<UUID> release(UUID bidId) {
        List<RatingRequestEntity> released = requestRepository.findAllByBidId(bidId).stream()
                .filter(r -> r.getBidIds().stream().noneMatch(this::hasOpenDispute))
                .toList();
        if (released.isEmpty()) {
            return List.of();
        }
        released.forEach(r -> r.setOnHold(false));
        requestRepository.saveAll(released);
        return released.stream().map(RatingRequestEntity::getId).toList();
    }

    private boolean hasOpenDispute(UUID bidId) {
        return disputeRepository.existsByBidIdAndStatusNot(bidId, DisputeTypes.STATUS_RESOLVED);
    }
}
