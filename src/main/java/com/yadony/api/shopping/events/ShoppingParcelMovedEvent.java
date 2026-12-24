package com.yadony.api.shopping.events;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Un achat resté à quai partira avec un autre voyage du même voyageur, {@code announcementId}, le {@code departureDate}.
 * {@code notifications/} prévient le client après le commit. Aucun montant ni donnée personnelle.
 */
public record ShoppingParcelMovedEvent(UUID bidId, UUID senderId, UUID travelerId, UUID announcementId,
                                       LocalDate departureDate) {
}
