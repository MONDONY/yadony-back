package com.yadony.api.rewards.wheel;

import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.events.BidCancelledBeforePaymentEvent;
import com.yadony.api.cancellation.events.CancellationConfirmedEvent;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.matching.events.BidAwaitingPaymentAbandonedEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.payments.events.AdminPaymentRefundedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentExpiredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.UUID;

/**
 * Retire les chances d'un colis terminé sans livraison ({@link WheelObjectiveService#parcelCancelled}). Mêmes
 * événements que {@code promo/PromoReleaseListener} (tableau dans sa Javadoc) : les garder alignés. Une seule
 * différence : le no-show du voyageur vaut ici sur tous les rails, espèces comprises, car la question n'est pas
 * qui garde la commission mais si l'envoi a eu lieu.
 *
 * <p>Après commit, un colis à la fois, chacun dans sa transaction ; une erreur est journalisée et ne remonte jamais.
 */
@Component
public class WheelCancellationListener {

    private static final Logger log = LoggerFactory.getLogger(WheelCancellationListener.class);

    private final WheelObjectiveService objectives;
    private final WheelParcels parcels;

    public WheelCancellationListener(WheelObjectiveService objectives, WheelParcels parcels) {
        this.objectives = objectives;
        this.parcels = parcels;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidRejected(BidRejectedEvent event) {
        cancel(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTripCancelled(TripCancelledEvent event) {
        if (event.getAffectedBidIds() != null) {
            event.getAffectedBidIds().forEach(this::cancel);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidExpiredOnDeparture(BidExpiredOnDepartureEvent event) {
        cancel(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onMobileMoneyPaymentExpired(MobileMoneyPaymentExpiredEvent event) {
        cancel(event.bidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTravelerNoShow(VoyageurNoShowEvent event) {
        cancel(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onHandoverExpired(HandoverExpiredEvent event) {
        cancel(event.bidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCancellationConfirmed(CancellationConfirmedEvent event) {
        if (event.reason() == CancellationReason.SENDER_NO_SHOW) {
            cancel(event.bidId());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onParcelRefused(ParcelRefusedEvent event) {
        cancel(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidAwaitingPaymentAbandoned(BidAwaitingPaymentAbandonedEvent event) {
        cancel(event.bidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidCancelledBeforePayment(BidCancelledBeforePaymentEvent event) {
        cancel(event.bidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAdminPaymentRefunded(AdminPaymentRefundedEvent event) {
        if (event.bidId() != null) {
            cancel(event.bidId());
        } else if (event.negotiationThreadId() != null) {
            bidsOf(event.negotiationThreadId()).forEach(this::cancel);
        }
    }

    private List<UUID> bidsOf(UUID threadId) {
        try {
            return parcels.ofThread(threadId);
        } catch (RuntimeException e) {
            log.error("Roue : colis du fil {} illisibles, chances non annulées : {}", threadId, e.getMessage(), e);
            return List.of();
        }
    }

    private void cancel(UUID bidId) {
        if (bidId == null) {
            return;
        }
        try {
            objectives.parcelCancelled(bidId);
        } catch (RuntimeException e) {
            log.error("Roue : chances du colis {} non annulées : {}", bidId, e.getMessage(), e);
        }
    }
}
