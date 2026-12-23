package com.yadony.api.rewards.wheel.dto;

import java.math.BigDecimal;

/** Une case ou un lot : {@code NONE}, {@code FEE_CODE} ({@code percent}) ou {@code WALLET} ({@code amount}, {@code currency}). */
public record WheelPrizeResponse(String type, Integer percent, BigDecimal amount, String currency) {

    public static final String NONE = "NONE";
}
