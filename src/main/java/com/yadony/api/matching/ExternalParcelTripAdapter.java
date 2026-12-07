package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.tracking.TrackingActorPolicy;
import com.yadony.api.tracking.TrackingActorPolicy.ScanActor;
import com.yadony.api.tracking.TrackingSide;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Le trajet vu depuis {@code externalparcels/} ({@link TripPort}) : verrou pessimiste du trajet, kilos pris et rendus
 * par la règle de l'entité ({@link AnnouncementEntity#reserveCapacity} / {@link AnnouncementEntity#releaseCapacity},
 * via {@link TripCapacity}), droits d'agir par {@link TrackingActorPolicy}, la règle unique du suivi des colis.
 *
 * <p>L'appelant tient la transaction : verrou, contrôle et écriture se font sous le même verrou, comme les
 * acceptations de colis. Hors transaction, {@code MANDATORY} refuse plutôt que de prendre des kilos sans verrou.
 */
@Component
public class ExternalParcelTripAdapter implements TripPort {

    /**
     * Borne des trajets portés lus pour la liste « à confirmer » : un porteur est un membre d'équipe désigné pour un
     * voyage ; au-delà de 90 jours après le départ, la question reste posée au créateur du trajet (copie
     * {@code trip_creator_id} des colis, sans borne), et la liste du porteur ne grossit pas avec son historique.
     */
    static final int CARRIED_TRIPS_MAX_AGE_DAYS = 90;
    static final int CARRIED_TRIPS_MAX = 200;

    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final TrackingActorPolicy actorPolicy;
    private final EntityManager entityManager;

