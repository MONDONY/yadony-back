package com.yadony.api.shopping;

import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Acceptation unique d'un colis achat en ligne négocié : le voyageur a déjà donné son accord de réception et accepté
 * (ou proposé) le prix dans le fil, il n'a pas à accepter une seconde fois quand l'expéditeur a payé par carte. Au
 * passage en {@code PAYMENT_ESCROWED} ({@code PaymentService.promoteBid} publie {@link BidCreatedEvent}), le colis est
 * accepté pour lui par le chemin système de {@link BidService#acceptBidBySystem}, comme le fait l'automatisation.
 *
 * <p>Une offre à prix ferme (pas de prix négocié) reste à accepter à la main. Un échec (trajet clos, capacité, délai
 * de remise) est journalisé et laisse le colis {@code PAYMENT_ESCROWED}, à accepter par le voyageur.
 *
 * <p>Pas de {@code @Transactional} sur la méthode : en AFTER_COMMIT, un {@code REQUIRED} rejoindrait la transaction
 * déjà validée et n'écrirait rien. L'acceptation tourne dans sa propre transaction ({@code REQUIRES_NEW}), dont un
 * échec est attrapé ici sans toucher à la transaction de la promotion.
 */
@Component
public class ShoppingAutoAcceptListener {

    private static final Logger log = LoggerFactory.getLogger(ShoppingAutoAcceptListener.class);

    private final BidRepository bidRepository;
    private final ShoppingParcelRepository parcelRepository;
    private final BidService bidService;
    private final TransactionTemplate newTransaction;

    public ShoppingAutoAcceptListener(BidRepository bidRepository, ShoppingParcelRepository parcelRepository,
                                      BidService bidService, PlatformTransactionManager transactionManager) {
        this.bidRepository = bidRepository;
        this.parcelRepository = parcelRepository;
        this.bidService = bidService;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onBidCreated(BidCreatedEvent event) {
        try {
            newTransaction.executeWithoutResult(tx -> acceptIfEligible(event));
        } catch (Exception e) {
            // Jamais d'exception vers le paiement déjà validé : le voyageur acceptera à la main. Type d'erreur seul :
            // cette transaction écrit l'offre, le message d'une violation de contrainte en citerait la ligne.
            log.warn("Shopping: acceptation automatique du colis {} impossible, à accepter par le voyageur ({})",
                    event.getBidId(), e.getClass().getSimpleName());
        }
    }

    private void acceptIfEligible(BidCreatedEvent event) {
        BidEntity bid = bidRepository.findById(event.getBidId()).orElse(null);
        if (bid == null || bid.getParcelKind() != ParcelKind.SHOPPING
                || bid.getStatus() != BidStatus.PAYMENT_ESCROWED || bid.getNegotiatedGrossEur() == null) {
            return;
        }
        boolean consented = parcelRepository.findByBidId(bid.getId())
                .map(parcel -> parcel.getConsentAt() != null)
                .orElse(false);
        if (!consented) {
            log.info("Shopping: colis négocié {} payé sans accord de réception, à accepter par le voyageur",
                    bid.getId());
            return;
        }
        bidService.acceptBidBySystem(bid.getId(), event.getTravelerId());
        log.info("Shopping: colis négocié {} accepté automatiquement après paiement", bid.getId());
    }
}
