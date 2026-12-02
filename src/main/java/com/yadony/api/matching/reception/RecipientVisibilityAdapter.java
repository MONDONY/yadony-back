package com.yadony.api.matching.reception;

import com.yadony.api.tracking.declaration.RecipientVisibilityPort;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Réponse de {@code matching/reception/} à {@link RecipientVisibilityPort} : même règle que la fiche du colis
 * ({@code BidResponse.recipientDeclined}), un lien actif refusé ou retiré masque le destinataire au voyageur. Une
 * requête {@code IN (...)} pour tout le lot.
 */
@Component
public class RecipientVisibilityAdapter implements RecipientVisibilityPort {

    private final BidRecipientLinkRepository links;

    public RecipientVisibilityAdapter(BidRecipientLinkRepository links) {
        this.links = links;
    }

    @Override
    public Set<UUID> hiddenFromTraveler(Collection<UUID> bidIds) {
        if (bidIds == null || bidIds.isEmpty()) {
            return Set.of();
        }
        return links.findByBidIdIn(Set.copyOf(bidIds)).stream()
                .filter(link -> link.getStatus().hidesRecipientFromTraveler())
                .map(BidRecipientLinkEntity::getBidId)
                .collect(Collectors.toUnmodifiableSet());
    }
}
