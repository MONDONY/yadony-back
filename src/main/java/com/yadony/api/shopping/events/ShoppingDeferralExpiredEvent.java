package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Un achat reporté depuis plus de {@code deferralMaxDays} jours vient d'être annulé par le système, avec remboursement
 * intégral de l'expéditeur. {@code notifications/} prévient les deux après le commit. Aucun montant ni donnée
 * personnelle.
 */
public record ShoppingDeferralExpiredEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
