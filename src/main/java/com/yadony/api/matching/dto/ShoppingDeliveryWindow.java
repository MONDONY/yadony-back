package com.yadony.api.matching.dto;

import java.time.LocalDate;

/**
 * Fenêtre de livraison d'une commande en ligne chez le voyageur, calculée par {@code shopping/} (port
 * {@code ShoppingGate.deliveryWindow}) : la boutique la plus lente fixe tout.
 *
 * @param min                 début de fourchette (aujourd'hui + plus grand minimum), affiché seulement (« min à max
 *                            jours »)
 * @param max                 fin de fourchette (aujourd'hui + plus grand maximum) : date par défaut, et plus tôt
 *                            acceptée pour toutes les boutiques (lot 4)
 * @param slow                une boutique au moins livre lentement (fin de fourchette ≥ 15 jours) : affichage
 *                            seulement (pastille « Livraison lente »)
 * @param deliveryCountry     pays (ISO alpha-2) où livre la boutique la plus lente : pays de départ des trajets
 * @param slowestMerchantCode code de la boutique la plus lente, nul quand c'est un site hors vitrine (« Autre site »)
 */
public record ShoppingDeliveryWindow(LocalDate min, LocalDate max, boolean slow, String deliveryCountry,
                                     String slowestMerchantCode) {
}
