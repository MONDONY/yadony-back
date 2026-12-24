package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Le voyageur n'a ni accepté ni contre-proposé dans le délai de première réponse (24 h) : {@code notifications/} dit au
 * client, après le commit, qu'il peut choisir un autre voyageur. La discussion reste ouverte. Aucun montant ni donnée
 * personnelle.
 */
public record ShoppingReplyOverdueEvent(UUID bidId, UUID senderId, UUID announcementId) {
}
