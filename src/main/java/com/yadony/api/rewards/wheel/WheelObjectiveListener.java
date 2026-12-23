package com.yadony.api.rewards.wheel;

import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.BidMaterializedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.payments.events.PaymentMethodAddedEvent;
import com.yadony.api.payments.events.StripeOnboardingCompletedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Donne les chances des objectifs, une fois le fait validé en base. L'événement qui confirme un colis dépend du
 * chemin, et chaque colis n'a qu'une référence, son id :
 *
 * <ul>
 *   <li>carte, y compris acceptée par une automatisation, et espèces, commission réglée : {@link BidAcceptedEvent} ;</li>
 *   <li>mobile money : {@link MobileMoneyPaymentConfirmedEvent} (à l'acceptation, rien n'est encore payé) ;</li>
 *   <li>demande négociée, tous rails : {@link BidMaterializedEvent}, publié quand le fil payé devient un colis.
 *       {@code PackageRequestAcceptedEvent} n'est pas écouté : le colis n'existe pas encore.</li>
 * </ul>
 *
 * <p>{@code ACCOUNT_COMPLETED} n'est pas ici : il est évalué à la lecture de la roue. Une erreur est journalisée et
 * ne remonte jamais. Écritures dans leur propre transaction ({@code REQUIRES_NEW}, {@link WheelObjectiveService}).
 */
@Component
public class WheelObjectiveListener {

    private static final Logger log = LoggerFactory.getLogger(WheelObjectiveListener.class);

    private final WheelObjectiveService objectives;

    public WheelObjectiveListener(WheelObjectiveService objectives) {
        this.objectives = objectives;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidAccepted(BidAcceptedEvent event) {
        if (!event.isMobileMoney()) {
            parcelConfirmed(event.getBidId());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onMobileMoneyPaymentConfirmed(MobileMoneyPaymentConfirmedEvent event) {
        parcelConfirmed(event.bidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onBidMaterialized(BidMaterializedEvent event) {
        parcelConfirmed(event.getBidId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPaymentMethodAdded(PaymentMethodAddedEvent event) {
        safely("moyen de paiement", event.userId(), objectives::paymentMethodAdded);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onStripeOnboardingCompleted(StripeOnboardingCompletedEvent event) {
        safely("compte de versement", event.userId(), objectives::paymentMethodAdded);
    }

    private void parcelConfirmed(UUID bidId) {
        safely("colis envoyé", bidId, objectives::parcelSent);
        safely("premier colis du trajet", bidId, objectives::tripFirstParcel);
    }

    private static void safely(String objective, UUID id, Consumer<UUID> action) {
        try {
            action.accept(id);
        } catch (RuntimeException e) {
            log.error("Roue : objectif « {} » non donné pour {} : {}", objective, id, e.getMessage(), e);
        }
    }
}
