package com.yadony.api.referral;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("FeeDiscountEquivalent : remise sur les frais exprimée en pourcentage du prix")
class FeeDiscountEquivalentTest {

    private static final BigDecimal FIVE_PERCENT = new BigDecimal("0.05");

    @Test
    @DisplayName("80 % des frais à 5 % de taux : 3 % du prix (arrondi vers le bas)")
    void eightyPercentOfFees() {
        assertThat(FeeDiscountEquivalent.pricePercent(80, FIVE_PERCENT)).isEqualTo(3);
    }

    @Test
    @DisplayName("100 % des frais à 5 % de taux : 4 % du prix (4,76 arrondi vers le bas)")
    void allFees() {
        assertThat(FeeDiscountEquivalent.pricePercent(100, FIVE_PERCENT)).isEqualTo(4);
    }

    @Test
    @DisplayName("20 % des frais à 5 % de taux : au moins 1 % (0,95 remonté à 1)")
    void atLeastOne() {
        assertThat(FeeDiscountEquivalent.pricePercent(20, FIVE_PERCENT)).isEqualTo(1);
    }

    @Test
    @DisplayName("un taux nul reste à 1 % (jamais 0 affiché)")
    void zeroRateStillOne() {
        assertThat(FeeDiscountEquivalent.pricePercent(100, BigDecimal.ZERO)).isEqualTo(1);
    }

    @Test
    @DisplayName("un taux plus haut donne un équivalent plus haut : 100 % des frais à 12 % = 10 %")
    void higherRate() {
        assertThat(FeeDiscountEquivalent.pricePercent(100, new BigDecimal("0.12"))).isEqualTo(10);
    }
}
