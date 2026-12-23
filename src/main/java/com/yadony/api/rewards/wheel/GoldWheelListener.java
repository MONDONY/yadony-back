package com.yadony.api.rewards.wheel;

import com.yadony.api.cancellation.events.NoShowAdminDecisionEvent;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.referral.events.ReferralRewardAvailableEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Branche la roue en or sur les livraisons et les litiges, une fois le fait validé en base. Une erreur est
 * journalisée et ne remonte jamais : ni une livraison, ni un versement, ni une décision de litige n'échoue à cause de
 * la roue. L'annulation après remboursement est dans {@link WheelCancellationListener}.
 *
 * <p>Filleul : {@link ReferralRewardAvailableEvent}, publié une seule fois, au premier envoi livré et seulement si la
 * récompense du parrain est débloquée. Une récompense plafonnée ne le publie pas.
 */
@Component
public class GoldWheelListener {

    private static final Logger log = LoggerFactory.getLogger(GoldWheelListener.class);

    private final GoldWheelService gold;

    public GoldWheelListener(GoldWheelService gold) {
        this.gold = gold;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        safely("livraison, expéditeur", event.getBidId(), gold::deliveredForSender);
        safely("livraison, voyageur", event.getBidId(), gold::deliveredForTraveler);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRefereeDelivered(ReferralRewardAvailableEvent event) {
        safely("filleul livré", event.bidId(), bidId -> gold.refereeDelivered(bidId, event.referrerUserId()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDisputeOpened(DisputeOpenedEvent event) {
        safely("litige ouvert", event.getBidId(), bidId -> gold.disputeOpened(bidId, event.getType()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onDisputeResolved(DisputeResolvedEvent event) {
        safely("litige clos", event.bidId(), gold::disputeClosed);
    }

    /** Décision sur une absence : elle clôt son litige sans {@link DisputeResolvedEvent}. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onNoShowDecision(NoShowAdminDecisionEvent event) {
        if (!event.disputeTypesToClose().isEmpty()) {
            safely("absence tranchée", event.bidId(), gold::disputeClosed);
        }
    }

    private static void safely(String fact, UUID bidId, Consumer<UUID> action) {
        if (bidId == null) {
            return;
        }
        try {
            action.accept(bidId);
        } catch (RuntimeException e) {
            log.error("Roue en or : « {} » non traité pour le colis {} : {}", fact, bidId, e.getMessage(), e);
        }
    }
}
