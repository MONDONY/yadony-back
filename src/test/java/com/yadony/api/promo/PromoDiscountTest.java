package com.yadony.api.promo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PromoDiscount : taux de commission après remise")
class PromoDiscountTest {

    @Test
    @DisplayName("COMMISSION_PERCENT : base x (1 - valeur)")
    void commissionPercent_scalesBaseRate() {
        assertThat(PromoDiscount.commissionPercent(new BigDecimal("0.80")).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0.010");
    }

    @Test
    @DisplayName("COMMISSION_PERCENT à 100 % : taux nul")
    void commissionPercent_fullDiscount_isZero() {
        assertThat(PromoDiscount.commissionPercent(BigDecimal.ONE).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("COMMISSION_PERCENT : une valeur au-dessus de 1 plafonne à 0, jamais négatif")
    void commissionPercent_valueAboveOne_clampsToZero() {
        assertThat(PromoDiscount.commissionPercent(new BigDecimal("1.5")).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("COMMISSION_PERCENT : réduction arrondie HALF_UP à 6 décimales")
    void commissionPercent_roundsHalfUpAtSixDecimals() {
        // 0.0725 x 0.333 = 0.0241425 -> 0.024143 (HALF_UP) ; taux = 0.0725 - 0.024143 = 0.048357
        assertThat(PromoDiscount.commissionPercent(new BigDecimal("0.333")).applyTo(new BigDecimal("0.0725")))
                .isEqualByComparingTo("0.048357");
    }

    @Test
    @DisplayName("PRICE_PERCENT : base - valeur x (1 + base), arrondi au millième, plancher 0")
    void pricePercent_clampsAtZero() {
        assertThat(PromoDiscount.pricePercent(new BigDecimal("0.05")).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0");
        assertThat(PromoDiscount.pricePercent(new BigDecimal("0.02")).applyTo(new BigDecimal("0.10")))
                .isEqualByComparingTo("0.078");
    }

    @Test
    @DisplayName("COMMISSION_POINTS : base - valeur, plancher 0")
    void points_subtractsAndClamps() {
        assertThat(PromoDiscount.points(new BigDecimal("0.02")).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0.03");
        assertThat(PromoDiscount.points(new BigDecimal("0.20")).applyTo(new BigDecimal("0.05")))
                .isEqualByComparingTo("0");
    }
}
