package com.yadony.api.common.rewards;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Publié dans la transaction du tour quand la roue fait gagner du solde. Le paquet {@code payments/wallet} crédite
 * le portefeuille après le commit, une seule fois par gain grâce à la clé {@code wheel-reward:<grantId>}. Le gain
 * reste acquis si ce crédit échoue : {@code WalletCreditRecoveryJob} le rejoue avec la même clé.
 *
 * @param grantId  le gain ({@code reward_grants.id})
 * @param userId   le compte à créditer
 * @param amount   montant à créditer
 * @param currency devise du portefeuille crédité (EUR)
 */
public record WheelWalletRewardWonEvent(UUID grantId, UUID userId, BigDecimal amount, String currency) {

    public String idempotencyKey() {
        return "wheel-reward:" + grantId;
    }
}
