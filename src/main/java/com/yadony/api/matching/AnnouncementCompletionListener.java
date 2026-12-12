package com.yadony.api.matching;

import com.yadony.api.common.AuditService;
import com.yadony.api.externalparcels.events.ExternalParcelClosedEvent;
import com.yadony.api.matching.events.AnnouncementCompletedEvent;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.TripActivityChangedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.matching.port.ExternalParcelCounts;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
import com.yadony.api.shopping.events.ShoppingTripCompletionCheckEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Transitions an {@link AnnouncementEntity} to {@link AnnouncementStatus#COMPLETED} when all
 * in-flight bids are resolved. Triggers on three events:
 * <ul>
 *   <li>{@link DeliveryConfirmedEvent} — last ACCEPTED bid delivered via QR scan</li>
 *   <li>{@link VoyageurNoShowEvent} — traveler no-showed, bid → NO_SHOW</li>
 *   <li>{@link ParcelRefusedEvent} — traveler refused parcel, bid → PARCEL_REFUSED</li>
 *   <li>{@link HandoverExpiredEvent} — cash handover never confirmed nor reported, bid → CANCELLED</li>
 * </ul>
 *
 * <p>Rule: a trip is done when no bid on the announcement remains in flight
 * ({@link BidStatus#IN_FLIGHT}) AND the trip actually carried something or actually left:
 * <ul>
 *   <li>at least one parcel delivered ({@link BidStatus#COMPLETED}) → COMPLETED ;</li>
 *   <li>nothing delivered, trip {@link AnnouncementStatus#IN_PROGRESS} (departure passed, or
 *       underway early through a transit scan) → COMPLETED, same rule as the departure
 *       transition ({@code AnnouncementService#applyInProgressTransition}, trigger
 *       {@code DEPARTURE_NO_ACCEPTED_BIDS}) ;</li>
 *   <li>nothing delivered, trip still ACTIVE/FULL → left open (YADONY-FLUTTER-PROD-15) : a
 *       parcel refused, a cash handover expired or a no-show before departure must not close
 *       the trip, which stays bookable. The freed capacity is given back (and FULL → ACTIVE) by
 *       the transaction that ended the parcel ({@code BidService#refuseParcel},
 *       {@code NoShowService#expireUnconfirmedCashHandover}), never here. If departure time
 *       has passed meanwhile, the departure scheduler closes the trip and also expires the
 *       pending requests, which completing it here would have skipped.</li>
 * </ul>
 * PENDING/EXPIRED are not counted (pre-departure commitments, not in-flight).
 *
 * <p>Colis hors Yadony : un colis encore vivant (au magasin de départ, chez le voyageur ou arrivé,
 * {@link ExternalParcelCounts#blocksTripRemoval}) compte comme un colis en vol, le trajet reste
 * « En cours » et l'app y propose encore l'arrivée et la livraison. Le dernier colis hors Yadony
 * clos ({@link ExternalParcelClosedEvent}) relance le même contrôle.
 *
 * <p>Idempotent: COMPLETED/CANCELLED announcements are silently skipped.
 * Uses AFTER_COMMIT to prevent phantom transitions on rollback.
 */
@Component
public class AnnouncementCompletionListener {

    private static final Logger log = LoggerFactory.getLogger(AnnouncementCompletionListener.class);

    /** Déclencheurs audités sans colis Yadony : dernier colis hors Yadony clos, rattrapage planifié. */
    static final String TRIGGER_EXTERNAL_PARCEL_CLOSED = "LAST_EXTERNAL_PARCEL_CLOSED";
    static final String TRIGGER_SWEEP = "COMPLETION_SWEEP";
    /** Dernier colis à bord reporté au départ : un achat en ligne non reçu ne retient plus le trajet. */
    static final String TRIGGER_SHOPPING_PARCEL_DEFERRED = "SHOPPING_PARCEL_DEFERRED";
    /** Rattrapage horaire du report : un trajet en cours dont les seuls colis en vol sont des achats reportés. */
    static final String TRIGGER_SHOPPING_CATCH_UP = "SHOPPING_CATCH_UP";

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;

    public AnnouncementCompletionListener(BidRepository bidRepository,
                                          AnnouncementRepository announcementRepository,
                                          AuditService auditService,
                                          ApplicationEventPublisher eventPublisher) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
    }

    /** Colis hors Yadony du trajet ({@code externalparcels/}) ; absent tant que Spring ne l'a pas injecté. */
    private ExternalParcelCounts externalParcelCounts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExternalParcelCounts(ExternalParcelCounts externalParcelCounts) {
        this.externalParcelCounts = externalParcelCounts;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onDeliveryConfirmed(DeliveryConfirmedEvent event) {
        Optional<BidEntity> bidOpt = bidRepository.findById(event.getBidId());
        if (bidOpt.isEmpty()) {
            log.warn("DeliveryConfirmedEvent for unknown bidId={} — skipping", event.getBidId());
            return;
        }
        checkAndCompleteIfDone(bidOpt.get().getAnnouncementId(), event.getBidId(), true, null);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onVoyageurNoShow(VoyageurNoShowEvent event) {
        Optional<BidEntity> bidOpt = bidRepository.findById(event.getBidId());
        if (bidOpt.isEmpty()) {
            log.warn("VoyageurNoShowEvent for unknown bidId={} — skipping", event.getBidId());
            return;
        }
        checkAndCompleteIfDone(bidOpt.get().getAnnouncementId(), event.getBidId(), false, null);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onParcelRefused(ParcelRefusedEvent event) {
        Optional<BidEntity> bidOpt = bidRepository.findById(event.getBidId());
        if (bidOpt.isEmpty()) {
            log.warn("ParcelRefusedEvent for unknown bidId={} — skipping", event.getBidId());
            return;
        }
        checkAndCompleteIfDone(bidOpt.get().getAnnouncementId(), event.getBidId(), false, null);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onHandoverExpired(HandoverExpiredEvent event) {
        if (event.announcementId() == null) {
            return;
        }
        checkAndCompleteIfDone(event.announcementId(), event.bidId(), false, null);
    }

    /**
     * Un colis achat en ligne vient d'être reporté au départ du trajet : s'il n'y avait plus que des colis reportés à
     * bord, le trajet se termine. Même contrôle que les autres déclencheurs, sous le verrou du trajet ; relancé par
     * chaque colis reporté, idempotent.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onShoppingParcelDeferred(ShoppingParcelDeferredEvent event) {
        if (event.announcementId() == null) {
            return;
        }
        checkAndCompleteIfDone(event.announcementId(), null, false, TRIGGER_SHOPPING_PARCEL_DEFERRED);
    }

    /**
     * Rattrapage du report des achats ({@code ShoppingDeferralCatchUpJob}) : même contrôle de fin pour un trajet en
     * cours dont les seuls colis en vol sont reportés, quand la fin déclenchée par le report s'est perdue.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onShoppingTripCompletionCheck(ShoppingTripCompletionCheckEvent event) {
        if (event.announcementId() == null) {
            return;
        }
        checkAndCompleteIfDone(event.announcementId(), null, false, TRIGGER_SHOPPING_CATCH_UP);
    }

    /**
     * Un colis hors Yadony vient d'être livré, rendu ou annulé : si c'était le dernier colis en route d'un trajet parti,
     * le trajet se termine. Avant le départ, il reste ouvert (même règle que PROD-15). Asynchrone : la requête de
     * l'étape (« J'ai livré », réponse à la question) ne tient pas une seconde connexion du pool pour ce contrôle,
     * qui ne change rien à sa réponse.
     */
    @org.springframework.scheduling.annotation.Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onExternalParcelClosed(ExternalParcelClosedEvent event) {
        if (event.announcementId() == null) {
            return;
        }
        checkAndCompleteIfDone(event.announcementId(), null, false, TRIGGER_EXTERNAL_PARCEL_CLOSED);
    }

    /**
     * Rattrapage ({@code TripCompletionSweepJob}) : relance le contrôle de fin d'un trajet, si la fin asynchrone
     * déclenchée par son dernier colis hors Yadony s'est perdue (arrêt de l'appli) ou si ses colis jamais clos ont
     * dépassé leur délai. Idempotent ; transaction propre, sous le verrou du trajet.
     *
     * @return vrai si le trajet vient de passer COMPLETED
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean completeIfDone(UUID announcementId) {
        return checkAndCompleteIfDone(announcementId, null, false, TRIGGER_SWEEP);
    }

    /**
     * Sous le verrou de la ligne du trajet ({@code findByIdForUpdate}), état relu sous ce verrou : deux contrôles
     * simultanés (fin asynchrone et rattrapage, deux colis livrés au même instant) passent l'un après l'autre, le
     * second voit COMPLETED et ne fait rien. Un seul audit {@code ANNOUNCEMENT_COMPLETED}, aucune écriture écrasée.
     *
     * @param triggeringBidId        colis Yadony déclencheur ; nul quand un colis hors Yadony ou le rattrapage déclenche
     * @param triggeringBidDelivered le colis déclencheur vient d'être livré (DeliveryConfirmedEvent) :
     *                               inutile de chercher un colis livré en base
     * @param trigger                déclencheur audité quand aucun colis Yadony ne déclenche
     * @return vrai si le trajet vient de passer COMPLETED
     */
    private boolean checkAndCompleteIfDone(UUID announcementId, UUID triggeringBidId,
                                           boolean triggeringBidDelivered, String trigger) {
        Optional<AnnouncementEntity> announcementOpt = announcementRepository.findByIdForUpdate(announcementId);
        if (announcementOpt.isEmpty()) {
            log.warn("Completion check for unknown announcementId={} (triggering bid={}) — skipping",
                    announcementId, triggeringBidId);
            return false;
        }

        AnnouncementEntity announcement = announcementOpt.get();

        if (announcement.getStatus() == AnnouncementStatus.COMPLETED
                || announcement.getStatus() == AnnouncementStatus.CANCELLED
                // Lot B (correction 4) : une annonce retirée par la modération ne doit jamais
                // être réécrite en COMPLETED — sinon un événement de livraison asynchrone
                // écraserait REMOVED_BY_ADMIN et laisserait une entrée fallacieuse dans
                // audit_log (immuable).
                || announcement.getStatus() == AnnouncementStatus.REMOVED_BY_ADMIN) {
            return false;
        }

        // A trip is done only when NO bid is still in flight. "In flight" =
        // ACCEPTED (paid, awaiting handover), HANDED_OVER, IN_TRANSIT or ARRIVED
        // (landed, awaiting pickup). Checking ACCEPTED alone wrongly completed a
        // trip whose other parcels were still HANDED_OVER/IN_TRANSIT — the trip
        // then vanished from "À venir"/"En cours" into "Historique" with a delivery
        // still ongoing. ARRIVED reopens exactly the same hole after a grouped
        // markArrived: the first confirmed delivery would complete the trip while
        // the other parcels are still waiting to be picked up.
        boolean stillHasInFlightBids = bidRepository.existsByAnnouncementIdAndStatusIn(
                announcementId, List.copyOf(BidStatus.IN_FLIGHT));
        // Un colis achat en ligne accepté et reporté (pas reçu au départ) ne retient pas le trajet : il n'est pas à
        // bord et reste annulable sans frais. Dès qu'un autre colis est en vol, le trajet reste ouvert.
        if (stillHasInFlightBids
                && !bidRepository.onlyDeferredShoppingInFlight(announcementId, List.copyOf(BidStatus.IN_FLIGHT))) {
            return false;
        }
        // Colis hors Yadony encore à livrer ou à rendre : le trajet reste « En cours », sinon il passait dans
        // l'historique avec des colis à bord, sans « Je suis arrivé » ni livraison proposés par l'app.
        // Drapeau éteint : rien ne retient le trajet ; colis jamais clos : retenu 30 jours au plus (holdsTripOpen).
        if (externalParcelCounts != null
                && externalParcelCounts.holdsTripOpen(announcementId, announcement.getDepartureDate())) {
            log.info("Announcement {} left {} : external parcels still on board (triggering bid={})",
                    announcementId, announcement.getStatus(), triggeringBidId);
            return false;
        }

        // YADONY-FLUTTER-PROD-15 : refuser à la remise le seul colis d'un trajet, avant le
        // départ, le passait « Terminé » et le sortait des trajets actifs. Plus aucun colis en
        // vol ne suffit pas : il faut qu'un colis ait été livré, ou que le trajet soit parti.
        boolean anyDelivered = triggeringBidDelivered
                || bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED);
        boolean underway = announcement.getStatus() == AnnouncementStatus.IN_PROGRESS;
        if (!anyDelivered && !underway) {
            log.info("Announcement {} left {} : no parcel in flight nor delivered, trip not underway "
                    + "(triggering bid={})", announcementId, announcement.getStatus(), triggeringBidId);
            return false;
        }

        AnnouncementStatus previousStatus = announcement.getStatus();
        announcement.setStatus(AnnouncementStatus.COMPLETED);
        announcementRepository.save(announcement);
        // FLUTTER-FC : le trajet quitte « Trajets actifs ». Publié dans la transaction
        // REQUIRES_NEW, l'éviction suit son commit (l'éviction sur DeliveryConfirmedEvent
        // peut passer avant ce passage en COMPLETED).
        eventPublisher.publishEvent(
                new TripActivityChangedEvent(announcement.getId(), announcement.getTravelerId()));
        // Vie privée : le tracking efface les positions floues du voyageur (package tracking).
        eventPublisher.publishEvent(new AnnouncementCompletedEvent(announcement.getId()));

        Map<String, Object> payload = new HashMap<>();
        payload.put("previousStatus", previousStatus.name());
        if (triggeringBidId != null) {
            payload.put("lastDeliveredBidId", triggeringBidId.toString());
            payload.put("trigger", anyDelivered ? "LAST_PARCEL_RESOLVED" : "UNDERWAY_NO_PARCEL_DELIVERED");
        } else {
            payload.put("trigger", trigger);
        }
        auditService.log(
                "ANNOUNCEMENT",
                announcement.getTravelerId(),
                "ANNOUNCEMENT_COMPLETED",
                announcement.getId(),
                payload
        );

        log.info("Announcement {} → COMPLETED (triggering bid={}, previousStatus={})",
                announcement.getId(), triggeringBidId, previousStatus);
        return true;
    }
}
