package com.yadony.api.matching;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.tracking.TrackingNumbers;
import com.yadony.api.matching.events.BidMaterializedEvent;
import com.yadony.api.promo.PromoService;
import com.yadony.api.requests.event.PackageRequestAcceptedEvent;
import com.yadony.api.requests.event.PackageRequestDetailsCompletedEvent;
import com.yadony.api.voucher.CommissionVoucherService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bridges the package_request marketplace flow to the classic bid-based
 * "Mes envois" infrastructure. When a NegotiationThread reaches ACCEPTED
 * (sender paid), we materialise an ACCEPTED Bid so the shipment shows up
 * in the sender's "Mes envois → En cours" tab and the rest of the flow
 * (tracking, livraison, capture Stripe) can keep using the existing Bid id.
 *
 * Listens AFTER_COMMIT in REQUIRES_NEW so we never see uncommitted state
 * from NegotiationService.finalizeAfterPayment, and we don't roll back the
 * whole acceptance if the bid creation hiccups.
 */
@Component
public class ThreadAcceptedBidListener {

    private static final Logger log = LoggerFactory.getLogger(ThreadAcceptedBidListener.class);

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final StorageService storageService;
    private final BidPhotoService bidPhotoService;
    private final PromoService promoService;
    private final CommissionVoucherService voucherService;
    private final PayoutTriggerPolicy payoutTriggerPolicy;

