package com.yadony.api.payments.wallet;

import com.yadony.api.common.rewards.WheelWalletRewardWonEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Crédite le solde gagné à la roue, après le commit du tour et dans sa propre transaction, comme
 * {@link ReferralRewardWalletListener}. La clé {@code wheel-reward:<gain>} garantit un seul mouvement. Un échec ne
 * touche pas au tour : {@link WalletCreditRecoveryJob} rejoue le crédit.
 */
@Component
public class WheelRewardWalletListener {

    private static final Logger log = LoggerFactory.getLogger(WheelRewardWalletListener.class);

    private final WalletService walletService;

    public WheelRewardWalletListener(WalletService walletService) {
        this.walletService = walletService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onWalletRewardWon(WheelWalletRewardWonEvent event) {
        try {
            walletService.credit(event.userId(), event.currency(), event.amount(), WalletTransactionType.WHEEL_REWARD,
                    event.grantId().toString(), event.idempotencyKey());
        } catch (RuntimeException e) {
            log.error("Roue : crédit de {} {} non écrit pour {} (gain {}), le rattrapage le rejouera", event.amount(),
                    event.currency(), event.userId(), event.grantId(), e);
            throw e;
        }
    }
}
