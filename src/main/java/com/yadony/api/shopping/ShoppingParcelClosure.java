package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Fin d'un colis achat en ligne, écrite à un seul endroit.
 *
 * <ul>
 *   <li><b>Carton orphelin</b> ({@link #flagStrayIfReceived}) : le voyageur avait déjà reçu l'achat et le colis ne
 *       partira plus (annulé, refusé, report échu). L'objet est chez lui : {@code stray_arrival_at} est posé, audit
 *       {@code SHOPPING_STRAY_FLAGGED} (acteur nul, sans donnée personnelle), puis {@link ShoppingStrayArrivalEvent}
 *       (push à l'expéditeur avec le délai de retrait, alerte au support). Appelé par l'échéance du report
 *       ({@link ShoppingDeferralExpiryService}, dans sa transaction) et par {@link #closeIfEnded}.</li>
 *   <li><b>Fiche close</b> ({@link #closeIfEnded}) : le colis est terminé (annulé, refusé, rejeté, expiré, livré) ;
 *       la fiche passe {@code CLOSED} en gardant la réception, le report, le carton et les clés de photos.</li>
 * </ul>
 *
 * <p>Idempotent : un carton déjà signalé (par le voyageur ou par un passage précédent) ne l'est pas deux fois, une fiche
 * close ne change plus. Le colis est relu sous son verrou, comme la déclaration du voyageur : les deux se sérialisent.
 */
@Component
public class ShoppingParcelClosure {

    /** Statuts où le colis est terminé : sa fiche passe {@code CLOSED}. */
    static final Set<BidStatus> ENDED = EnumSet.of(BidStatus.CANCELLED, BidStatus.PARCEL_REFUSED, BidStatus.REJECTED,
            BidStatus.EXPIRED, BidStatus.NO_SHOW, BidStatus.NEGOTIATION_CLOSED, BidStatus.COMPLETED);

    /** Cause du signalement à la fin du colis (annulation, refus) : audit {@code SHOPPING_STRAY_FLAGGED}. */
    static final String CAUSE_BID_CLOSED = "BID_CLOSED";

    /** Cause du signalement à l'échéance du report. */
    static final String CAUSE_DEFERRAL_EXPIRED = "DEFERRAL_EXPIRED";

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    public ShoppingParcelClosure(BidRepository bids, ShoppingParcelRepository parcels,
                                 AnnouncementRepository announcements, AuditService auditService,
                                 ApplicationEventPublisher events) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.auditService = auditService;
        this.events = events;
    }

    /**
     * Signale le carton resté chez le voyageur si l'achat a été reçu et que rien n'est encore signalé. Rejoint la
     * transaction de l'appelant ; l'appelant a verrouillé le colis et sait qu'il ne partira plus.
     *
     * @return vrai si le carton vient d'être signalé
     */
    boolean flagStrayIfReceived(BidEntity bid, ShoppingParcelEntity parcel, UUID travelerId, LocalDateTime now,
                                String cause) {
        if (parcel.getReceivedAt() == null || parcel.getStrayArrivalAt() != null) {
            return false;
        }
        parcel.setStrayArrivalAt(now);
        parcels.save(parcel);
        // Ni adresse, ni nom, ni marchand : l'audit est immuable.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("announcementId", String.valueOf(bid.getAnnouncementId()));
        payload.put("bidStatus", bid.getStatus().name());
        payload.put("cause", cause);
        auditService.log("BID", bid.getId(), "SHOPPING_STRAY_FLAGGED", null, payload);
        events.publishEvent(new ShoppingStrayArrivalEvent(bid.getId(), bid.getSenderId(), travelerId));
        return true;
    }

    /**
     * Le colis vient de se terminer par un autre chemin que la livraison prévue (annulation par l'une ou l'autre partie,
     * par l'équipe ou par le système, refus, trajet annulé, expiration) ou d'être livré : fiche close, et carton
     * signalé si l'achat reçu reste chez le voyageur. Sans effet pour un colis ordinaire, un colis encore en cours ou
     * une fiche absente. Une transaction neuve par colis.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void closeIfEnded(UUID bidId) {
        BidEntity bid = bids.findByIdForUpdate(bidId).orElse(null);
        if (bid == null || bid.getParcelKind() != ParcelKind.SHOPPING || !ENDED.contains(bid.getStatus())) {
            return;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null) {
            return;
        }
        if (ShoppingStrayRules.STRAY_STATUSES.contains(bid.getStatus())) {
            UUID travelerId = announcements.findById(bid.getAnnouncementId())
                    .map(AnnouncementEntity::getTravelerId).orElse(null);
            flagStrayIfReceived(bid, parcel, travelerId, LocalDateTime.now(ZoneOffset.UTC), CAUSE_BID_CLOSED);
        }
        if (parcel.getState() != ShoppingParcelState.CLOSED) {
            parcel.setState(ShoppingParcelState.CLOSED);
            parcels.save(parcel);
        }
    }
}
