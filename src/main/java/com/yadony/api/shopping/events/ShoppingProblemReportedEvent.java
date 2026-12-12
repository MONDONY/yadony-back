package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Le voyageur signale un problème à la réception de l'achat (contenu interdit, article manquant ou différent, abîmé,
 * autre). Le colis reste accepté. {@code reason} est le code du motif, sans le commentaire libre.
 * {@code notifications/} prévient l'expéditeur après le commit.
 */
public record ShoppingProblemReportedEvent(UUID bidId, UUID senderId, UUID travelerId, String reason) {
}
