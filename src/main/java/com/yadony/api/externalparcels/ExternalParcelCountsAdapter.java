package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.matching.port.ExternalParcelCounts;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Compteurs des colis hors Yadony d'un trajet ({@link ExternalParcelCounts}, défini dans {@code matching}) : les colis
 * ni annulés ni rendus à l'expéditeur, pour l'équipe du trajet ({@link TripPort#isTeamMember}). Le plafond par trajet ({@code maxPerTrip}) borne la liste lue : les kilos sont
 * sommés ici plutôt que par une agrégation SQL, sans risque de type selon la base.
 */
@Component
public class ExternalParcelCountsAdapter implements ExternalParcelCounts {

    /** Colis qui ne comptent plus sur le trajet : annulé avant le départ, rendu à l'expéditeur. */
    static final List<ExternalParcelStatus> NOT_COUNTED = List.of(ExternalParcelStatus.CANCELLED,
            ExternalParcelStatus.RETURNED);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelsProperties properties;
    private final TripPort trips;
    private final Clock clock;

    ExternalParcelCountsAdapter(ExternalParcelRepository parcels, ExternalParcelsProperties properties,
                                TripPort trips, Clock clock) {
        this.parcels = parcels;
        this.properties = properties;
        this.trips = trips;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Counts> forTripTeam(UUID announcementId, UUID viewerId) {
        // Drapeau éteint : rien n'est lu (ni lecteur, ni droits, ni colis).
        if (!properties.enabled() || viewerId == null) {
            return Optional.empty();
        }
        if (!trips.isTeamMember(announcementId, viewerId)) {
            return Optional.empty();
        }
        List<BigDecimal> weights = parcels.findWeightsByAnnouncementIdAndStatusNotIn(announcementId, NOT_COUNTED);
        BigDecimal kg = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return Optional.of(new Counts(weights.size(), kg));
    }

    /** Pas de {@code @Transactional} : lu dans la transaction de {@code markArrived}, sous le verrou du trajet. */
    @Override
    public ArrivalFacts arrivalFacts(UUID announcementId) {
        if (!properties.enabled()) {
            return ArrivalFacts.NONE;
        }
        boolean withTraveler = parcels.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(ExternalParcelStatus.WITH_TRAVELER));
        boolean live = withTraveler || parcels.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(ExternalParcelStatus.AT_DEPARTURE_STORE));
        return new ArrivalFacts(live, withTraveler);
    }

    @Override
    public boolean blocksTripRemoval(UUID announcementId) {
        return parcels.existsByAnnouncementIdAndStatusIn(announcementId, ExternalParcelStatus.LIVE);
    }

    /** Pas de {@code @Transactional} : lu dans la transaction de l'appelant (bascule au départ, fin du trajet). */
    @Override
    public boolean holdsTripOpen(UUID announcementId, LocalDate departureDate) {
        if (!properties.enabled()) {
            return false;
        }
        LocalDateTime cutoff = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).minus(properties.tripCloseGrace());
        if (departureDate == null || !departureDate.isBefore(cutoff.toLocalDate())) {
            return parcels.existsByAnnouncementIdAndStatusIn(announcementId, ExternalParcelStatus.LIVE);
        }
        return parcels.existsByAnnouncementIdAndStatusAndArrivedAtGreaterThanEqual(announcementId,
                ExternalParcelStatus.ARRIVED, cutoff);
    }

    @Override
    public Set<UUID> tripsWithExternalParcels(Collection<UUID> announcementIds) {
        if (announcementIds == null || announcementIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(parcels.findAnnouncementIdsAmong(announcementIds));
    }
}
