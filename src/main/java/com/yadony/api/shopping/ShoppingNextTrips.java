package com.yadony.api.shopping;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.NextTripRules;
import com.yadony.api.payments.amendment.BidAmendmentCapacity;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Prochains voyages possibles d'un achat resté à quai : lecture seule, partagée par la fiche ({@link ShoppingViewService})
 * et par le déplacement ({@link ShoppingNextTripService}).
 */
@Component
public class ShoppingNextTrips {

    private static final Comparator<AnnouncementEntity> SOONEST_FIRST = Comparator
            .comparing(AnnouncementEntity::getDepartureDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(AnnouncementEntity::getId);

    private final AnnouncementRepository announcements;
    private final BidAmendmentCapacity amendments;
    private final ShoppingProperties properties;
    private Clock clock = Clock.systemUTC();

    public ShoppingNextTrips(AnnouncementRepository announcements, BidAmendmentCapacity amendments,
                             ShoppingProperties properties) {
        this.announcements = announcements;
        this.amendments = amendments;
        this.properties = properties;
    }

    /** Horloge des tests. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Trajets à venir du même voyageur où ce colis peut aller, place comprise ou non, le plus proche d'abord. */
    List<AnnouncementEntity> possible(AnnouncementEntity current, ShoppingParcelEntity parcel) {
        return announcements.findActiveByTravelerId(current.getTravelerId()).stream()
                .filter(candidate -> isPossible(current, candidate, parcel))
                .sorted(SOONEST_FIRST)
                .toList();
    }

    /**
     * Le client attend {@code deferralMaxDays} jours au plus depuis le report : au-delà, son colis est annulé et
     * remboursé. Un trajet qui part plus tard ne peut donc pas l'emporter, l'ajouter le priverait de cette sortie.
     */
    boolean isPossible(AnnouncementEntity current, AnnouncementEntity candidate, ShoppingParcelEntity parcel) {
        return NextTripRules.possible(current, candidate, clock) && candidate.getDepartureDate() != null
                && !candidate.getDepartureDate().isAfter(
                        parcel.getDeferredAt().toLocalDate().plusDays(properties.deferralMaxDays()));
    }

    /** Kilos que le colis prendra au trajet, modifications acquises comprises ; null pour un colis sans poids. */
    BigDecimal neededKg(BidEntity bid, AnnouncementEntity current) {
        return bid.getWeightKg() == null ? null : bid.getWeightKg().add(amendments.heldKg(bid.getId(), current));
    }

    /** Reste-t-il la place ? Toujours vrai au kilo libre, sans poids ou sans capacité connue. */
    static boolean fits(AnnouncementEntity trip, BigDecimal neededKg) {
        return trip.getCapacityUnit() == CapacityUnit.KG_FREE || neededKg == null || trip.getAvailableKg() == null
                || neededKg.compareTo(trip.getAvailableKg()) <= 0;
    }

    /** Date du prochain voyage où le colis tient ; null si aucun n'est publié (l'app dit alors « pas encore de date »). */
    LocalDate nextDeparture(BidEntity bid, ShoppingParcelEntity parcel) {
        Optional<AnnouncementEntity> current = announcements.findById(bid.getAnnouncementId());
        if (current.isEmpty()) {
            return null;
        }
        BigDecimal needed = neededKg(bid, current.get());
        return possible(current.get(), parcel).stream()
                .filter(trip -> fits(trip, needed))
                .map(AnnouncementEntity::getDepartureDate)
                .findFirst().orElse(null);
    }
}
