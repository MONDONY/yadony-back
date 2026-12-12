package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Rappel avant le départ : le voyageur n'a pas encore confirmé la réception de l'achat d'un colis achat en ligne
 * accepté. {@code daysBefore} vaut 2 (départ dans moins de 48 h) ou 1 (départ dans moins de 24 h). {@code notifications/}
 * prévient l'expéditeur et le voyageur après le commit. Aucun montant ni donnée personnelle.
 */
public record ShoppingReminderEvent(UUID bidId, UUID senderId, UUID travelerId, UUID announcementId, int daysBefore) {
}
