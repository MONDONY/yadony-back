package com.yadony.api.referral.events;

import com.yadony.api.promo.PromoDiscountKind;

import java.util.UUID;

/**
 * Publié quand un filleul saisit un code de parrainage et reçoit son code promo de bienvenue.
 * Les écouteurs (notification au filleul) s'exécutent après la validation de la transaction.
 *
 * @param refereeUserId     le filleul, propriétaire du code promo.
 * @param referrerUserId    le parrain.
 * @param referrerFirstName prénom du parrain (jamais le nom ni le téléphone), peut être null.
 * @param promoCode         code promo de bienvenue créé.
 * @param discountKind     sens de la remise du code (prix ou frais Yadony), pour que le texte dise la vérité.
 * @param discountPercent  remise du code en pourcent (5 = 5 %).
 */
public record ReferralWelcomeCodeCreatedEvent(UUID refereeUserId, UUID referrerUserId,
                                              String referrerFirstName, String promoCode,
                                              PromoDiscountKind discountKind, int discountPercent) {
}
