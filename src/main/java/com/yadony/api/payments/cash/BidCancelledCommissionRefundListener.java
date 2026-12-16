package com.yadony.api.payments.cash;

import com.yadony.api.cancellation.events.ParcelUnclaimedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.CashOnDelivery;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Rembourse la commission Yadony lorsqu'un bid CASH est annulé individuellement
 * (avant remise) via {@code BidService.cancelBid} — qui publie {@link BidRejectedEvent}
 * (reason CANCELLED_BY_SENDER / CANCELLED_BY_TRAVELER).
 *
 * <p>Sans ce listener, seule l'annulation de TRAJET ({@code TripCancelledEvent} →
 * Wallet/CardCommissionTripCancelRefundListener) et le SENDER_NO_SHOW
 * ({@code CancellationConfirmedEvent} → CommissionRefundListener) remboursaient la
 * commission : un bid cash accepté puis annulé laissait la commission prélevée au
 * voyageur (wallet débité) sans restitution.
 *
 * <p>Route selon commissionChargedVia :
 * <ul>
 *   <li>WALLET → crédit wallet (clé idempotente {@code wallet-refund-cancel-{bidId}}) ;</li>
 *   <li>CARD   → refund Stripe.</li>
 * </ul>
 * Remise espèces jamais confirmée ni signalée ({@link HandoverExpiredEvent}, FLUTTER-QR,
 * « pas de fautif automatique ») : même remboursement, clé {@code wallet-refund-expired-{bidId}}.
 *
 * <p>Règle du propriétaire (19/10/2026) : « la commission est toujours rendue en cas de refus
 * ou d'annulation », quel que soit le fautif. Le colis refusé à la remise par le voyageur
 * ({@link ParcelRefusedEvent}, clé {@code wallet-refund-refused-{bidId}}) et le voyageur
 * absent au rendez-vous ({@link VoyageurNoShowEvent}, clé {@code wallet-refund-noshow-{bidId}})
 * rendent donc aussi la commission : le paiement de l'expéditeur était déjà remboursé sur ces
 * deux chemins, la commission prélevée au voyageur restait acquise.
 * Commande en ligne payée en espèces à la livraison jamais réclamée ({@link ParcelUnclaimedEvent}, shopping lot 4,
 * clé {@code wallet-refund-unclaimed-{bidId}}) : le voyageur n'a rien encaissé, sa commission lui est rendue.
 * Bid issu d'une négociation : la ligne COMMISSION_DEDUCTED porte l'id du fil (bid_id NULL),
 * {@link CashCommissionService#refundCommissionToWallet} la retrouve par
 * {@code linkedNegotiationThreadId}.
 *
 * <p>Gardes : ne traite que les bids CASH dont {@code commissionStatus == CHARGED}
 * (refundCommissionToWallet/refundCommission verrouillent le colis et relisent son statut
 * de commission en base, prévenant tout double remboursement avec les autres flux).
 */
@Component
public class BidCancelledCommissionRefundListener {

    private static final Logger log = LoggerFactory.getLogger(BidCancelledCommissionRefundListener.class);

    private final CashCommissionService cashCommissionService;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;

    public BidCancelledCommissionRefundListener(CashCommissionService cashCommissionService,
                                                BidRepository bidRepository,
                                                AnnouncementRepository announcementRepository) {
        this.cashCommissionService = cashCommissionService;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onBidRejected(BidRejectedEvent event) {
        refund(event.getBidId(), "wallet-refund-cancel-", "bid-cancel");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onHandoverExpired(HandoverExpiredEvent event) {
        refund(event.bidId(), "wallet-refund-expired-", "handover-expired");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onParcelRefused(ParcelRefusedEvent event) {
        refund(event.getBidId(), "wallet-refund-refused-", "parcel-refused");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onTravelerNoShow(VoyageurNoShowEvent event) {
        refund(event.getBidId(), "wallet-refund-noshow-", "traveler-no-show");
    }

    /**
     * Commande en ligne payée en espèces à la livraison (shopping lot 4), garde échue sans retrait : personne n'a payé
     * le voyageur, qui avait avancé la commission. Elle lui est rendue (clé {@code wallet-refund-unclaimed-{bidId}}).
     * Un colis ordinaire en espèces non réclamé garde sa commission (payé à la remise). Le colis est relu ici : la
     * décision ne dépend pas du marqueur de l'événement. Publié une seule fois par colis ; un retrait ultérieur par un
     * mandataire ne reprend pas la commission.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onParcelUnclaimed(ParcelUnclaimedEvent event) {
        BidEntity bid = bidRepository.findById(event.bidId()).orElse(null);
        if (!CashOnDelivery.applies(bid)) {
            return;
        }
        refund(bid.getId(), "wallet-refund-unclaimed-", "parcel-unclaimed");
    }

    /**
     * Rattrapage d'un recrédit jamais fait ({@code CommissionRefundRecoveryJob}) : l'écouteur après
     * commit a échoué, Spring a seulement journalisé l'exception et la commission restait
     * CHARGED. Même chemin que les déclencheurs ; le verrou et la relecture du statut dans
     * {@link CashCommissionService} empêchent tout second recrédit.
     *
     * @return {@code true} si un remboursement a été demandé pour ce colis
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recover(UUID bidId) {
        return refund(bidId, "wallet-refund-recovered-", "recovery");
    }

    /**
     * Rattrapage du recrédit d'une commande en ligne payée en espèces à la livraison jamais réclamée
     * ({@link #onParcelUnclaimed} en échec après commit). Même garde (colis relu, {@code CashOnDelivery}) et même clé
     * {@code wallet-refund-unclaimed-{bidId}} que le déclencheur : avec le verrou et la relecture du statut dans
     * {@link CashCommissionService}, jamais de second recrédit.
     *
     * @return {@code true} si un remboursement a été demandé pour ce colis
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recoverUnclaimed(UUID bidId) {
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (!CashOnDelivery.applies(bid)) {
            return false;
        }
        return refund(bid.getId(), "wallet-refund-unclaimed-", "unclaimed-recovery");
    }

    private boolean refund(UUID bidId, String walletKeyPrefix, String trigger) {
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null) return false;
        if (bid.getPaymentMethod() != PaymentMethod.CASH) return false;
        if (bid.getCommissionStatus() != CommissionStatus.CHARGED) return false;

        CommissionChargedVia via = bid.getCommissionChargedVia();
        if (via == null) {
            log.warn("BidCancelledCommissionRefundListener: bid {} CHARGED mais commissionChargedVia=null"
                    + " — remboursement impossible", bid.getId());
            return false;
        }

        switch (via) {
            case WALLET -> {
                AnnouncementEntity announcement =
                        announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
                if (announcement == null) {
                    log.warn("BidCancelledCommissionRefundListener: annonce introuvable pour bid {}"
                            + " — wallet refund impossible", bid.getId());
                    return false;
                }
                cashCommissionService.refundCommissionToWallet(
                        bid, announcement.getTravelerId(), walletKeyPrefix + bid.getId());
                log.info("BidCancelledCommissionRefundListener: commission wallet recréditée pour bid {} ({})",
                        bid.getId(), trigger);
            }
            case CARD -> {
                cashCommissionService.refundCommission(bid);
                log.info("BidCancelledCommissionRefundListener: commission carte remboursée pour bid {} ({})",
                        bid.getId(), trigger);
            }
        }
        return true;
    }
}
