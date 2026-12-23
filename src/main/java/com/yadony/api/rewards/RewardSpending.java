package com.yadony.api.rewards;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Ce que les récompenses ont coûté sur un mois, en euros, parrainage et roue réunis.
 *
 * @param walletGranted soldes offerts, à leur valeur faciale
 * @param waivedFees    frais Yadony abandonnés par les codes utilisés et non rendus
 * @param failure       colis dont le calcul a échoué (taux de change absent) : la dépense réelle est plus haute ;
 *                      nul si tout est connu
 */
public record RewardSpending(BigDecimal walletGranted, BigDecimal waivedFees, Failure failure) {

    /** @param cause la première erreur rencontrée */
    public record Failure(List<UUID> bidIds, RuntimeException cause) {
    }

    public boolean complete() {
        return failure == null;
    }

    public BigDecimal total() {
        return walletGranted.add(waivedFees);
    }
}
