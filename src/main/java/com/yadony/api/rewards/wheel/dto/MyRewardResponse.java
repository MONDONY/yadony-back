package com.yadony.api.rewards.wheel.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Une récompense. {@code origin} : {@code WHEEL}, {@code WHEEL_GOLD}, {@code REFERRAL}, {@code REFERRAL_WELCOME}.
 * {@code type} : {@code FEE_CODE} ({@code feePercent}), {@code PRICE_CODE} ({@code pricePercent}),
 * {@code WALLET} ({@code amount}, {@code currency}, toujours utilisée).
 */
public record MyRewardResponse(UUID id, String origin, String type, String code, Integer feePercent,
                               Integer pricePercent, BigDecimal amount, String currency, Instant obtainedAt,
                               Instant expiresAt, Instant usedAt, Status status) {

    public enum Status { TO_USE, USED, EXPIRED }
}