    public ThreadAcceptedBidListener(BidRepository bidRepository,
                                     AnnouncementRepository announcementRepository,
                                     AuditService auditService,
                                     ApplicationEventPublisher eventPublisher,
                                     StorageService storageService,
                                     BidPhotoService bidPhotoService,
                                     PromoService promoService,
                                     CommissionVoucherService voucherService,
                                     PayoutTriggerPolicy payoutTriggerPolicy) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.storageService = storageService;
        this.bidPhotoService = bidPhotoService;
        this.promoService = promoService;
        this.voucherService = voucherService;
        this.payoutTriggerPolicy = payoutTriggerPolicy;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onPackageRequestAccepted(PackageRequestAcceptedEvent e) {
        // Idempotence: if another listener (or a webhook retry) already
        // materialised the bid for this thread, do nothing.
        if (bidRepository.findByLinkedNegotiationThreadId(e.threadId()).isPresent()) {
            log.debug("Bid already exists for thread {}, skipping creation", e.threadId());
            return;
        }
        if (e.travelerAnnouncementId() == null) {
            log.warn("Cannot create bid for thread {}: travelerAnnouncementId is null", e.threadId());
            return;
        }

        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(e.travelerAnnouncementId());
        bid.setSenderId(e.senderId());
        bid.setWeightKg(e.weightKg());
        // Taille du colis de la demande (D8) : le bid d'une négociation n'est créé qu'ici.
        bid.setItemSize(e.itemSize());
        bid.setDescription(e.description() != null ? e.description() : e.contentCategory());
        bid.setContentCategory(e.contentCategory());
        // Le trajet est lu avant le passage à ACCEPTED : la règle de versement se fige sur lui, à
        // cet instant (le colis d'un fil naît accepté). Trajet introuvable : à la livraison.
        // Verrou du trajet AVANT sa lecture (UPDATE neutre, en conflit avec le findByIdForUpdate des autres
        // acceptations) : la place prise plus bas (kilos ou dernier m³) ne peut pas être écrasée par une
        // acceptation simultanée sur le même trajet.
        announcementRepository.lockForUpdate(e.travelerAnnouncementId());
        java.util.Optional<AnnouncementEntity> trip = announcementRepository.findById(e.travelerAnnouncementId());
        payoutTriggerPolicy.freeze(bid, trip.orElse(null));
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setPaymentIntentId(e.paymentIntentId());
        bid.setLinkedNegotiationThreadId(e.threadId());
        // Le bid matérialisé garde la grille du fil : les rails de paiement ne relisent jamais la grille du jour.
        bid.setCommissionGridId(e.commissionGridId());
        // Fige le net négocié : l'affichage ne doit pas dériver si l'annonce
        // dédiée ouvre son surplus (réécrit price_per_kg) ou si le trajet lié a
        // un tarif catalogue différent du prix d'accord.
        bid.setNegotiatedNetEur(e.agreedPriceEur());
        // Fil à grille payé par l'expéditeur (carte, mobile money) : son total exact, scellé
        // sur le fil (taux spécial, bon, code compris). « Mes envois » l'affiche tel quel ; le
        // recalculer depuis le net perdrait les réductions déjà appliquées. Le paiement vit sur
        // le fil : aucun rail ne relit ce brut pour prélever (createEscrow refuse un bid
        // matérialisé, les rails mobile money et espèces exigent un bid PENDING). En espèces,
        // senderGross est nul : le net seul, comme avant.
        if (e.commissionGridId() != null && e.senderGross() != null) {
            bid.setNegotiatedGrossEur(e.senderGross());
        }
        // Recipient details + disclaimer are completed by the sender before payment,
        // so they are carried on the event and set here at bid creation. If absent
        // (edited afterwards), onPackageRequestDetailsCompleted re-applies them.
        bid.setRecipientName(e.recipientName());
        bid.setRecipientPhone(e.recipientPhone());
        bid.setDisclaimerSignedAt(e.disclaimerSignedAt());
        bid.setDisclaimerSignedIp(e.disclaimerSignedIp());
        // Valeur estimée du colis et signature douane de la demande : recopiées telles quelles. La devise
        // est celle de la valeur (pas celle du trajet, posée plus bas) ; événement ancien : tout reste nul.
        bid.setParcelValueAmount(e.parcelValueAmount());
        bid.setParcelValueCurrency(e.parcelValueCurrency());
        bid.setParcelValueEur(e.parcelValueEur());
        bid.setCustomsRiskAcknowledgedAt(e.customsRiskAcknowledgedAt());
        // Tracking artefacts generated at acceptance, mirroring BidService.acceptBid
        // so the marketplace-issued bid exposes the same QR + tracking number as a
        // classic bid (sender's "Mes envois" screen relies on these to render the
        // QR card and the recipient tracking link).
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingNumber(TrackingNumbers.random());
        bid.setTrackingToken(UUID.randomUUID().toString());
        // Carry the negotiation thread's payment method onto the materialised bid so
        // the app shows the correct payment UI (a CASH bid must NOT prompt the sender
        // for a Stripe payment).
        if (e.paymentMethod() != null) {
            bid.setPaymentMethod(e.paymentMethod());
        }
        if (e.paymentMethod() == com.yadony.api.payments.cash.PaymentMethod.CASH) {
            // Commission for cash negotiations is charged on the thread at finalize;
            // mark the bid so the classic cash flow never re-charges and the UI shows "réglée".
            bid.setCommissionStatus(com.yadony.api.payments.cash.CommissionStatus.CHARGED);
            // Carry over HOW it was charged (WALLET/CARD, stamped on the thread by
            // CashCommissionService.settleNegotiationCommission) — without this,
            // BidCancelledCommissionRefundListener sees commissionChargedVia=null on
            // the materialised bid and silently skips the refund if this bid is later
            // cancelled before handover, leaving the traveler's commission un-refunded.
            if (e.commissionChargedVia() != null) {
                bid.setCommissionChargedVia(
                    com.yadony.api.payments.cash.CommissionChargedVia.valueOf(e.commissionChargedVia()));
            }
        }

        trip.ifPresent(announcement -> {
            // Même règle que BidService/BidNegotiationService : le bid hérite
            // toujours la devise de l'annonce (trajet), jamais celle de la
            // demande/du thread — cf. spec 2026-08-20-devise-par-annonce.
            // Sans cette ligne le bid matérialisé retombe silencieusement sur
            // le défaut Java de BidEntity.currency ("EUR").
            bid.setCurrency(announcement.getCurrency());
            bid.applyHandoverFrom(announcement);
            // Trajet vendu au m³ : le colis porte le volume de la demande (calculé par le serveur à sa
            // publication), qui prend la place. Hors m³ : aucun volume (celui, facultatif, d'un bateau au kilo
            // n'est jamais décrémenté, cf. TripCapacity).
            if (announcement.isPricedPerM3()) {
                bid.setVolumeM3(e.volumeM3());
            }
            // Dedicated trips (linkedPackageRequestId != null) intentionally start with
            // all their capacity reserved for the sender (availableKg = 0 ; au m³, tout le volume
            // de la demande, jamais vendu à un tiers). Subtracting weightKg would produce a negative
            // value and violate the DB constraint. Surplus capacity is managed separately via openSurplus().
            boolean isDedicatedTrip = announcement.getLinkedPackageRequestId() != null;
            // Lot B (correction 2) : jamais de bascule FULL sur une annonce retirée par la modération (ni,
            // règle de TripCapacity, sur un trajet annulé ou livré) — le paiement de l'expéditeur est déjà
            // acquis à ce stade (AFTER_COMMIT), on matérialise donc quand même le bid, sans ressusciter le trajet.
            if (!isDedicatedTrip) {
                TripCapacity.reserve(announcement, bid);
            }
            announcementRepository.save(announcement);
        });
        BidEntity saved = bidRepository.save(bid);
        // Fil déjà payé dont le trajet au m³ s'est rempli pendant le paiement : le colis ne prend que ce qui restait
        // (TripCapacity), l'équipe est alertée pour arbitrer avec le transporteur.
        if (TripCapacity.overbooked(saved)) {
            eventPublisher.publishEvent(new com.yadony.api.matching.events.TripVolumeOverbookedEvent(
                    saved.getAnnouncementId(), saved.getId(), saved.getVolumeM3(), saved.getCapacityReservedVolumeM3()));
        }
        if (TripCapacity.overbookedKg(saved)) {
            eventPublisher.publishEvent(new com.yadony.api.matching.events.TripWeightOverbookedEvent(
                    saved.getAnnouncementId(), saved.getId(), saved.getWeightKg(), saved.getCapacityReservedKg()));
        }

        // Rachat (redeem) du code promo appliqué au paiement, si présent — le bid_id vient
        // d'être créé, c'est le SEUL point où promo_redemptions (UNIQUE(promo_code_id, bid_id))
        // peut être écrit pour un thread de négociation (aucun bid n'existait avant). Best-effort :
        // un échec ne doit pas casser la matérialisation, l'argent a déjà été correctement
        // débité au taux promo par PaymentService.createNegotiationEscrow. D'où
        // recordGrantedRedemption et non redeem : la remise est déjà accordée, une limite
        // atteinte entre-temps est journalisée au lieu d'être levée — une exception levée par
        // un bean @Transactional marquerait cette transaction rollback-only malgré le catch.
        if (e.promoCode() != null && e.commissionRate() != null) {
            saved.setCommissionRate(e.commissionRate());
            bidRepository.save(saved);
            try {
                promoService.recordGrantedRedemption(e.promoCode(), e.senderId(), saved.getId(), e.commissionRate());
            } catch (Exception ex) {
                log.error("Échec rachat promo {} pour bid {} (thread {}): {}",
                    e.promoCode(), saved.getId(), e.threadId(), ex.toString());
            }
        }

        // Consommation du bon de parrainage (lot 3) — même best-effort que le rachat
        // promo ci-dessus. Contrairement au promo, aucun code à propager sur l'event :
        // automatique dès qu'un bon est disponible, consume() est un no-op silencieux
        // si l'expéditeur n'en détient aucun.
        try {
            voucherService.consume(e.senderId(), saved.getId());
        } catch (Exception ex) {
            log.error("Échec consommation bon parrainage pour bid {} (thread {}): {}",
                saved.getId(), e.threadId(), ex.toString());
        }

        // Les photos colis de la demande (package_requests/…) sont copiées vers bids/ pour
        // donner au bid sa propre copie (lifecycle/cleanup indépendants), puis attachées.
        // Best-effort : un échec de copie ne doit pas casser la matérialisation du bid.
        attachCopiedPhotos(saved.getId(), e.senderId(), e.photoObjectKeys());

        // Valeur estimée et signature du risque douanier : ajoutées seulement si présentes (pas de null).
        Map<String, Object> createdAudit = new java.util.HashMap<>();
        createdAudit.put("threadId", e.threadId().toString());
        createdAudit.put("packageRequestId", e.packageRequestId().toString());
        createdAudit.put("agreedPrice", e.agreedPriceEur().toString());
        createdAudit.put("payoutTrigger", saved.getPayoutTrigger().name());
        if (saved.getParcelValueAmount() != null) {
            createdAudit.put("parcelValue",
                saved.getParcelValueAmount().toPlainString() + " " + saved.getParcelValueCurrency());
        }
        if (saved.getCustomsRiskAcknowledgedAt() != null) {
            createdAudit.put("customsRiskAcknowledgedAt", saved.getCustomsRiskAcknowledgedAt().toString());
        }
        auditService.log("BID", saved.getId(), "CREATED_FROM_THREAD", e.senderId(), createdAudit);
        log.info("Bid {} created from thread {} (announcement {})",
            saved.getId(), e.threadId(), e.travelerAnnouncementId());

        // Notify requests/ so it can stamp materialized_bid_id on the thread and let
        // the mobile app open the bid detail (tracking, no-show…) from the thread.
        // Cross-package boundary: event only, never direct service injection.
        eventPublisher.publishEvent(new BidMaterializedEvent(e.threadId(), saved.getId()));
    }

