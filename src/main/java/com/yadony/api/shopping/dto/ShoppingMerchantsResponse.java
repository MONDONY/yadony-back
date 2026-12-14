package com.yadony.api.shopping.dto;

import java.util.List;

/** Corps de {@code GET /config/shopping-merchants}. */
public record ShoppingMerchantsResponse(List<ShoppingMerchantResponse> merchants) {
}
