package com.yadony.api.shopping.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Une boutique de la vitrine Shopping. {@code categories} part en codes ({@code fashion}, {@code electronics},
 * {@code beauty}, {@code home}, {@code sport}, {@code other}) : l'app les traduit, la réponse ne dépend pas de la
 * langue. {@code deliveryDays} est un délai indicatif, absent quand il n'est pas connu.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ShoppingMerchantResponse(String code, String name, String startUrl, List<String> categories,
                                       Integer deliveryDays, int order) {
}
