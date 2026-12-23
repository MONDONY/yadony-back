package com.yadony.api.rewards;

import java.math.BigDecimal;

/**
 * Ce que les récompenses ont coûté sur un mois, en euros, parrainage et roue réunis.
 *
 * @param walletGranted soldes offerts, à leur valeur faciale
 * @param waivedFees    frais Yadony abandonnés par les codes utilisés et non rendus
 * @param complete      faux si le calcul d'un colis a échoué (taux de change absent) : la dépense réelle est plus haute
 */
public record RewardSpending(BigDecimal walletGranted, BigDecimal waivedFees, boolean complete) {

    public BigDecimal total() {
        return walletGranted.add(waivedFees);
    }
}
