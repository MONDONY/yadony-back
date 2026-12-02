package com.yadony.api.disputes;

import com.yadony.api.common.AuditService;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.tracking.declaration.events.DeclarationDisputeWithdrawnEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * Une partie a retiré sa position sur une déclaration de remise ou de livraison : le litige de ce
 * type, s'il est encore {@code OPEN}, passe {@code RESOLVED} ({@code WITHDRAWN_BY_PARTY}). Un litige
 * déjà tranché par l'administration n'est jamais rouvert ni modifié : le litige est lu sous verrou de
 * ligne, puis son statut revérifié, pour qu'une décision admin concurrente ({@code /resolve},
 * {@code /parcel-decision}, qui verrouillent la même ligne) ne soit jamais écrasée.
 */
@Component
public class DeclarationDisputeWithdrawnListener {

    static final String RESOLUTION_WITHDRAWN = DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY;

    private final DisputeRepository disputeRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;

    public DeclarationDisputeWithdrawnListener(DisputeRepository disputeRepository,
                                               AuditService auditService,
                                               ApplicationEventPublisher eventPublisher) {
        this.disputeRepository = disputeRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onWithdrawn(DeclarationDisputeWithdrawnEvent event) {
        // Verrou d'abord, lecture ensuite : la transaction est neuve, la lecture rend l'état commité après toute
        // décision admin concurrente.
        if (disputeRepository.lockByBidIdAndType(event.bidId(), event.disputeType()) == 0) {
            return;
        }
        // Seul le litige encore ouvert de ce type est retiré : les litiges du même type déjà tranchés ou retirés
        // (types renouvelables, V408) restent tels quels.
        disputeRepository.findOpenByBidIdAndType(event.bidId(), event.disputeType())
                .filter(d -> DisputeTypes.STATUS_OPEN.equals(d.getStatus()))
                .ifPresent(d -> resolve(d, event));
    }

    private void resolve(DisputeEntity dispute, DeclarationDisputeWithdrawnEvent event) {
        dispute.setStatus(DisputeTypes.STATUS_RESOLVED);
        dispute.setResolutionType(RESOLUTION_WITHDRAWN);
        dispute.setResolvedAt(OffsetDateTime.now(ZoneOffset.UTC));
        disputeRepository.save(dispute);
        auditService.log("DISPUTE", dispute.getId(), "DECLARATION_DISPUTE_WITHDRAWN", event.actorId(),
                Map.of("bidId", event.bidId().toString(), "type", event.disputeType()));
        eventPublisher.publishEvent(new DisputeResolvedEvent(
                dispute.getId(), dispute.getBidId(), dispute.getSenderId(), dispute.getTravelerId(),
                RESOLUTION_WITHDRAWN, dispute.getType()));
    }
}
