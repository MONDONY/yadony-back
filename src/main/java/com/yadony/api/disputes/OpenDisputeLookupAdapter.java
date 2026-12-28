package com.yadony.api.disputes;

import com.yadony.api.notifications.OpenDisputeLookup;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Litiges ouverts d'un colis, pour ne prévenir les parties qu'une fois ({@link OpenDisputeLookup}). */
@Component
public class OpenDisputeLookupAdapter implements OpenDisputeLookup {

    private final DisputeRepository disputeRepository;

    public OpenDisputeLookupAdapter(DisputeRepository disputeRepository) {
        this.disputeRepository = disputeRepository;
    }

    @Override
    public boolean hasEarlierOpenDispute(UUID bidId, String disputeType) {
        List<DisputeEntity> open = openOn(bidId);
        // Le litige annoncé peut ne pas être encore enregistré (il l'est après commit) : tout autre litige est alors
        // plus ancien. Sinon l'ordre de création tranche, pour que deux litiges simultanés laissent un message.
        Optional<DisputeEntity> announced = open.stream().filter(d -> d.getType() != null
                && d.getType().equals(disputeType)).findFirst();
        return open.stream()
                .filter(d -> d.getType() == null || !d.getType().equals(disputeType))
                .anyMatch(d -> announced.isEmpty() || d.getCreatedAt().isBefore(announced.get().getCreatedAt()));
    }

    @Override
    public boolean hasOtherOpenDispute(UUID bidId, UUID disputeId) {
        return openOn(bidId).stream().anyMatch(d -> !d.getId().equals(disputeId));
    }

    private List<DisputeEntity> openOn(UUID bidId) {
        return bidId == null ? List.of() : disputeRepository.findByBidIdIn(List.of(bidId)).stream()
                .filter(d -> !DisputeTypes.STATUS_RESOLVED.equals(d.getStatus()))
                .toList();
    }
}
