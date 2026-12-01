package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.AssignedTripDetailResponse;
import com.yadony.api.company.dto.AssignedTripResponse;
import com.yadony.api.company.dto.PublicStoreView;
import com.yadony.api.company.dto.StoreView;
import com.yadony.api.company.dto.CarrierView;
import com.yadony.api.company.events.CarrierAssignedEvent;
import com.yadony.api.company.events.CarrierRemovedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.DepartureRules;
import com.yadony.api.matching.TripCarrierPort;
import com.yadony.api.travelerstatus.WeeklyTripCapService;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Porteur d'un trajet de société : un membre accepté de son équipe, au KYC vérifié, qui voyage et scanne à sa
 * place. La société reste le créateur ({@code travelerId}) : négociation, argent, annulation et litiges. Le
 * porteur s'associe à la création ou après, se change et se retire jusqu'au départ, et se fige dès qu'un colis
 * lui est remis (scan DEPART ; avec un magasin de départ, scan TRANSIT). Chaque modification verrouille d'abord la ligne de la société.
 *
 * <p>Le porteur passe le plafond hebdomadaire des non-sociétés ({@link WeeklyTripCapService}) avant d'être associé.
 * Verrous, toujours dans cet ordre : la ligne de la société, puis celle du porteur (seulement s'il est plafonné,
 * donc pas une société : jamais deux sociétés qui s'attendent l'une l'autre), puis les colis vivants du trajet.
 * Deux sociétés qui associent en même temps le même voyageur à deux trajets de la même semaine s'attendent sur
 * la ligne du voyageur : la seconde recompte après la validation de la première.
 */
@Service
public class CarrierAssignmentService implements TripCarrierPort {

    /** Statuts où le trajet n'accepte plus de changement de porteur, en plus du départ lui-même. */
    private static final Set<AnnouncementStatus> CLOSED = EnumSet.of(AnnouncementStatus.IN_PROGRESS,
            AnnouncementStatus.COMPLETED, AnnouncementStatus.CANCELLED, AnnouncementStatus.REMOVED_BY_ADMIN);

    /** « Mes trajets assignés » : préparés, à venir et en cours ; ni terminés, ni annulés, ni retirés. */
    private static final Set<AnnouncementStatus> VISIBLE_TO_CARRIER = EnumSet.of(AnnouncementStatus.DRAFT,
            AnnouncementStatus.ACTIVE, AnnouncementStatus.FULL, AnnouncementStatus.IN_PROGRESS);

    /**
     * Colis qu'un scan DEPART peut encore faire passer à « remis » ({@code TrackingService.recordScan}, seul
     * point d'écriture d'un DEPART, n'accepte que ces statuts et verrouille d'abord le colis).
     */
    static final Set<BidStatus> SCANNABLE = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT);

    /** Comptes qui ne peuvent pas porter de trajet, traités comme hors de l'équipe. */
    private static final Set<UserStatus> BARRED = EnumSet.of(UserStatus.SUSPENDED, UserStatus.BANNED);

    private static final String ENTITY = "ANNOUNCEMENT";

    private final AnnouncementRepository announcements;
    private final BidRepository bids;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final CompanyMemberService members;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final CompanyProperties properties;
    private final BlockVisibility blocks;
    private final WeeklyTripCapService weeklyCap;
    private final StoreViews storeViews;
    private final StoreRules rules;

    public CarrierAssignmentService(AnnouncementRepository announcements, BidRepository bids, UserRepository users,
                                    CompanyPolicy policy, CompanyMemberService members,
                                    AuditService audit,
                                    ApplicationEventPublisher events, Clock clock, CompanyProperties properties,
                                    BlockVisibility blocks, WeeklyTripCapService weeklyCap, StoreViews storeViews,
                                    StoreRules rules) {
        this.announcements = announcements;
        this.bids = bids;
        this.users = users;
        this.policy = policy;
        this.members = members;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
        this.properties = properties;
        this.blocks = blocks;
        this.weeklyCap = weeklyCap;
        this.storeViews = storeViews;
        this.rules = rules;
    }

    /**
     * Associe, change ou retire ({@code carrierIdOrNull} nul) le porteur d'un trajet, par son seul créateur.
     * Redemander le porteur actuel ne change rien.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public void assign(UUID announcementId, UUID companyUserId, UUID carrierIdOrNull) {
        UserEntity company = users.findByIdForUpdate(companyUserId).orElseThrow(CarrierAssignmentService::userNotFound);
        AnnouncementEntity trip = announcements.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
        if (!companyUserId.equals(trip.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.modifier-ce-trajet");
        }
        // Retirer reste possible pour un créateur qui n'est plus une société : il reprend son trajet.
        if (carrierIdOrNull != null) {
            requireCompany(company);
        }
        UUID current = trip.getCarrierId();
        if (Objects.equals(current, carrierIdOrNull)) {
            return;
        }
        requireNotStarted(trip);
        if (carrierIdOrNull != null) {
            // Après la ligne société, avant les colis : verrou de la ligne du porteur, puis comptage de sa semaine.
            requireWeeklyRoom(requireEligibleCarrier(company.getId(), carrierIdOrNull), trip.getDepartureDate());
        }
        if (hasRemittance(trip)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "carrier-locked-parcel-remitted",
                    "problem.carrier-locked-parcel-remitted");
        }
        announcements.assignCarrier(trip.getId(), carrierIdOrNull);
        if (current != null) {
            removed(trip, company.getId(), current, carrierIdOrNull == null ? "REMOVED" : "REPLACED",
                    carrierIdOrNull != null);
        }
        if (carrierIdOrNull != null) {
            assigned(trip, company, carrierIdOrNull, current);
        }
    }

    /** Porteur demandé à la création (brouillon compris), dans la transaction de création. */
    @Override
    @Transactional
    public void assignOnCreate(AnnouncementEntity created, UUID carrierId) {
        if (carrierId == null) {
            return;
        }
        UserEntity company = users.findByIdForUpdate(created.getTravelerId())
                .orElseThrow(CarrierAssignmentService::userNotFound);
        requireCompany(company);
        requireNotStarted(created);
        requireWeeklyRoom(requireEligibleCarrier(company.getId(), carrierId), created.getDepartureDate());
        announcements.assignCarrier(created.getId(), carrierId);
        assigned(created, company, carrierId, null);
    }

    @Override
    @Transactional
    public void assertCarrierCanTake(AnnouncementEntity trip, java.time.LocalDate departureDate) {
        if (trip.getCarrierId() == null) {
            return;
        }
        users.findById(trip.getCarrierId()).ifPresent(carrier -> requireWeeklyRoom(carrier, departureDate));
    }

    /**
     * Place libre dans la semaine de ce départ pour ce porteur : verrou de sa ligne puis comptage (créés et portés),
     * 403 {@code weekly-limit-reached} sinon. Un porteur société n'est pas plafonné.
     */
    private void requireWeeklyRoom(UserEntity carrier, java.time.LocalDate departureDate) {
        weeklyCap.assertCanTake(carrier, java.util.Collections.singletonList(departureDate));
    }

    /**
     * Détache ce membre des trajets de la société qui ne sont pas partis et n'ont aucun colis remis. Un trajet
     * dont un colis est déjà remis garde son porteur jusqu'à la livraison.
     *
     * @return le nombre de trajets détachés
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public int detachFromUpcoming(UUID companyId, UUID memberId) {
        users.findByIdForUpdate(companyId);
        int detached = 0;
        for (AnnouncementEntity trip : announcements.findByTravelerIdAndCarrierId(companyId, memberId)) {
            if (isStarted(trip) || hasRemittance(trip)) {
                continue;
            }
            announcements.assignCarrier(trip.getId(), null);
            removed(trip, companyId, memberId, "DETACHED", false);
            detached++;
        }
        return detached;
    }

    /** « Mes trajets assignés » du porteur, par date de départ. Jamais de numéro de téléphone. */
    @Transactional(readOnly = true)
    public List<AssignedTripResponse> assignedTrips(UUID carrierId) {
        List<AnnouncementEntity> trips =
                announcements.findByCarrierIdAndStatusInOrderByDepartureDateAsc(carrierId, VISIBLE_TO_CARRIER);
        if (trips.isEmpty()) {
            return List.of();
        }
        Map<UUID, UserEntity> companies = users.findAllById(
                        trips.stream().map(AnnouncementEntity::getTravelerId).distinct().toList()).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        return trips.stream().map(trip -> AssignedTripResponse.of(trip, companyNameOrNull(companies.get(trip.getTravelerId()))))
                .toList();
    }

    /**
     * Détail d'un trajet confié (spec §8, écran 32) : le trajet, ses colis vivants (acceptés, remis, en route,
     * arrivés) triés par numéro, leur nombre et leur poids total, le magasin où prendre et celui où déposer (sans
     * téléphone). Aucun nom de personne, aucun téléphone, aucun montant. 404 {@code announcement-not-found} pour un
     * trajet inconnu, dont l'appelant n'est pas le porteur, ou que « Mes trajets assignés » ne montre plus ; 404
     * aussi drapeau des magasins éteint.
     */
    @Transactional(readOnly = true)
    public AssignedTripDetailResponse assignedTrip(UUID carrierId, UUID announcementId) {
        if (!properties.storesEnabled()) {
            throw tripNotFound();
        }
        AnnouncementEntity trip = announcements.findById(announcementId)
                .filter(a -> carrierId.equals(a.getCarrierId()) && VISIBLE_TO_CARRIER.contains(a.getStatus()))
                .orElseThrow(CarrierAssignmentService::tripNotFound);
        String company = users.findById(trip.getTravelerId()).map(CarrierAssignmentService::companyName).orElse(null);
        String area = deliveryArea(trip.getDeliveryAddressLabel(), trip.getArrivalCity());
        List<AssignedTripDetailResponse.Parcel> parcels = bids.findByAnnouncementIdAndStatusIn(trip.getId(), CARRIED)
                .stream()
                .sorted(Comparator.comparing(BidEntity::getTrackingNumber,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(b -> new AssignedTripDetailResponse.Parcel(b.getTrackingNumber(), StoreParcelQuery.content(b),
                        b.getWeightKg(), area, b.getStatus().name()))
                .toList();
        BigDecimal total = parcels.stream().map(AssignedTripDetailResponse.Parcel::weightKg).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new AssignedTripDetailResponse(AssignedTripResponse.of(trip, company),
                publicStore(trip.getDepartureStoreId()), publicStore(trip.getArrivalStoreId()), parcels.size(), total,
                parcels);
    }

    /** Colis montrés au porteur : ceux qu'il a à prendre, qu'il porte ou qu'il a déposés, pas encore livrés. */
    private static final List<BidStatus> CARRIED = List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    private PublicStoreView publicStore(UUID storeId) {
        StoreView view = storeId == null ? null : storeViews.view(storeId, false);
        return view == null ? null : PublicStoreView.of(view);
    }

    /**
     * Quartier d'arrivée lisible par le porteur, tiré du libellé de livraison : le morceau qui précède la ville
     * (« Riviera 2, Cocody, Abidjan » → « Cocody »), sinon le dernier morceau court sans chiffre qui n'est pas la
     * ville (« Rue des Jardins, Cocody » → « Cocody »). Un morceau avec un chiffre (numéro de rue, code postal) ou de
     * plus de trois mots n'est jamais repris. Rien d'exploitable : la ville du trajet.
     */
    static String deliveryArea(String label, String city) {
        if (label == null || label.isBlank()) {
            return city;
        }
        List<String> parts = Arrays.stream(label.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList();
        String foldedCity = city == null ? null : foldedWord(city);
        for (int i = 1; i < parts.size(); i++) {
            if (foldedCity != null && foldedCity.equals(foldedWord(parts.get(i).replaceAll("\\d", "")))
                    && usableArea(parts.get(i - 1))) {
                return parts.get(i - 1);
            }
        }
        for (int i = parts.size() - 1; i >= 0; i--) {
            String part = parts.get(i);
            if (usableArea(part) && (foldedCity == null || !foldedCity.equals(foldedWord(part)))) {
                return part;
            }
        }
        return city;
    }

    private static boolean usableArea(String part) {
        return !part.matches(".*\\d.*") && part.split("\\s+").length <= 3;
    }

    private static String foldedWord(String s) {
        return java.text.Normalizer.normalize(s.trim(), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static YadonyBusinessException tripNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                "problem.announcement-not-found");
    }

    @Override
    public TripCarrier describe(AnnouncementEntity announcement, UserEntity creator, UserEntity carrier) {
        if (!properties.carrierUiEnabled()) {
            return null; // écrans du porteur pas encore dans l'app : réponses inchangées
        }
        CarrierState state = CarrierStates.of(announcement, policy.isCompany(creator), clock.instant(),
                properties.carrierDeadlineHours());
        if (state == null) {
            return null;
        }
        boolean shown = carrier != null && carrier.getId().equals(announcement.getCarrierId());
        return new TripCarrier(shown ? CarrierView.of(carrier) : null, state.name());
    }

    /**
     * Un colis est-il déjà remis au porteur sur ce trajet ? Sans magasin de départ, ou drapeau des magasins éteint :
     * au premier scan DEPART. Avec un magasin de départ (point tranché 2, {@link StoreRules#usesDepartureStore})
     * : le DEPART n'est que la réception au magasin, le colis reste chez la société ; le porteur se fige au premier
     * TRANSIT (remise au voyageur, passage 2) ou au premier DEPART qu'il a scanné lui-même, le départ du trajet le
     * figeant aussi ({@link #isStarted}). Les colis encore scannables sont verrouillés AVANT le comptage (toujours après la
     * ligne société) : un scan DEPART ou TRANSIT concurrent, qui verrouille d'abord son colis, passe entièrement
     * avant (et le comptage le voit) ou après le changement de porteur, jamais entre les deux.
     */
    private boolean hasRemittance(AnnouncementEntity trip) {
        bids.lockByAnnouncementIdAndStatusIn(trip.getId(), SCANNABLE);
        if (rules.usesDepartureStore(trip)) {
            // Décision A (relecture tour 1) : un DEPART scanné par le porteur lui-même le fige aussi, il tient le colis.
            return announcements.countBidsHandedToCarrier(trip.getId()) > 0
                    || (trip.getCarrierId() != null
                        && announcements.countBidsDepartedBy(trip.getId(), trip.getCarrierId()) > 0);
        }
        return announcements.countRemittedBids(trip.getId()) > 0;
    }

    private void requireCompany(UserEntity company) {
        if (!policy.isCompany(company)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "not-a-company", "problem.not-a-company");
        }
    }

    private void requireNotStarted(AnnouncementEntity trip) {
        if (isStarted(trip)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "trip-already-started",
                    "problem.trip-already-started");
        }
    }

    private boolean isStarted(AnnouncementEntity trip) {
        Instant now = clock.instant();
        return CLOSED.contains(trip.getStatus()) || trip.getDepartedAt() != null
                || DepartureRules.hasDeparted(trip, now);
    }

    /**
     * Membre accepté de l'équipe, sans blocage entre la société et lui (dans un sens ou dans l'autre, comme pour
     * l'équipe), compte ni suspendu ni banni : sinon le même refus « hors de l'équipe », avant tout KYC (rien
     * n'est dit du KYC d'un inconnu). Puis KYC vérifié.
     */
    private UserEntity requireEligibleCarrier(UUID companyId, UUID carrierId) {
        UserEntity carrier = members.isAcceptedMember(companyId, carrierId)
                && !CompanyMemberService.blockedEitherWay(blocks, companyId, carrierId)
                ? users.findById(carrierId).orElse(null)
                : null;
        if (carrier == null || BARRED.contains(carrier.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "carrier-not-member",
                    "problem.carrier-not-member");
        }
        if (carrier.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "carrier-kyc-required",
                    "problem.carrier-kyc-required");
        }
        return carrier;
    }

    /**
     * Les notifications partent après la validation (voir {@link CarrierNotificationListener}) : une création
     * annulée n'envoie rien. Un trajet multi-étapes créé en une requête n'en envoie qu'une par porteur.
     */
    private void assigned(AnnouncementEntity trip, UserEntity company, UUID carrierId, UUID previousCarrierId) {
        audit.log(ENTITY, trip.getId(), "CARRIER_ASSIGNED", company.getId(), Map.of("carrierId", carrierId.toString()));
        events.publishEvent(new CarrierAssignedEvent(trip.getId(), company.getId(), carrierId, previousCarrierId,
                firstPushOfGroup(trip, carrierId, "A")));
    }

    private void removed(AnnouncementEntity trip, UUID companyId, UUID carrierId, String cause, boolean replaced) {
        audit.log(ENTITY, trip.getId(), "CARRIER_REMOVED", companyId,
                Map.of("carrierId", carrierId.toString(), "cause", cause));
        events.publishEvent(new CarrierRemovedEvent(trip.getId(), companyId, carrierId, replaced,
                firstPushOfGroup(trip, carrierId, "R")));
    }

    private static final String NOTIFIED_KEY = CarrierAssignmentService.class.getName() + ".notified";

    /**
     * Premier tronçon de ce groupe (et de ce porteur) dans la transaction en cours : les suivants ne renotifient
     * pas le porteur. Sans groupe ni transaction, toujours vrai.
     */
    @SuppressWarnings("unchecked")
    private static boolean firstPushOfGroup(AnnouncementEntity trip, UUID carrierId, String kind) {
        if (trip.getTripGroupId() == null || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return true;
        }
        Set<String> seen = (Set<String>) TransactionSynchronizationManager.getResource(NOTIFIED_KEY);
        if (seen == null) {
            seen = new HashSet<>();
            TransactionSynchronizationManager.bindResource(NOTIFIED_KEY, seen);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(NOTIFIED_KEY);
                }
            });
        }
        return seen.add(kind + "/" + trip.getTripGroupId() + "/" + carrierId);
    }

    private static String companyNameOrNull(UserEntity company) {
        return company == null ? null : companyName(company);
    }

    static String companyName(UserEntity company) {
        String name = company.getBusinessName();
        return name == null || name.isBlank() ? company.publicDisplayName() : name;
    }

    private static YadonyBusinessException userNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found");
    }

    @Override
    public boolean carrierUiEnabled() {
        return properties.carrierUiEnabled();
    }
}
