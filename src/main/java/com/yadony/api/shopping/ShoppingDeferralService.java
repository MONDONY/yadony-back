package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
import com.yadony.api.shopping.events.ShoppingTripCompletionCheckEvent;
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
 * Le report d'un colis achat en ligne au départ de son trajet, écrit à un seul endroit : appelé par
 * {@link ShoppingDepartureListener} (au départ) et par {@link ShoppingDeferralCatchUpJob} (rattrapage horaire).
 *
 * <p>« Reporté pour ce trajet » = {@code deferred_at} posé ET {@code origin_announcement_id} = ce trajet. {@code deferred_at}
 * seul est la vérité de « ce colis est reporté » ({@link ShoppingGateAdapter#isDeferred}, la réception) ; le trajet
 * d'origine, le compteur, l'audit, l'événement et les pushs ne sont écrits qu'ici. La réception d'un voyageur arrivée
 * entre l'heure de départ et la bascule du trajet pose {@code deferred_at} seul : le départ ou le rattrapage complète
 * alors le report, en gardant la date déjà posée. Un second passage sur le même trajet ne fait rien.
 *
 * <p>Un état {@code PROBLEM} (problème à lever) ou {@code RECEIVED_DEFERRED} (déjà reçu) est gardé ; tout autre devient
 * {@code DEFERRED}. Un colis {@code RECEIVED} (remis) ou {@code CLOSED} n'est jamais touché, ni un colis plus
 * {@code ACCEPTED}. Le trajet doit être parti ({@code IN_PROGRESS} ou {@code COMPLETED}).
 *
 * <p>Une transaction neuve par colis ({@code REQUIRES_NEW}) : l'échec d'un colis n'empêche ni les autres ni l'appelant.
 */
@Component
public class ShoppingDeferralService {

    /** États où le voyageur a remis l'achat au transport, ou où le dossier est clos : rien à reporter. */
    private static final Set<ShoppingParcelState> NOTHING_TO_DEFER =
            EnumSet.of(ShoppingParcelState.RECEIVED, ShoppingParcelState.CLOSED);

    /** États gardés tels quels au report : le problème reste à lever, le colis est déjà reçu. */
    private static final Set<ShoppingParcelState> KEPT_STATES =
            EnumSet.of(ShoppingParcelState.PROBLEM, ShoppingParcelState.RECEIVED_DEFERRED);

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    public ShoppingDeferralService(BidRepository bids, ShoppingParcelRepository parcels,
                                   AnnouncementRepository announcements, AuditService auditService,
                                   ApplicationEventPublisher events) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.auditService = auditService;
        this.events = events;
    }

    /**
     * Reporte le colis s'il ne l'est pas encore pour ce trajet : {@code deferred_at} (gardé s'il est déjà posé),
     * trajet d'origine, {@code deferral_count + 1}, audit {@code SHOPPING_DEFERRED} (sans donnée personnelle, acteur
     * système), puis {@link ShoppingParcelDeferredEvent}. Colis relu sous son verrou, comme la réception du voyageur.
     *
     * @return vrai si le report vient d'être écrit
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean deferIfNeeded(UUID bidId, UUID announcementId) {
        BidEntity bid = bids.findByIdForUpdate(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED || bid.getParcelKind() != ParcelKind.SHOPPING
                || !announcementId.equals(bid.getAnnouncementId())) {
            return false;
        }
        AnnouncementEntity trip = announcements.findById(announcementId).orElse(null);
        if (trip == null || (trip.getStatus() != AnnouncementStatus.IN_PROGRESS
                && trip.getStatus() != AnnouncementStatus.COMPLETED)) {
            return false;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null || NOTHING_TO_DEFER.contains(parcel.getState())
                || (parcel.getDeferredAt() != null && announcementId.equals(parcel.getOriginAnnouncementId()))) {
            return false;
        }
        ShoppingParcelState previous = parcel.getState();
        if (parcel.getDeferredAt() == null) {
            parcel.setDeferredAt(LocalDateTime.now(ZoneOffset.UTC));
        }
        parcel.setDeferralCount(parcel.getDeferralCount() + 1);
        parcel.setOriginAnnouncementId(announcementId);
        if (!KEPT_STATES.contains(previous)) {
            parcel.setState(ShoppingParcelState.DEFERRED);
        }
        parcels.save(parcel);

        // Ni adresse, ni nom, ni marchand : l'audit est immuable.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("announcementId", announcementId.toString());
        payload.put("deferralCount", parcel.getDeferralCount());
        payload.put("previousState", previous.name());
        auditService.log("BID", bidId, "SHOPPING_DEFERRED", null, payload);
        events.publishEvent(new ShoppingParcelDeferredEvent(bidId, bid.getSenderId(), trip.getTravelerId(),
                announcementId));
        return true;
    }

    /**
     * Demande le contrôle de fin d'un trajet dont les seuls colis en vol sont reportés (rattrapage d'une fin perdue).
     * Publié dans une transaction neuve : {@code matching/} l'écoute après le commit.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void requestCompletionCheck(UUID announcementId) {
        events.publishEvent(new ShoppingTripCompletionCheckEvent(announcementId));
    }
}
