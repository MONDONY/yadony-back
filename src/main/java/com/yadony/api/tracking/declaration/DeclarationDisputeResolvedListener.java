package com.yadony.api.tracking.declaration;

import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Un litige de déclaration (remise ou livraison) a été tranché par l'admin sans décision sur le colis
 * ({@code /resolve}, fonds de garantie) : ses déclarations {@code CONTESTED} ou {@code DENIED} sont closes
 * ({@link HandoverDeclarationService#closeAfterDisputeResolved}). Sinon une nouvelle déclaration de livraison serait
 * refusée à vie ({@code delivery-dispute-open}) et l'avis de démenti de remise resterait affiché.
 *
 * <p>Ignorés : les litiges d'un autre type ; les résolutions de {@code /parcel-decision} (la décision a déjà clos les
 * déclarations, {@code CONFIRMED} ou {@code SUPERSEDED}, dans sa transaction) ; le retrait par une partie
 * ({@code WITHDRAWN_BY_PARTY}, la déclaration a été close par le geste qui a retiré le litige).
 */
@Component
public class DeclarationDisputeResolvedListener {

    private final HandoverDeclarationService declarations;

    public DeclarationDisputeResolvedListener(HandoverDeclarationService declarations) {
        this.declarations = declarations;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onResolved(DisputeResolvedEvent event) {
        if (event.bidId() == null || !DisputeTypes.isDeclarationType(event.disputeType())
                || closedElsewhere(event.resolution())) {
            return;
        }
        declarations.closeAfterDisputeResolved(event.bidId(), event.disputeType(), event.disputeId());
    }

    /** Résolution dont le chemin a déjà clos les déclarations (une résolution vide de {@code /resolve} n'en est pas). */
    private static boolean closedElsewhere(String resolution) {
        return resolution != null && (DisputeTypes.PARCEL_DECISION_RESOLUTIONS.contains(resolution)
                || DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY.equals(resolution));
    }
}
