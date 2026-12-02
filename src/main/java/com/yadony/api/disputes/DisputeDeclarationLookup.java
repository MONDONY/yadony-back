package com.yadony.api.disputes;

import com.yadony.api.tracking.declaration.DeclarationDisputeLookup;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.UUID;

/**
 * Réponse de {@code disputes/} à {@link DeclarationDisputeLookup} : un litige de ces types résolu sur ce colis par une
 * décision de l'admin, pas par le retrait d'une partie ({@link DisputeTypes#RESOLUTION_WITHDRAWN_BY_PARTY}).
 */
@Component
public class DisputeDeclarationLookup implements DeclarationDisputeLookup {

    private final DisputeRepository disputeRepository;

    public DisputeDeclarationLookup(DisputeRepository disputeRepository) {
        this.disputeRepository = disputeRepository;
    }

    @Override
    public boolean hasAdminDecidedDispute(UUID bidId, Collection<String> types) {
        if (bidId == null || types == null || types.isEmpty()) {
            return false;
        }
        return disputeRepository.existsDecidedByAdmin(bidId, types, DisputeTypes.RESOLUTION_WITHDRAWN_BY_PARTY);
    }
}