    /**
     * After the sender fills the post-acceptance details on the package_request
     * (recipient + declared value + disclaimer), propagate them onto the
     * marketplace-issued bid so the existing flow (capture, etc.) sees them.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onPackageRequestDetailsCompleted(PackageRequestDetailsCompletedEvent e) {
        var bidOpt = bidRepository.findByLinkedNegotiationThreadId(e.threadId());
        if (bidOpt.isEmpty()) {
            log.debug("No bid for thread {} yet — details will be re-applied on bid creation if it arrives later",
                e.threadId());
            return;
        }
        BidEntity bid = bidOpt.get();
        bid.setRecipientName(e.recipientName());
        bid.setRecipientPhone(e.recipientPhone());
        bid.setDisclaimerSignedAt(e.disclaimerSignedAt());
        bid.setDisclaimerSignedIp(e.disclaimerSignedIp());
        bidRepository.save(bid);
        log.info("Bid {} synced with package_request details (thread {})", bid.getId(), e.threadId());
    }

    /**
     * Copie chaque photo source (package_requests/…) vers bids/{senderId}/ puis les attache
     * au bid. Best-effort : toute erreur de copie/attache est loggée sans interrompre la
     * matérialisation (les photos sont un confort, pas un bloquant métier).
     */
    private void attachCopiedPhotos(UUID bidId, UUID senderId, List<String> sourceKeys) {
        if (sourceKeys == null || sourceKeys.isEmpty()) {
            return;
        }
        List<String> copied = new ArrayList<>();
        for (String src : sourceKeys) {
            try {
                copied.add(storageService.copyObject(src, "bids/" + senderId + "/"));
            } catch (Exception ex) {
                log.error("Échec copie photo demande {} vers bid {}: {}", src, bidId, ex.toString());
            }
        }
        if (!copied.isEmpty()) {
            try {
                bidPhotoService.attachPhotos(bidId, senderId, copied);
            } catch (Exception ex) {
                log.error("Échec attache photos copiées au bid {}: {}", bidId, ex.toString());
            }
        }
    }
}
