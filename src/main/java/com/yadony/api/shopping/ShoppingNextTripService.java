package com.yadony.api.shopping;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.TripCapacity;
import com.yadony.api.matching.events.TripActivityChangedEvent;
import com.yadony.api.payments.amendment.BidAmendmentCapacity;
import com.yadony.api.shopping.dto.ShoppingNextTripsResponse;
import com.yadony.api.shopping.events.ShoppingParcelMovedEvent;
import com.yadony.api.shopping.events.ShoppingTripCompletionCheckEvent;
import com.yadony.api.shopping.events.ShoppingWaitChosenEvent;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Achat en ligne resté à quai au départ de son trajet ({@code deferred_at}) : le client choisit d'attendre le prochain
 * voyage du même voyageur, puis le voyageur l'ajoute à l'un de ses trajets à venir. Règle du propriétaire (22/12/2026) :
 * même voyageur, même prix ; sinon le client annule sans frais, tant que le colis n'est pas ajouté.
 *
 * <p>Le déplacement change le trajet d'un colis accepté et payé : tout ce qui dépend du trajet est écrit dans la même
 * transaction, sous le verrou du colis puis des deux trajets (toujours dans l'ordre de leurs identifiants) :
 * <ul>
 *   <li>le prix convenu est figé avant le changement, un colis au tarif du trajet suivrait sinon le nouveau tarif ;</li>
 *   <li>les kilos (colis et modifications acquises) sont rendus à l'ancien trajet et pris au nouveau ;</li>
 *   <li>la limite de dépôt, les rappels et la réponse à un report de trajet repartent de zéro ;</li>
 *   <li>un achat déjà reçu est remis au transport tout de suite : sa réception et son scan seraient refusés ensuite.</li>
 * </ul>
 */
@Service
public class ShoppingNextTripService {

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final ShoppingNextTrips nextTrips;
    private final BidService bidService;
    private final BidAmendmentCapacity amendments;
    private final ParcelTransitions parcelTransitions;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;

    public ShoppingNextTripService(BidRepository bids, ShoppingParcelRepository parcels,
                                   AnnouncementRepository announcements, UserRepository users,
                                   ShoppingNextTrips nextTrips, BidService bidService,
                                   BidAmendmentCapacity amendments, ParcelTransitions parcelTransitions,
                                   AuditService auditService, ApplicationEventPublisher events) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.users = users;
        this.nextTrips = nextTrips;
        this.bidService = bidService;
        this.amendments = amendments;
        this.parcelTransitions = parcelTransitions;
        this.auditService = auditService;
        this.events = events;
    }

    /**
     * Le client attend le prochain voyage. Déjà choisi : sans effet. Refus : 404 {@code user-not-found},
     * {@code bid-not-found}, 403 (pas le client du colis), 409 {@code shopping-not-deferred}.
     */
    @Transactional
    public void waitForNextTrip(UUID bidId, String firebaseUid) {
        BidRepository.BidParties parties = requireParty(bidId, firebaseUid, BidRepository.BidParties::getSenderId,
                "problem.forbidden.shopping-sender-only");
        BidEntity bid = lockBid(bidId);
        ShoppingParcelEntity parcel = requireDeferred(bid);
        if (parcel.getWaitNextTripAt() != null) {
            return;
        }
        parcel.setWaitNextTripAt(LocalDateTime.now(ZoneOffset.UTC));
        parcels.save(parcel);
        auditService.log("BID", bidId, "SHOPPING_WAIT_CHOSEN", bid.getSenderId(),
                Map.of("announcementId", bid.getAnnouncementId().toString()));
        events.publishEvent(new ShoppingWaitChosenEvent(bidId, bid.getSenderId(), parties.getTravelerId()));
    }

    /** Trajets à venir du voyageur où ce colis peut partir. Mêmes refus que {@link #moveToNextTrip}. */
    @Transactional(readOnly = true)
    public ShoppingNextTripsResponse possibleTrips(UUID bidId, String firebaseUid) {
        requireParty(bidId, firebaseUid, BidRepository.BidParties::getTravelerId,
                "problem.forbidden.autorise-effectuer-action");
        BidEntity bid = bids.findById(bidId).orElseThrow(ShoppingNextTripService::bidNotFound);
        ShoppingParcelEntity parcel = requireDeferred(bid);
        AnnouncementEntity current = announcements.findById(bid.getAnnouncementId()).orElseThrow(
                ShoppingNextTripService::bidNotFound);
        BigDecimal needed = nextTrips.neededKg(bid, current);
        return new ShoppingNextTripsResponse(parcel.getWaitNextTripAt() != null, nextTrips.possible(current, parcel).stream()
                .map(trip -> new ShoppingNextTripsResponse.Trip(trip.getId(), trip.getDepartureCity(),
                        trip.getArrivalCity(), trip.getDepartureDate(), trip.getDepartureTime(), trip.getArrivalDate(),
                        trip.getCapacityUnit() == CapacityUnit.KG_FREE ? null : trip.getAvailableKg(),
                        ShoppingNextTrips.fits(trip, needed)))
                .toList());
    }

    /**
     * Le voyageur emporte le colis à son trajet {@code targetId}. Déjà fait : sans effet. Refus : 404
     * {@code user-not-found}, {@code bid-not-found} ; 403 (pas le voyageur du colis) ; 409
     * {@code shopping-not-deferred} (annulé, terminé ou pas reporté), {@code shopping-next-trip-problem} (problème
     * signalé, à lever d'abord), {@code shopping-next-trip-client-choice} (le client n'a pas choisi d'attendre),
     * {@code shopping-next-trip-not-possible} (trajet d'un autre, parti, trop lointain, autre ville, autre devise...),
     * {@code capacity-insufficient}, ou une demande en cours sur le colis (mêmes codes que la remise).
     */
    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public void moveToNextTrip(UUID bidId, String firebaseUid, UUID targetId) {
        BidRepository.BidParties parties = requireParty(bidId, firebaseUid, BidRepository.BidParties::getTravelerId,
                "problem.forbidden.autorise-effectuer-action");
        BidEntity bid = lockBid(bidId);
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel != null && parcel.getDeferredAt() == null && targetId.equals(bid.getAnnouncementId())
                && BidStatus.IN_FLIGHT.contains(bid.getStatus())) {
            return;
        }
        parcel = requireDeferred(bid);
        if (parcel.getState() == ShoppingParcelState.PROBLEM) {
            throw conflict("shopping-next-trip-problem");
        }
        if (parcel.getWaitNextTripAt() == null) {
            throw conflict("shopping-next-trip-client-choice");
        }

        UUID currentId = bid.getAnnouncementId();
        Map<UUID, AnnouncementEntity> trips = lockTrips(currentId, targetId);
        AnnouncementEntity from = trips.get(currentId);
        AnnouncementEntity to = trips.get(targetId);
        if (!nextTrips.isPossible(from, to, parcel)) {
            throw conflict("shopping-next-trip-not-possible");
        }
        // Supplément, modification ou déclaration en attente : ils se jugent sur le trajet où ils ont été demandés.
        parcelTransitions.assertHandoverNotBlocked(bid);
        TripCapacity.assertWeightFitsRemaining(to.getCapacityUnit() == CapacityUnit.KG_FREE ? null : to.getAvailableKg(),
                nextTrips.neededKg(bid, from));

        bidService.freezeAgreedPrice(bid, from);
        TripCapacity.release(from, bid);
        bid.setAnnouncementId(targetId);
        TripCapacity.reserve(to, bid);
        amendments.moveTo(bidId, from, to);
        announcements.save(from);
        announcements.save(to);

        bid.applyHandoverFrom(to);
        bid.setPendingRescheduleId(null);
        bid.setH2AlertSentAt(null);
        bid.setVoyageurConfirmed(false);
        bids.save(bid);

        boolean alreadyReceived = parcel.isReceivedConform();
        parcel.setDeferredAt(null);
        parcel.setOriginAnnouncementId(null);
        parcel.setWaitNextTripAt(null);
        parcel.setReminderD2SentAt(null);
        parcel.setReminderD1SentAt(null);
        parcel.setState(alreadyReceived ? ShoppingParcelState.RECEIVED : ShoppingParcelState.CONSENTED);
        parcels.save(parcel);
        if (alreadyReceived) {
            parcelTransitions.markHandedOver(new ParcelTransitions.HandoverInput(bid, to, to.getTravelerId(),
                    ScanMethod.SHOPPING_RECEPTION, lastPhotoKey(parcel), null, null, null, null, "SHOPPING_NEXT_TRIP"));
        }

        // Ni adresse, ni nom, ni marchand : l'audit est immuable.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("fromAnnouncementId", currentId.toString());
        payload.put("toAnnouncementId", targetId.toString());
        payload.put("deferralCount", parcel.getDeferralCount());
        payload.put("handedOver", alreadyReceived);
        auditService.log("BID", bidId, "SHOPPING_MOVED_TO_NEXT_TRIP", parties.getTravelerId(), payload);
        events.publishEvent(new ShoppingParcelMovedEvent(bidId, bid.getSenderId(), to.getTravelerId(), targetId,
                to.getDepartureDate()));
        // Dernier colis en vol de l'ancien trajet : sans ce contrôle, il resterait « En cours » pour toujours.
        events.publishEvent(new ShoppingTripCompletionCheckEvent(currentId));
        events.publishEvent(new TripActivityChangedEvent(targetId, to.getTravelerId()));
    }

    // ── Gardes ───────────────────────────────────────────────────────────────

    /** Droit lu sans verrou ni entité chargée : un tiers ne verrouille jamais le colis d'un autre. */
    private BidRepository.BidParties requireParty(UUID bidId, String firebaseUid,
                                                  Function<BidRepository.BidParties, UUID> role, String messageKey) {
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        BidRepository.BidParties parties = bids.findPartiesById(bidId).orElseThrow(
                ShoppingNextTripService::bidNotFound);
        if (!userId.equals(role.apply(parties))) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", messageKey);
        }
        return parties;
    }

    private BidEntity lockBid(UUID bidId) {
        return bids.findByIdForUpdate(bidId).orElseThrow(ShoppingNextTripService::bidNotFound);
    }

    /** Fiche d'un achat en ligne accepté et resté à quai, sinon 409 {@code shopping-not-deferred}. */
    private ShoppingParcelEntity requireDeferred(BidEntity bid) {
        return Optional.of(bid)
                .filter(b -> b.getStatus() == BidStatus.ACCEPTED && b.getParcelKind() == ParcelKind.SHOPPING)
                .flatMap(b -> parcels.findByBidId(b.getId()))
                .filter(parcel -> parcel.getDeferredAt() != null)
                .orElseThrow(() -> conflict("shopping-not-deferred"));
    }

    /** Les deux trajets sous verrou, dans l'ordre de leurs identifiants : deux déplacements croisés ne se bloquent pas. */
    private Map<UUID, AnnouncementEntity> lockTrips(UUID first, UUID second) {
        Map<UUID, AnnouncementEntity> locked = new LinkedHashMap<>();
        Stream.of(first, second).distinct().sorted()
                .forEach(id -> announcements.findByIdForUpdate(id).ifPresent(trip -> locked.put(id, trip)));
        return locked;
    }

    /** Photo de la dernière réception : les plus anciennes, gardées en tête, peuvent être celles d'un problème levé. */
    private static String lastPhotoKey(ShoppingParcelEntity parcel) {
        String keys = parcel.getPhotosPurgedAt() == null ? parcel.getReceivedPhotoKeys() : null;
        return keys == null || keys.isBlank() ? null : keys.substring(keys.lastIndexOf(',') + 1).strip();
    }

    private static YadonyBusinessException bidNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found");
    }

    private static YadonyBusinessException conflict(String code) {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, code, "problem." + code);
    }
}
