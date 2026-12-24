package com.yadony.api.shopping;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.MatchingNegotiationConfig;
import com.yadony.api.matching.ShoppingReplyRules;
import com.yadony.api.shopping.events.ShoppingReplyOverdueEvent;
import com.yadony.api.tracking.TripPositionService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Relance d'UNE demande d'achat en ligne restée sans réponse du voyageur, appelée par {@link ShoppingScheduler} : passé
 * le délai de première réponse ({@code shopping-first-reply-hours}, 24 h), le client apprend qu'il peut choisir un autre
 * voyageur. Rien n'est fermé : un accord à la trentième heure reste valable.
 *
 * <p>Tout est relu ici ({@link ShoppingReplyRules#awaitingFirstReply} : discussion ouverte, aucune contre-offre du
 * voyageur), trajet encore à venir compris. Idempotent par réservation : l'UPDATE conditionnel pose la date avant la
 * publication, donc une seule relance par demande, même si le client et le voyageur négocient ensuite. Une transaction
 * neuve par demande.
 */
@Component
public class ShoppingReplyReminderService {

    private final BidRepository bids;
    private final ShoppingParcelRepository parcels;
    private final AnnouncementRepository announcements;
    private final MatchingNegotiationConfig config;
    private final ApplicationEventPublisher events;
    private final ShoppingProperties properties;

    public ShoppingReplyReminderService(BidRepository bids, ShoppingParcelRepository parcels,
                                        AnnouncementRepository announcements, MatchingNegotiationConfig config,
                                        ApplicationEventPublisher events, ShoppingProperties properties) {
        this.bids = bids;
        this.parcels = parcels;
        this.announcements = announcements;
        this.config = config;
        this.events = events;
        this.properties = properties;
    }

    /** Une demande envoyée avant cet instant a dépassé le délai de première réponse à {@code now}. */
    public LocalDateTime cutoff(LocalDateTime now) {
        return now.minusHours(config.shoppingFirstReplyHours());
    }

    /** @return vrai si la relance vient d'être réservée et publiée */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean remindIfDue(UUID bidId, LocalDateTime now) {
        // Drapeau éteint : plus aucun nouvel achat, donc aucun autre voyageur à proposer.
        if (!properties.enabled()) {
            return false;
        }
        BidEntity bid = bids.findById(bidId).orElse(null);
        if (bid == null || !ShoppingReplyRules.awaitingFirstReply(bid) || bid.getCreatedAt().isAfter(cutoff(now))) {
            return false;
        }
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId()).orElse(null);
        if (trip == null || (trip.getStatus() != AnnouncementStatus.ACTIVE
                && trip.getStatus() != AnnouncementStatus.FULL)) {
            return false;
        }
        OffsetDateTime departure = TripPositionService.departureInstant(trip);
        if (departure != null && !departure.toInstant().isAfter(now.toInstant(ZoneOffset.UTC))) {
            return false;
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElse(null);
        if (parcel == null || parcels.claimReplyOverdue(parcel.getId(), now) != 1) {
            return false;
        }
        events.publishEvent(new ShoppingReplyOverdueEvent(bidId, bid.getSenderId(), trip.getId()));
        return true;
    }
}
