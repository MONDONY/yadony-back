package com.yadony.api.referral;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Une remise sur les frais Yadony, dite en « % du prix » pour les versions de l'app qui n'affichent
 * que ce sens-là ({@code rewardDiscountPercent}, {@code DiscountCode.percent}).
 *
 * <p>Le prix payé vaut {@code net × (1 + taux)}, les frais {@code net × taux} : offrir {@code f} % des frais
 * retire {@code f × taux / (1 + taux)} du prix. Arrondi vers le bas (on ne promet jamais plus que la
 * réalité), au moins 1 (un 0 % affiché serait faux et incompréhensible). Indicatif : avec une grille de
 * frais, le taux global n'est qu'un plancher.
 */
final class FeeDiscountEquivalent {

    private FeeDiscountEquivalent() {
    }

    static int pricePercent(int feePercent, BigDecimal globalRate) {
        BigDecimal equivalent = BigDecimal.valueOf(feePercent).multiply(globalRate)
                .divide(BigDecimal.ONE.add(globalRate), 0, RoundingMode.DOWN);
        return Math.max(1, equivalent.intValue());
    }
}
