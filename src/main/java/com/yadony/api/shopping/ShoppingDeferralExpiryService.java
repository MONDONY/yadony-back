package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.shopping.events.ShoppingDeferralExpiredEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Annulation d'UN achat en ligne reporté depuis trop longtemps, appelée par {@link ShoppingScheduler} : au-delà de
 * {@code deferralMaxDays} jours, le colis est annulé par le système avec remboursement intégral de l'expéditeur
 * ({@link BidService#cancelBySystem}, ni retenue ni compteur de fiabilité), audit {@code SHOPPING_DEFERRAL_EXPIRED}
 * (acteur nul, sans donnée personnelle), puis {@link ShoppingDeferralExpiredEvent} (push aux deux). Si le voyageur avait
 * déjà reçu l'achat ({@code received_at}), un objet est à rendre : {@link ShoppingParcelClosure#flagStrayIfReceived}
 * pose {@code stray_arrival_at} (la déclaration du voyageur devient inutile), puis {@link ShoppingStrayArrivalEvent}
 * prévient l'expéditeur et alerte le support. Même code que la fin d'un colis par un autre chemin
 * ({@link ShoppingBidClosedListener}), qui passe ensuite, trouve le carton signalé et ne fait que clore la fiche.
 *
 * <p>Offre et colis sont relus sous le verrou de l'offre, jamais crus sur la foi du balayage ; une offre qui n'est plus
 * {@code ACCEPTED} n'est pas touchée, donc deux passages successifs ne produisent qu'une annulation. Une transaction
 * neuve par colis ({@code REQUIRES_NEW}). Tourne sans condition sur le drapeau {@code yadony.shopping.enabled}.
 */
@Component
public class ShoppingDeferralExpiryService {

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final BidService bidService;
    private final AuditService auditService;
    private final ShoppingProperties properties;
    private final ApplicationEventPublisher events;
    private final ShoppingParcelClosure closure;

    public ShoppingDeferralExpiryService(BidRepository bids, ShoppingParcelRepository parcels,
                                         AnnouncementRepository announcements, BidService bidService,
                                         AuditService auditService, ShoppingProperties properties,
                                         ApplicationEventPublisher events, ShoppingParcelClosure closure) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.bidService = bidService;
        this.auditService = auditService;
        this.properties = properties;
        this.events = events;
        this.closure = closure;
    }

    /** Date avant laquelle un report est échu à l'instant {@code now}. */
    LocalDateTime cutoff(LocalDateTime now) {
        return now.minusDays(properties.deferralMaxDays());
    }

    /**
     * Annule le colis si son report est échu à l'instant {@code now}.
     *
     * @return vrai si le colis vient d'être annulé
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean expireIfDue(UUID bidId, LocalDateTime now) {
        BidEntity bid = bids.findByIdForUpdate(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED || bid.getParcelKind() != ParcelKind.SHOPPING) {
            return false;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null || parcel.getDeferredAt() == null || !parcel.getDeferredAt().isBefore(cutoff(now))) {
            return false;
        }
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId()).orElse(null);
        UUID travelerId = trip == null ? null : trip.getTravelerId();
        boolean received = parcel.getReceivedAt() != null;

        bidService.cancelBySystem(bidId, BidRejectedEvent.REASON_SHOPPING_DEFERRAL_EXPIRED);

        // Ni adresse, ni nom, ni marchand : l'audit est immuable.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("announcementId", bid.getAnnouncementId().toString());
        payload.put("deferralMaxDays", properties.deferralMaxDays());
        payload.put("previousState", parcel.getState().name());
        payload.put("received", received);
        auditService.log("BID", bidId, "SHOPPING_DEFERRAL_EXPIRED", null, payload);

        events.publishEvent(new ShoppingDeferralExpiredEvent(bidId, bid.getSenderId(), travelerId));
        // Objet déjà reçu : carton signalé dans cette transaction, une seule fois (le passage de clôture qui suit le
        // commit le trouve signalé).
        closure.flagStrayIfReceived(bid, parcel, travelerId, now, ShoppingParcelClosure.CAUSE_DEFERRAL_EXPIRED);
        return true;
    }
}
