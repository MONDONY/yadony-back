package com.yadony.api.shopping.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Une boutique de la vitrine Shopping. {@code categories} part en codes ({@code fashion}, {@code electronics},
 * {@code beauty}, {@code home}, {@code sport}, {@code other}) : l'app les traduit, la réponse ne dépend pas de la
 * langue. {@code deliveryDaysMin}/{@code deliveryDaysMax} : fourchette (en jours) de livraison chez le voyageur dans
 * {@code deliveryCountry}, absente quand elle n'est pas connue ; {@code slowDelivery} vrai quand la fin de fourchette
 * atteint {@code ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS} (absent sans fourchette).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ShoppingMerchantResponse(String code, String name, String startUrl, List<String> categories,
                                       Integer deliveryDaysMin, Integer deliveryDaysMax, Boolean slowDelivery,
                                       String deliveryCountry, int order) {

    /**
     * Ancien délai unique, lu par les builds jusqu'au lot 2c qui l'affichent comme délai : la fin de fourchette, valeur
     * prudente. Hors composantes du record (pas dans {@code equals}), servi au JSON seulement.
     */
    @JsonProperty("deliveryDays")
    public Integer deliveryDays() {
        return deliveryDaysMax;
    }
}
