package com.yadony.api.shopping;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.events.ShoppingReminderEvent;
import com.yadony.api.tracking.TripPositionService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Rappel d'UN colis achat en ligne avant le départ de son trajet, appelé par {@link ShoppingScheduler} : tant que le
 * voyageur n'a pas confirmé la réception de l'achat, l'expéditeur et lui sont prévenus à moins de 48 h du départ (J-2),
 * puis à moins de 24 h (J-1).
 *
 * <p>Tout est relu ici, jamais cru sur la foi du balayage : offre {@code ACCEPTED}, colis ni reçu ni reporté, trajet
 * encore à venir ({@code ACTIVE} ou {@code FULL}), heure de départ exacte. Le colis n'est pas fermé quand l'offre est
 * annulée ou refusée : le statut de l'offre fait foi. Un colis vu pour la première fois dans les dernières 24 h ne
 * reçoit que le J-1 (le J-2 est marqué envoyé avec lui, pour ne jamais partir en retard).
 *
 * <p>Idempotent par réservation : un UPDATE conditionnel ({@code reminder_dX_sent_at IS NULL}) pose la date avant la
 * publication, deux passages concurrents n'envoient jamais deux fois (modèle {@code TripPromptScheduler}). Le revers
 * est un envoi au plus une fois : un push perdu n'est pas rejoué, voulu pour un simple rappel. Une transaction neuve
 * par colis ({@code REQUIRES_NEW}).
 */
@Component
public class ShoppingReminderService {

    /** Le rappel J-2 part à moins de 48 h du départ, le J-1 à moins de 24 h. */
    static final Duration D2_WINDOW = Duration.ofHours(48);
    static final Duration D1_WINDOW = Duration.ofHours(24);

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final ApplicationEventPublisher events;

    public ShoppingReminderService(BidRepository bids, ShoppingParcelRepository parcels,
                                   AnnouncementRepository announcements, ApplicationEventPublisher events) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.events = events;
    }

    /**
     * Envoie le rappel dû à l'instant {@code now}, s'il y en a un et s'il n'est pas déjà parti.
     *
     * @return vrai si un rappel vient d'être réservé et publié
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean remindIfDue(UUID bidId, LocalDateTime now) {
        BidEntity bid = bids.findById(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED || bid.getParcelKind() != ParcelKind.SHOPPING) {
            return false;
        }
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId()).orElse(null);
        if (trip == null || (trip.getStatus() != AnnouncementStatus.ACTIVE
                && trip.getStatus() != AnnouncementStatus.FULL)) {
            return false;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null || parcel.getReceivedAt() != null || parcel.getDeferredAt() != null) {
            return false;
        }
        OffsetDateTime departure = TripPositionService.departureInstant(trip);
        if (departure == null) {
            return false;
        }
        Duration remaining = Duration.between(now.toInstant(ZoneOffset.UTC), departure.toInstant());
        if (remaining.isNegative() || remaining.isZero() || remaining.compareTo(D2_WINDOW) > 0) {
            return false;
        }
        int daysBefore = remaining.compareTo(D1_WINDOW) <= 0 ? 1 : 2;
        int claimed = daysBefore == 1
                ? parcels.claimReminderD1(parcel.getId(), now)
                : parcels.claimReminderD2(parcel.getId(), now);
        if (claimed != 1) {
            return false;
        }
        events.publishEvent(new ShoppingReminderEvent(bidId, bid.getSenderId(), trip.getTravelerId(), trip.getId(),
                daysBefore));
        return true;
    }
}
