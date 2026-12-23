package com.yadony.api.rewards.wheel.dto;

import java.math.BigDecimal;
import java.util.List;

/** Règles affichées dans l'app. {@code cooldownMinutes} absent pour la roue en or ; {@code NONE} en dernier. */
public record WheelRulesResponse(int chances, Integer cooldownMinutes, int monthlyWinCap, int minAge,
                                 Integer codeValidityDays, int chancesExpiryDays, Money minimumFee, List<Odd> odds) {

    public record Money(BigDecimal amount, String currency) {
    }

    public record Odd(String type, Integer percent, BigDecimal amount, String currency, int probabilityBp) {
    }
}
