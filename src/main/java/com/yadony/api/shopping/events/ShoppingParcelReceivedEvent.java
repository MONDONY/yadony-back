package com.yadony.api.shopping.events;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Le voyageur a reçu l'achat chez lui, conforme (remis au transport, ou reçu après report ou départ). {@code weightKg}
 * est le poids réel pesé, {@code agreedWeightKg} celui sur lequel le prix a été convenu : l'écart éventuel se règle
 * ailleurs. {@code notifications/} prévient l'expéditeur après le commit.
 */
public record ShoppingParcelReceivedEvent(UUID bidId, UUID senderId, UUID travelerId, BigDecimal weightKg,
                                          BigDecimal agreedWeightKg) {
}
