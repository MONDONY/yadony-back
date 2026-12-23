package com.yadony.api.matching.dto;

/**
 * Délai d'une boutique de la vitrine Shopping, vu de {@code matching/} (port {@code ShoppingGate.shopDelays}).
 *
 * @param merchantCode    code de la vitrine, {@code other} pour un site hors vitrine (« Autre site »)
 * @param maxDays         fin de sa fourchette de livraison, en jours : seule elle compte pour la date limite
 * @param deliveryCountry pays (ISO alpha-2) où elle livre : pays de départ des trajets
 */
public record ShoppingShopDelay(String merchantCode, int maxDays, String deliveryCountry) {
}
