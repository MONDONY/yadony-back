package com.yadony.api.gppro;

import com.yadony.api.matching.BidRepository;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Livraison payée en espèces : aucun versement ne passe par Yadony, donc le gel ne réclame rien. La société
 * créatrice du trajet ({@code travelerId} de l'événement, le bénéficiaire) reçoit une seule fois le rappel de son
 * justificatif. Un paiement en espèces se reconnaît comme dans {@code CashCommissionService} :
 * {@code bid.paymentMethod == CASH}. Après validation de la livraison, dans une transaction à lui ; ne renvoie
 * jamais d'erreur à la livraison.
 */
@Component
class CompanyProofCashReminderListener {

    private static final Logger log = LoggerFactory.getLogger(CompanyProofCashReminderListener.class);

    private final BidRepository bids;
    private final CompanyProofService service;

    CompanyProofCashReminderListener(BidRepository bids, CompanyProofService service) {
        this.bids = bids;
        this.service = service;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        try {
            if (event.getTravelerId() == null) {
                return;
            }
            boolean cash = bids.findById(event.getBidId())
                    .map(b -> b.getPaymentMethod() == PaymentMethod.CASH)
                    .orElse(false);
            if (cash) {
                service.remindAfterCashDelivery(event.getTravelerId());
            }
        } catch (RuntimeException e) {
            log.warn("Rappel de justificatif de société non envoyé après la livraison du colis {} : {}",
                    event.getBidId(), e.getClass().getSimpleName());
        }
    }
}
