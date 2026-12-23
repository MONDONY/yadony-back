package com.yadony.api.tracking.declaration.events;

import java.util.UUID;

/**
 * Le voyageur n'a jamais répondu à « Avez-vous livré ? » : la question et ses rappels sont partis, un délai de réponse
 * a passé, plus rien ne lui sera envoyé. Écouté par {@code admin/}, qui prévient l'équipe : sans cela, le colis
 * resterait « en route » sans que personne ne le sache.
 *
 * @param bidId      colis concerné
 * @param senderId   expéditeur
 * @param travelerId voyageur resté silencieux
 */
public record DeliveryQuestionUnansweredEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