    ExternalParcelTripAdapter(AnnouncementRepository announcements, UserRepository users,
                              TrackingActorPolicy actorPolicy, EntityManager entityManager) {
        this.announcements = announcements;
        this.users = users;
        this.actorPolicy = actorPolicy;
        this.entityManager = entityManager;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public TripView lockForExternalParcel(UUID announcementId) {
        return view(lock(announcementId));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<TripView> findForPublicPage(UUID announcementId) {
        return announcements.findById(announcementId).map(ExternalParcelTripAdapter::view);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> travelerFirstName(UUID announcementId) {
        return announcements.findById(announcementId).map(AnnouncementEntity::getTravelerId)
                .flatMap(users::findById).map(UserEntity::getFirstName)
                .map(String::trim).filter(name -> !name.isEmpty());
    }

    /**
     * Même règle que le fuseau de livraison des déclarations : ville d'arrivée, sinon pays d'arrivée, sinon fuseau
     * enregistré du trajet.
     */
    @Override
    @Transactional(readOnly = true)
    public ZoneId arrivalZone(UUID announcementId) {
        return announcements.findById(announcementId).map(trip -> {
            String city = trip.getArrivalCity();
            String country = trip.getArrivalCountryCode();
            boolean known = (city != null && !city.isBlank()) || (country != null && !country.isBlank());
            return known
                    ? TripTimezones.zoneOf(TripTimezones.resolve(city, country, TripTimezones.Lookup.of(announcements)))
                    : TripTimezones.zoneOf(trip.getTimezone());
        }).orElseGet(() -> TripTimezones.zoneOf(null));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<LocalZone> knownZone(UUID announcementId, Side side) {
        return announcements.findById(announcementId).flatMap(trip -> {
            String city = side == Side.DEPARTURE ? trip.getDepartureCity() : trip.getArrivalCity();
            String country = side == Side.DEPARTURE ? trip.getDepartureCountryCode() : trip.getArrivalCountryCode();
            TripTimezones.Lookup lookup = TripTimezones.Lookup.of(announcements);
            Optional<String> byCity = TripTimezones.find(city, country,
                    new TripTimezones.Lookup(lookup.byCity(), code -> Optional.empty()));
            if (byCity.isPresent()) {
                return Optional.of(new LocalZone(ZoneId.of(byCity.get()), true));
            }
            // Fuseau principal du pays : l'heure de la ville seulement si le pays n'a qu'un fuseau.
            return TripTimezones.find(null, country, lookup).map(zone -> new LocalZone(ZoneId.of(zone),
                    announcements.countTimezonesByCountryCode(country.trim().toUpperCase(java.util.Locale.ROOT))
                            <= 1));
        });
    }

    private static TripView view(AnnouncementEntity trip) {
        // Heure de départ inconnue : minuit, le jour de départ compte seul.
        LocalTime time = trip.getDepartureTime() != null ? trip.getDepartureTime() : LocalTime.MIDNIGHT;
        LocalDateTime departureAt = trip.getDepartureDate() != null ? trip.getDepartureDate().atTime(time) : null;
        return new TripView(trip.getId(), trip.getTravelerId(), trip.getCarrierId(), trip.getStatus().name(),
                !trip.isPricedPerM3(), trip.getLinkedPackageRequestId() != null, trip.getArrivalStoreId(),
                trip.getDepartureCity(), trip.getArrivalCity(), departureAt, trip.getDepartureCountryCode(),
                trip.getArrivalCountryCode());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void reserveKg(UUID announcementId, BigDecimal kg) {
        requirePositive(kg);
        AnnouncementEntity trip = lock(announcementId);
        TripCapacity.assertWeightBookableExternal(trip, kg);
        if (trip.reserveCapacity(kg)) {
            announcements.save(trip);
        }
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseKg(UUID announcementId, BigDecimal kg) {
        requirePositive(kg);
        AnnouncementEntity trip = lock(announcementId);
        if (trip.releaseCapacity(kg)) {
            announcements.save(trip);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public ScanRight assertCanAct(UUID announcementId, UUID userId, Side side) {
        AnnouncementEntity trip = announcements.findById(announcementId).orElseThrow(ExternalParcelTripAdapter::tripNotFound);
        UserEntity user = users.findById(userId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        ScanActor actor = actorPolicy.assertCanScan(trip, user,
                side == Side.ARRIVAL ? TrackingSide.ARRIVAL : TrackingSide.DEPARTURE,
                "forbidden", "problem.forbidden.autorise-effectuer-action");
        return new ScanRight(actor.actorId(), actor.storeIdOrNull(), actor.kind().name());
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isTeamMember(UUID announcementId, UUID userId) {
        AnnouncementEntity trip = announcements.findById(announcementId).orElse(null);
        UserEntity user = trip == null ? null : users.findById(userId).orElse(null);
        return user != null && actorPolicy.readAccess(trip, user) != TrackingActorPolicy.ReadAccess.NONE;
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> announcementIdsCarriedBy(UUID userId) {
        return announcements.findIdsCarriedSince(userId,
                LocalDate.now(ZoneOffset.UTC).minusDays(CARRIED_TRIPS_MAX_AGE_DAYS),
                PageRequest.of(0, CARRIED_TRIPS_MAX));
    }

    /** Erreur de programmation, pas une erreur d'API : l'appelant valide le poids en amont. */
    private static void requirePositive(BigDecimal kg) {
        if (kg == null || kg.signum() <= 0) {
            throw new IllegalArgumentException("Les kilos d'un colis hors Yadony doivent être strictement positifs : " + kg);
        }
    }

    /**
     * Verrouille le trajet et le rend À JOUR, quel que soit l'ordre des appels de l'appelant. Si le trajet est déjà dans
     * la session (chargé par {@link #assertCanAct}, par exemple), la requête verrouillée rend l'instance gérée avec ses
     * kilos d'avant l'attente du verrou : deux colis se partageraient les mêmes kilos. D'où le
     * {@code refresh} après le verrou, précédé d'un {@code flush} pour ne pas perdre un changement déjà fait dans
     * cette transaction (deux réservations successives).
     */
    private AnnouncementEntity lock(UUID announcementId) {
        entityManager.flush();
        AnnouncementEntity trip = announcements.findByIdForUpdate(announcementId)
                .orElseThrow(ExternalParcelTripAdapter::tripNotFound);
        entityManager.refresh(trip);
        return trip;
    }

    private static YadonyBusinessException tripNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                "problem.announcement-not-found");
    }
}
