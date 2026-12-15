package com.yadony.api.matching.dto;

import java.time.LocalDate;

/**
 * Fenêtre de livraison d'une commande en ligne chez le voyageur, calculée par {@code shopping/} (port
 * {@code ShoppingGate.deliveryWindow}) : la boutique la plus lente fixe tout.
 *
 * @param min                 plancher : aucune date de livraison avant (aujourd'hui + plus grand minimum)
 * @param max                 fin de fourchette (aujourd'hui + plus grand maximum) : date par défaut, et date imposée si
 *                            {@code slow}
 * @param slow                une boutique au moins livre lentement (fin de fourchette ≥ 15 jours) : date figée à
 *                            {@code max}
 * @param deliveryCountry     pays (ISO alpha-2) où livre la boutique la plus lente : pays de départ des trajets
 * @param slowestMerchantCode code de la boutique la plus lente, nul quand c'est un site hors vitrine (« Autre site »)
 */
public record ShoppingDeliveryWindow(LocalDate min, LocalDate max, boolean slow, String deliveryCountry,
                                     String slowestMerchantCode) {
}
