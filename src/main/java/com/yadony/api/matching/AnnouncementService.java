package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserProStatusChangedEvent;
import com.yadony.api.gppro.events.GpProStatusChangedEvent;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.favorites.FavoriteTargetType;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.cash.exception.CommissionMethodMissingException;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.MessagingMute;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.config.ContentCategoryNormalizer;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.payments.currency.ExchangeRateService;
import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.AnnouncementDetailResponse;
import com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse;
import com.yadony.api.matching.dto.ParcelsSummary;
import com.yadony.api.matching.dto.AnnouncementRequest;
import com.yadony.api.matching.dto.AnnouncementResponse;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.SimilarAnnouncementResponse;
import com.yadony.api.matching.dto.TravelerProfileDto;
import com.yadony.api.matching.dto.UnmetCriterionDto;
import com.yadony.api.matching.dto.SeriesDateResponse;
import com.yadony.api.matching.ranking.SearchCriteria;
import com.yadony.api.matching.ranking.SearchCriteriaMatcher;
import com.yadony.api.matching.ranking.TripRankingProperties;
import com.yadony.api.matching.ranking.TripScoreCalculator;
import com.yadony.api.matching.ranking.UnmetCriterion;
import com.yadony.api.matching.events.AnnouncementDeletedEvent;
import com.yadony.api.matching.events.TripActivityChangedEvent;
import com.yadony.api.matching.events.ArrivalInstructionsUpdatedEvent;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.matching.port.ExternalParcelCounts;
import com.yadony.api.matching.AnnouncementPublishedEvent;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.repository.PackageRequestRepository;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AnnouncementService {

    private static final Logger log = LoggerFactory.getLogger(AnnouncementService.class);
    private static final ZoneId DEFAULT_ZONE = ZoneId.of(TripTimezones.DEFAULT_ZONE);

    /**
     * Dérive l'instant canonique de départ : (date + heure) interprétées dans le
     * fuseau de la ville de départ (défaut Europe/Paris). Sert de backstop temporel
     * au verrou d'annulation après remise (D1/D3).
     *
     * <p>Tolérant : retourne {@code null} si la date ou l'heure manque, sans pré-empter
     * les autres validations (date limite de dépôt, date passée…). L'obligation de l'heure
     * de départ est portée par {@code @NotNull} sur {@code AnnouncementRequest.departureTime}
     * (validation bean au niveau du contrôleur).
     */
    public static OffsetDateTime deriveDepartureAt(LocalDate date, LocalTime time, String zone) {
        if (date == null || time == null) {
            return null;
        }
        return date.atTime(time).atZone(TripTimezones.zoneOf(zone)).toOffsetDateTime();
    }

    /**
     * Devise du trajet à la création : choisie par le voyageur si fournie et valide,
     * sinon repli sur {@link ActiveCurrencyResolver#resolve} (portefeuille, sinon pays).
     * Un client qui n'envoie pas de devise (champ omis) garde le comportement historique.
     */
    /**
     * Bornes du prix au kilo dans la devise de l'annonce (FLUTTER-GK) : plancher de 1 €/kg
     * et plafond de 500 €/kg, mis à l'échelle de la devise, comme pour une récurrence ou un
     * modèle de trajet. Le DTO ne garde qu'un garde-fou large : sans cette règle, chaque
     * étape d'un voyage (POST /announcements/trips) passait n'importe quel prix, jusqu'à
     * 8 XOF/kg saisis en croyant taper des euros. Appliqué à la création (trajet simple,
     * étape, récurrence) et à la modification.
     */
    private static void assertPricePerKgWithinBounds(java.math.BigDecimal pricePerKg, String currency) {
        com.yadony.api.payments.currency.PricePerKgBounds.assertWithinBounds(
                pricePerKg, SupportedCurrency.fromCodeOrDefault(currency), "price-out-of-bounds");
    }

    /**
     * Règles d'un trajet bateau (lot 3), appelées à la création et à la modification, avant toute
     * écriture. Hors bateau : rien (les champs bateau sont ignorés et stockés nuls).
     * <ul>
     *   <li>fourchette d'arrivée estimée obligatoire et cohérente : {@code arrivalDate} (début) et
     *       {@code arrivalDateMax} (fin), fin pas avant le début (422 {@code arrival-range-invalid}),
     *       fin au plus départ + 120 jours (422 {@code arrival-too-far}) ;</li>
     *   <li>un seul prix : au m³ ({@code pricePerM3}) ou au kilo ({@code pricePerKg} strictement
     *       positif), jamais les deux, jamais aucun, et pas de grille d'articles (422
     *       {@code boat-price-required}) ;</li>
     *   <li>au m³, le volume proposé est obligatoire (422 {@code boat-volume-required}) ; ses bornes
     *       (0,1 à 9 999 m³) et celles du prix au m³ (strictement positif, sans borne haute métier)
     *       sont portées par {@link AnnouncementRequest}.</li>
     * </ul>
     */
    static void validateBoatFields(AnnouncementRequest request, TransportMode mode) {
        if (mode != TransportMode.BOAT) {
            return;
        }
        ArrivalRules.validateRange(request.departureDate(), request.arrivalDate(), request.arrivalDateMax());
        boolean perM3 = request.pricePerM3() != null;
        boolean perKg = request.pricePerKg() != null && request.pricePerKg().signum() > 0;
        if (request.pricingMode() == PricingMode.MIXED || perM3 == perKg) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "boat-price-required",
                    "problem.boat-price-required");
        }
        if (perM3 && request.volumeCapacityM3() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "boat-volume-required",
                    "problem.boat-volume-required");
        }
        // Un trajet au m³ n'a pas de kilos : le « kilo libre » (aucune limite de poids) le ferait passer dans les
        // filtres et les recherches en kilos.
        if (perM3 && request.capacityUnit() == CapacityUnit.KG_FREE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "boat-volume-unit-invalid",
                    "problem.boat-volume-unit-invalid");
        }
    }

    /**
     * Modification d'un trajet bateau d'avant le lot 3 (au kilo, sans fourchette ni volume) par un
     * client qui n'envoie aucun champ bateau, en restant bateau : ancienne app, ou dony-pro avant son
     * lot bateau. Les règles bateau ne s'y appliquent pas, le trajet reste au kilo sans fourchette.
     * Dès qu'un champ bateau est envoyé, ou que le trajet a déjà une fourchette ou un volume, les
     * règles s'appliquent entières.
     */
    private static boolean isLegacyBoatEdit(AnnouncementEntity announcement, AnnouncementRequest request) {
        return announcement.getTransportMode() == TransportMode.BOAT
                && request.transportMode() == TransportMode.BOAT
                && announcement.getArrivalDateMax() == null
                && announcement.getVolumeCapacityM3() == null
                && announcement.getPricePerM3() == null
                && request.arrivalDateMax() == null
                && request.volumeCapacityM3() == null
                && request.pricePerM3() == null;
    }

    /** La requête décrit un trajet bateau vendu au m³ (sans kilos). */
    private static boolean isPricedPerM3(AnnouncementRequest request) {
        return request.transportMode() == TransportMode.BOAT && request.pricePerM3() != null;
    }

    /** Trajet au m³ : capacité, capacité initiale, prix au kilo et son pivot EUR à null. */
    private static void clearKgCapacityAndPrice(AnnouncementEntity announcement) {
        announcement.setAvailableKg(null);
        announcement.setTotalKg(null);
        announcement.setPricePerKg(null);
        announcement.setPricePerKgEur(null);
    }

    /**
     * Champs bateau du trajet selon le mode enregistré : fourchette, volume proposé et restant, prix
     * au m³ en bateau ; tous nuls hors bateau (V382, chk_announcements_boat_columns). Le volume
     * restant repart du volume proposé : la création n'a aucun colis, et la modification est refusée
     * dès qu'un colis est accepté (409 modification-impossible). Volume arrondi au litre et prix au
     * centime, comme leurs colonnes.
     */
    private static void applyBoatFields(AnnouncementEntity announcement, AnnouncementRequest request,
                                        TransportMode mode) {
        if (mode != TransportMode.BOAT) {
            announcement.setArrivalDateMax(null);
            announcement.setVolumeCapacityM3(null);
            announcement.setAvailableVolumeM3(null);
            announcement.setPricePerM3(null);
            return;
        }
        BigDecimal volume = request.volumeCapacityM3() == null ? null
                : request.volumeCapacityM3().setScale(3, java.math.RoundingMode.HALF_UP);
        announcement.setArrivalDateMax(request.arrivalDateMax());
        announcement.setVolumeCapacityM3(volume);
        announcement.setAvailableVolumeM3(volume);
        announcement.setPricePerM3(request.pricePerM3() == null ? null
                : request.pricePerM3().setScale(2, java.math.RoundingMode.HALF_UP));
    }

    /** Capacité et prix d'un trajet pour l'audit : kilos au kilo, volume et prix au m³ au m³. */
    private static void putCapacityAndPrice(Map<String, Object> audit, AnnouncementEntity saved) {
        if (saved.getAvailableKg() != null) audit.put("availableKg", saved.getAvailableKg().toString());
        if (saved.getPricePerKg() != null) audit.put("pricePerKg", saved.getPricePerKg().toString());
        if (saved.getVolumeCapacityM3() != null) audit.put("volumeCapacityM3", saved.getVolumeCapacityM3().toString());
        if (saved.getPricePerM3() != null) audit.put("pricePerM3", saved.getPricePerM3().toString());
        if (saved.getArrivalDateMax() != null) audit.put("arrivalDateMax", saved.getArrivalDateMax().toString());
    }

    /**
     * Statuts de bid qui figent la devise d'un trajet (FLUTTER-KV) : une demande en attente
     * (y compris celle dont l'expéditeur n'a pas encore payé), une négociation de prix en cours
     * ou un colis engagé. Plus large que {@code countVisibleByAnnouncementId} (PENDING et
     * PAYMENT_ESCROWED non masqués) : chacun de ces bids porte un montant dans la devise
     * actuelle, qu'un changement rendrait faux.
     */
    static final Set<BidStatus> CURRENCY_LOCKING_BID_STATUSES = java.util.Collections.unmodifiableSet(EnumSet.of(
            BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.AWAITING_PAYMENT, BidStatus.NEGOTIATING,
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED));

    /**
     * La devise du trajet est figée dès qu'une demande, une offre ou une négociation vivante
     * existe : bid d'un statut de {@link #CURRENCY_LOCKING_BID_STATUSES}, ou fil de négociation
     * d'une demande d'envoi lié à ce trajet (statut actif).
     */
    private boolean isPricingUnitLocked(java.util.UUID announcementId) {
        return bidRepository.existsByAnnouncementId(announcementId)
                || negotiationThreadRepository.existsActiveByTravelerAnnouncementId(announcementId);
    }

    /**
     * Le passage vers ou depuis le bateau est figé dès qu'un colis ou une offre vivante (statut de
     * {@link #CURRENCY_LOCKING_BID_STATUSES} : en attente de paiement, en attente, payé, en négociation, ou
     * engagé) ou un fil de négociation vivant lié à ce trajet existe : chacun a été réservé sous la règle de
     * versement du mode courant.
     */
    private boolean isTransportModeLocked(java.util.UUID announcementId) {
        return isCurrencyLocked(announcementId);
    }

    private boolean isCurrencyLocked(java.util.UUID announcementId) {
        return bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, List.copyOf(CURRENCY_LOCKING_BID_STATUSES))
                || negotiationThreadRepository.existsActiveByTravelerAnnouncementId(announcementId);
    }

    /**
     * La modification mène-t-elle le trajet ailleurs ? Casse et espaces ne comptent pas. Un même nom dans un autre
     * pays (Paris, France puis Paris, États-Unis) est une autre ville ; un pays complété ou absent n'en est pas une.
     */
    private static boolean changesCities(AnnouncementEntity announcement, AnnouncementRequest request) {
        return changesCity(announcement.getDepartureCity(), announcement.getDepartureCountryCode(),
                        request.departureCity(), request.departureCountryCode())
                || changesCity(announcement.getArrivalCity(), announcement.getArrivalCountryCode(),
                        request.arrivalCity(), request.arrivalCountryCode());
    }

    private static boolean changesCity(String currentCity, String currentCountry, String newCity, String newCountry) {
        if (!currentCity.trim().equalsIgnoreCase(newCity.trim())) {
            return true;
        }
        String current = TripCountryCodes.normalize(currentCountry);
        String requested = TripCountryCodes.normalize(newCountry);
        return current != null && requested != null && !current.equals(requested);
    }

    /**
     * Devise du trajet après une modification (FLUTTER-KV). Champ absent ou vide : inchangée
     * (compatibilité des clients qui ne l'envoient pas). Devise inconnue : 422
     * {@code currency-unsupported}. Devise différente alors que le trajet a déjà une demande,
     * une offre ou une négociation vivante : 409 {@code currency-locked}.
     */
    private String resolveCurrencyOnUpdate(AnnouncementEntity announcement, String requestedCurrency,
                                           java.util.UUID travelerId) {
        String current = announcement.getCurrency();
        if (requestedCurrency == null || requestedCurrency.isBlank()) {
            return current;
        }
        String requested = resolveAnnouncementCurrency(requestedCurrency, travelerId);
        if (requested.equalsIgnoreCase(current)) {
            return current;
        }
        if (isCurrencyLocked(announcement.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "currency-locked", "problem.currency-locked");
        }
        return requested;
    }

    private String resolveAnnouncementCurrency(String requestedCurrency, java.util.UUID travelerId) {
        if (requestedCurrency == null || requestedCurrency.isBlank()) {
            return activeCurrencyResolver.resolve(travelerId);
        }
        com.yadony.api.payments.currency.SupportedCurrency validated =
                com.yadony.api.payments.currency.SupportedCurrency.fromCode(requestedCurrency);
        if (validated == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "currency-unsupported", "problem.currency-unsupported");
        }
        return validated.code().toUpperCase(java.util.Locale.ROOT);
    }

    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final YadonyConfigProperties config;
    /** Uniquement pour le seuil d'urgence, éditable depuis le back-office. Les limites de
     *  publication restent des properties : elles ne sont pas exposées à l'administration. */
    private final PlatformSettingsService settings;
    private final PriceGridService priceGridService;
    private final com.yadony.api.country.FlagService flagService;
    private final StorageService storageService;
    private final FavoriteRepository favoriteRepository;
    private final ActiveCurrencyResolver activeCurrencyResolver;
    private final ExchangeRateService exchangeRateService;
    private final AnnouncementSearchMapper announcementSearchMapper;
    private final PackageRequestRepository packageRequestRepository;
    private final NegotiationThreadRepository negotiationThreadRepository;
    private final NotificationDispatcher notificationDispatcher;
    /** Masquage mutuel des comptes bloqués, cf. {@link BlockVisibility}. */
    private final BlockVisibility blockVisibility;
    private final AnnouncementViewService announcementViewService;
    /** Réseaux mobile money du voyageur affichés sur la fiche d'un trajet (implémenté dans {@code payments/}). */
    private final TravelerPayoutNetworksPort travelerPayoutNetworks;
    /** Classement de la recherche de trajets (seuils, plafonds) et score caché du voyageur. */
    private final TripRankingProperties rankingProperties;
    private final TripScoreCalculator tripScoreCalculator;

    /** Net estimé des colis en possession du voyageur (implémenté dans {@code payments/}). */
    private final TravelerParcelsNetPort travelerParcelsNet;

    /** Interrupteurs des modes de transport (bateau fermé tant qu'il n'est pas ouvert depuis l'admin). */
    private final TransportModeGuard transportModeGuard;
    private final com.yadony.api.likes.TripLikeService tripLikeService;

    /** Retards annoncés du trajet (V382) ; aucun tant que Spring ne l'a pas injecté. */
    private TripDelayRepository tripDelayRepository;

    /** Numéro de l'expéditeur pour le push d'arrivée ; absent, seul l'identifiant compte. */
    private com.yadony.api.auth.FirebaseContactService firebaseContact;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFirebaseContact(com.yadony.api.auth.FirebaseContactService firebaseContact) {
        this.firebaseContact = firebaseContact;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTripDelayRepository(TripDelayRepository tripDelayRepository) {
        this.tripDelayRepository = tripDelayRepository;
    }

    /** Compteurs des colis hors Yadony du trajet ({@code externalparcels/}) ; absent tant que Spring ne l'a pas injecté. */
    private ExternalParcelCounts externalParcelCounts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExternalParcelCounts(ExternalParcelCounts externalParcelCounts) {
        this.externalParcelCounts = externalParcelCounts;
    }

    @Value("${yadony.kyc.enforce:true}")
    private boolean enforceKyc;

    @Value("${yadony.stripe.enforce:true}")
    private boolean enforceStripeOnboarding;

    public AnnouncementService(
            AnnouncementRepository announcementRepository,
            BidRepository bidRepository,
            UserRepository userRepository,
            AuditService auditService,
            ApplicationEventPublisher eventPublisher,
            YadonyConfigProperties config,
            PlatformSettingsService settings,
            PriceGridService priceGridService,
            com.yadony.api.country.FlagService flagService,
            StorageService storageService,
            FavoriteRepository favoriteRepository,
            ActiveCurrencyResolver activeCurrencyResolver,
            ExchangeRateService exchangeRateService,
            AnnouncementSearchMapper announcementSearchMapper,
            PackageRequestRepository packageRequestRepository,
            NegotiationThreadRepository negotiationThreadRepository,
            NotificationDispatcher notificationDispatcher,
            BlockVisibility blockVisibility,
            AnnouncementViewService announcementViewService,
            TravelerPayoutNetworksPort travelerPayoutNetworks,
            TripRankingProperties rankingProperties,
            TripScoreCalculator tripScoreCalculator,
            TravelerParcelsNetPort travelerParcelsNet,
            TransportModeGuard transportModeGuard,
            com.yadony.api.likes.TripLikeService tripLikeService,
            TripStorePort tripStorePort
    ) {
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.config = config;
        this.settings = settings;
        this.priceGridService = priceGridService;
        this.flagService = flagService;
        this.storageService = storageService;
        this.favoriteRepository = favoriteRepository;
        this.activeCurrencyResolver = activeCurrencyResolver;
        this.exchangeRateService = exchangeRateService;
        this.announcementSearchMapper = announcementSearchMapper;
        this.packageRequestRepository = packageRequestRepository;
        this.negotiationThreadRepository = negotiationThreadRepository;
        this.notificationDispatcher = notificationDispatcher;
        this.blockVisibility = blockVisibility;
        this.announcementViewService = announcementViewService;
        this.travelerPayoutNetworks = travelerPayoutNetworks;
        this.rankingProperties = rankingProperties;
        this.tripScoreCalculator = tripScoreCalculator;
        this.travelerParcelsNet = travelerParcelsNet;
        this.transportModeGuard = transportModeGuard;
        this.tripLikeService = tripLikeService;
        this.tripStorePort = tripStorePort;
    }

    // La clé porte la taille de page en plus du numéro : l'app compte les résultats
    // avec page=0&size=1 (elle ne lit que totalElements) juste avant de charger la
    // liste avec page=0&size=20 et les mêmes filtres. Sans la taille, la liste
    // relisait pendant 5 min la page à un seul élément mise en cache par le compteur.
    @Transactional(readOnly = true)
    @Cacheable(value = "announcements-search", key = "#departureCity + '_' + #arrivalCity + '_' + #departureDateFrom + '_' + #departureDateTo + '_' + #minAvailableKg + '_' + #maxAvailableKg + '_' + #maxPricePerKg + '_' + #minRating + '_' + #gpProOnly + '_' + #weekendOnly + '_' + #transportMode + '_' + #kycVerifiedOnly + '_' + #contentType + '_' + #userLat + '_' + #userLng + '_' + #radiusKm + '_' + #sortBy + '_' + #sortDir + '_' + #pageable.pageNumber + '_' + #pageable.pageSize + '_' + #viewerFirebaseUid + '_' + #urgent")
    public Page<AnnouncementSearchResponse> searchAnnouncements(
            String departureCity, String arrivalCity,
            LocalDate departureDateFrom, LocalDate departureDateTo,
            BigDecimal minAvailableKg, BigDecimal maxAvailableKg,
            BigDecimal maxPricePerKg, BigDecimal minRating,
            Boolean gpProOnly, Boolean weekendOnly,
            String transportMode, Boolean kycVerifiedOnly, String contentType,
            Double userLat, Double userLng, Double radiusKm,
            String sortBy, String sortDir, Pageable pageable,
            String viewerFirebaseUid, Boolean urgent) {
        return searchAnnouncements(departureCity, arrivalCity, departureDateFrom, departureDateTo,
                minAvailableKg, maxAvailableKg, maxPricePerKg, minRating, gpProOnly, weekendOnly,
                transportMode, kycVerifiedOnly, contentType, userLat, userLng, radiusKm,
                sortBy, sortDir, pageable, viewerFirebaseUid, urgent, AnnouncementSearchExtras.NONE);
    }

    /**
     * Recherche avec les filtres ajoutés depuis (escales FLUTTER-GD, moyens de paiement FLUTTER-G0),
     * servie en deux blocs (spec 2026-10-21-classement-annonces).
     *
     * <p><b>Filtres stricts</b>, jamais relâchés : villes, {@code kycVerifiedOnly}, prix max,
     * escales, moyens de paiement, taille minimale ({@code minItemSize}), ville de passage
     * ({@code viaCity}), plus la visibilité (statut, public ou surplus ouvert, date
     * limite de remise, comptes bloqués). <b>Filtres souples</b> : dates (et {@code urgent}),
     * kilos, mode de transport, note minimale, type de contenu, rayon, week-end, GP Pro.
     *
     * <p><b>Bloc 1</b> (le contenu paginé) : strict + souple, ordonné par le score interne du
     * voyageur ({@code sortBy=score}, aussi pour toute valeur inconnue) ou par le tri manuel
     * ({@code date}, {@code price}). Avec {@code includeFull}, les trajets complets viennent
     * après les réservables, chacun des deux groupes ordonné de la même façon.
     *
     * <p>Sans ville de départ ni d'arrivée, le tri par score lit au plus
     * {@code maxCandidatesWithoutCity} candidats au lieu de {@code maxCandidates}.
     *
     * <p><b>Appel compteur</b> ({@code size <= 1}, ce que fait l'app pour afficher le nombre de
     * résultats) : ni score ni bloc 2. La recherche prend le chemin SQL simple (tri par date
     * quand {@code sortBy} vaut score ou est absent, sinon le tri manuel demandé) : une ligne
     * lue et un COUNT, aucun chargement de candidats ni de voyageurs en masse.
     * {@code totalElements} et {@code bookableElements} restent exacts ;
     * {@code similarAnnouncements} est toujours vide.
     *
     * <p><b>Bloc 2</b> ({@link TripSearchPage#similarAnnouncements()}) : seulement sur la
     * première page d'une recherche de plus d'une ligne ({@code size > 1}), avec au moins une
     * ville, et quand moins de {@code exactThreshold} trajets
     * réservables respectent toute la recherche. Trajets réservables du socle strict qui ratent
     * au moins un critère souple, chacun avec ses écarts ; moins d'écarts d'abord, puis le même
     * ordre que le bloc 1 ; plafonné à {@code similarMax}.
     *
     * <p><b>Vue publique</b> ({@link AnnouncementSearchExtras#publicView()}, recherche anonyme
     * du site) : ni bloc 2 ni conversions de devise ({@code convertedPricePerKg},
     * {@code convertedCurrency}, {@code pricePerKgDisplayConverted} restent nuls). La carte
     * publique ne sert ni l'un ni les autres ; les calculer coûtait jusqu'à 1000 lignes lues et
     * faisait échouer toute la page en 422 {@code exchange-rate-missing} pour un taux manquant.
     * Les appels de l'app ne posent jamais ce drapeau : leur comportement est inchangé.
     *
     * <p>Le score ne sort jamais de cette classe : ni DTO, ni log, ni réponse.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "announcements-search", key = "#departureCity + '_' + #arrivalCity + '_' + #departureDateFrom + '_' + #departureDateTo + '_' + #minAvailableKg + '_' + #maxAvailableKg + '_' + #maxPricePerKg + '_' + #minRating + '_' + #gpProOnly + '_' + #weekendOnly + '_' + #transportMode + '_' + #kycVerifiedOnly + '_' + #contentType + '_' + #userLat + '_' + #userLng + '_' + #radiusKm + '_' + #sortBy + '_' + #sortDir + '_' + #pageable.pageNumber + '_' + #pageable.pageSize + '_' + #viewerFirebaseUid + '_' + #urgent + '_' + #extras?.cacheKey()")
    public Page<AnnouncementSearchResponse> searchAnnouncements(
            String departureCity, String arrivalCity,
            LocalDate departureDateFrom, LocalDate departureDateTo,
            BigDecimal minAvailableKg, BigDecimal maxAvailableKg,
            BigDecimal maxPricePerKg, BigDecimal minRating,
            Boolean gpProOnly, Boolean weekendOnly,
            String transportMode, Boolean kycVerifiedOnly, String contentType,
            Double userLat, Double userLng, Double radiusKm,
            String sortBy, String sortDir, Pageable pageable,
            String viewerFirebaseUid, Boolean urgent, AnnouncementSearchExtras extras) {
        AnnouncementSearchExtras filters = extras != null ? extras : AnnouncementSearchExtras.NONE;
        LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);

        // Confidentialité v2 — exclure (dans les deux sens) les voyageurs en relation
        // de blocage avec le viewer. Le firebaseUid est intégré à la clé de cache pour
        // éviter qu'un utilisateur reçoive les résultats filtrés d'un autre.
        UUID viewerId = (viewerFirebaseUid == null || viewerFirebaseUid.isBlank())
                ? null
                : userRepository.findByFirebaseUid(viewerFirebaseUid)
                        .map(UserEntity::getId)
                        .orElse(null);
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(viewerId);

        // ── Socle strict : commun aux deux blocs, jamais relâché ──────────────
        Specification<AnnouncementEntity> strict = AnnouncementSpecification.publicOrOpenSurplus()
                .and(AnnouncementSpecification.handoverDeadlineNotPassed(
                        java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)));
        if (viewerId != null)
            strict = strict.and(AnnouncementSpecification.notBlockedBy(viewerId));
        boolean hasCity = false;
        if (departureCity != null && !departureCity.isBlank()) {
            strict = strict.and(AnnouncementSpecification.hasDepartureCity(departureCity));
            hasCity = true;
        }
        if (arrivalCity != null && !arrivalCity.isBlank()) {
            strict = strict.and(AnnouncementSpecification.hasArrivalCity(arrivalCity));
            hasCity = true;
        }
        if (maxPricePerKg != null) {
            // La borne est saisie dans la devise ACTIVE du lecteur (celle dans laquelle il
            // lit les prix convertis du fil) ; on la ramène au pivot EUR pour comparer une
            // liste multidevise sur une échelle commune. Anonyme → EUR (repli du resolver).
            strict = strict.and(AnnouncementSpecification.maxPricePerKgEur(
                    exchangeRateService.toEurPivot(maxPricePerKg, viewerCurrency)));
        }
        if (Boolean.TRUE.equals(kycVerifiedOnly))
            strict = strict.and(AnnouncementSpecification.kycVerifiedOnly());
        Integer stopsBound = TripStops.searchBound(filters.maxStops());
        if (stopsBound != null)
            strict = strict.and(AnnouncementSpecification.maxStops(stopsBound));
        if (!filters.paymentMethods().isEmpty())
            strict = strict.and(AnnouncementSpecification.offersAnyPaymentMethod(filters.paymentMethods()));
        // Taille minimale et ville de passage : stricts (jamais relâchés au bloc 2). Un trajet qui
        // les rate n'a pas d'écart à expliquer, il ne correspond simplement pas à la recherche.
        if (filters.minItemSize() != null)
            strict = strict.and(AnnouncementSpecification.minItemSize(filters.minItemSize()));
        if (filters.viaCity() != null)
            strict = strict.and(AnnouncementSpecification.voyageStopsAt(filters.viaCity()));
        // Filtres bateau (volume restant, prix au m³, arrivée estimée) : stricts eux aussi. Un trajet qui
        // les rate (au kilo, sans volume ni prix au m³, trop tardif) ne correspond pas à la recherche ;
        // il n'y a pas d'écart à expliquer au bloc 2.
        if (filters.minVolumeM3() != null)
            strict = strict.and(AnnouncementSpecification.minAvailableVolume(filters.minVolumeM3()));
        if (filters.maxPricePerM3() != null)
            strict = strict.and(AnnouncementSpecification.maxPricePerM3(
                    maxPricePerM3ByCurrency(filters.maxPricePerM3(), viewerCurrency)));
        if (filters.arrivalBefore() != null)
            strict = strict.and(AnnouncementSpecification.arrivalNotAfter(filters.arrivalBefore()));
        // Pays de départ et d'arrivée (codes ISO) : stricts, comme les villes.
        if (filters.departureCountry() != null)
            strict = strict.and(AnnouncementSpecification.hasDepartureCountry(filters.departureCountry()));
        if (filters.arrivalCountry() != null)
            strict = strict.and(AnnouncementSpecification.hasArrivalCountry(filters.arrivalCountry()));

        // ── Critères souples : filtres SQL du bloc 1, écarts expliqués au bloc 2 ──
        Specification<AnnouncementEntity> exact = strict;
        // urgent=true restreint la fenêtre de départ à [today, today+seuil] (UTC) ;
        // combiné à un filtre de date explicite, on applique l'intersection des deux bornes.
        LocalDate effectiveFrom = departureDateFrom;
        LocalDate effectiveTo = departureDateTo;
        LocalDate urgentTo = null;
        if (Boolean.TRUE.equals(urgent)) {
            urgentTo = today.plusDays(settings.urgencyThresholdDays());
            effectiveFrom = (effectiveFrom == null || effectiveFrom.isBefore(today)) ? today : effectiveFrom;
            effectiveTo = (effectiveTo == null || effectiveTo.isAfter(urgentTo)) ? urgentTo : effectiveTo;
        }
        if (effectiveFrom != null)
            exact = exact.and(AnnouncementSpecification.departureDateFrom(effectiveFrom));
        if (effectiveTo != null)
            exact = exact.and(AnnouncementSpecification.departureDateTo(effectiveTo));
        if (minAvailableKg != null)
            exact = exact.and(AnnouncementSpecification.minAvailableKg(minAvailableKg));
        if (maxAvailableKg != null)
            exact = exact.and(AnnouncementSpecification.maxAvailableKg(maxAvailableKg));
        if (Boolean.TRUE.equals(weekendOnly))
            exact = exact.and(AnnouncementSpecification.weekendOnly());
        if (minRating != null)
            exact = exact.and(AnnouncementSpecification.minRating(minRating));
        if (Boolean.TRUE.equals(gpProOnly))
            exact = exact.and(AnnouncementSpecification.gpProOnly());
        if (transportMode != null && !transportMode.isBlank()) {
            try {
                TransportMode mode = TransportMode.valueOf(transportMode.toUpperCase());
                exact = exact.and(AnnouncementSpecification.hasTransportMode(mode));
            } catch (IllegalArgumentException ignored) {
                // invalid enum value → ignore filter, don't crash
            }
        }
        if (contentType != null && !contentType.isBlank())
            exact = exact.and(AnnouncementSpecification.hasAcceptedContentType(contentType));
        // Radius filter: only active when ALL 3 params provided
        Set<UUID> radiusIds = null;
        if (userLat != null && userLng != null && radiusKm != null && radiusKm > 0) {
            List<UUID> idsInRadius = announcementRepository.findIdsWithinPickupRadius(
                            userLat, userLng, radiusKm)
                    .stream()
                    .map(UUID::fromString)
                    .toList();
            radiusIds = new HashSet<>(idsInRadius);
            exact = exact
                    .and(AnnouncementSpecification.hasPickupCoordinates())
                    .and(AnnouncementSpecification.idIn(idsInRadius));
        }
        // Mêmes valeurs que les filtres SQL ci-dessus. Les dates restent celles saisies : la
        // fenêtre d'urgence est portée à part (urgentTo), sinon un trajet hors fenêtre serait
        // signalé deux fois (DATE et URGENT). L'union des deux contrôles vaut l'intersection SQL.
        SearchCriteria criteria = new SearchCriteria(departureDateFrom, departureDateTo,
                minAvailableKg, maxAvailableKg, transportMode, minRating, contentType, radiusIds,
                Boolean.TRUE.equals(weekendOnly), Boolean.TRUE.equals(urgent), urgentTo,
                Boolean.TRUE.equals(gpProOnly));

        // FLUTTER-JH : les trajets complets à venir s'affichent après les réservables,
        // seulement quand l'app le demande (includeFull). Le statut seul les distingue.
        Specification<AnnouncementEntity> statusSpec = filters.includeFull()
                ? AnnouncementSpecification.bookableOrUpcomingFull(today)
                : AnnouncementSpecification.hasStatus(AnnouncementStatus.ACTIVE);
        Specification<AnnouncementEntity> exactSpec = statusSpec.and(exact);

        // Batch-load favorite trip IDs for the caller (single query, no N+1).
        // Anonymous callers (viewerId == null) get isFavorite=false for all results.
        final Set<UUID> favIds;
        if (viewerId != null) {
            favIds = new HashSet<>(favoriteRepository.findTargetIds(viewerId, FavoriteTargetType.TRIP));
        } else {
            favIds = Set.of();
        }

        // ── Bloc 1 ────────────────────────────────────────────────────────────
        // Appel compteur (size <= 1) : chemin SQL simple, sans score ni bloc 2.
        boolean counterCall = pageable.getPageSize() <= 1;
        String mode = rankingMode(sortBy);
        // Tri par score : une carte par voyageur, corridor et mode de transport (les tris manuels date
        // et prix gardent une ligne par annonce). Le total et le compteur comptent alors des groupes.
        final boolean groupSeries = SORT_SCORE.equals(mode);
        // Autres trajets du groupe de chaque annonce montrée (page puis bloc 2).
        Map<UUID, List<SeriesDateResponse>> seriesOthers = new HashMap<>();
        if (counterCall && SORT_SCORE.equals(mode)) {
            mode = "date";
        }
        Map<UUID, UserEntity> travelers = new HashMap<>();
        Set<UUID> lookedUp = new HashSet<>();
        Sort byDeparture = Sort.by(Sort.Direction.ASC, "departureDate").and(Sort.by(Sort.Direction.ASC, "id"));
        List<AnnouncementEntity> pageEntities;
        List<RankingRow> pageRows = List.of();
        List<RankingRow> exactRows;
        long total;
        if (SORT_SCORE.equals(mode)) {
            // Score calculé en mémoire sur au plus maxCandidates exactes (maxCandidatesWithoutCity
            // sans aucune ville), lues par date de départ (réservables d'abord avec includeFull),
            // puis la page est découpée. Les candidats sont des lignes légères (projection) :
            // seules les annonces de la page sont ensuite chargées en entités.
            int max = hasCity ? rankingProperties.maxCandidates() : rankingProperties.maxCandidatesWithoutCity();
            List<RankingRow> candidates = filters.includeFull()
                    ? announcementRepository.findRankingRows(
                            exactSpec.and(AnnouncementSpecification.bookableFirstThen(byDeparture)),
                            PageRequest.of(0, max))
                    : announcementRepository.findRankingRows(exactSpec, PageRequest.of(0, max, byDeparture));
            List<RankingRow> ranked = new java.util.ArrayList<>(candidates);
            lookupTravelers(ranked, travelers, lookedUp);
            Comparator<RankingRow> byScore = byScoreDesc(rankingScores(ranked, travelers, today));
            ranked.sort(filters.includeFull() ? fullLast().thenComparing(byScore) : byScore);
            // Une carte par groupe (même voyageur, même corridor, même mode), à la place de la meilleure
            // annonce du groupe ; ses autres trajets voyagent avec elle. Même total qu'une page Spring :
            // COUNT seulement quand le plafond est atteint (alors compté par groupe, comme la liste).
            List<SeriesGroup> groups = groupBySeries(ranked);
            List<RankingRow> heads = groups.stream().map(SeriesGroup::head).toList();
            total = candidates.size() < max ? heads.size() : announcementRepository.countSeriesGroups(exactSpec);
            pageRows = slice(heads, pageable);
            rememberOtherDates(groups, pageRows, seriesOthers);
            pageEntities = null;
            exactRows = ranked;
        } else {
            // Tri par prix inclus : le pivot EUR (price_per_kg_eur) ordonne la liste
            // multidevise en SQL. Multiplier par le taux du lecteur préserve l'ordre
            // (facteur strictement positif), donc trier sur le pivot équivaut à trier
            // sur le prix converti dans sa devise — sans charger tout le fil en mémoire.
            Sort sort = buildSort(mode, sortDir);
            // Tri par prix : les trajets au m³ (sans pivot) passent après les trajets au kilo, dans les
            // deux sens (NULLS FIRST de PostgreSQL les mettrait en tête du tri décroissant). Un tri
            // porté par la spécification impose un Pageable non trié.
            boolean priceSort = "price".equals(mode);
            Page<AnnouncementEntity> page = (filters.includeFull() || priceSort)
                    ? announcementRepository.findAll(
                            exactSpec.and(priceSort
                                    ? AnnouncementSpecification.unpricedLastThen(sort, filters.includeFull())
                                    : AnnouncementSpecification.bookableFirstThen(sort)),
                            PageRequest.of(pageable.getPageNumber(), pageable.getPageSize()))
                    : announcementRepository.findAll(exactSpec,
                            PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort));
            // Appel compteur d'un tri par score : le total compte des groupes, comme la liste complète.
            total = groupSeries ? announcementRepository.countSeriesGroups(exactSpec) : page.getTotalElements();
            pageEntities = page.getContent();
            exactRows = pageEntities.stream().map(RankingRow::of).toList();
        }
        Specification<AnnouncementEntity> bookableSpec =
                exactSpec.and(AnnouncementSpecification.hasStatus(AnnouncementStatus.ACTIVE));
        Long bookable = filters.includeFull()
                ? (groupSeries ? announcementRepository.countSeriesGroups(bookableSpec)
                        : announcementRepository.count(bookableSpec))
                : null;

        // ── Bloc 2 ────────────────────────────────────────────────────────────
        long bookableExact = bookable != null ? bookable : total;
        List<RankingRow> similarRows = List.of();
        Map<UUID, List<UnmetCriterion>> unmetById = new HashMap<>();
        if (!counterCall && !filters.publicView() && pageable.getPageNumber() == 0 && hasCity
                && bookableExact < rankingProperties.exactThreshold()) {
            // Exactes réservables à écarter du bloc 2 : déjà lues si toutes sont en mémoire,
            // sinon relues (moins de exactThreshold lignes).
            Set<UUID> exactIds = exactRows.stream()
                    .filter(a -> a.status() == AnnouncementStatus.ACTIVE)
                    .map(RankingRow::id)
                    .collect(Collectors.toSet());
            // Par groupe, bookableExact compte des groupes : toutes les annonces exactes sont déjà
            // en mémoire (tri par score), inutile de les relire.
            if (!groupSeries && exactIds.size() != bookableExact) {
                exactIds = announcementRepository.findRankingRows(
                                exactSpec.and(AnnouncementSpecification.hasStatus(AnnouncementStatus.ACTIVE)),
                                PageRequest.of(0, rankingProperties.exactThreshold()))
                        .stream().map(RankingRow::id).collect(Collectors.toSet());
            }
            similarRows = similarTrips(strict, exactIds, criteria, mode, sortDir, today,
                    travelers, lookedUp, unmetById, groupSeries, seriesOthers);
        }

        // Entités complètes : seulement la page affichée et le bloc 2, en une requête.
        Map<UUID, AnnouncementEntity> loaded = loadEntities(pageRows, similarRows);
        if (pageEntities == null) {
            pageEntities = inOrder(pageRows, loaded);
        }
        List<AnnouncementEntity> similarEntities = inOrder(similarRows, loaded);

        List<AnnouncementEntity> toMap = new java.util.ArrayList<>(pageEntities);
        toMap.addAll(similarEntities);
        lookupTravelers(toMap.stream().map(RankingRow::of).toList(), travelers, lookedUp);
        List<AnnouncementSearchResponse> mapped = mapAnnouncements(toMap, favIds, viewerCurrency,
                !filters.publicView(), viewerId, travelers).stream()
                .map(r -> seriesOthers.containsKey(r.id()) ? r.withOtherDates(seriesOthers.get(r.id())) : r)
                .toList();
        List<AnnouncementSearchResponse> content = new java.util.ArrayList<>(mapped.subList(0, pageEntities.size()));
        List<SimilarAnnouncementResponse> similar = new java.util.ArrayList<>(similarEntities.size());
        for (int i = 0; i < similarEntities.size(); i++) {
            List<UnmetCriterionDto> unmet = unmetById.get(similarEntities.get(i).getId()).stream()
                    .map(UnmetCriterionDto::from)
                    .toList();
            similar.add(new SimilarAnnouncementResponse(mapped.get(pageEntities.size() + i), unmet));
        }
        return new TripSearchPage<>(content, pageable, total, bookable, similar);
    }

    private static final String SORT_SCORE = "score";

    /** {@code date} et {@code price} sont des tris manuels ; toute autre valeur (ou null) = score. */
    private static String rankingMode(String sortBy) {
        if ("date".equalsIgnoreCase(sortBy)) return "date";
        if ("price".equalsIgnoreCase(sortBy)) return "price";
        return SORT_SCORE;
    }

    /**
     * Bloc 2 : trajets réservables du socle strict, hors exactes, qui ratent au moins un
     * critère souple. Un trajet sans écart détecté n'y entre jamais (aucune annonce du bloc 2
     * sans explication). Remplit {@code unmetById} avec les écarts des trajets retenus.
     * Le vivier est lu en lignes légères ; les types de contenu ne sont lus que si la
     * recherche filtre dessus.
     */
    private List<RankingRow> similarTrips(Specification<AnnouncementEntity> strict, Set<UUID> exactIds,
                                          SearchCriteria criteria, String mode, String sortDir,
                                          LocalDate today, Map<UUID, UserEntity> travelers,
                                          Set<UUID> lookedUp, Map<UUID, List<UnmetCriterion>> unmetById,
                                          boolean groupSeries, Map<UUID, List<SeriesDateResponse>> seriesOthers) {
        Sort byDeparture = Sort.by(Sort.Direction.ASC, "departureDate").and(Sort.by(Sort.Direction.ASC, "id"));
        List<RankingRow> pool = new java.util.ArrayList<>(announcementRepository.findRankingRows(
                // Jamais un trajet déjà parti, même encore ACTIVE : les dates souples sont
                // relâchées, pas le passé.
                AnnouncementSpecification.hasStatus(AnnouncementStatus.ACTIVE).and(strict)
                        .and(AnnouncementSpecification.departureDateFrom(today)),
                PageRequest.of(0, rankingProperties.maxCandidates(), byDeparture)));
        pool.removeIf(a -> exactIds.contains(a.id()));
        lookupTravelers(pool, travelers, lookedUp);
        boolean contentTypeFilter = criteria.contentType() != null && !criteria.contentType().isBlank();
        Map<UUID, List<String>> contentTypes = contentTypeFilter && !pool.isEmpty()
                ? announcementRepository.findAcceptedContentTypes(pool.stream().map(RankingRow::id).toList())
                : Map.of();
        for (RankingRow a : pool) {
            UserEntity t = travelers.get(a.travelerId());
            List<UnmetCriterion> misses = SearchCriteriaMatcher.unmet(
                    a.facts(contentTypes.getOrDefault(a.id(), List.of())),
                    t == null ? null : t.getAverageRating(),
                    // Même drapeau que AnnouncementSpecification.gpProOnly (users.gp_pro).
                    t != null && t.isGpPro(),
                    criteria);
            if (!misses.isEmpty()) {
                unmetById.put(a.id(), misses);
            }
        }
        pool.removeIf(a -> !unmetById.containsKey(a.id()));
        Comparator<RankingRow> within = SORT_SCORE.equals(mode)
                ? byScoreDesc(rankingScores(pool, travelers, today))
                : manualOrder(mode, sortDir);
        pool.sort(Comparator.<RankingRow>comparingInt(a -> unmetById.get(a.id()).size())
                .thenComparing(within));
        if (groupSeries) {
            // Même règle que le bloc 1 : une carte par groupe, ses autres trajets avec elle.
            List<SeriesGroup> groups = groupBySeries(pool);
            List<RankingRow> heads = groups.stream().map(SeriesGroup::head).toList();
            List<RankingRow> shown = heads.subList(0, Math.min(heads.size(), rankingProperties.similarMax()));
            rememberOtherDates(groups, shown, seriesOthers);
            return shown;
        }
        return pool.subList(0, Math.min(pool.size(), rankingProperties.similarMax()));
    }

    /** Nombre maximal d'autres trajets servis avec la carte d'un groupe. */
    private static final int MAX_SERIES_DATES = 60;

    /** Un groupe de trajets : l'annonce montrée et les autres du même voyageur, corridor et mode (par date croissante). */
    record SeriesGroup(RankingRow head, List<RankingRow> others) {
    }

    /**
     * Regroupe une liste déjà triée en une carte par voyageur, corridor et mode de transport, que les
     * trajets aient été créés à la main, en série ou par récurrence. L'ordre des groupes
     * est celui de leur meilleure annonce ; l'annonce montrée est la prochaine date réservable (les
     * complets après), c'est-à-dire la prochaine qui respecte les filtres de dates déjà appliqués.
     * Une annonce isolée forme un groupe d'une seule annonce, sans autres dates.
     */
    static List<SeriesGroup> groupBySeries(List<RankingRow> sorted) {
        Map<String, List<RankingRow>> byKey = new java.util.LinkedHashMap<>();
        for (RankingRow r : sorted) {
            byKey.computeIfAbsent(r.groupKey(), k -> new java.util.ArrayList<>()).add(r);
        }
        Comparator<RankingRow> byDate = Comparator
                .comparingInt((RankingRow a) -> a.status() == AnnouncementStatus.FULL ? 1 : 0)
                .thenComparing(RankingRow::departureDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(RankingRow::id, Comparator.nullsLast(Comparator.naturalOrder()));
        List<SeriesGroup> groups = new java.util.ArrayList<>(byKey.size());
        for (List<RankingRow> members : byKey.values()) {
            List<RankingRow> ordered = new java.util.ArrayList<>(members);
            ordered.sort(byDate);
            groups.add(new SeriesGroup(ordered.get(0), ordered.subList(1, ordered.size())));
        }
        return groups;
    }

    /** Retient, pour chaque annonce montrée qui a d'autres dates, ces dates (au plus {@code MAX_SERIES_DATES}). */
    private static void rememberOtherDates(List<SeriesGroup> groups, List<RankingRow> shown,
                                           Map<UUID, List<SeriesDateResponse>> seriesOthers) {
        Set<UUID> shownIds = shown.stream().map(RankingRow::id).collect(Collectors.toSet());
        for (SeriesGroup g : groups) {
            if (g.others().isEmpty() || !shownIds.contains(g.head().id())) {
                continue;
            }
            seriesOthers.put(g.head().id(), g.others().stream()
                    .limit(MAX_SERIES_DATES)
                    .map(o -> new SeriesDateResponse(o.id(), o.departureDate(), o.availableKg(),
                            o.status() == null ? null : o.status().name()))
                    .toList());
        }
    }

    /** Charge en une requête les entités des lignes affichées (page puis bloc 2). */
    private Map<UUID, AnnouncementEntity> loadEntities(List<RankingRow> pageRows, List<RankingRow> similarRows) {
        List<UUID> ids = new java.util.ArrayList<>(pageRows.size() + similarRows.size());
        pageRows.forEach(r -> ids.add(r.id()));
        similarRows.forEach(r -> ids.add(r.id()));
        Map<UUID, AnnouncementEntity> byId = new HashMap<>();
        if (!ids.isEmpty()) {
            for (AnnouncementEntity a : announcementRepository.findAllById(ids)) {
                byId.put(a.getId(), a);
            }
        }
        return byId;
    }

    /** Entités dans l'ordre des lignes ; une annonce disparue entre-temps est simplement omise. */
    private static List<AnnouncementEntity> inOrder(List<RankingRow> rows, Map<UUID, AnnouncementEntity> loaded) {
        return rows.stream().map(r -> loaded.get(r.id())).filter(java.util.Objects::nonNull).toList();
    }

    /** Charge en une requête les voyageurs pas encore cherchés (introuvables compris). */
    private void lookupTravelers(List<RankingRow> rows, Map<UUID, UserEntity> travelers,
                                 Set<UUID> lookedUp) {
        List<UUID> missing = rows.stream()
                .map(RankingRow::travelerId)
                .filter(id -> id != null && !lookedUp.contains(id))
                .distinct()
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        lookedUp.addAll(missing);
        for (UserEntity u : userRepository.findAllById(missing)) {
            travelers.putIfAbsent(u.getId(), u);
        }
    }

    /** Score interne par annonce : jamais exposé, sert uniquement à ordonner. */
    private Map<UUID, Double> rankingScores(List<RankingRow> rows, Map<UUID, UserEntity> travelers,
                                            LocalDate today) {
        Map<UUID, Double> scores = new HashMap<>();
        // Un seul comptage des j'aime pour tous les candidats (au plus maxCandidates).
        Map<UUID, Long> likeCounts = rows.isEmpty() ? Map.of()
                : tripLikeService.countsFor(rows.stream().map(RankingRow::id).toList());
        for (RankingRow a : rows) {
            scores.put(a.id(), rankingScore(a, travelers.get(a.travelerId()), today,
                    likeCounts.getOrDefault(a.id(), 0L)));
        }
        return scores;
    }

    private double rankingScore(RankingRow a, UserEntity traveler, LocalDate today, long likeCount) {
        TripScoreCalculator.TravelerQuality quality = traveler == null
                ? new TripScoreCalculator.TravelerQuality(0, 0, 0, null, 0)
                : new TripScoreCalculator.TravelerQuality(traveler.getCancellationCount(), traveler.getNoShowCount(),
                        traveler.getTotalDeliveries(), traveler.getAverageRating(), traveler.getRatingCount());
        Set<PaymentMethod> methods = a.acceptedPaymentMethods();
        boolean online = methods != null
                && (methods.contains(PaymentMethod.STRIPE) || methods.contains(PaymentMethod.MOBILE_MONEY));
        long daysToDeparture = a.departureDate() == null ? 0
                : java.time.temporal.ChronoUnit.DAYS.between(today, a.departureDate());
        long ageDays = a.createdAt() == null ? 0
                : java.time.temporal.ChronoUnit.DAYS.between(a.createdAt().toLocalDate(), today);
        return tripScoreCalculator.score(quality, online, daysToDeparture, ageDays, likeCount);
    }

    /** Score décroissant, id en départage : ordre total stable sous pagination. */
    private static Comparator<RankingRow> byScoreDesc(Map<UUID, Double> scores) {
        return Comparator.<RankingRow>comparingDouble(a -> scores.getOrDefault(a.id(), 0.0))
                .reversed()
                .thenComparing(RankingRow::id, Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /** Trajets complets après les réservables (FLUTTER-JH). */
    private static Comparator<RankingRow> fullLast() {
        return Comparator.comparingInt(a -> a.status() == AnnouncementStatus.FULL ? 1 : 0);
    }

    /**
     * Tri manuel en mémoire du bloc 2, pendant de {@link #buildSort} (pivot EUR pour le prix) :
     * même départage GP Pro d'abord quelle que soit la direction, puis id.
     */
    private static Comparator<RankingRow> manualOrder(String mode, String sortDir) {
        boolean desc = "desc".equalsIgnoreCase(sortDir);
        Comparator<RankingRow> primary = "price".equals(mode)
                ? Comparator.comparing(RankingRow::pricePerKgEur, Comparator.nullsLast(
                        desc ? Comparator.<BigDecimal>reverseOrder() : Comparator.<BigDecimal>naturalOrder()))
                : Comparator.comparing(RankingRow::departureDate, Comparator.nullsLast(
                        desc ? Comparator.<LocalDate>reverseOrder() : Comparator.<LocalDate>naturalOrder()));
        return primary
                .thenComparing(RankingRow::gpPro, Comparator.reverseOrder())
                .thenComparing(RankingRow::id, Comparator.nullsLast(Comparator.naturalOrder()));
    }

    private static <T> List<T> slice(List<T> all, Pageable pageable) {
        int from = (int) Math.min(pageable.getOffset(), all.size());
        int to = (int) Math.min(pageable.getOffset() + pageable.getPageSize(), all.size());
        return all.subList(from, to);
    }

    /**
     * Batch-loads related data (travelers, bid counts, grid items) for a page of entities,
     * maps each to {@link AnnouncementSearchResponse}, then enriches the response with the
     * price equivalent converted into {@code viewerCurrency} (Tâche 10). Les voyageurs sont
     * déjà chargés par {@link #searchAnnouncements} (une seule requête pour les deux blocs).
     * {@code convertPrices} faux (vue publique) : aucune conversion, champs convertis laissés nuls.
     */
    private List<AnnouncementSearchResponse> mapAnnouncements(List<AnnouncementEntity> entities,
                                                                Set<UUID> favIds, String viewerCurrency,
                                                                boolean convertPrices,
                                                                UUID viewerId, Map<UUID, UserEntity> userMap) {
        List<UUID> announcementIds = entities.stream().map(AnnouncementEntity::getId).toList();

        Map<UUID, Long> bidCountMap = announcementIds.isEmpty() ? Map.of() :
                bidRepository.countVisibleByAnnouncementIds(announcementIds).stream()
                        .collect(Collectors.toMap(
                                row -> (UUID) row[0],
                                row -> (Long) row[1],
                                (a2, b2) -> a2));

        // Batch grid items only for MIXED-priced announcements (avoids calling priceGridService per row).
        // priceGridService does not expose a batch API yet; left per-row only for MIXED announcements.
        // Non-MIXED rows get an empty list directly in the mapper.
        Map<UUID, List<AnnouncementPriceGridItemResponse>> gridItemMap = new HashMap<>();
        for (AnnouncementEntity a : entities) {
            if (a.getPricingMode() == PricingMode.MIXED) {
                gridItemMap.put(a.getId(), priceGridService.getAnnouncementGridItems(a.getId(), a.getTravelerId()));
            }
        }

        // Audience : seulement les trajets du lecteur, les autres restent à null.
        Map<UUID, Long> ownViewCounts = announcementViewService.ownerViewCounts(viewerId, entities);

        // Porteurs des trajets de société de la page, en une requête, à côté des voyageurs.
        Map<UUID, UserEntity> users = userMap;
        List<UUID> missingCarriers = entities.stream().map(AnnouncementEntity::getCarrierId)
                .filter(id -> id != null && !userMap.containsKey(id)).distinct().toList();
        if (!missingCarriers.isEmpty()) {
            users = new HashMap<>(userMap);
            for (UserEntity carrier : userRepository.findAllById(missingCarriers)) {
                users.putIfAbsent(carrier.getId(), carrier);
            }
        }

        // J'aime : non calculés ici (0 / faux). La page est mise en cache 5 min ; l'état frais
        // est recollé à chaque requête par withFreshLikes, hors cache.
        List<AnnouncementSearchResponse> result = new java.util.ArrayList<>(entities.size());
        for (AnnouncementEntity a : entities) {
            AnnouncementSearchResponse base = announcementSearchMapper.toSearchResponse(
                    a, favIds.contains(a.getId()), users, bidCountMap, gridItemMap);
            AnnouncementSearchResponse priced = !convertPrices
                    ? base
                    : base.withConvertedPrice(
                            convertedPricePerKgForResponse(a, viewerCurrency),
                            viewerCurrency,
                            pricePerKgDisplayConverted(base.pricePerKgDisplay(), a.getCurrency(), viewerCurrency));
            result.add(priced.withUniqueViewerCount(ownViewCounts.get(a.getId())));
        }
        return result;
    }

    /**
     * Cartes de recherche de ces trajets, dans leur ordre, pour ce lecteur : même mappeur que {@code GET /announcements}
     * (prix affiché et converti dans sa devise, places, voyageur, moyens de paiement, favoris, j'aime frais), sans
     * aucune adresse (point de remise ni d'arrivée). Sert aux trajets compatibles avec une commande en ligne
     * ({@link ShoppingTripSearch}), où le lieu se convient ensuite dans la discussion.
     */
    @Transactional(readOnly = true)
    public List<AnnouncementSearchResponse> searchCardsWithoutAddresses(List<AnnouncementEntity> entities,
                                                                        UUID viewerId) {
        if (entities.isEmpty()) {
            return List.of();
        }
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(viewerId);
        Set<UUID> favIds = viewerId == null ? Set.of()
                : new HashSet<>(favoriteRepository.findTargetIds(viewerId, FavoriteTargetType.TRIP));
        Map<UUID, UserEntity> travelers = new HashMap<>();
        lookupTravelers(entities.stream().map(RankingRow::of).toList(), travelers, new HashSet<>());
        List<UUID> ids = entities.stream().map(AnnouncementEntity::getId).toList();
        Map<UUID, Long> likes = tripLikeService.countsFor(ids);
        Set<UUID> liked = viewerId == null ? Set.of() : tripLikeService.likedBy(viewerId, ids);
        return mapAnnouncements(entities, favIds, viewerCurrency, true, viewerId, travelers).stream()
                .map(card -> card.withLikes(likes.getOrDefault(card.id(), 0L), liked.contains(card.id()))
                        .withoutAddresses())
                .toList();
    }

    /**
     * Recolle l'état FRAIS des j'aime sur une page de recherche (éventuellement servie par le
     * cache {@code announcements-search}, qui garde 5 min le compteur et « aimé par moi » d'avant).
     * Un seul {@code countsFor} et un seul {@code likedBy} pour tous les trajets de la page, bloc 2
     * « similaires » compris. La page reçue n'est jamais modifiée : on renvoie des copies.
     * Visiteur sans compte (ou compte inconnu) : le compteur est relu, {@code likedByMe} reste faux.
     */
    @Transactional(readOnly = true)
    public Page<AnnouncementSearchResponse> withFreshLikes(Page<AnnouncementSearchResponse> page,
                                                           String viewerFirebaseUid) {
        List<SimilarAnnouncementResponse> similar = page instanceof TripSearchPage<?> trips
                ? trips.similarAnnouncements()
                : List.of();
        Set<UUID> ids = new java.util.LinkedHashSet<>();
        page.getContent().forEach(r -> ids.add(r.id()));
        similar.forEach(s -> ids.add(s.announcement().id()));
        if (ids.isEmpty()) {
            return page;
        }
        UUID viewerId = (viewerFirebaseUid == null || viewerFirebaseUid.isBlank())
                ? null
                : userRepository.findIdByFirebaseUid(viewerFirebaseUid).orElse(null);
        Map<UUID, Long> counts = tripLikeService.countsFor(ids);
        Set<UUID> liked = viewerId == null ? Set.of() : tripLikeService.likedBy(viewerId, ids);
        java.util.function.UnaryOperator<AnnouncementSearchResponse> fresh = r ->
                r.withLikes(counts.getOrDefault(r.id(), 0L), liked.contains(r.id()));
        List<AnnouncementSearchResponse> content = page.getContent().stream().map(fresh).toList();
        if (page instanceof TripSearchPage<?> trips) {
            return new TripSearchPage<>(content, page.getPageable(), page.getTotalElements(),
                    trips.bookableElements(),
                    similar.stream()
                            .map(s -> new SimilarAnnouncementResponse(fresh.apply(s.announcement()), s.unmet()))
                            .toList());
        }
        return new org.springframework.data.domain.PageImpl<>(content, page.getPageable(), page.getTotalElements());
    }

    /**
     * Équivalent de {@code pricePerKg} dans la devise du lecteur, au taux courant.
     *
     * <p>Le tri, lui, passe par le pivot SQL {@code pricePerKgEur} ({@link #buildSort}) ;
     * cette méthode ne sert plus que la valeur exposée via
     * {@link #convertedPricePerKgForResponse}.
     *
     * <p>{@code null} quand {@code pricePerKg} l'est (mode MIXED sans prix au kilo).
     */
    private java.math.BigDecimal convertedPricePerKgForSort(AnnouncementEntity entity, String viewerCurrency) {
        if (entity.getPricePerKg() == null) {
            return null;
        }
        return exchangeRateService.convert(entity.getPricePerKg(), entity.getCurrency(), viewerCurrency);
    }

    /**
     * Le même équivalent, mais tel qu'il doit être SERVI : {@code null} pour un invité.
     *
     * <p>Ce champ n'est pas un dérivé du brut, c'est <b>le net voyageur lui-même</b> exprimé
     * dans une autre devise. Masquer {@code pricePerKg} sans masquer celui-ci le reconduirait
     * en clair, à l'identique dès que le lecteur lit dans la devise de l'annonce (la conversion
     * est alors l'identité). Un invité garde {@code pricePerKgDisplay}, le brut, dans la devise
     * d'origine de l'annonce.
     */
    private java.math.BigDecimal convertedPricePerKgForResponse(AnnouncementEntity entity, String viewerCurrency) {
        return com.yadony.api.common.GuestSession.isGuest()
                ? null
                : convertedPricePerKgForSort(entity, viewerCurrency);
    }

    /**
     * Le prix BRUT au kilo, converti dans la devise du lecteur. Servi à tout le monde.
     *
     * <p>Décision produit A16. {@code convertedPricePerKg} étant le net, il est masqué pour une
     * session anonyme, et un visiteur perdait alors toute conversion de devise : il lisait un
     * prix dans la devise de l'annonce, sans équivalent dans la sienne. Ce champ le lui rend,
     * sans qu'aucun net ne lui soit servi.
     *
     * <p>Prend en entrée le brut <b>déjà calculé</b> par le mappeur plutôt que de rejouer le
     * taux de commission : une seule source pour le multiplicateur
     * ({@link PriceGridService#displayPrice}), et la garantie que la valeur convertie est bien
     * l'équivalent exact de {@code pricePerKgDisplay} servi à côté.
     */
    private java.math.BigDecimal pricePerKgDisplayConverted(java.math.BigDecimal display,
                                                            String announcementCurrency,
                                                            String viewerCurrency) {
        if (display == null) {
            return null;
        }
        return exchangeRateService.convert(display, announcementCurrency, viewerCurrency);
    }

    /**
     * Borne « prix max au m³ » (saisie dans la devise du lecteur) convertie dans chaque devise connue :
     * le prix au m³ n'a pas de pivot EUR, chaque trajet est comparé à la borne de sa propre devise.
     * Arrondie vers le bas à la plus petite unité de la devise cible ({@link RoundingMode#DOWN}) pour ne
     * jamais laisser passer un prix au-dessus de la borne. Une devise sans taux est omise (ses trajets
     * ne passent pas) plutôt que de faire échouer toute la recherche en 422 {@code exchange-rate-missing}.
     */
    private Map<String, BigDecimal> maxPricePerM3ByCurrency(BigDecimal bound, String viewerCurrency) {
        Map<String, BigDecimal> byCurrency = new java.util.LinkedHashMap<>();
        for (SupportedCurrency currency : SupportedCurrency.values()) {
            String code = currency.code().toUpperCase(java.util.Locale.ROOT);
            try {
                byCurrency.put(code, exchangeRateService.convert(bound, viewerCurrency, code, RoundingMode.DOWN));
            } catch (YadonyBusinessException e) {
                if (!ExchangeRateService.RATE_MISSING_CODE.equals(e.getErrorCode())) {
                    throw e;
                }
            }
        }
        return byCurrency;
    }

    private Sort buildSort(String sortBy, String sortDir) {
        Sort.Direction direction = "desc".equalsIgnoreCase(sortDir) ? Sort.Direction.DESC : Sort.Direction.ASC;
        // Tri manuel : plus de clé « pro d'abord » (travelerIsPro), le critère choisi passe
        // en tête (spec classement-annonces). Le départage GP Pro, lui, reste.
        Sort gpTie = Sort.by(Sort.Direction.DESC, "travelerIsGpPro");
        Sort secondary = switch (sortBy != null ? sortBy : "date") {
            // Pivot EUR, jamais le brut : seul lui ordonne un fil multidevise.
            // Pas de NullHandling : Spring Data JPA le refuse sur une requête
            // Criteria (« Applying Null Precedence using Criteria Queries is not
            // yet supported », 500 assurée). Le pivot est non null pour tout trajet au
            // kilo (CHECK > 0 depuis V3, backfill V235, posé à chaque écriture) ; seul
            // un trajet bateau au m³ (V382) n'en a pas : PostgreSQL le range en fin
            // en croissant, en tête en décroissant (NULLS FIRST). Id en départage :
            // ordre total stable sous pagination.
            // Départage GP Pro : à date (ou prix) égale, le voyageur GP Pro passe avant,
            // quelle que soit la direction du tri principal.
            case "price" -> Sort.by(direction, "pricePerKgEur").and(gpTie)
                    .and(Sort.by(Sort.Direction.ASC, "id"));
            default -> Sort.by(direction, "departureDate").and(gpTie)
                    .and(Sort.by(Sort.Direction.ASC, "id"));
        };
        return secondary;
    }

    /**
     * Prix « affiché expéditeur » (net + commission Yadony) pour le mode KG, symétrique de
     * {@code unitPriceDisplay} du mode MIXED. Source unique du multiplicateur :
     * {@link PriceGridService#displayPrice}. {@code null} si aucun prix au kilo (MIXED pur).
     */
    private java.math.BigDecimal pricePerKgDisplay(java.math.BigDecimal net, java.util.UUID travelerId) {
        return net == null ? null : priceGridService.displayPrice(net, travelerId);
    }

    /**
     * Prix au m³ payé par l'expéditeur (brut), même règle que {@link #pricePerKgDisplay} : la
     * commission s'applique au prix unitaire, au kilo comme au m³. {@code null} sans prix au m³.
     */
    private java.math.BigDecimal pricePerM3Display(AnnouncementEntity announcement) {
        return pricePerKgDisplay(announcement.getPricePerM3(), announcement.getTravelerId());
    }

    /**
     * Reusable mapper: converts an {@link AnnouncementEntity} to an {@link AnnouncementSearchResponse}.
     * The {@code isFavorite} flag is supplied by the caller so this method remains pure and testable.
     * Delegates to {@link AnnouncementSearchMapper} so that external packages can also call
     * the mapper directly without injecting this service.
     */
    public AnnouncementSearchResponse toSearchResponse(AnnouncementEntity entity, boolean isFavorite) {
        return announcementSearchMapper.toSearchResponse(entity, isFavorite);
    }

    /**
     * Délègue à {@link UserEntity#publicDisplayName()}, qui ne rend jamais {@code null}.
     *
     * <p>Cette méthode retournait auparavant {@code null} pour un compte sans nom, et le client
     * comblait ce vide avec le numéro de téléphone du voyageur : une coordonnée personnelle
     * s'affichait comme nom sur les cartes de recherche. Le nom de famille est par ailleurs
     * réduit à son initiale, comme partout ailleurs, alors qu'il était ici rendu en entier.
     */
    private String buildDisplayName(UserEntity user) {
        return user.publicDisplayName();
    }

    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createAnnouncement(String firebaseUid, AnnouncementRequest request) {
        return createAnnouncement(firebaseUid, request, null);
    }

    /**
     * Création ordinaire qui garde la clé {@code Idempotency-Key} avec le trajet. Le rejeu (même clé
     * déjà vue) est traité AVANT, par {@link TripCreationIdempotency} ; ici, l'index unique de la clé
     * départage deux requêtes simultanées.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createIdempotentAnnouncement(String firebaseUid, AnnouncementRequest request,
                                                             String idempotencyKey) {
        return createAnnouncement(firebaseUid, request, null, null, null, null, idempotencyKey);
    }

    /**
     * Trajet direct déjà créé par ce voyageur sous cette clé, relu comme à sa création. Lecture seule :
     * aucun contrôle (limites, date, capacité), aucun effet de bord. 409 si la clé a servi à un voyage
     * à étapes ({@code POST /announcements/trips}).
     */
    @Transactional(readOnly = true)
    public Optional<AnnouncementResponse> findIdempotentAnnouncement(String firebaseUid, String idempotencyKey) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .flatMap(user -> announcementRepository.findByTravelerIdAndIdempotencyKey(user.getId(), idempotencyKey))
                .map(existing -> {
                    if (existing.getTripGroupId() != null) {
                        throw TripCreationIdempotency.keyReused();
                    }
                    return toResponse(existing);
                });
    }

    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createRecurringAnnouncement(
            String firebaseUid,
            AnnouncementRequest request,
            UUID recurrenceId
    ) {
        return createAnnouncement(firebaseUid, request, recurrenceId);
    }

    /**
     * Une étape d'un voyage à plusieurs étapes (FLUTTER-4D) : une annonce ordinaire, marquée
     * de l'identifiant commun du voyage et de son rang. Appelée par {@link TripGroupService}
     * dans sa propre transaction, que rejoint celle-ci : une étape refusée annule tout le voyage.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createTripLeg(
            String firebaseUid,
            AnnouncementRequest request,
            UUID tripGroupId,
            int legIndex
    ) {
        return createTripLeg(firebaseUid, request, tripGroupId, legIndex, null);
    }

    /** Comme {@link #createTripLeg(String, AnnouncementRequest, UUID, int)}, l'étape portant la clé du voyage. */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createTripLeg(
            String firebaseUid,
            AnnouncementRequest request,
            UUID tripGroupId,
            int legIndex,
            String idempotencyKey
    ) {
        return createAnnouncement(firebaseUid, request, null, tripGroupId, legIndex, null, idempotencyKey);
    }

    /**
     * Trajet récurrent par dates précises : prépare la série depuis le trajet d'origine
     * (direct, du voyageur courant). Le trajet d'origine reçoit l'identifiant de série,
     * qui vaut son propre identifiant à la première copie.
     */
    @Transactional
    public TripSeriesStart startSeries(String firebaseUid, UUID sourceId) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        AnnouncementEntity source = announcementRepository.findById(sourceId)
                .filter(a -> user.getId().equals(a.getTravelerId()))
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        if (source.getTripGroupId() != null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "series-multi-leg-trip", "problem.series-multi-leg-trip");
        }
        if (source.getStatus() == AnnouncementStatus.REMOVED_BY_ADMIN) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "series-source-removed", "problem.series-source-removed");
        }
        UUID seriesId = source.getSeriesId() != null ? source.getSeriesId() : source.getId();
        if (source.getSeriesId() == null) {
            source.setSeriesId(seriesId);
            announcementRepository.save(source);
        }
        // Trajet au m³ : ni kilos ni prix au kilo, la capacité copiée est le volume proposé.
        BigDecimal capacity = source.getTotalKg() != null ? source.getTotalKg() : source.getAvailableKg();
        AnnouncementRequest base = new AnnouncementRequest(
                source.getDepartureCity(),
                source.getArrivalCity(),
                source.getDepartureDate(),
                source.getDepartureTime(),
                source.getArrivalTime(),
                new AddressDto(source.getPickupAddressLabel(),
                        source.getPickupLat().doubleValue(), source.getPickupLng().doubleValue()),
                new AddressDto(source.getDeliveryAddressLabel(),
                        source.getDeliveryLat().doubleValue(), source.getDeliveryLng().doubleValue()),
                capacity,
                source.getPricePerKg(),
                source.getTransportMode(),
                source.getDescription(),
                source.getAcceptedContentTypes() == null ? null : List.copyOf(source.getAcceptedContentTypes()),
                source.getRefusedTypes() == null ? null : List.copyOf(source.getRefusedTypes()),
                source.getAcceptedPaymentMethods() == null ? null : Set.copyOf(source.getAcceptedPaymentMethods()),
                source.getCapacityUnit(),
                source.getPricingMode(),
                source.getDepartureCountryCode(),
                source.getArrivalCountryCode(),
                source.getHandoverDeadline(),
                Boolean.FALSE,
                source.isNegotiable(),
                source.getCurrency(),
                source.getArrivalDate(),
                source.getStopsCount(),
                source.getMaxItemSize() == null ? null : source.getMaxItemSize().name(),
                source.getMaxParcelWeightKg(),
                source.getArrivalDateMax(),
                source.getVolumeCapacityM3(),
                source.getPricePerM3());
        return new TripSeriesStart(seriesId, source.getDepartureDate(),
                TripTimezones.zoneOf(source.getTimezone()), base);
    }

    /** Une copie de la série : création ordinaire (quotas, KYC, audit, événements), marquée de la série. */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementResponse createSeriesCopy(String firebaseUid, AnnouncementRequest request, UUID seriesId) {
        return createAnnouncement(firebaseUid, request, null, null, null, seriesId, null);
    }

    private AnnouncementResponse createAnnouncement(
            String firebaseUid,
            AnnouncementRequest request,
            UUID recurrenceId
    ) {
        return createAnnouncement(firebaseUid, request, recurrenceId, null, null, null, null);
    }

    /**
     * @param idempotencyKey clé {@code Idempotency-Key} validée, gardée avec le trajet ; {@code null} sans
     *        clé (comportement historique inchangé)
     */
    private AnnouncementResponse createAnnouncement(
            String firebaseUid,
            AnnouncementRequest request,
            UUID recurrenceId,
            UUID tripGroupId,
            Integer tripLegIndex,
            UUID seriesId,
            String idempotencyKey
    ) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        // Bateau fermé tant que l'interrupteur est éteint : avant toute écriture, brouillon compris.
        // Une occurrence générée par une récurrence déjà enregistrée n'est pas une nouvelle ouverture
        // du mode : la récurrence a passé la garde à sa création, ses trajets continuent de sortir.
        transportModeGuard.assertTripModeAllowed(request.transportMode(),
                recurrenceId != null ? request.transportMode() : null);
        // Puis le profil : le bateau est réservé aux transporteurs vérifiés (GP Pro ou compte PRO).
        transportModeGuard.assertBoatCarrierAllowed(request.transportMode(),
                recurrenceId != null ? request.transportMode() : null, user);

        // D4 : voyageur suspendu de publication (retour de colis non rendu, décision admin).
        // S'applique aussi bien à un brouillon qu'à une publication directe.
        assertPublishingNotSuspended(user);

        // Bateau (lot 3) : fourchette d'arrivée, prix au m³ ou au kilo, volume. Avant toute écriture,
        // brouillon compris. Une occurrence de récurrence bateau déjà enregistrée (créée avant le
        // refus des récurrences bateau) reste un trajet au kilo sans fourchette : non recontrôlée.
        if (recurrenceId == null) {
            validateBoatFields(request, request.transportMode());
        }

        boolean isDraft = request.isDraft();

        if (isDraft) {
            YadonyConfigProperties.Limits limits = config.limits() != null
                    ? config.limits()
                    : new YadonyConfigProperties.Limits(null, null);
            boolean proQuotas = settings.hasProQuotas(user.isProAccount());
            int maxDrafts = proQuotas ? limits.maxDraftsPro() : limits.maxDrafts();
            long draftCount = announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT)
                    + packageRequestRepository.countBySenderIdAndStatus(user.getId(), PackageRequestStatus.DRAFT);
            if (draftCount >= maxDrafts) {
                throw draftLimitReached(maxDrafts, proQuotas);
            }
        }

        if (!isDraft) {
            // Publication directe : mêmes contrôles que publishAnnouncement (DRAFT→ACTIVE). Sa date de départ
            // prend une place dans sa semaine (plafond hebdomadaire).
            assertCanPublish(user, java.util.Collections.singletonList(request.departureDate()), true);
        }

        if (!user.getRoles().contains(Role.TRAVELER)) {
            user.getRoles().add(Role.TRAVELER);
            userRepository.save(user);
        }

        String currency = resolveAnnouncementCurrency(request.currency(), user.getId());
        Set<PaymentMethod> paymentMethods = resolvePaymentMethods(request.acceptedPaymentMethods(), user, currency);

        if (!isDraft) {
            // La capacité « carte » exige Stripe Connect ; le cash-only est libre.
            assertStripeCapability(user, paymentMethods);
        }

        // Magasins d'un trajet de société : contrôlés (société, magasin ACTIVE) sous le verrou de la ligne société
        // avant toute écriture ; posés après l'adresse libre, qu'ils remplacent de leur côté.
        TripStoreSelection.Plan stores = TripStoreSelection.forCreate(tripStorePort, user.getId(),
                request.departureStoreId(), request.arrivalStoreId());

        AnnouncementEntity announcement = new AnnouncementEntity();
        announcement.setTravelerId(user.getId());
        announcement.setSourceRecurrenceId(recurrenceId);
        announcement.setCurrency(currency);
        announcement.setTravelerIsPro(user.isProAccount());
        announcement.setTravelerIsGpPro(user.isGpPro());
        announcement.setDepartureCity(request.departureCity());
        announcement.setArrivalCity(request.arrivalCity());
        // Code absent (modèle de trajet appliqué, trajet récurrent, ancien client) : déduit
        // du référentiel des villes plutôt que laissé NULL (FLUTTER-EH).
        announcement.setDepartureCountryCode(TripCountryCodes.resolve(
                request.departureCountryCode(), request.departureCity(),
                announcementRepository::findCountryCodeByCityName));
        announcement.setArrivalCountryCode(TripCountryCodes.resolve(
                request.arrivalCountryCode(), request.arrivalCity(),
                announcementRepository::findCountryCodeByCityName));
        // Date et heure sont saisies en heure locale de la ville de départ : le fuseau en
        // est déduit, sans quoi tout départ était lu à l'heure de Paris.
        announcement.setTimezone(TripTimezones.resolve(
                request.departureCity(), announcement.getDepartureCountryCode(),
                TripTimezones.Lookup.of(announcementRepository)));
        announcement.setDepartureDate(request.departureDate());
        announcement.setDepartureTime(request.departureTime());
        announcement.setArrivalTime(request.arrivalTime());
        announcement.setArrivalDate(request.arrivalDate());
        announcement.setDepartureAt(deriveDepartureAt(
                request.departureDate(), request.departureTime(), announcement.getTimezone()));
        announcement.setPickupAddressLabel(request.pickupAddress().label());
        announcement.setPickupLat(java.math.BigDecimal.valueOf(request.pickupAddress().lat()));
        announcement.setPickupLng(java.math.BigDecimal.valueOf(request.pickupAddress().lng()));
        announcement.setDeliveryAddressLabel(request.deliveryAddress().label());
        announcement.setDeliveryLat(java.math.BigDecimal.valueOf(request.deliveryAddress().lat()));
        announcement.setDeliveryLng(java.math.BigDecimal.valueOf(request.deliveryAddress().lng()));
        stores.applyTo(announcement);
        boolean pricedPerM3 = isPricedPerM3(request);
        if (pricedPerM3) {
            // Trajet bateau au m³ : aucun kilo (ni capacité, ni prix au kilo, ni pivot), jamais de
            // valeur factice (V382, chk_announcements_kg_or_m3).
            clearKgCapacityAndPrice(announcement);
        } else {
            // Plafond par mode (V380) : 999,99 kg en avion, train, autre ; tonnes en route et bateau.
            // En kilo libre, availableKg est une valeur technique basse : elle passe toujours.
            WeightLimits.assertTripCapacity(request.availableKg(), request.transportMode());
            announcement.setAvailableKg(request.availableKg());
            announcement.setTotalKg(request.availableKg());
            assertPricePerKgWithinBounds(request.pricePerKg(), announcement.getCurrency());
            announcement.setPricePerKg(request.pricePerKg());
            announcement.setPricePerKgEur(
                    exchangeRateService.toEurPivot(request.pricePerKg(), announcement.getCurrency()));
        }
        announcement.setTransportMode(request.transportMode());
        // Fourchette, volume (restant = proposé à la création) et prix au m³ : bateau seulement.
        applyBoatFields(announcement, request, request.transportMode());
        announcement.setStopsCount(TripStops.normalize(request.stopsCount(), request.transportMode()));
        // Taille et poids maximaux par colis : gardés selon le mode, effacés sinon (ParcelFitRules).
        announcement.setMaxItemSize(ParcelFitRules.normalizeMaxItemSize(
                ItemSize.parseOrNull(request.maxItemSize()), request.transportMode()));
        announcement.setMaxParcelWeightKg(ParcelFitRules.normalizeMaxParcelWeight(
                request.maxParcelWeightKg(), request.transportMode()));
        announcement.setStatus(isDraft ? AnnouncementStatus.DRAFT : AnnouncementStatus.ACTIVE);
        announcement.setDescription(request.description());
        // Normalisé à l'écriture (C2) — cf. ContentCategoryNormalizer javadoc.
        if (request.acceptedContentTypes() != null)
            announcement.setAcceptedContentTypes(ContentCategoryNormalizer.normalizeList(request.acceptedContentTypes()));
        if (request.refusedTypes() != null)
            announcement.setRefusedTypes(ContentCategoryNormalizer.normalizeList(request.refusedTypes()));
        announcement.setAcceptedPaymentMethods(paymentMethods);
        announcement.setCardDeclined(declinesCard(request.acceptedPaymentMethods(), user, currency));
        // Absent : kilo exact en route, valise de 23 kg ailleurs (comportement d'avant en avion).
        announcement.setCapacityUnit(
            request.capacityUnit() != null ? request.capacityUnit()
                    : ParcelFitRules.defaultCapacityUnit(request.transportMode())
        );
        PricingMode pricingMode = request.pricingMode() != null ? request.pricingMode() : PricingMode.KG;
        announcement.setPricingMode(pricingMode);
        // Un trajet au m³ n'a pas de prix au kilo : son prix (au m³) est contrôlé par validateBoatFields.
        if (!pricedPerM3 && pricingMode == PricingMode.KG &&
                (request.pricePerKg() == null || request.pricePerKg().compareTo(java.math.BigDecimal.ZERO) <= 0)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-price", "problem.invalid-price");
        }
        if (request.departureDate() != null && request.departureDate().isBefore(
                LocalDate.now(TripTimezones.zoneOf(announcement.getTimezone())))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-departure-date", "problem.invalid-departure-date");
        }

        validateHandoverDeadline(request.handoverDeadline(),
                request.departureDate(), request.departureTime(), announcement.getTimezone());
        assertNotAlreadyDeparted(request.departureDate(), request.departureTime(),
                request.handoverDeadline(), TripTimezones.zoneOf(announcement.getTimezone()),
                Instant.now());
        ArrivalRules.validate(request.departureDate(), request.departureTime(),
                request.arrivalDate(), request.arrivalTime(), request.transportMode());
        announcement.setHandoverDeadline(request.handoverDeadline());
        // Absent = prix ferme : un client pas encore à jour ne doit jamais ouvrir
        // un trajet à la négociation sans que le voyageur l'ait demandé.
        announcement.setNegotiable(request.isNegotiable());
        // Voyage à plusieurs étapes (FLUTTER-4D) : lien purement informatif entre étapes.
        announcement.setTripGroupId(tripGroupId);
        announcement.setTripLegIndex(tripGroupId != null ? tripLegIndex : null);
        announcement.setSeriesId(seriesId);
        announcement.setIdempotencyKey(idempotencyKey);
        // Nouvelle date d'une série ou d'une récurrence : « Je reçois des achats en ligne » se dit une seule fois.
        if (seriesId != null) {
            announcementRepository
                    .findFirstBySeriesIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(seriesId)
                    .ifPresent(announcement::copyShoppingOptionFrom);
        } else if (recurrenceId != null) {
            announcementRepository
                    .findFirstBySourceRecurrenceIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(recurrenceId)
                    .ifPresent(announcement::copyShoppingOptionFrom);
        }

        // Avec une clé, l'insertion part tout de suite : une requête concurrente de même clé bute sur
        // l'index unique ici, avant la grille, l'audit et les événements, et non au commit.
        AnnouncementEntity saved = idempotencyKey == null
                ? announcementRepository.save(announcement)
                : announcementRepository.saveAndFlush(announcement);

        if (pricingMode == PricingMode.MIXED) {
            priceGridService.snapshotToAnnouncement(user.getId(), saved.getId(), saved.getCurrency());
        }

        Map<String, Object> createdAudit = new java.util.LinkedHashMap<>();
        createdAudit.put("departureCity", saved.getDepartureCity());
        createdAudit.put("arrivalCity", saved.getArrivalCity());
        createdAudit.put("departureDate", saved.getDepartureDate().toString());
        putCapacityAndPrice(createdAudit, saved);
        createdAudit.put("transportMode", saved.getTransportMode().name());
        createdAudit.put("status", saved.getStatus().name());
        auditService.log(
                "USER",
                user.getId(),
                "ANNOUNCEMENT_CREATED",
                saved.getId(),
                createdAudit
        );
        if (stores.changed()) {
            auditTripStores(saved, user.getId());
        }

        // Trajet de société : porteur demandé dès la création. Un refus annule toute la création.
        tripCarrierPort.assignOnCreate(saved, request.carrierId());

        // Un brouillon est invisible des expéditeurs : pas de matching/notification/alerte
        // corridor tant qu'il n'a pas été explicitement publié (voir publishAnnouncement).
        if (!isDraft) {
            publishMatchingEvents(saved, user);
        }

        return toResponse(saved);
    }

    /**
     * Events déclenchant matching (alertes corridor), stats de corridor et notifications
     * d'abonnement voyageur — publiés uniquement quand une annonce devient réellement
     * visible (création directe non-brouillon, ou publication d'un brouillon).
     */
    private void publishMatchingEvents(AnnouncementEntity saved, UserEntity user) {
        eventPublisher.publishEvent(new com.yadony.api.matching.events.AnnouncementCreatedEvent(
            saved.getId(),
            saved.getDepartureCity(),
            "",
            saved.getArrivalCity(),
            ""
        ));

        eventPublisher.publishEvent(new AnnouncementPublishedEvent(
            saved.getId(),
            saved.getTravelerId(),
            // publicDisplayName() plutôt qu'une concaténation : des champs nuls produisaient
            // « null null » dans le corps de la notification envoyée aux expéditeurs.
            user.publicDisplayName(),
            saved.getDepartureCity(),
            saved.getArrivalCity()
        ));
    }

    /**
     * Liste « Mes trajets », en lecture seule. Les compteurs de chaque carte (demandes en
     * attente, colis confirmés, net réservé, étapes du voyage) sont lus par lot pour toute
     * la page : un par trajet, ils coûtaient de 3 à 5 requêtes par carte (test k6 du
     * 08/10/2026 : p95 3,3 s à 200 utilisateurs).
     *
     * <p>Le passage des trajets partis en « En cours » se fait avant, dans sa propre
     * transaction ({@link #triggerInProgressTransitionsForTraveler}, appelé par le contrôleur).
     */
    @Transactional(readOnly = true)
    public Page<AnnouncementResponse> getMyAnnouncements(
            String firebaseUid, AnnouncementStatus statusFilter, String q,
            LocalDate date, LocalDate dateFrom, LocalDate dateTo,
            String departure, String arrival, Pageable pageable) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        String qParam         = (q         != null && !q.isBlank())         ? q.trim()         : null;
        String departureParam = (departure != null && !departure.isBlank()) ? departure.trim() : null;
        String arrivalParam   = (arrival   != null && !arrival.isBlank())   ? arrival.trim()   : null;
        Page<AnnouncementEntity> page = announcementRepository.findByTravelerIdFiltered(
                user.getId(), statusFilter, qParam, date, dateFrom, dateTo, departureParam, arrivalParam, pageable);
        CardCounts counts = loadCardCounts(page.getContent());
        return page.map(a -> toResponse(a, counts));
    }

    /**
     * Fait passer en « En cours » les trajets partis de ce voyageur, dès l'ouverture de
     * « Mes trajets », sans attendre le scheduler horaire.
     *
     * <p>Bornée aux trajets de l'appelant : la version globale tournait à chaque ouverture
     * de l'écran par n'importe qui, lisait tous les trajets partis de la plateforme et
     * écrivait sur ceux des autres. Transaction séparée de la lecture : un échec ici ne doit
     * pas empêcher l'affichage de la liste.
     */
    @Transactional
    public void triggerInProgressTransitionsForTraveler(String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid).orElse(null);
        if (user == null) {
            return;
        }
        Instant now = Instant.now();
        LocalDate maxDate = now.atZone(DEFAULT_ZONE).toLocalDate().plusDays(1);
        applyInProgressTransitions(
                announcementRepository.findActiveOrFullDepartingOnOrBeforeForTraveler(maxDate, user.getId()), now);
    }

    public List<com.yadony.api.matching.dto.CorridorDto> getMyCorridors(String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        return announcementRepository
                .findTopDestinationsForTraveler(user.getId(), PageRequest.of(0, 100))
                .stream()
                .map(d -> new com.yadony.api.matching.dto.CorridorDto(d.from(), d.to()))
                .toList();
    }

    /**
     * Checks all ACTIVE/FULL announcements whose departure time has passed and transitions
     * them to IN_PROGRESS (or directly COMPLETED if no ACCEPTED bids remain).
     * Appelée par le scheduler horaire ; l'ouverture de « Mes trajets » passe par
     * {@link #triggerInProgressTransitionsForTraveler}, bornée aux trajets de l'appelant.
     *
     * @Transactional requis : BidExpiredOnDepartureEvent est écouté en
     * AFTER_COMMIT — publié hors transaction (chemin scheduler), l'event serait
     * silencieusement perdu et les remboursements jamais déclenchés.
     */
    @Transactional
    public void triggerInProgressTransitions() {
        Instant now = Instant.now();
        // Fetch broad (timezone-agnostic, +1 jour de marge pour couvrir tout
        // décalage horaire), puis décider trajet par trajet dans SON fuseau —
        // et non avec un « maintenant » Europe/Paris global pour tous.
        LocalDate maxDate = now.atZone(DEFAULT_ZONE).toLocalDate().plusDays(1);
        applyInProgressTransitions(announcementRepository.findActiveOrFullDepartingOnOrBefore(maxDate), now);
    }

    private void applyInProgressTransitions(List<AnnouncementEntity> candidates, Instant now) {
        for (AnnouncementEntity announcement : candidates) {
            if (!hasDeparted(announcement, now)) {
                continue;
            }
            try {
                applyInProgressTransition(announcement);
            } catch (Exception e) {
                log.error("Inline transition failed for announcement {}: {}",
                        announcement.getId(), e.getMessage(), e);
            }
        }
    }

    /**
     * Un trajet est « parti » : règle de {@link DepartureRules#hasDeparted}, partagée
     * avec la confirmation de livraison (FLUTTER-CB).
     */
    static boolean hasDeparted(AnnouncementEntity a, Instant now) {
        return DepartureRules.hasDeparted(a, now);
    }

    /**
     * Retire du marché un trajet effectivement parti avant son heure de départ
     * prévue : un colis est passé en transit, ou le voyageur a marqué l'arrivée
     * (FLUTTER-AE). Même bascule que le départ horaire
     * ({@link #triggerInProgressTransitions}) : IN_PROGRESS, et les demandes
     * encore en attente expirent avec remboursement. Idempotent : un trajet déjà
     * IN_PROGRESS, terminé ou annulé n'est pas touché.
     */
    @Transactional
    public void markUnderway(UUID announcementId, String trigger) {
        announcementRepository.findByIdForUpdate(announcementId).ifPresent(announcement -> {
            if (announcement.getStatus() != AnnouncementStatus.ACTIVE
                    && announcement.getStatus() != AnnouncementStatus.FULL) {
                return;
            }
            applyInProgressTransition(announcement, trigger);
        });
    }

    private void applyInProgressTransition(AnnouncementEntity announcement) {
        applyInProgressTransition(announcement, "DEPARTURE_TIME");
    }

    private void applyInProgressTransition(AnnouncementEntity announcement, String trigger) {
        AnnouncementStatus previous = announcement.getStatus();
        boolean hasAcceptedBids = bidRepository.existsByAnnouncementIdAndStatusIn(
                announcement.getId(), List.copyOf(BidStatus.IN_FLIGHT));
        // Colis hors Yadony encore à bord (au magasin de départ, chez le voyageur ou arrivés) : ils comptent comme des
        // colis en route. Sans eux, un trajet qui ne porte qu'eux passait COMPLETED au départ, sortait des trajets
        // « En cours » et l'app n'y proposait plus ni « Je suis arrivé » ni la livraison. Il se termine au dernier
        // colis clos (AnnouncementCompletionListener#onExternalParcelClosed).
        boolean hasLiveExternalParcels = !hasAcceptedBids && externalParcelCounts != null
                && externalParcelCounts.holdsTripOpen(announcement.getId(), announcement.getDepartureDate());

        if (!hasAcceptedBids && !hasLiveExternalParcels) {
            announcement.setStatus(AnnouncementStatus.COMPLETED);
            announcementRepository.save(announcement);
            auditService.log("ANNOUNCEMENT", announcement.getTravelerId(),
                    "ANNOUNCEMENT_COMPLETED", announcement.getId(),
                    Map.of("previousStatus", previous.name(), "trigger", "DEPARTURE_NO_ACCEPTED_BIDS"));
            eventPublisher.publishEvent(
                    new TripActivityChangedEvent(announcement.getId(), announcement.getTravelerId()));
            log.info("Announcement {} → COMPLETED (no ACCEPTED bids at departure)", announcement.getId());
        } else {
            announcement.setStatus(AnnouncementStatus.IN_PROGRESS);
            announcementRepository.save(announcement);
            auditService.log("ANNOUNCEMENT", announcement.getTravelerId(),
                    "ANNOUNCEMENT_IN_PROGRESS", announcement.getId(),
                    Map.of("previousStatus", previous.name(), "trigger", trigger));
            eventPublisher.publishEvent(
                    new AnnouncementInProgressEvent(announcement.getId(), announcement.getTravelerId()));
            log.info("Announcement {} → IN_PROGRESS", announcement.getId());
        }

        expirePendingBids(announcement);
    }

    private void expirePendingBids(AnnouncementEntity announcement) {
        List<BidEntity> pendingBids = bidRepository.findByAnnouncementIdAndStatusIn(
                announcement.getId(),
                List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.NEGOTIATING));
        for (BidEntity bid : pendingBids) {
            bid.setStatus(BidStatus.EXPIRED);
            bidRepository.save(bid);
            auditService.log("BID", bid.getId(), "BID_EXPIRED_ON_DEPARTURE",
                    announcement.getTravelerId(),
                    Map.of("announcementId", announcement.getId().toString()));
            eventPublisher.publishEvent(new BidExpiredOnDepartureEvent(
                    bid.getId(), bid.getSenderId(), announcement.getId(), announcement.getTravelerId()));
        }
    }

    @Transactional(readOnly = true)
    public AnnouncementDetailResponse getAnnouncementDetail(UUID id, String firebaseUid) {
        AnnouncementEntity announcement = announcementRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        // Un viewer anonyme (pas de token, ou uid inconnu) reste résolu à null : il n'a pas
        // d'identité à confronter aux blocages et continue donc de voir l'annonce.
        UUID viewerId = resolveViewerId(firebaseUid);

        // Confidentialité v2 — le trajet d'un voyageur bloqué (dans un sens ou dans
        // l'autre) devient introuvable. On relève exactement la même erreur que pour une
        // annonce absente, et non un 403 : un code distinct rendrait le blocage
        // détectable par celui qui en fait l'objet.
        if (blockVisibility.isHidden(viewerId, announcement.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found");
        }

        // Un brouillon est invisible des tiers : même erreur que si l'annonce n'existait
        // pas, pour ne pas révéler son existence à un utilisateur non-propriétaire.
        if (announcement.getStatus() == AnnouncementStatus.DRAFT
                && (viewerId == null || !viewerId.equals(announcement.getTravelerId()))) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found");
        }

        long bidsCount = bidRepository.countVisibleByAnnouncementId(id);
        long confirmedParcelCount = bidRepository.countByAnnouncementIdAndStatusIn(
                id,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.COMPLETED)
        );

        // Les instructions de retrait décrivent une adresse / un point de rendez-vous
        // physique : elles ne sont visibles que des parties du trajet (le voyageur
        // propriétaire, et les expéditeurs ayant un colis actif dessus). L'endpoint
        // reste ouvert à tout utilisateur authentifié, seul ce champ est masqué.
        String arrivalInstructions = canSeeArrivalInstructions(announcement, firebaseUid)
                ? announcement.getArrivalInstructions()
                : null;

        UserEntity traveler = userRepository.findById(announcement.getTravelerId()).orElse(null);
        boolean kycVerified = traveler != null && traveler.getKycStatus() == KycStatus.VERIFIED;
        TravelerProfileDto travelerDto = traveler != null
                ? new TravelerProfileDto(
                        traveler.getId(),
                        buildDisplayName(traveler),
                        traveler.getAverageRating() != null ? traveler.getAverageRating().doubleValue() : null,
                        null,
                        // déprécié : apps antérieures à GP Pro, à retirer
                        false,
                        traveler.isGpPro(),
                        traveler.isProAccount(),
                        kycVerified,
                        storageService.avatarUrl(traveler.getAvatarUrl()),
                        !traveler.isContactKycOnly(),
                        traveler.publicTravelerStatus(),
                        traveler.publicBusinessName(),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessRegistrationNumber()),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessCountry()))
                : null;

        List<com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse> gridItems =
                announcement.getPricingMode() == PricingMode.MIXED
                        ? priceGridService.getAnnouncementGridItems(announcement.getId(), announcement.getTravelerId())
                        : List.of();

        AnnouncementDetailResponse detail = new AnnouncementDetailResponse(
                announcement.getId(),
                announcement.getTravelerId(),
                announcement.getDepartureCity(),
                announcement.getArrivalCity(),
                announcement.getDepartureDate(),
                announcement.getDepartureTime(),
                announcement.getArrivalTime(),
                announcement.getArrivalDate(),
                com.yadony.api.common.GuestSession.exactAddressOrNull(new com.yadony.api.matching.dto.AddressDto(announcement.getPickupAddressLabel(), announcement.getPickupLat().doubleValue(), announcement.getPickupLng().doubleValue())),
                com.yadony.api.common.GuestSession.exactAddressOrNull(new com.yadony.api.matching.dto.AddressDto(announcement.getDeliveryAddressLabel(), announcement.getDeliveryLat().doubleValue(), announcement.getDeliveryLng().doubleValue())),
                announcement.getAvailableKg(),
                announcement.getTotalKg(),
                com.yadony.api.common.GuestSession.travelerNetOrNull(announcement.getPricePerKg()),
                pricePerKgDisplay(announcement.getPricePerKg(), announcement.getTravelerId()),
                announcement.getTransportMode(),
                announcement.getStopsCount(),
                announcement.getStatus().name(),
                bidsCount,
                confirmedParcelCount,
                travelerDto,
                announcement.getDescription(),
                announcement.getAcceptedContentTypes(),
                announcement.getRefusedTypes(),
                announcement.getAcceptedPaymentMethods().stream().map(Enum::name).toList(),
                announcement.getCapacityUnit(),
                announcement.getAcceptedPaymentMethods().contains(com.yadony.api.payments.cash.PaymentMethod.CASH),
                announcement.getCreatedAt(),
                announcement.getUpdatedAt(),
                announcement.getPricingMode(),
                gridItems,
                announcement.getReservedKg(),
                announcement.isSurplusEligible(),
                announcement.isSurplusPublished(),
                announcement.getHandoverDeadline(),
                announcement.getCurrency(),
                arrivalInstructions,
                announcement.isNegotiable(),
                com.yadony.api.payments.currency.AnnouncementPaymentRails.offerable(
                        announcement.getAcceptedPaymentMethods(), announcement.getCurrency(),
                        traveler != null && traveler.hasActiveStripeConnect(),
                        traveler != null && traveler.canReceiveMobileMoney(announcement.getCurrency())),
                // Convertis joints juste en dessous (withConvertedPrices).
                null, null, null,
                viewerId != null && viewerId.equals(announcement.getTravelerId())
                        ? TripRescheduleRules.remaining(announcement) : null,
                announcement.getDepartureCountryCode(),
                announcement.getArrivalCountryCode()
        ).withDepartureTimezone(announcement.getTimezone())
                .withMaxParcelLimits(
                        announcement.getMaxItemSize() == null ? null : announcement.getMaxItemSize().name(),
                        announcement.getMaxParcelWeightKg())
                // Prix au m³ : net masqué pour un invité (comme pricePerKg), brut servi à tous.
                .withBoatFields(announcement.getArrivalDateMax(), announcement.getVolumeCapacityM3(),
                        announcement.getAvailableVolumeM3(),
                        com.yadony.api.common.GuestSession.travelerNetOrNull(announcement.getPricePerM3()),
                        pricePerM3Display(announcement))
                .withHidden(announcement.isHidden());
        detail = withCarrier(detail, announcement, traveler);
        detail = withStores(detail, announcement);
        if (viewerId != null && viewerId.equals(announcement.getTravelerId())) {
            detail = detail.withCurrencyEditable(!isCurrencyLocked(id));
            detail = detail.withParcelsSummary(parcelsSummary(announcement));
            // Dernier retard annoncé, message libre compris : lu par le seul voyageur propriétaire.
            detail = detail.withLatestTripDelay(TripDelays.latest(tripDelayRepository, id));
            // Même règle que la liste « Mes trajets » (TripPositionService.isWindowOpen), lue ici
            // pour un seul trajet : le booléen suffit, jamais de position.
            detail = detail.withTrackingActive(com.yadony.api.tracking.TripPositionService.isWindowOpen(
                    announcement, java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC),
                    () -> bidRepository.existsByAnnouncementIdAndStatusIn(id,
                            com.yadony.api.tracking.TripPositionService.carriedStatuses())));
        }

        detail = withExternalParcelCounts(detail, announcement, viewerId);

        // Réseaux où le voyageur reçoit en mobile money, seulement quand ce rail est réellement
        // offert sur le trajet : l'app les affiche pour que le payeur choisisse un réseau accepté.
        if (detail.availablePaymentMethods().contains(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY)) {
            detail = detail.withMobileMoneyNetworks(
                    travelerPayoutNetworks.acceptedNetworks(announcement.getTravelerId(), announcement.getCurrency()));
        }

        // Même repère de lecture que le fil (Tâche 10) : équivalents « environ » dans
        // la devise active du lecteur quand elle diffère de celle de l'annonce. Le net
        // converti suit la règle A16 du fil : masqué pour un invité, comme le net brut.
        // viewerId est déjà résolu en tête de méthode pour la garde de blocage : le
        // réutiliser évite un second findByFirebaseUid identique sur le même appel.
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(viewerId);
        if (announcement.getCurrency() != null
                && !announcement.getCurrency().equalsIgnoreCase(viewerCurrency)) {
            java.math.BigDecimal convertedNet = com.yadony.api.common.GuestSession.isGuest()
                    || detail.pricePerKg() == null
                    ? null
                    : exchangeRateService.convert(detail.pricePerKg(), announcement.getCurrency(), viewerCurrency);
            java.math.BigDecimal convertedDisplay = detail.pricePerKgDisplay() == null
                    ? null
                    : exchangeRateService.convert(detail.pricePerKgDisplay(), announcement.getCurrency(), viewerCurrency);
            List<com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse> convertedGrid =
                    detail.priceGridItems().stream()
                            .map(item -> item.unitPriceDisplay() == null
                                    ? item
                                    : item.withConvertedDisplay(exchangeRateService.convert(
                                            item.unitPriceDisplay(), announcement.getCurrency(), viewerCurrency)))
                            .toList();
            detail = detail.withConvertedPrices(convertedNet, convertedDisplay, viewerCurrency, convertedGrid);
        }
        return detail;
    }

    /**
     * Colis que le voyageur a en sa possession (remis, en transit, arrivés : scannés, pas encore
     * livrés) : nombre, kilos et net estimé, en une lecture des colis du trajet et une du net.
     * {@code null} quand il n'en a aucun, pour que le champ soit absent du JSON.
     */
    private ParcelsSummary parcelsSummary(AnnouncementEntity announcement) {
        List<BidEntity> held = bidRepository.findByAnnouncementIdAndStatusIn(
                announcement.getId(), List.copyOf(BidStatus.EN_ROUTE));
        if (held.isEmpty()) {
            return null;
        }
        BigDecimal totalKg = held.stream()
                .map(BidEntity::getWeightKg)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal net = travelerParcelsNet.estimatedNet(
                held.stream().map(BidEntity::getId).toList(), announcement.getCurrency());
        return new ParcelsSummary(held.size(), totalKg, net, announcement.getCurrency());
    }

    /**
     * Identité de l'appelant, ou {@code null} s'il est anonyme (aucun uid transmis) ou si
     * l'uid ne correspond à aucun compte. Même résolution que dans
     * {@link #searchAnnouncements} : un viewer sans identité ne subit aucun masquage.
     */
    private UUID resolveViewerId(String firebaseUid) {
        if (firebaseUid == null || firebaseUid.isBlank()) {
            return null;
        }
        return userRepository.findByFirebaseUid(firebaseUid).map(UserEntity::getId).orElse(null);
    }

    /**
     * Qui a le droit de lire {@code arrivalInstructions} : le voyageur propriétaire du
     * trajet, et tout expéditeur ayant un colis encore actif dessus (statut hors
     * {@link #INACTIVE_BID_STATUSES}). Un expéditeur dont le colis a été refusé/annulé,
     * comme n'importe quel autre utilisateur authentifié, n'a plus de raison légitime de
     * connaître le point de retrait.
     */
    private boolean canSeeArrivalInstructions(AnnouncementEntity announcement, String firebaseUid) {
        if (announcement.getArrivalInstructions() == null || firebaseUid == null) {
            return false;
        }
        UUID viewerId = userRepository.findByFirebaseUid(firebaseUid).map(UserEntity::getId).orElse(null);
        if (viewerId == null) {
            return false;
        }
        if (viewerId.equals(announcement.getTravelerId())) {
            return true;
        }
        return bidRepository.existsByAnnouncementIdAndSenderIdAndStatusNotIn(
                announcement.getId(), viewerId, INACTIVE_BID_STATUSES);
    }

    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse updateAnnouncement(UUID id, String firebaseUid, AnnouncementRequest request) {
        // Verrou de ligne AVANT tout contrôle et toute lecture (FLUTTER-KV) : le changement de
        // devise vérifie qu'aucun bid ni fil n'existe, et la création d'un bid (BidService.createBid,
        // BidCheckoutService, BidNegotiationService.propose : findByIdForUpdate) ou la liaison d'un
        // trajet à un fil (NegotiationService : lockForUpdate) prennent un verrou en conflit puis
        // relisent la devise. Sans lui, un bid créé entre le contrôle et l'écriture garderait
        // l'ancienne devise.
        // Choisir un magasin verrouille la ligne société (TripStorePort#claim, comme l'archivage d'un magasin et
        // l'affectation du porteur) : on la prend AVANT la ligne trajet, dans le même ordre que
        // CarrierAssignmentService, sinon deux transactions s'interbloquent. Ligne de l'appelant : celle de la société
        // s'il est le créateur ; sinon le refus 403 tombe plus bas, avant tout magasin.
        java.util.Optional<UserEntity> caller = userRepository.findByFirebaseUid(firebaseUid);
        boolean choosesStore = tripStorePort.enabled()
                && (request.departureStoreId() != null || request.arrivalStoreId() != null);
        if (choosesStore && caller.isPresent()) {
            userRepository.lockForUpdate(caller.get().getId());
        }
        announcementRepository.lockForUpdate(id);
        AnnouncementEntity announcement = announcementRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        UserEntity user = caller
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.modifier-cette-annonce");
        }

        // Magasins : AVANT le refus général « colis en cours », pour qu'un changement de magasin d'un côté figé
        // reçoive son propre code (departure-store-locked, arrival-store-locked). Avant toute écriture.
        TripStoreSelection.Plan stores = TripStoreSelection.forUpdate(tripStorePort, announcement,
                request.departureStoreId(), request.isRemoveDepartureStore(),
                request.arrivalStoreId(), request.isRemoveArrivalStore(),
                () -> announcementRepository.countRemittedBids(id),
                () -> announcementRepository.countArrivedOrDeliveredBids(id));

        // ARRIVED inclus : un colis arrivé mais pas encore retiré est toujours un
        // engagement en cours, modifier le trajet sous ses pieds n'a pas de sens.
        boolean hasAcceptedBids = bidRepository.existsByAnnouncementIdAndStatusIn(
                id, List.copyOf(BidStatus.IN_FLIGHT));
        if (hasAcceptedBids) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "modification-impossible", "problem.modification-impossible");
        }

        // Trajet dédié : sa note s'adresse au seul expéditeur à qui il est réservé (même règle qu'à sa création,
        // NegotiationService#buildDedicatedTripAnnouncement). Note inchangée : le reste du trajet se modifie.
        if (announcement.getLinkedPackageRequestId() != null
                && !java.util.Objects.equals(announcement.getDescription(), request.description())) {
            MessagingMute.assertMayWrite(user, request.description());
        }

        final com.yadony.api.matching.TransportMode oldTransportMode = announcement.getTransportMode();
        // Un trajet bateau déjà en base reste modifiable interrupteur éteint ; y passer ne l'est pas.
        transportModeGuard.assertTripModeAllowed(request.transportMode(), oldTransportMode);
        // Passer à bateau demande le profil vérifié ; un trajet qui reste bateau n'est pas recontrôlé.
        transportModeGuard.assertBoatCarrierAllowed(request.transportMode(), oldTransportMode, user);
        // Entrer dans le bateau ou en sortir change la règle de versement que figera l'acceptation
        // (PayoutTriggerPolicy : versé au dépôt, sans remboursement, pour un colis bateau d'un transporteur
        // vérifié). Un expéditeur qui a réservé, payé ou négocié sous une règle ne doit pas se la voir changer
        // avant l'acceptation : refusé dès qu'un colis, une offre ou un fil vivant existe.
        if (request.transportMode() != null
                && (oldTransportMode == TransportMode.BOAT) != (request.transportMode() == TransportMode.BOAT)
                && isTransportModeLocked(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "transport-mode-locked",
                    "problem.transport-mode-locked");
        }
        // Règles bateau (fourchette, un seul prix, volume), sauf pour un trajet bateau d'avant le lot 3
        // (au kilo, sans fourchette ni volume) modifié par un client qui n'envoie aucun champ bateau :
        // il reste tel quel, comme l'interrupteur et le profil ne le recontrôlent pas. Sa fourchette
        // reste nulle, aucun CHECK ne peut donc la contredire.
        if (!isLegacyBoatEdit(announcement, request)) {
            validateBoatFields(request, request.transportMode());
        }
        final boolean pricedPerM3 = isPricedPerM3(request);
        // Passer du kilo au m³ (ou l'inverse) change ce que portent les demandes, offres et
        // négociations vivantes, et efface le prix au kilo que lisent encore les revenus des colis
        // terminés : refusé dès qu'il existe un colis ou une offre, quel que soit son statut
        // (livré, no-show et refusé compris), ou une négociation vivante.
        if (pricedPerM3 != announcement.isPricedPerM3() && isPricingUnitLocked(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "pricing-unit-locked",
                    "problem.pricing-unit-locked");
        }
        final String oldCurrency = announcement.getCurrency();
        final String newCurrency = resolveCurrencyOnUpdate(announcement, request.currency(), user.getId());
        final boolean currencyChanged = !newCurrency.equalsIgnoreCase(oldCurrency);
        // L'expéditeur a réservé ou négocié pour ces villes : les changer lui ferait payer un trajet qui ne va
        // plus où il l'a demandé. Même portée que la devise ; les autres champs restent modifiables. Après les
        // verrous du mode, de l'unité de prix et de la devise, qui gardent chacun leur propre code.
        if (changesCities(announcement, request) && isCurrencyLocked(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "trip-cities-locked",
                    "problem.trip-cities-locked");
        }

        final PricingMode previousPricingMode = announcement.getPricingMode();
        PricingMode updatePricingMode = request.pricingMode() != null ? request.pricingMode() : previousPricingMode;
        // Mode de prix absent = conservé : un trajet en grille qui passe au bateau garderait sa grille.
        // Le bateau n'en a pas (même refus que validateBoatFields), sauf le bateau d'avant le lot 3.
        if (request.transportMode() == TransportMode.BOAT && updatePricingMode == PricingMode.MIXED
                && !isLegacyBoatEdit(announcement, request)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "boat-price-required",
                    "problem.boat-price-required");
        }
        if (!pricedPerM3 && updatePricingMode == PricingMode.KG &&
                (request.pricePerKg() == null || request.pricePerKg().compareTo(java.math.BigDecimal.ZERO) <= 0)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-price", "problem.invalid-price");
        }

        ArrivalRules.validate(request.departureDate(), request.departureTime(),
                request.arrivalDate(), request.arrivalTime(), request.transportMode());
        // Plafond sur le mode APRÈS modification (V380), avant toute écriture.
        if (!pricedPerM3) {
            WeightLimits.assertTripCapacity(request.availableKg(), request.transportMode());
        }

        // Calculés AVANT d'écraser les villes : une modification qui omet le code pays
        // (l'édition ne le recevait pas du détail) le conserve si la ville n'a pas changé,
        // au lieu de l'effacer comme avant (FLUTTER-EH : 19 trajets vidés en staging).
        String departureCountryCode = TripCountryCodes.resolveOnUpdate(
                request.departureCountryCode(), request.departureCity(),
                announcement.getDepartureCity(), announcement.getDepartureCountryCode(),
                announcementRepository::findCountryCodeByCityName);
        String arrivalCountryCode = TripCountryCodes.resolveOnUpdate(
                request.arrivalCountryCode(), request.arrivalCity(),
                announcement.getArrivalCity(), announcement.getArrivalCountryCode(),
                announcementRepository::findCountryCodeByCityName);
        // Le fuseau suit la ville de départ : recalculé seulement si elle (ou son pays) change.
        String timezone = TripTimezones.resolveOnUpdate(
                request.departureCity(), departureCountryCode,
                announcement.getDepartureCity(), announcement.getDepartureCountryCode(),
                announcement.getTimezone(), TripTimezones.Lookup.of(announcementRepository));
        // Départ (heure murale) ramené en UTC dans le fuseau à jour avant de le comparer à la
        // date limite UTC (YADONY-FLUTTER-PROD-1R).
        validateHandoverDeadline(request.handoverDeadline(),
                request.departureDate(), request.departureTime(), timezone);
        assertWeeklyRoomOnMove(announcement, user, request.departureDate());
        // Départ déplacé : les rappels de porteur (société sans porteur) repartent pour la nouvelle échéance.
        boolean departureMoved = !java.util.Objects.equals(announcement.getDepartureDate(), request.departureDate())
                || !java.util.Objects.equals(announcement.getDepartureTime(), request.departureTime())
                || !java.util.Objects.equals(announcement.getTimezone(), timezone);
        if (departureMoved) {
            announcement.setCarrierReminderStage((short) 0);
        }
        announcement.setDepartureCity(request.departureCity());
        announcement.setTimezone(timezone);
        announcement.setArrivalCity(request.arrivalCity());
        announcement.setDepartureCountryCode(departureCountryCode);
        announcement.setArrivalCountryCode(arrivalCountryCode);
        announcement.setDepartureDate(request.departureDate());
        announcement.setDepartureTime(request.departureTime());
        announcement.setArrivalTime(request.arrivalTime());
        announcement.setArrivalDate(request.arrivalDate());
        announcement.setDepartureAt(deriveDepartureAt(
                request.departureDate(), request.departureTime(), announcement.getTimezone()));
        announcement.setHandoverDeadline(request.handoverDeadline());
        announcement.setNegotiable(request.isNegotiable());
        announcement.setPickupAddressLabel(request.pickupAddress().label());
        announcement.setPickupLat(java.math.BigDecimal.valueOf(request.pickupAddress().lat()));
        announcement.setPickupLng(java.math.BigDecimal.valueOf(request.pickupAddress().lng()));
        announcement.setDeliveryAddressLabel(request.deliveryAddress().label());
        announcement.setDeliveryLat(java.math.BigDecimal.valueOf(request.deliveryAddress().lat()));
        announcement.setDeliveryLng(java.math.BigDecimal.valueOf(request.deliveryAddress().lng()));
        stores.applyTo(announcement);
        if (stores.changed()) {
            auditTripStores(announcement, user.getId());
        }
        announcement.setCurrency(newCurrency);
        if (pricedPerM3) {
            clearKgCapacityAndPrice(announcement);
        } else {
            announcement.setAvailableKg(request.availableKg());
            // Update is blocked if any bid is ACCEPTED, so no booked weight to preserve → keep total in sync.
            announcement.setTotalKg(request.availableKg());
            // Bornes et pivot dans la devise FINALE du trajet : la nouvelle si elle change (FLUTTER-KV).
            assertPricePerKgWithinBounds(request.pricePerKg(), newCurrency);
            announcement.setPricePerKg(request.pricePerKg());
            announcement.setPricePerKgEur(
                    exchangeRateService.toEurPivot(request.pricePerKg(), announcement.getCurrency()));
        }
        announcement.setStopsCount(TripStops.normalizeOnUpdate(
                request.stopsCount(), announcement.getStopsCount(), request.transportMode()));
        announcement.setTransportMode(request.transportMode());
        // Mode et magasins sont ceux d'APRÈS la modification.
        announcement.dropShoppingOptionIfImpossible();
        // Champs bateau selon le mode APRÈS modification (effacés hors bateau). Même règle que les
        // kilos : aucun colis accepté, le volume restant repart du volume proposé.
        applyBoatFields(announcement, request, request.transportMode());
        // Taille et poids maximaux : absents = conservés (client antérieur), « NONE » / 0 = effacés ;
        // selon le mode APRÈS modification, un passage hors route les efface toujours.
        announcement.setMaxItemSize(ParcelFitRules.resolveMaxItemSizeOnUpdate(
                request.maxItemSize(), announcement.getMaxItemSize(), request.transportMode()));
        announcement.setMaxParcelWeightKg(ParcelFitRules.resolveMaxParcelWeightOnUpdate(
                request.maxParcelWeightKg(), announcement.getMaxParcelWeightKg(), request.transportMode()));
        announcement.setDescription(request.description());
        // Normalisé à l'écriture (C2) — cf. ContentCategoryNormalizer javadoc.
        if (request.acceptedContentTypes() != null)
            announcement.setAcceptedContentTypes(ContentCategoryNormalizer.normalizeList(request.acceptedContentTypes()));
        if (request.refusedTypes() != null)
            announcement.setRefusedTypes(ContentCategoryNormalizer.normalizeList(request.refusedTypes()));
        if (request.acceptedPaymentMethods() != null) {
            Set<PaymentMethod> updatedMethods = resolvePaymentMethods(
                    request.acceptedPaymentMethods(), user, announcement.getCurrency());
            if (announcement.getStatus() != AnnouncementStatus.DRAFT) {
                assertStripeCapability(user, updatedMethods);
            }
            announcement.setAcceptedPaymentMethods(updatedMethods);
            announcement.setCardDeclined(declinesCard(
                    request.acceptedPaymentMethods(), user, announcement.getCurrency()));
        } else if (currencyChanged) {
            // Moyens non renvoyés mais devise changée : les rails de la nouvelle devise
            // s'imposent (pas de carte en zone CFA, pas de mobile money ailleurs).
            announcement.setAcceptedPaymentMethods(
                    com.yadony.api.payments.currency.AnnouncementPaymentRails.restrictToCurrency(
                            announcement.getAcceptedPaymentMethods(), newCurrency));
            if (!com.yadony.api.payments.currency.CurrencyPaymentRails.allowsCode(newCurrency, PaymentMethod.STRIPE)) {
                announcement.setCardDeclined(false);
            }
        }
        if (currencyChanged && previousPricingMode == PricingMode.MIXED && updatePricingMode == PricingMode.MIXED) {
            // Grille figée de l'annonce : ses nets étaient dans l'ancienne devise.
            priceGridService.convertAnnouncementGridCurrency(id, user.getId(), oldCurrency, newCurrency);
        }
        if (request.capacityUnit() != null) {
            announcement.setCapacityUnit(request.capacityUnit());
        } else if (pricedPerM3 && announcement.getCapacityUnit() == CapacityUnit.KG_FREE) {
            // Trajet passé au m³ qui était en kilo libre : l'unité en kilos n'a plus de sens.
            announcement.setCapacityUnit(ParcelFitRules.defaultCapacityUnit(TransportMode.BOAT));
        }
        // Le mode validé plus haut est celui qu'on enregistre : sans cette écriture, un trajet resté
        // en mode KG recevait le prix 0 d'une demande en mode grille et la base refusait la ligne
        // (chk_announcements_price_per_kg, YADONY-BACK-STAGING-1D).
        announcement.setPricingMode(updatePricingMode);

        AnnouncementEntity saved = announcementRepository.save(announcement);

        if (updatePricingMode == PricingMode.MIXED && previousPricingMode != PricingMode.MIXED) {
            // Passage au mode grille : même copie de la grille du profil qu'à la création
            // (422 price-grid-empty si le profil n'en a pas, la transaction est annulée).
            priceGridService.snapshotToAnnouncement(user.getId(), saved.getId(), saved.getCurrency());
        }

        if (currencyChanged) {
            auditService.log(
                    "ANNOUNCEMENT",
                    saved.getId(),
                    "ANNOUNCEMENT_CURRENCY_CHANGED",
                    user.getId(),
                    Map.of(
                            "currency_old", oldCurrency,
                            "currency_new", newCurrency,
                            "pricePerKg", String.valueOf(saved.getPricePerKg()),
                            "acceptedPaymentMethods", saved.getAcceptedPaymentMethods().stream()
                                    .map(Enum::name).sorted().toList().toString()
                    )
            );
        }

        Map<String, Object> updatedAudit = new java.util.LinkedHashMap<>();
        updatedAudit.put("departureCity", saved.getDepartureCity());
        updatedAudit.put("arrivalCity", saved.getArrivalCity());
        updatedAudit.put("departureDate", saved.getDepartureDate().toString());
        putCapacityAndPrice(updatedAudit, saved);
        updatedAudit.put("transportMode_old", oldTransportMode.name());
        updatedAudit.put("transportMode_new", saved.getTransportMode().name());
        auditService.log(
                "USER",
                user.getId(),
                "ANNOUNCEMENT_UPDATED",
                saved.getId(),
                updatedAudit
        );

        long bidsCount = bidRepository.countVisibleByAnnouncementId(id);
        long confirmedParcelCount = bidRepository.countByAnnouncementIdAndStatusIn(
                id,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.COMPLETED)
        );

        boolean kycVerified = user.getKycStatus() == KycStatus.VERIFIED;
        TravelerProfileDto updatedTravelerDto = new TravelerProfileDto(
                user.getId(),
                buildDisplayName(user),
                null, null, false, user.isGpPro(), user.isProAccount(), kycVerified,
                user.getAvatarUrl(),
                !user.isContactKycOnly(),
                user.publicTravelerStatus(),
                user.publicBusinessName(),
                com.yadony.api.common.GuestSession.businessDetailOrNull(user.publicBusinessRegistrationNumber()),
                com.yadony.api.common.GuestSession.businessDetailOrNull(user.publicBusinessCountry()));

        List<com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse> updatedGridItems =
                saved.getPricingMode() == PricingMode.MIXED
                        ? priceGridService.getAnnouncementGridItems(saved.getId(), saved.getTravelerId())
                        : List.of();

        AnnouncementDetailResponse updatedDetail = new AnnouncementDetailResponse(
                saved.getId(),
                saved.getTravelerId(),
                saved.getDepartureCity(),
                saved.getArrivalCity(),
                saved.getDepartureDate(),
                saved.getDepartureTime(),
                saved.getArrivalTime(),
                saved.getArrivalDate(),
                new com.yadony.api.matching.dto.AddressDto(saved.getPickupAddressLabel(), saved.getPickupLat().doubleValue(), saved.getPickupLng().doubleValue()),
                new com.yadony.api.matching.dto.AddressDto(saved.getDeliveryAddressLabel(), saved.getDeliveryLat().doubleValue(), saved.getDeliveryLng().doubleValue()),
                saved.getAvailableKg(),
                saved.getTotalKg(),
                saved.getPricePerKg(),
                pricePerKgDisplay(saved.getPricePerKg(), saved.getTravelerId()),
                saved.getTransportMode(),
                saved.getStopsCount(),
                saved.getStatus().name(),
                bidsCount,
                confirmedParcelCount,
                updatedTravelerDto,
                saved.getDescription(),
                saved.getAcceptedContentTypes(),
                saved.getRefusedTypes(),
                saved.getAcceptedPaymentMethods().stream().map(Enum::name).toList(),
                saved.getCapacityUnit(),
                saved.getAcceptedPaymentMethods().contains(com.yadony.api.payments.cash.PaymentMethod.CASH),
                saved.getCreatedAt(),
                saved.getUpdatedAt(),
                saved.getPricingMode(),
                updatedGridItems,
                saved.getReservedKg(),
                saved.isSurplusEligible(),
                saved.isSurplusPublished(),
                saved.getHandoverDeadline(),
                saved.getCurrency(),
                saved.getArrivalInstructions(),
                saved.isNegotiable(),
                com.yadony.api.payments.currency.AnnouncementPaymentRails.offerable(
                        saved.getAcceptedPaymentMethods(), saved.getCurrency(),
                        user.hasActiveStripeConnect(),
                        user.canReceiveMobileMoney(saved.getCurrency())),
                // Retour d'écriture : le lecteur est le propriétaire, qui lit dans la
                // devise de sa propre annonce — rien à convertir.
                null, null, null,
                TripRescheduleRules.remaining(saved),
                saved.getDepartureCountryCode(),
                saved.getArrivalCountryCode()
        ).withDepartureTimezone(saved.getTimezone())
                .withMaxParcelLimits(
                        saved.getMaxItemSize() == null ? null : saved.getMaxItemSize().name(),
                        saved.getMaxParcelWeightKg())
                .withBoatFields(saved.getArrivalDateMax(), saved.getVolumeCapacityM3(),
                        saved.getAvailableVolumeM3(), saved.getPricePerM3(),
                        pricePerM3Display(saved))
                .withHidden(saved.isHidden());
        return withStores(withCarrier(updatedDetail, saved, user), saved);
    }

    /**
     * Publie un brouillon (DRAFT → ACTIVE) : exécute tous les contrôles de publication
     * ({@link #assertCanPublish}) puis la validation de date de départ, avant de rendre
     * l'annonce visible des expéditeurs (events de matching/notification déclenchés ici).
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse publishAnnouncement(UUID id, String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        AnnouncementEntity announcement = announcementRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (!announcement.getTravelerId().equals(user.getId())) {
            // Même pattern d'ownership que updateAnnouncement (statut + code identiques).
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.publier-cette-annonce");
        }

        if (announcement.getStatus() != AnnouncementStatus.DRAFT) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "not-a-draft", "problem.not-a-draft");
        }

        // Dépublié puis republié dans le mois de sa publication : déjà compté ce mois-ci, la limite ne s'applique
        // pas (le KYC, Stripe et la date restent contrôlés). Publié un mois précédent (ou jamais) : il compte
        // dans le mois courant, la limite s'applique et la date de publication passe à ce mois.
        boolean alreadyCountedThisMonth = announcement.getPublishedAt() != null
                && com.yadony.api.travelerstatus.IndividualFrequencyEvaluator.monthOf(announcement.getPublishedAt())
                        .equals(com.yadony.api.travelerstatus.IndividualFrequencyEvaluator.monthOf(
                                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)));
        // Un brouillon bateau ne sort que si le mode est encore proposé (interrupteur d'abord, comme à la création),
        // puis d'un compte encore vérifié (badge retiré depuis la création).
        transportModeGuard.assertTripModeAllowed(announcement.getTransportMode(), null);
        transportModeGuard.assertBoatCarrierAllowed(announcement.getTransportMode(), null, user);
        // Plafond hebdomadaire : un trajet déjà publié une fois (dépublié depuis) garde sa place dans sa semaine,
        // le republier ne la reprend pas ; un brouillon jamais publié en prend une, pour son créateur et pour le
        // porteur déjà associé (sinon associer un porteur à des brouillons puis les publier contournerait le plafond).
        boolean neverPublished = announcement.getPublishedAt() == null;
        assertCanPublish(user, neverPublished
                ? java.util.Collections.singletonList(announcement.getDepartureDate()) : List.of(),
                !alreadyCountedThisMonth);
        if (neverPublished && announcement.getCarrierId() != null) {
            tripCarrierPort.assertCarrierCanTake(announcement, announcement.getDepartureDate());
        }
        assertStripeCapability(user, announcement.getAcceptedPaymentMethods());

        if (announcement.getDepartureDate() != null
                && announcement.getDepartureDate().isBefore(
                        LocalDate.now(TripTimezones.zoneOf(announcement.getTimezone())))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "departure-date-passed", "problem.departure-date-passed");
        }

        // Les mises à jour de badge ne touchent que les trajets ACTIVE/FULL : un brouillon garde
        // les drapeaux de sa création. On les rafraîchit donc à la publication (Pro et GP Pro).
        announcement.setTravelerIsPro(user.isProAccount());
        announcement.setTravelerIsGpPro(user.isGpPro());
        announcement.setStatus(AnnouncementStatus.ACTIVE);
        // Date de la publication la plus récente faite dans un nouveau mois : inchangée si le trajet est déjà
        // compté ce mois-ci (limite mensuelle).
        if (!alreadyCountedThisMonth) {
            announcement.setPublishedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        }
        boolean newOffer = announcement.markAnnounced();
        AnnouncementEntity saved = announcementRepository.save(announcement);

        auditService.log("USER", user.getId(), "ANNOUNCEMENT_PUBLISHED", saved.getId(),
                Map.of("departureCity", saved.getDepartureCity(),
                       "arrivalCity", saved.getArrivalCity(),
                       "departureDate", saved.getDepartureDate().toString()));

        // Le brouillon devient réel : c'est ici (et non à sa création) que les expéditeurs
        // doivent en être informés — cf. matching/notifications/alertes corridor. Dépublié puis republié à
        // l'identique, ils le sont déjà : seul le nombre de trajets actifs du voyageur change.
        if (newOffer) {
            publishMatchingEvents(saved, user);
        } else {
            eventPublisher.publishEvent(new TripActivityChangedEvent(saved.getId(), saved.getTravelerId()));
        }

        return getAnnouncementDetail(saved.getId(), firebaseUid);
    }

    /**
     * Retire un trajet de la circulation sans l'annuler (ACTIVE → DRAFT).
     *
     * <p>Un trajet ne peut être dépublié que s'il ne porte AUCUN colis vivant : un expéditeur
     * ayant déjà sollicité le voyageur a agi sur la foi de sa publication, et un brouillon peut être
     * supprimé. Refus (409 {@code announcement/has-bids}) dès qu'il existe un colis PENDING ou
     * PAYMENT_ESCROWED (hors ceux que le voyageur a masqués, {@code deletedByTraveler}), ou un colis
     * engagé : AWAITING_PAYMENT, ACCEPTED, HANDED_OVER, IN_TRANSIT, ARRIVED, sans exception. Refusé aussi
     * (409 {@code announcement/has-external-parcels}) tant qu'un colis hors Yadony est vivant. Le
     * voyageur qui porte des colis peut à la place {@linkplain #hideAnnouncement cacher} le trajet.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse unpublishAnnouncement(UUID id, String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.depublier-cette-annonce");
        }
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement/not-unpublishable", "problem.announcement-not-unpublishable");
        }
        if (bidRepository.countVisibleByAnnouncementId(id) > 0
                || bidRepository.existsByAnnouncementIdAndStatusIn(id, ENGAGED_BID_STATUSES)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement/has-bids", "problem.announcement-has-bids");
        }
        if (negotiationThreadRepository.existsActiveByTravelerAnnouncementId(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement/has-negotiations", "problem.announcement-has-negotiations");
        }
        // Colis hors Yadony vivant : en brouillon, le trajet ne partirait jamais et le colis resterait bloqué.
        if (externalParcelCounts != null && externalParcelCounts.blocksTripRemoval(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement/has-external-parcels",
                    "problem.announcement-has-external-parcels");
        }

        YadonyConfigProperties.Limits limits = config.limits() != null
                ? config.limits()
                : new YadonyConfigProperties.Limits(null, null);
        boolean proQuotas = settings.hasProQuotas(user.isProAccount());
        int maxDrafts = proQuotas ? limits.maxDraftsPro() : limits.maxDrafts();
        long draftCount = announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT)
                + packageRequestRepository.countBySenderIdAndStatus(user.getId(), PackageRequestStatus.DRAFT);
        if (draftCount >= maxDrafts) {
            throw draftLimitReached(maxDrafts, proQuotas);
        }

        announcement.setStatus(AnnouncementStatus.DRAFT);
        AnnouncementEntity saved = announcementRepository.save(announcement);

        eventPublisher.publishEvent(new TripActivityChangedEvent(saved.getId(), saved.getTravelerId()));

        auditService.log("ANNOUNCEMENT", saved.getId(), "UNPUBLISHED", user.getId(),
                Map.of("departureCity", saved.getDepartureCity(),
                        "arrivalCity", saved.getArrivalCity()));

        return getAnnouncementDetail(saved.getId(), firebaseUid);
    }

    /** Colis engagés au-delà de l'attente du voyageur : leur présence interdit de dépublier le trajet. */
    private static final List<BidStatus> ENGAGED_BID_STATUSES = List.of(
            BidStatus.AWAITING_PAYMENT, BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    /**
     * Cache un trajet ACTIVE ou FULL : il disparaît de la recherche et de toutes les surfaces
     * publiques, mais son statut ne change pas et les colis ne sont pas touchés. Aucune nouvelle
     * demande, offre ni négociation n'y est acceptée tant qu'il est caché. Idempotent.
     * Propriétaire seulement (403), statut ACTIVE/FULL seulement (409 {@code announcement/not-hideable}).
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse hideAnnouncement(UUID id, String firebaseUid) {
        return setHidden(id, firebaseUid, true);
    }

    /** Réaffiche un trajet caché. Idempotent ; refusé (409) si le trajet n'est plus ACTIVE/FULL. */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse showAnnouncement(UUID id, String firebaseUid) {
        return setHidden(id, firebaseUid, false);
    }

    private AnnouncementDetailResponse setHidden(UUID id, String firebaseUid, boolean hide) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.depublier-cette-annonce");
        }
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE
                && announcement.getStatus() != AnnouncementStatus.FULL) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement/not-hideable", "problem.announcement-not-hideable");
        }
        if (announcement.isHidden() != hide) {
            announcement.setHidden(hide);
            announcementRepository.save(announcement);
            eventPublisher.publishEvent(new TripActivityChangedEvent(announcement.getId(), announcement.getTravelerId()));
            auditService.log("ANNOUNCEMENT", announcement.getId(), hide ? "ANNOUNCEMENT_HIDDEN" : "ANNOUNCEMENT_SHOWN",
                    user.getId(),
                    Map.of("departureCity", announcement.getDepartureCity(),
                            "arrivalCity", announcement.getArrivalCity()));
        }
        return getAnnouncementDetail(announcement.getId(), firebaseUid);
    }

    /**
     * Augmente la capacité totale d'un trajet au kilo (le voyageur veut accepter une demande plus lourde que les
     * kilos restants). Les kilos des colis déjà acceptés restent pris : seuls les kilos restants et le total
     * montent du même écart, et un trajet {@code FULL} rouvre. Réservé au propriétaire d'un trajet {@code ACTIVE}
     * ou {@code FULL}, au kilo (ni kilo libre, ni bateau vendu au m³). Jamais une baisse : 422
     * {@code capacity-not-increased}.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementDetailResponse increaseCapacity(UUID id, String firebaseUid, BigDecimal newTotalKg) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.depublier-cette-annonce");
        }
        if ((announcement.getStatus() != AnnouncementStatus.ACTIVE && announcement.getStatus() != AnnouncementStatus.FULL)
                || announcement.isPricedPerM3()
                || announcement.getCapacityUnit() == CapacityUnit.KG_FREE
                || announcement.getAvailableKg() == null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "capacity-not-increasable",
                    "problem.capacity-not-increasable");
        }
        BigDecimal currentTotal = announcement.getTotalKg() != null
                ? announcement.getTotalKg() : announcement.getAvailableKg();
        if (newTotalKg.compareTo(currentTotal) <= 0) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "capacity-not-increased",
                    "problem.capacity-not-increased");
        }
        WeightLimits.assertTripCapacity(newTotalKg, announcement.getTransportMode());
        BigDecimal added = newTotalKg.subtract(currentTotal);
        announcement.setTotalKg(newTotalKg);
        announcement.setAvailableKg(announcement.getAvailableKg().add(added));
        if (announcement.getStatus() == AnnouncementStatus.FULL && announcement.getAvailableKg().signum() > 0) {
            announcement.setStatus(AnnouncementStatus.ACTIVE);
        }
        announcementRepository.save(announcement);
        eventPublisher.publishEvent(new TripActivityChangedEvent(announcement.getId(), announcement.getTravelerId()));
        auditService.log("ANNOUNCEMENT", announcement.getId(), "ANNOUNCEMENT_CAPACITY_INCREASED", user.getId(),
                Map.of("previousTotalKg", currentTotal.toPlainString(),
                        "totalKg", newTotalKg.toPlainString(),
                        "availableKg", announcement.getAvailableKg().toPlainString()));
        return getAnnouncementDetail(announcement.getId(), firebaseUid);
    }

    /**
     * Statuts de bid exclus du calcul « colis actifs pris en charge » : jamais
     * pris en charge (REJECTED/CANCELLED/EXPIRED), abandonné (NO_SHOW/PARCEL_REFUSED),
     * déjà au bout du parcours (COMPLETED), ou pas encore réservé (NEGOTIATING).
     *
     * <p>NEGOTIATING en fait partie parce que les TROIS usages de cette constante
     * demandent « ce colis est-il pris en charge par le voyageur ? », et un fil de
     * négociation ouvert n'est pas un colis pris en charge :
     * <ul>
     *   <li>{@code canSeeArrivalInstructions} — un expéditeur qui discute encore le
     *       prix n'a aucune raison légitime de connaître le point de retrait ;</li>
     *   <li>{@code markArrived} — un bid en négociation ne doit jamais basculer en
     *       ARRIVED, ni bloquer le marquage d'arrivée par la garde « tous IN_TRANSIT » ;</li>
     *   <li>{@code updateArrivalInstructions} — un fil ouvert ne doit pas faire croire
     *       que le trajet n'est pas soldé.</li>
     * </ul>
     * La garde « cet expéditeur a-t-il déjà une demande sur ce trajet ? » ne passe
     * PAS par cette constante : elle vit dans {@code BidService#createBid} et
     * {@code BidCheckoutService}, via {@code existsBySenderIdAndAnnouncementIdAndStatusIn},
     * qui liste NEGOTIATING explicitement. Les deux sémantiques restent donc séparées.
     *
     * <p><b>Aucun effet sur l'affichage.</b> On pourrait craindre que la présence de
     * NEGOTIATING ici fasse proposer « Proposer un prix » à un expéditeur qui a déjà un
     * fil ouvert, pour lui répondre 409 {@code already-bid} au clic. Ce n'est pas le cas :
     * {@code existsByAnnouncementIdAndSenderIdAndStatusNotIn} n'a qu'un seul appelant, la
     * lecture de {@code arrivalInstructions} ci-dessus, et aucun DTO de trajet ne porte
     * de drapeau « j'ai déjà une demande ici » (le seul champ dépendant du spectateur est
     * {@code isFavorite}). Le client apprend ses fils ouverts par
     * {@code GET /bids/negotiations/me}, exactement comme il apprend ses offres fermes par
     * {@code GET /bids/me} — la négociation ne crée donc aucune asymétrie d'affichage.
     */
    private static final Set<BidStatus> INACTIVE_BID_STATUSES = EnumSet.of(
            BidStatus.REJECTED, BidStatus.CANCELLED, BidStatus.PARCEL_REFUSED,
            BidStatus.EXPIRED, BidStatus.NO_SHOW, BidStatus.COMPLETED,
            BidStatus.NEGOTIATING);

    private record OwnedAnnouncement(UserEntity user, AnnouncementEntity announcement) {}

    /**
     * Charge le trajet verrouillé pour mise à jour et vérifie que l'appelant en
     * est le voyageur propriétaire (créateur seul). Utilisé par
     * {@link #updateArrivalInstructions} ; {@link #markArrived} accepte aussi le
     * porteur ({@link #loadCreatorOrCarrierForUpdate}).
     */
    private OwnedAnnouncement loadOwnedAnnouncementForUpdate(UUID id, String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.modifier-ce-trajet");
        }

        return new OwnedAnnouncement(user, announcement);
    }

    /**
     * Comme {@link #loadOwnedAnnouncementForUpdate}, en acceptant aussi le porteur du trajet de société (spec §6,
     * passage 3 : « Je suis arrivé » sans magasin d'arrivée appelle {@code mark-arrived}), l'écran du porteur allumé
     * seulement ({@link TripCarrierPort#carrierUiEnabled}). Le porteur doit avoir
     * vérifié son identité, comme pour scanner (403 {@code carrier-kyc-required}). Un magasinier n'y a pas droit : il
     * reçoit chaque colis par son scan. Réservé à {@link #markArrived} ; les instructions restent au créateur.
     */
    private OwnedAnnouncement loadCreatorOrCarrierForUpdate(UUID id, String firebaseUid) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (announcement.getTravelerId().equals(user.getId())) {
            return new OwnedAnnouncement(user, announcement);
        }
        // Porteur : seulement l'écran du porteur allumé (revue finale, point 13) ; sinon créateur seul, comme avant.
        if (tripCarrierPort.carrierUiEnabled()
                && announcement.getCarrierId() != null && announcement.getCarrierId().equals(user.getId())) {
            if (user.getKycStatus() != KycStatus.VERIFIED) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "carrier-kyc-required",
                        "problem.carrier-kyc-required.arrival");
            }
            return new OwnedAnnouncement(user, announcement);
        }
        throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.modifier-ce-trajet");
    }

    /**
     * Marque les colis récupérés sur ce trajet comme arrivés à destination
     * (HANDED_OVER ou IN_TRANSIT → ARRIVED), en une action groupée par le
     * voyageur. Le scan Transit est facultatif : seuls le départ (récupération du
     * colis) et la remise au destinataire sont obligatoires. Les colis pas encore
     * récupérés (ACCEPTED) restent tels quels ; relancer l'action plus tard marque
     * ceux récupérés entre-temps.
     *
     * <p>Créateur ou porteur du trajet (spec §6). Sur un trajet avec magasin d'arrivée (drapeau allumé), des
     * instructions vides prennent celles du magasin (nom et adresse ; les horaires restent servis vivants par la vue du
     * magasin). Sans magasin d'arrivée, des instructions absentes ou vides gardent celles déjà posées.
     *
     * <p>Refuse si aucun colis n'est pris en charge, ou si aucun n'a été récupéré. Les colis hors Yadony comptent
     * ({@link ExternalParcelCounts#arrivalFacts}, drapeau allumé) : un colis au magasin de départ évite
     * {@code trip/no-active-parcel}, un colis chez le voyageur évite aussi {@code trip/no-parcel-departed}. Un trajet
     * qui ne porte que des colis hors Yadony arrive donc ; {@code TripArrivedEvent} part alors sans cible. Le trajet
     * passe « En cours » (pas COMPLETED) tant que ces colis ne sont ni livrés ni rendus.
     */
    @Transactional
    public AnnouncementDetailResponse markArrived(UUID id, String firebaseUid, String arrivalInstructions) {
        markArrivedAndCount(id, firebaseUid, arrivalInstructions);
        return getAnnouncementDetail(id, firebaseUid);
    }

    /**
     * {@link #markArrived} sans la fiche du trajet : « Je suis arrivé » d'un trajet sans magasin d'arrivée
     * ({@code tracking/}, par {@code TripArrivalAdapter}).
     *
     * @return nombre de colis passés ARRIVED
     */
    @Transactional
    public int markArrivedAndCount(UUID id, String firebaseUid, String arrivalInstructions) {
        OwnedAnnouncement owned = loadCreatorOrCarrierForUpdate(id, firebaseUid);
        UserEntity user = owned.user();
        AnnouncementEntity announcement = owned.announcement();

        List<BidEntity> activeBids = bidRepository.findByAnnouncementIdAndStatusNotIn(id, INACTIVE_BID_STATUSES);
        // Colis hors Yadony (lus sous le verrou du trajet) : un trajet qui ne porte qu'eux arrive aussi. Ils passent
        // ARRIVED par TripArrivedEvent (externalparcels/), après le commit. Drapeau éteint : NONE, rien ne change.
        ExternalParcelCounts.ArrivalFacts external = externalArrivalFacts(id);

        if (activeBids.isEmpty() && !external.live()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "trip/no-active-parcel", "problem.trip-no-active-parcel");
        }

        List<BidEntity> enRoute = activeBids.stream()
                .filter(b -> b.getStatus() == BidStatus.HANDED_OVER || b.getStatus() == BidStatus.IN_TRANSIT)
                .toList();
        if (enRoute.isEmpty() && !external.withTraveler()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "trip/no-parcel-departed", "problem.trip-no-parcel-departed");
        }

        // Instructions fournies : elles remplacent. Sans instructions (absentes ou vides), celles du magasin d'arrivée
        // remplacent comme avant ; sans magasin d'arrivée, les instructions déjà posées restent (correctifs app,
        // points c et d : jamais d'écrasement par null).
        if (normalizeInstructions(arrivalInstructions) != null) {
            announcement.setArrivalInstructions(arrivalInstructions);
        } else {
            String storeInstructions = arrivalStoreInstructions(announcement);
            if (storeInstructions != null) {
                announcement.setArrivalInstructions(storeInstructions);
            }
        }
        // Heure de l'arrivée déclarée : point de départ du délai d'attente avant de pouvoir
        // signaler un destinataire absent (CancellationService#reportDeliveryNoShow).
        java.time.LocalDateTime arrivedAt = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        for (BidEntity bid : enRoute) {
            bid.setStatus(BidStatus.ARRIVED);
            bid.setArrivedAt(arrivedAt);
        }
        bidRepository.saveAll(enRoute);
        AnnouncementEntity saved = announcementRepository.save(announcement);

        auditService.log("ANNOUNCEMENT", saved.getId(), "TRIP_ARRIVED", user.getId(),
                Map.of("bidCount", enRoute.size(),
                        "notYetDepartedCount", activeBids.size() - enRoute.size()));

        // Nom du destinataire et drapeau « c'est l'expéditeur » portés par l'événement : le push d'arrivée
        // choisit son texte sans que notifications/ relise les colis.
        Map<UUID, UserEntity> sendersById = new HashMap<>();
        for (UserEntity u : userRepository.findAllById(enRoute.stream().map(BidEntity::getSenderId).distinct().toList())) {
            sendersById.put(u.getId(), u);
        }
        List<TripArrivedEvent.BidTarget> targets = enRoute.stream()
                .map(b -> new TripArrivedEvent.BidTarget(b.getId(), b.getSenderId(), b.getRecipientName(),
                        RecipientIsSender.resolve(b, sendersById.get(b.getSenderId()), firebaseContact)))
                .toList();
        eventPublisher.publishEvent(new TripArrivedEvent(saved.getId(), targets));

        // Arrivé à destination : le trajet n'accepte plus de colis (FLUTTER-AE).
        if (saved.getStatus() == AnnouncementStatus.ACTIVE || saved.getStatus() == AnnouncementStatus.FULL) {
            applyInProgressTransition(saved, "TRIP_ARRIVED");
        }

        return enRoute.size();
    }

    /**
     * Premier colis reçu au magasin d'arrivée (point tranché 3, {@code StoreArrivalTripListener}) : ce que
     * {@link #markArrived} fait au trajet, une fois. Instructions de retrait du magasin si elles sont vides, et trajet
     * ACTIVE ou FULL passé IN_PROGRESS (déclencheur {@code STORE_ARRIVAL}). Idempotent : les arrivées suivantes ne
     * trouvent ni instructions vides ni trajet encore ouvert. Le statut et l'{@code arrivedAt} de chaque colis, et
     * son push d'arrivée, sont posés par le scan lui-même.
     */
    @Transactional
    public void closeOnArrival(UUID announcementId) {
        announcementRepository.findByIdForUpdate(announcementId).ifPresent(announcement -> {
            if (normalizeInstructions(announcement.getArrivalInstructions()) == null) {
                String fromStore = arrivalStoreInstructions(announcement);
                if (fromStore != null) {
                    announcement.setArrivalInstructions(fromStore);
                    announcementRepository.save(announcement);
                }
            }
            if (announcement.getStatus() == AnnouncementStatus.ACTIVE
                    || announcement.getStatus() == AnnouncementStatus.FULL) {
                applyInProgressTransition(announcement, "STORE_ARRIVAL");
            }
        });
    }

    /**
     * Instructions de retrait tirées du magasin d'arrivée (« {nom}, {adresse}. ») ; {@code null} sans magasin
     * d'arrivée, drapeau éteint ou magasin introuvable. Jamais d'horaires figés : la vue du magasin les sert vivants.
     */
    private String arrivalStoreInstructions(AnnouncementEntity announcement) {
        if (announcement.getArrivalStoreId() == null) {
            return null;
        }
        com.yadony.api.company.dto.StoreView view = tripStorePort.view(announcement.getArrivalStoreId(), false);
        return view != null ? storeArrivalInstructions(view) : null;
    }

    /**
     * Instructions de retrait par défaut d'un trajet avec magasin d'arrivée (spec §6, passage 3) : « {nom},
     * {adresse}. ». Écrites une fois dans {@code announcements.arrival_instructions}, champ libre partagé par tous les
     * lecteurs. Les horaires n'y sont jamais figés (ils changeraient le lendemain) : la vue du magasin d'arrivée les
     * sert vivants ({@code openNow}, {@code nextChange}).
     */
    static String storeArrivalInstructions(com.yadony.api.company.dto.StoreView store) {
        return store.name() + ", " + store.addressLabel() + ".";
    }

    /**
     * Édite le texte d'instructions de retrait après le marquage initial.
     * Refuse une fois le trajet totalement soldé (plus aucun colis actif —
     * tout est livré/annulé/refusé), pour éviter de modifier une information
     * qui n'a plus personne à qui s'adresser.
     */
    @Transactional
    public AnnouncementDetailResponse updateArrivalInstructions(UUID id, String firebaseUid, String arrivalInstructions) {
        AnnouncementEntity announcement = loadOwnedAnnouncementForUpdate(id, firebaseUid).announcement();

        List<BidEntity> activeBids = bidRepository.findByAnnouncementIdAndStatusNotIn(id, INACTIVE_BID_STATUSES);
        if (activeBids.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "trip/already-delivered", "problem.trip-already-delivered");
        }

        // Le trajet doit réellement être arrivé : sans cette garde, un voyageur
        // pouvait publier des instructions de retrait à ses expéditeurs alors que
        // les colis sont encore à embarquer ou en vol. Le marquage initial passe
        // par markArrived(), qui accepte les instructions au moment même du
        // basculement — cet endpoint ne sert qu'à l'édition ultérieure.
        boolean hasArrived = bidRepository.existsByAnnouncementIdAndStatusIn(
                id, List.of(BidStatus.ARRIVED, BidStatus.COMPLETED));
        if (!hasArrived) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "trip/not-arrived-yet", "problem.trip-not-arrived-yet");
        }

        boolean changed = !java.util.Objects.equals(
                normalizeInstructions(announcement.getArrivalInstructions()),
                normalizeInstructions(arrivalInstructions));
        announcement.setArrivalInstructions(arrivalInstructions);
        AnnouncementEntity saved = announcementRepository.save(announcement);

        // Les destinataires qui attendent leur colis (ARRIVED) sont prévenus du nouveau
        // point de retrait ; un enregistrement à l'identique ne dérange personne.
        List<UUID> waitingBidIds = activeBids.stream()
                .filter(b -> b.getStatus() == BidStatus.ARRIVED)
                .map(BidEntity::getId)
                .toList();
        if (changed && !waitingBidIds.isEmpty()) {
            eventPublisher.publishEvent(new ArrivalInstructionsUpdatedEvent(saved.getId(), waitingBidIds));
        }

        return getAnnouncementDetail(saved.getId(), firebaseUid);
    }

    /** Espaces de bord et texte vide ne comptent pas comme un changement d'instructions. */
    private static String normalizeInstructions(String instructions) {
        return instructions == null || instructions.isBlank() ? null : instructions.strip();
    }

    /**
     * Garde « limite mensuelle de trajets », injecté par setter pour ne pas élargir le constructeur
     * (construit à la main dans de nombreux tests) ; sans garde, aucun contrôle.
     */
    private com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate;

    @org.springframework.beans.factory.annotation.Autowired
    void setPublishingLimitGate(com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate) {
        this.publishingLimitGate = publishingLimitGate;
    }

    /**
     * Porteur des trajets de société, injecté par setter pour la même raison ; sans port (tests construits à la
     * main), aucun porteur n'est associé ni montré.
     */
    private TripCarrierPort tripCarrierPort = TripCarrierPort.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTripCarrierPort(TripCarrierPort tripCarrierPort) {
        this.tripCarrierPort = tripCarrierPort;
    }

    /** Magasins des trajets de société ({@code company/StoreViews}). */
    private final TripStorePort tripStorePort;

    /**
     * Fiche d'un trajet : ses magasins (nom, adresse, horaires, ouvert ou fermé), jamais le téléphone, qui ne sort
     * que dans la fiche colis de l'expéditeur. Inchangée sans magasin ou drapeau éteint.
     */
    private AnnouncementDetailResponse withStores(AnnouncementDetailResponse detail, AnnouncementEntity announcement) {
        // Invité (session anonyme) : pas d'adresse précise, donc pas de magasin non plus (même règle que
        // pickupAddress / deliveryAddress, GuestSession.exactAddressOrNull).
        if ((announcement.getDepartureStoreId() == null && announcement.getArrivalStoreId() == null)
                || com.yadony.api.common.GuestSession.isGuest()) {
            return detail;
        }
        return detail.withStores(tripStorePort.view(announcement.getDepartureStoreId(), false),
                tripStorePort.view(announcement.getArrivalStoreId(), false));
    }

    /** Audit du choix des magasins : leurs identifiants seulement (jamais de téléphone ni d'adresse). */
    private void auditTripStores(AnnouncementEntity trip, UUID actorId) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("departureStoreId", trip.getDepartureStoreId() == null ? null : trip.getDepartureStoreId().toString());
        payload.put("arrivalStoreId", trip.getArrivalStoreId() == null ? null : trip.getArrivalStoreId().toString());
        auditService.log("ANNOUNCEMENT", trip.getId(), "TRIP_STORES_CHANGED", actorId, payload);
    }

    /**
     * Compteurs des colis hors Yadony (carte « Colis », jauge, feuille de l'app), servis à l'équipe du trajet
     * seulement. L'équipe se décide dans {@code externalparcels/} (drapeau d'abord, puis droit de lecture du suivi des
     * colis) : ici, seul le garde sans base de données (non authentifié, invité) ; un visiteur, un expéditeur ou un
     * drapeau éteint rendent un résultat vide et la fiche reste inchangée, sans 404.
     */
    private AnnouncementDetailResponse withExternalParcelCounts(AnnouncementDetailResponse detail,
                                                                AnnouncementEntity announcement, UUID viewerId) {
        if (externalParcelCounts == null || viewerId == null || com.yadony.api.common.GuestSession.isGuest()) {
            return detail;
        }
        return externalParcelCounts.forTripTeam(announcement.getId(), viewerId)
                .map(counts -> detail.withExternalParcels(counts.count(), counts.kg()))
                .orElse(detail);
    }

    /** Fiche d'un trajet de société : son porteur et son état ; inchangée pour un trajet ordinaire. */
    private AnnouncementDetailResponse withCarrier(AnnouncementDetailResponse detail, AnnouncementEntity announcement,
                                                   UserEntity creator) {
        UserEntity carrier = announcement.getCarrierId() == null ? null
                : userRepository.findById(announcement.getCarrierId()).orElse(null);
        TripCarrierPort.TripCarrier shown = tripCarrierPort.describe(announcement, creator, carrier);
        return shown == null ? detail : detail.withCarrier(shown.carrier(), shown.state());
    }

    /**
     * Plafond hebdomadaire d'une modification : un trajet déjà publié une fois (actif, ou dépublié et repassé en
     * brouillon, qui garde sa place) dont le départ change de semaine prend une place dans la nouvelle, pour son
     * créateur (plafond seul, le mois n'est pas recompté) et pour son porteur. Sans lui, on publierait dans des
     * semaines vides pour tout ramener ensuite dans une seule. À appeler AVANT toute écriture sur l'entité : la
     * requête native de comptage déclenche un flush automatique, la ligne en base doit encore porter l'ancienne
     * date pour que le +1 soit exact. Un brouillon jamais publié ne compte pas : il est contrôlé à sa publication. Le report d'un trajet qui
     * a des colis réservés ({@code TripRescheduleService}) n'est pas contrôlé : les réservations restent intactes.
     */
    private void assertWeeklyRoomOnMove(AnnouncementEntity announcement, UserEntity creator, LocalDate newDate) {
        if (announcement.getPublishedAt() == null || newDate == null
                || com.yadony.api.travelerstatus.WeeklyTripCapService.sameWeek(announcement.getDepartureDate(), newDate)) {
            return;
        }
        List<LocalDate> newWeek = java.util.Collections.singletonList(newDate);
        if (publishingLimitGate != null) {
            publishingLimitGate.assertWeeklyRoom(creator, newWeek);
        }
        tripCarrierPort.assertCarrierCanTake(announcement, newDate);
    }

    /**
     * Contrôles de publication partagés entre {@link #createAnnouncement} (chemin non-brouillon)
     * et {@link #publishAnnouncement} (DRAFT→ACTIVE) : suspension de publication, KYC vérifié,
     * limite mensuelle d'annonces (hors PRO, et seulement tant que l'offre PRO est ouverte —
     * voir {@link PlatformSettingsService#hasProQuotas(boolean)}), plafond hebdomadaire.
     *
     * @param departureDates places prises dans leur semaine par cette publication (plafond hebdomadaire) : la date
     *        de départ d'un trajet jamais publié, rien pour un trajet qui garde déjà la sienne
     * @param checkMonthlyLimit faux pour republier, dans le mois de sa première publication, un trajet déjà
     *        compté : il a déjà consommé son quota de ce mois (et sa place dans sa semaine), le republier ne le
     *        fait pas augmenter
     */
    private void assertCanPublish(UserEntity user, List<LocalDate> departureDates, boolean checkMonthlyLimit) {
        assertPublishingNotSuspended(user);

        if (enforceKyc && user.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "kyc-not-verified", "problem.kyc-not-verified");
        }

        // Après le KYC, avant la limite PRO. Jamais pour un brouillon : assertCanPublish n'est
        // appelé que pour une publication (directe ou DRAFT vers ACTIVE).
        if (checkMonthlyLimit && publishingLimitGate != null) {
            publishingLimitGate.assertCanPublish(user, departureDates);
        }

        if (!settings.hasProQuotas(user.isProAccount()) && config.limits() != null) {
            YearMonth current = YearMonth.now();
            LocalDateTime from = current.atDay(1).atStartOfDay();
            LocalDateTime to = current.atEndOfMonth().atTime(23, 59, 59);
            long count = announcementRepository.countByTravelerIdAndCreatedAtBetweenAndStatusNot(
                    user.getId(), from, to, AnnouncementStatus.DRAFT);
            if (count >= config.limits().monthlyAnnouncements()) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "pro-limit-reached",
                        "problem.pro-limit-reached", config.limits().monthlyAnnouncements());
            }
        }
    }

    /**
     * La capacité « accepter la carte » exige un onboarding Stripe Connect complet.
     * Un trajet cash-only est publiable sans compte Stripe (D3/D4 — spec
     * voyageur-universel). Gouverné par yadony.stripe.enforce (kill-switch).
     */
    private void assertStripeCapability(UserEntity user, Set<PaymentMethod> methods) {
        if (enforceStripeOnboarding
                && methods.contains(PaymentMethod.STRIPE)
                && !user.hasActiveStripeConnect()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "stripe-onboarding-incomplete", "problem.stripe-onboarding-incomplete");
        }
    }

    /** Limite de brouillons atteinte ; la suite « Passez en PRO » n'est proposée qu'aux comptes non PRO. */
    private static YadonyBusinessException draftLimitReached(int maxDrafts, boolean proQuotas) {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "draft-limit-reached",
                proQuotas ? "problem.draft-limit-reached" : "problem.draft-limit-reached.upgrade", maxDrafts);
    }

    /** D4 : voyageur suspendu de publication (retour de colis non rendu, décision admin). */
    private void assertPublishingNotSuspended(UserEntity user) {
        if (user.isPublishingSuspended()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "publishing-suspended", "problem.publishing-suspended");
        }
    }

    /**
     * Lot B — Retrait d'une annonce par la modération (contenu frauduleux, litige,
     * signalement…). Refusé si un colis est déjà accepté ou au-delà (ACCEPTED,
     * HANDED_OVER, IN_TRANSIT, ARRIVED — {@link BidStatus#IN_FLIGHT}) : une livraison
     * engagée ne doit jamais être interrompue par une action de modération. On refuse le
     * retrait plutôt que de forcer une annulation, délibérément : un fraudeur qui maintient
     * un bid engagé sur sa propre annonce ne doit pas pouvoir la rendre irretirable —
     * l'admin garde la main via un refus explicite qu'il peut instruire autrement.
     *
     * <p>Les bids encore ouverts et sans livraison engagée (PENDING, PAYMENT_ESCROWED,
     * AWAITING_PAYMENT, NEGOTIATING) sont en revanche liquidés — statut REJECTED avec le
     * motif technique {@link BidEntity#REJECTION_ANNOUNCEMENT_DELETED} (exclu du taux
     * d'acceptation du voyageur), une entrée d'audit par bid, et la publication de
     * {@link BidRejectedEvent} (même patron que {@link #deleteAnnouncement}) :
     * {@code setStatus(REJECTED)} seul ne rembourse rien — seul {@code RefundProcessor},
     * déclenché par cet événement via {@code BidRejectedEventListener}, libère l'escrow.
     * AWAITING_PAYMENT compte : son {@code PaymentEntity} est déjà en statut Stripe
     * {@code PENDING} (PaymentIntent créé, en attente de confirmation carte) dès
     * {@code BidCheckoutService.checkout}/{@code negotiationCheckout} —
     * {@code RefundProcessor} l'annule via la même branche que PAYMENT_ESCROWED, sur le
     * statut du paiement, pas celui du bid. Sans ce correctif (revue round 3), un bid
     * AWAITING_PAYMENT restait orphelin : ni bloqué par {@code IN_FLIGHT} (il n'y est pas),
     * ni liquidé — l'expéditeur pouvait ensuite confirmer son paiement et voir son argent
     * partir en escrow sur un trajet déjà retiré pour fraude. Aucun filet de rattrapage
     * n'existe : {@link #expirePendingBids} n'est déclenché que pour des annonces
     * ACTIVE/FULL ({@code findActiveOrFullDepartingOnOrBefore}), jamais REMOVED_BY_ADMIN —
     * il ne l'a d'ailleurs jamais été, y compris avant ce correctif (ce n'est pas une
     * régression du round 1, contrairement à ce qu'affirmait le rapport précédent).
     * {@code rematchEligible = false} ici (contrairement à {@code deleteAnnouncement}, où
     * c'est {@code true}) : pas de proposition de rematch automatique après une décision
     * de modération.
     *
     * <p>La recherche publique filtre déjà sur {@code AnnouncementStatus.ACTIVE}
     * ({@link AnnouncementSpecification#hasStatus}) : l'annonce disparaît des résultats
     * sans changement supplémentaire côté recherche.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementEntity removeByAdmin(UUID announcementId, UUID adminId,
                                            AnnouncementRemovalReason publicReason,
                                            String internalNote) {
        // Verrou pessimiste, et non un simple findById : BidCheckoutService.checkout() detient
        // ce meme verrou pendant tout son appel reseau a Stripe. Sans lui, un retrait pouvait
        // s'intercaler, lire la liste des bids AVANT que le checkout ne commite, puis marquer
        // l'annonce retiree — laissant un bid AWAITING_PAYMENT avec un PaymentIntent vivant sur
        // un trajet retire pour fraude. Rien ne le rattrapait ensuite :
        // promoteBidOnPaymentAuthorized n'a aucune garde de statut d'annonce, et
        // expirePendingBids ne balaie que les annonces ACTIVE/FULL.
        // Aucune inversion d'ordre possible : cette methode ne verrouille aucun bid.
        AnnouncementEntity ann = announcementRepository.findByIdForUpdate(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, List.copyOf(BidStatus.IN_FLIGHT))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-has-accepted-bids", "problem.announcement-has-accepted-bids");
        }

        // Lot C — mémorisé AVANT l'écrasement, et seulement si l'annonce n'était pas déjà
        // retirée : un second retrait ne doit pas mémoriser REMOVED_BY_ADMIN comme statut
        // « d'origine », ce qui rendrait la restauration impossible.
        if (ann.getStatus() != AnnouncementStatus.REMOVED_BY_ADMIN) {
            ann.setStatusBeforeRemoval(ann.getStatus());
        }
        ann.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);
        AnnouncementEntity saved = announcementRepository.save(ann);
        eventPublisher.publishEvent(new TripActivityChangedEvent(saved.getId(), saved.getTravelerId()));

        // Correction 1 (revue), élargie round 3 : liquider tous les bids encore ouverts et
        // sans livraison engagée — PENDING/PAYMENT_ESCROWED (round 1) + AWAITING_PAYMENT/
        // NEGOTIATING (round 3, oubliés initialement) — sans ça, l'argent déjà engagé
        // (PaymentIntent créé pour AWAITING_PAYMENT) reste bloqué, jamais remboursé.
        List<BidEntity> pendingBids = bidRepository.findByAnnouncementIdAndStatusIn(
                announcementId, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                        BidStatus.AWAITING_PAYMENT, BidStatus.NEGOTIATING));
        for (BidEntity bid : pendingBids) {
            // NEGOTIATING n'est JAMAIS une réservation (cf. BidNegotiationService#closeThread) :
            // le fermer en REJECTED le ferait ressurgir dans « Mes envois » et dégraderait à
            // tort le taux d'acceptation du voyageur. On ferme donc le fil proprement, comme le
            // fait déjà BidNegotiationService pour un refus/retrait explicite.
            if (bid.getStatus() == BidStatus.NEGOTIATING) {
                bid.setStatus(BidStatus.NEGOTIATION_CLOSED);
            } else {
                bid.setStatus(BidStatus.REJECTED);
                bid.setRejectionReason(BidEntity.REJECTION_ANNOUNCEMENT_DELETED);
            }
            bidRepository.save(bid);
            auditService.log("BID", bid.getId(), "BID_REJECTED_ANNOUNCEMENT_REMOVED_BY_ADMIN", adminId,
                    Map.of("announcementId", announcementId.toString(), "senderId", bid.getSenderId().toString(),
                            "finalStatus", bid.getStatus().name()));
            // Correction 2 (revue round 2) : setStatus(REJECTED) seul ne rembourse rien —
            // seul BidRejectedEventListener (déclenché par cet event) → RefundProcessor
            // libère l'escrow. rematchEligible=false : pas de rematch après modération. Publié
            // aussi pour un ex-NEGOTIATING (aucun paiement à ce stade — RefundProcessor
            // no-op proprement, cf. PaymentRepository.findByBidId absent) : l'expéditeur est
            // quand même notifié que le trajet a disparu.
            eventPublisher.publishEvent(new BidRejectedEvent(
                    bid.getId(), bid.getSenderId(), BidEntity.REJECTION_ANNOUNCEMENT_DELETED,
                    announcementId, false));
        }

        // L'audit reçoit les DEUX : le motif catalogué et la note interne complète. Celle-ci
        // n'a plus à être auto-censurée pour protéger le signalant, puisqu'elle ne sort pas.
        auditService.log("ANNOUNCEMENT", announcementId, "ANNOUNCEMENT_REMOVED_BY_ADMIN", adminId,
                Map.of("publicReason", publicReason.name(),
                        "internalNote", internalNote != null ? internalNote : "",
                        "rejectedBidsCount", String.valueOf(pendingBids.size())));

        // ⚠️ SEUL le libellé catalogué part au voyageur. La note interne ne doit JAMAIS entrer
        // ici : le même champ servait auparavant aux deux usages, si bien qu'un modérateur
        // écrivant « signalé par X, ticket #4821 » nommait le signalant auprès du sanctionné.
        var text = com.yadony.api.notifications.NotificationTexts.announcementRemoved(
                notificationDispatcher.messagesFor(ann.getTravelerId()), publicReason.name());
        notificationDispatcher.notifyUser(ann.getTravelerId(), text.title(), text.body(),
                Map.of("type", "ANNOUNCEMENT_REMOVED", "announcementId", announcementId.toString()));

        return saved;
    }

    /** Lot B — Restauration d'une annonce retirée par la modération, vers ACTIVE. */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public AnnouncementEntity restoreByAdmin(UUID announcementId, UUID adminId) {
        AnnouncementEntity ann = announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        if (ann.getStatus() != AnnouncementStatus.REMOVED_BY_ADMIN) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-removed", "problem.announcement-not-removed");
        }

        // Lot C — restitution du statut d'origine. Forcer ACTIVE remettait sur le marché
        // un trajet COMPLETED/CANCELLED, réservable avec une date de départ passée.
        // Fallback ACTIVE pour les lignes retirées avant la migration V220 (colonne NULL).
        AnnouncementStatus target = ann.getStatusBeforeRemoval() != null
                ? ann.getStatusBeforeRemoval()
                : AnnouncementStatus.ACTIVE;
        ann.setStatus(target);
        ann.setStatusBeforeRemoval(null);
        AnnouncementEntity saved = announcementRepository.save(ann);
        eventPublisher.publishEvent(new TripActivityChangedEvent(saved.getId(), saved.getTravelerId()));

        auditService.log("ANNOUNCEMENT", announcementId, "ANNOUNCEMENT_RESTORED_BY_ADMIN", adminId,
                Map.of("restoredStatus", target.name()));

        return saved;
    }

    /**
     * Colis hors Yadony vivants (au magasin de départ, chez le voyageur, arrivés) : le trajet ne se supprime pas, ils
     * resteraient orphelins. 409 {@code deletion-impossible}, avant toute écriture. Port absent (tests de tranche) :
     * aucun contrôle.
     */
    private void assertNoLiveExternalParcel(UUID announcementId) {
        if (externalParcelCounts != null && externalParcelCounts.blocksTripRemoval(announcementId)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "deletion-impossible",
                    "problem.deletion-impossible.colis-hors-yadony");
        }
    }

    /** Ce que « Je suis arrivé » sait des colis hors Yadony ; port absent ou réponse nulle : aucun. */
    private ExternalParcelCounts.ArrivalFacts externalArrivalFacts(UUID announcementId) {
        if (externalParcelCounts == null) {
            return ExternalParcelCounts.ArrivalFacts.NONE;
        }
        ExternalParcelCounts.ArrivalFacts facts = externalParcelCounts.arrivalFacts(announcementId);
        return facts != null ? facts : ExternalParcelCounts.ArrivalFacts.NONE;
    }

    /** Colis vivants qui interdisent la suppression d'un brouillon : engagés + demandes en cours. */
    static final List<BidStatus> DRAFT_BLOCKING_BID_STATUSES = List.of(
            BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.AWAITING_PAYMENT,
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public void deleteAnnouncement(UUID id, String firebaseUid) {
        AnnouncementEntity announcement = announcementRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        if (!announcement.getTravelerId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.supprimer-cette-annonce");
        }

        if (announcement.getStatus() == AnnouncementStatus.CANCELLED) {
            // Soft-delete all associated bids (already CANCELLED from the cancellation flow)
            List<BidEntity> bids = bidRepository.findByAnnouncementId(id);
            for (BidEntity bid : bids) {
                bid.softDelete();
                bidRepository.save(bid);
            }

            announcement.softDelete();
            announcementRepository.save(announcement);

            // Notify cancellation package to clean up rematch suggestions
            eventPublisher.publishEvent(new AnnouncementDeletedEvent(id, user.getId()));

            auditService.log("ANNOUNCEMENT", user.getId(), "CANCELLED_ANNOUNCEMENT_DELETED", id,
                    Map.of("departureCity", announcement.getDepartureCity(),
                            "arrivalCity", announcement.getArrivalCity(),
                            "deletedBidsCount", String.valueOf(bids.size())));
            return;
        }

        if (announcement.getStatus() == AnnouncementStatus.DRAFT) {
            // Un brouillon n'a jamais été publié : aucun bid n'a pu être placé dessus,
            // donc pas de remboursement ni de rejet de bids à gérer — soft-delete direct.
            // Sans cette branche, le slot de brouillon (quota 1 pour un compte standard)
            // resterait verrouillé à vie si l'utilisateur ne publie/supprime jamais.
            // Garde : un brouillon peut porter un colis vivant (trajet dépublié avec des colis, ou colis
            // posé avant la dépublication). Le supprimer le laisserait orphelin : refusé tant qu'un colis
            // engagé (IN_FLIGHT) ou une demande en cours (PENDING, PAYMENT_ESCROWED, AWAITING_PAYMENT) existe.
            if (bidRepository.existsByAnnouncementIdAndStatusIn(id, DRAFT_BLOCKING_BID_STATUSES)) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "deletion-impossible",
                        "problem.deletion-impossible.brouillon-avec-colis");
            }
            assertNoLiveExternalParcel(id);
            announcement.softDelete();
            announcementRepository.save(announcement);

            auditService.log("ANNOUNCEMENT", user.getId(), "DRAFT_ANNOUNCEMENT_DELETED", id,
                    Map.of("departureCity", announcement.getDepartureCity(),
                            "arrivalCity", announcement.getArrivalCity()));
            return;
        }

        if (announcement.getStatus() != AnnouncementStatus.ACTIVE) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "deletion-impossible", "problem.deletion-impossible");
        }

        // FLUTTER-F9 : un expéditeur a accepté l'offre liée à ce trajet et paie. Supprimer
        // le trajet retirerait l'offre sous ses pieds (paiement sur un trajet disparu).
        if (negotiationThreadRepository.existsAwaitingPaymentByTravelerAnnouncementId(id)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "offer-accepted-awaiting-payment", "problem.offer-accepted-awaiting-payment");
        }

        // ARRIVED inclus : le colis est arrivé mais pas encore retiré, la
        // transaction n'est pas soldée — supprimer le trajet la ferait disparaître.
        if (bidRepository.existsByAnnouncementIdAndStatusIn(
                id, List.copyOf(BidStatus.IN_FLIGHT))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "deletion-impossible", "problem.deletion-impossible.pour-ce-trajet");
        }
        assertNoLiveExternalParcel(id);

        // Correction round 4 (revue) : alignée sur removeByAdmin — PENDING/PAYMENT_ESCROWED
        // (round 1) + AWAITING_PAYMENT/NEGOTIATING (oubliés initialement ici aussi, même
        // défaut que removeByAdmin avant son propre correctif round 3). Un bid
        // AWAITING_PAYMENT laissé en place après le soft-delete de l'annonce est un mode
        // de défaillance réel, pas seulement théorique : si l'expéditeur confirme son
        // paiement dans la fenêtre des 15 minutes, PaymentService.promoteBidOnPaymentAuthorized
        // lève une IllegalStateException (l'annonce, soft-deleted, est invisible via le
        // filtre d'entité @Where) — rollback, hold Stripe autorisé et bloqué, puis le
        // scheduler relève la même exception à chaque tick, cassant aussi le nettoyage des
        // autres bids. Le nettoyage automatique (AwaitingPaymentCleanupScheduler, 15 min)
        // rattrape le cas nominal où l'expéditeur ne confirme jamais — ce n'est donc pas
        // « argent bloqué à vie », mais la fenêtre de course reste un vrai risque.
        List<BidEntity> pendingBids = bidRepository.findByAnnouncementIdAndStatusIn(
                id, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                        BidStatus.AWAITING_PAYMENT, BidStatus.NEGOTIATING));
        for (BidEntity bid : pendingBids) {
            // NEGOTIATING n'est JAMAIS une réservation (cf. BidNegotiationService#closeThread,
            // et removeByAdmin ci-dessus) : le fermer en REJECTED le ferait ressurgir dans
            // « Mes envois » et dégraderait à tort le taux d'acceptation du voyageur.
            if (bid.getStatus() == BidStatus.NEGOTIATING) {
                bid.setStatus(BidStatus.NEGOTIATION_CLOSED);
            } else {
                bid.setStatus(BidStatus.REJECTED);
                // Rejet « technique » (annonce supprimée), pas un refus du voyageur :
                // marqué pour être exclu du taux d'acceptation.
                bid.setRejectionReason(BidEntity.REJECTION_ANNOUNCEMENT_DELETED);
            }
            bidRepository.save(bid);
            auditService.log("BID", bid.getId(), "BID_REJECTED_ANNOUNCEMENT_DELETED", user.getId(),
                    Map.of("announcementId", id.toString(), "senderId", bid.getSenderId().toString(),
                            "finalStatus", bid.getStatus().name()));
            // Correction round 2 (levée sur demande utilisateur) : setStatus(REJECTED) seul
            // ne rembourse rien — même défaut que removeByAdmin avant son propre correctif
            // (seul RefundProcessor, déclenché par BidRejectedEvent via
            // BidRejectedEventListener, libère l'escrow). rematchEligible=true ICI,
            // contrairement à removeByAdmin : ce n'est pas une décision de modération mais
            // le voyageur qui supprime lui-même son trajet — même nature d'événement que
            // CancellationService.cancelOpenBidsAndPublish, qui tente TOUJOURS un rematch
            // (PENDING/PAYMENT_ESCROWED/ACCEPTED/NEGOTIATING confondus) pour ce type de
            // disruption. Un expéditeur dont le trajet disparaît mérite qu'on lui propose
            // une alternative, à la différence d'un retrait pour fraude.
            eventPublisher.publishEvent(new BidRejectedEvent(
                    bid.getId(), bid.getSenderId(), BidEntity.REJECTION_ANNOUNCEMENT_DELETED,
                    id, true));
        }

        announcement.softDelete();
        announcementRepository.save(announcement);

        // FLUTTER-FC : sans cet événement, le cache trips-summary gardait le trajet supprimé
        // dans « Trajets actifs » jusqu'au TTL. Il nettoie aussi les suggestions de rematch
        // qui proposaient ce trajet, comme pour la branche CANCELLED.
        eventPublisher.publishEvent(new AnnouncementDeletedEvent(id, user.getId()));

        auditService.log("ANNOUNCEMENT", user.getId(), "ANNOUNCEMENT_DELETED", id,
                Map.of("departureCity", announcement.getDepartureCity(),
                        "arrivalCity", announcement.getArrivalCity(),
                        "rejectedBidsCount", String.valueOf(pendingBids.size())));
    }

    /**
     * Réponses « propriétaire » d'annonces données, dans l'ordre des identifiants. Sert au
     * voyage à plusieurs étapes (FLUTTER-4D), relu une fois toutes ses étapes créées pour
     * que chacune porte le bon nombre d'étapes.
     */
    @Transactional(readOnly = true)
    public List<AnnouncementResponse> toResponses(List<UUID> ids) {
        Map<UUID, AnnouncementEntity> byId = new java.util.HashMap<>();
        announcementRepository.findAllById(ids).forEach(a -> byId.put(a.getId(), a));
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).map(this::toResponse).toList();
    }

    /** Compteurs des cartes d'une page, lus par lot (cf. {@link #loadCardCounts}). */
    private record CardCounts(Map<UUID, Long> pending, Map<UUID, Long> confirmed,
                              Map<UUID, BigDecimal> reservedNet, Map<UUID, Long> tripLegs,
                              java.util.Set<UUID> carried,
                              Map<UUID, com.yadony.api.matching.dto.TripDelayInfo> latestDelays) {}

    private static final List<BidStatus> CONFIRMED_STATUSES =
            List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.COMPLETED);

    private CardCounts loadCardCounts(List<AnnouncementEntity> announcements) {
        if (announcements.isEmpty()) {
            return new CardCounts(Map.of(), Map.of(), Map.of(), Map.of(), java.util.Set.of(), Map.of());
        }
        List<UUID> ids = announcements.stream().map(AnnouncementEntity::getId).toList();
        List<UUID> groupIds = announcements.stream().map(AnnouncementEntity::getTripGroupId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        return new CardCounts(
                countsById(bidRepository.countVisibleByAnnouncementIds(ids)),
                countsById(bidRepository.countByAnnouncementIdsAndStatusIn(ids, CONFIRMED_STATUSES)),
                amountsById(bidRepository.sumReservedNetByAnnouncementIds(
                        ids, CONFIRMED_STATUSES.stream().map(Enum::name).toList())),
                groupIds.isEmpty() ? Map.of() : countsById(announcementRepository.countByTripGroupIds(groupIds)),
                new java.util.HashSet<>(bidRepository.findAnnouncementIdsWithStatusIn(
                        ids, com.yadony.api.tracking.TripPositionService.carriedStatuses())),
                TripDelays.latestByAnnouncement(tripDelayRepository, ids));
    }

    private static Map<UUID, Long> countsById(List<Object[]> rows) {
        Map<UUID, Long> out = new java.util.HashMap<>();
        for (Object[] row : rows) {
            out.put(asUuid(row[0]), ((Number) row[1]).longValue());
        }
        return out;
    }

    private static Map<UUID, BigDecimal> amountsById(List<Object[]> rows) {
        Map<UUID, BigDecimal> out = new java.util.HashMap<>();
        for (Object[] row : rows) {
            if (row[1] != null) {
                out.put(asUuid(row[0]), row[1] instanceof BigDecimal b ? b : new BigDecimal(row[1].toString()));
            }
        }
        return out;
    }

    /**
     * Requête native : selon le pilote, la colonne UUID revient en {@link UUID} (PostgreSQL),
     * en 16 octets (H2) ou en texte.
     */
    private static UUID asUuid(Object raw) {
        if (raw instanceof UUID u) {
            return u;
        }
        if (raw instanceof byte[] bytes && bytes.length == 16) {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
            return new UUID(buffer.getLong(), buffer.getLong());
        }
        return UUID.fromString(raw.toString());
    }

    private AnnouncementResponse toResponse(AnnouncementEntity entity) {
        return toResponse(entity, null);
    }

    /**
     * @param counts compteurs préchargés pour la page, ou {@code null} pour les lire ici
     *               (une annonce seule).
     */
    private AnnouncementResponse toResponse(AnnouncementEntity entity, CardCounts counts) {
        UserEntity traveler = userRepository.findById(entity.getTravelerId()).orElse(null);
        boolean travelerHasConnect = traveler != null && traveler.hasActiveStripeConnect();
        // Compte de versement dans la devise du trajet : un compte XOF ne reçoit pas un trajet XAF.
        boolean travelerHasMobileMoney = traveler != null && traveler.canReceiveMobileMoney(entity.getCurrency());
        // Le choix explicite du voyageur borne aussi : un trajet déclaré « espèces
        // uniquement » n'annonçait pas moins la carte dès que le compte Connect était actif,
        // et l'expéditeur se heurtait à card-not-accepted au moment de la demande.
        java.util.Set<PaymentMethod> availablePaymentMethods =
                com.yadony.api.payments.currency.AnnouncementPaymentRails.offerable(
                        entity.getAcceptedPaymentMethods(), entity.getCurrency(),
                        travelerHasConnect, travelerHasMobileMoney);
        long pendingBidCount = counts != null
                ? counts.pending().getOrDefault(entity.getId(), 0L)
                : bidRepository.countVisibleByAnnouncementId(entity.getId());
        long confirmedParcelCount = counts != null
                ? counts.confirmed().getOrDefault(entity.getId(), 0L)
                : bidRepository.countByAnnouncementIdAndStatusIn(entity.getId(), CONFIRMED_STATUSES);
        // Même périmètre que confirmedParcelCount : le net des colis confirmés, dans la
        // devise de l'annonce. Le portail l'affichait à zéro faute de valeur serveur.
        BigDecimal reservedNetAmount = counts != null
                ? counts.reservedNet().getOrDefault(entity.getId(), BigDecimal.ZERO)
                : bidRepository.sumReservedNetByAnnouncementId(
                        entity.getId(), CONFIRMED_STATUSES.stream().map(Enum::name).toList());
        boolean cashAccepted = entity.getAcceptedPaymentMethods()
                .contains(com.yadony.api.payments.cash.PaymentMethod.CASH);
        List<com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse> gridItems =
                entity.getPricingMode() == PricingMode.MIXED
                        ? priceGridService.getAnnouncementGridItems(entity.getId(), entity.getTravelerId())
                        : List.of();
        return new AnnouncementResponse(
                entity.getId(),
                entity.getTravelerId(),
                entity.getDepartureCity(),
                entity.getArrivalCity(),
                entity.getDepartureDate(),
                entity.getDepartureTime(),
                entity.getArrivalTime(),
                entity.getArrivalDate(),
                com.yadony.api.common.GuestSession.exactAddressOrNull(new com.yadony.api.matching.dto.AddressDto(entity.getPickupAddressLabel(), entity.getPickupLat().doubleValue(), entity.getPickupLng().doubleValue())),
                com.yadony.api.common.GuestSession.exactAddressOrNull(new com.yadony.api.matching.dto.AddressDto(entity.getDeliveryAddressLabel(), entity.getDeliveryLat().doubleValue(), entity.getDeliveryLng().doubleValue())),
                entity.getAvailableKg(),
                entity.getTotalKg(),
                entity.getPricePerKg(),
                pricePerKgDisplay(entity.getPricePerKg(), entity.getTravelerId()),
                entity.getTransportMode(),
                entity.getStopsCount(),
                entity.getStatus().name(),
                pendingBidCount,
                confirmedParcelCount,
                entity.getDescription(),
                entity.getAcceptedContentTypes(),
                entity.getRefusedTypes(),
                entity.getAcceptedPaymentMethods().stream().map(Enum::name).toList(),
                entity.getCapacityUnit(),
                cashAccepted,
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getPricingMode(),
                gridItems,
                entity.getReservedKg(),
                entity.isSurplusEligible(),
                entity.isSurplusPublished(),
                entity.getDepartureCountryCode(),
                entity.getArrivalCountryCode(),
                flagService.getFlag(entity.getDepartureCountryCode()),
                flagService.getFlag(entity.getArrivalCountryCode()),
                entity.getHandoverDeadline(),
                entity.getCurrency(),
                entity.isNegotiable(),
                availablePaymentMethods,
                reservedNetAmount != null ? reservedNetAmount : BigDecimal.ZERO,
                entity.getTripGroupId(),
                entity.getTripLegIndex(),
                entity.getTripGroupId() == null ? null
                        : counts != null
                        ? counts.tripLegs().getOrDefault(entity.getTripGroupId(), 0L).intValue()
                        : (int) announcementRepository.countByTripGroupId(entity.getTripGroupId()),
                entity.getSeriesId(),
                entity.getTimezone(),
                com.yadony.api.tracking.TripPositionService.isWindowOpen(entity,
                        java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC),
                        () -> counts != null
                                ? counts.carried().contains(entity.getId())
                                : bidRepository.existsByAnnouncementIdAndStatusIn(entity.getId(),
                                        com.yadony.api.tracking.TripPositionService.carriedStatuses())),
                entity.getMaxItemSize() == null ? null : entity.getMaxItemSize().name(),
                entity.getMaxParcelWeightKg(),
                entity.getArrivalDateMax(),
                entity.getVolumeCapacityM3(),
                entity.getAvailableVolumeM3(),
                entity.getPricePerM3(),
                pricePerM3Display(entity),
                counts != null
                        ? counts.latestDelays().get(entity.getId())
                        : TripDelays.latest(tripDelayRepository, entity.getId()),
                entity.isHidden()
        );
    }

    /**
     * Trajets publics d'un voyageur (fiche voyageur). Endpoint public : le viewer peut
     * être anonyme, auquel cas aucun masquage ne s'applique. Un viewer bloqué (ou
     * bloqueur) reçoit un 404, comme pour le profil public lui-même.
     */
    @Transactional(readOnly = true)
    public java.util.List<com.yadony.api.matching.dto.TravelerAnnouncementResponse> getTravelerAnnouncements(
            String viewerFirebaseUid, java.util.UUID travelerId) {
        blockVisibility.assertVisible(resolveViewerId(viewerFirebaseUid), travelerId);
        var pageable = org.springframework.data.domain.PageRequest.of(0, 50,
            org.springframework.data.domain.Sort.by("departureDate").ascending());
        var active = announcementRepository.findByTravelerIdAndStatus(travelerId, AnnouncementStatus.ACTIVE, pageable).getContent();
        var full   = announcementRepository.findByTravelerIdAndStatus(travelerId, AnnouncementStatus.FULL, pageable).getContent();
        // Fiche voyageur : un trajet dont la date limite de dépôt est passée n'accepte plus de
        // demande, il n'y est plus proposé (même règle que la recherche, PROD-1R).
        Instant now = Instant.now();
        return java.util.stream.Stream.concat(active.stream(), full.stream())
            .filter(a -> !a.isHandoverDeadlinePassed(now))
            // Trajet caché, ou dédié à une négociation privée sans surplus ouvert (son prix est le montant négocié) :
            // absent de la fiche voyageur publique, même règle que la recherche.
            .filter(AnnouncementEntity::isPubliclyVisible)
            .map(a -> new com.yadony.api.matching.dto.TravelerAnnouncementResponse(
                a.getId(), a.getDepartureCity(), a.getArrivalCity(),
                a.getDepartureDate(), a.getPricePerKg(), a.getAvailableKg(), a.getStatus().name(),
                a.getCurrency(), a.isNegotiable(),
                a.getPricingMode() != null ? a.getPricingMode().name() : PricingMode.KG.name(),
                a.getPricingMode() == PricingMode.MIXED
                        ? priceGridService.minAnnouncementGridDisplay(a.getId(), a.getTravelerId())
                        : null,
                a.getMaxItemSize() == null ? null : a.getMaxItemSize().name(),
                a.getMaxParcelWeightKg(),
                a.getArrivalDateMax(),
                a.getVolumeCapacityM3(),
                a.getAvailableVolumeM3(),
                com.yadony.api.common.GuestSession.travelerNetOrNull(a.getPricePerM3()),
                pricePerM3Display(a)))
            .toList();
    }

    /**
     * Ajoute la carte aux trajets ouverts d'un voyageur qui vient de finir son onboarding
     * Stripe Connect (listener {@link StripeOnboardingAnnouncementListener}).
     *
     * <p>Avant l'onboarding, la carte ne pouvait pas être choisie : {@code resolvePaymentMethods}
     * et {@code assertStripeCapability} imposaient les espèces. Ces trajets n'étaient donc pas
     * « espèces par choix », et restaient pourtant fermés à la carte une fois Stripe activé :
     * rien ne les mettait à jour, et l'écran du trajet renvoyait vers un onboarding déjà fait
     * (Sentry FLUTTER-DH, recette du 2026-10-05).
     *
     * <p>Seuls les trajets ACTIVE ou FULL dont la devise accepte la carte sont touchés. Rejoué
     * (webhook puis rafraîchissement manuel), il ne change plus rien : idempotent.
     *
     * @return le nombre de trajets mis à jour
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public int enableCardOnOpenAnnouncements(UUID travelerId) {
        UserEntity traveler = userRepository.findById(travelerId).orElse(null);
        if (traveler == null || !traveler.hasActiveStripeConnect()) {
            return 0;
        }
        int updated = 0;
        for (AnnouncementEntity announcement : announcementRepository.findActiveByTravelerId(travelerId)) {
            Set<PaymentMethod> current = announcement.getAcceptedPaymentMethods();
            // Carte décochée par le voyageur alors qu'il pouvait l'offrir (FLUTTER-FT) : un
            // nouvel onboarding (compte restreint puis rétabli) ne la lui réimpose pas.
            if (current.contains(PaymentMethod.STRIPE) || announcement.isCardDeclined()) {
                continue;
            }
            Set<PaymentMethod> withCard = EnumSet.of(PaymentMethod.STRIPE);
            withCard.addAll(current);
            Set<PaymentMethod> allowed = com.yadony.api.payments.currency.AnnouncementPaymentRails
                    .restrictToCurrency(withCard, announcement.getCurrency());
            if (!allowed.contains(PaymentMethod.STRIPE)) {
                continue;
            }
            announcement.setAcceptedPaymentMethods(allowed);
            announcementRepository.save(announcement);
            auditService.log("ANNOUNCEMENT", announcement.getId(), "ANNOUNCEMENT_CARD_ENABLED_AFTER_ONBOARDING",
                    travelerId, Map.of("acceptedPaymentMethods", allowed.stream().map(Enum::name).sorted().toList()));
            updated++;
        }
        if (updated > 0) {
            log.info("Stripe onboarding complete for user {} — card enabled on {} open announcements",
                    travelerId, updated);
        }
        return updated;
    }

    @EventListener
    @Transactional
    public void onUserProStatusChanged(UserProStatusChangedEvent event) {
        int updated = announcementRepository.updateTravelerProStatus(event.userId(), event.isPro());
        log.info("PRO status change for user {} (isPro={}) — {} open announcements updated",
                event.userId(), event.isPro(), updated);
    }

    /**
     * Répercute le badge GP Pro d'un voyageur sur ses annonces ouvertes. Écouteur synchrone
     * (comme {@link #onUserProStatusChanged}) : la mise à jour rejoint la transaction de
     * l'émetteur (admin, suppression de compte) et le cache de recherche est vidé juste après.
     * Idempotent : l'événement peut arriver deux fois, la seconde mise à jour ne change rien.
     */
    @EventListener
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public void onGpProStatusChanged(GpProStatusChangedEvent event) {
        int updated = announcementRepository.updateTravelerGpProStatus(event.userId(), event.gpPro());
        log.info("GP Pro status change for user {} (gpPro={}) — {} open announcements updated",
                event.userId(), event.gpPro(), updated);
    }

    /**
     * Un voyageur vient de déclarer ou de changer son statut légal : la pastille est servie avec
     * les résultats de recherche, que le cache {@code announcements-search} garde 5 minutes. Sans
     * cette éviction, les expéditeurs verraient l'ancien statut. L'éviction a lieu APRÈS le commit
     * (hors transaction, tout de suite) : évincée avant, une recherche lancée avant le commit
     * remettrait l'ancien statut en cache pour 5 minutes. Le profil du voyageur est relu en base à
     * chaque affichage, rien d'autre à mettre à jour.
     */
    @org.springframework.transaction.event.TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @CacheEvict(value = "announcements-search", allEntries = true)
    public void onTravelerStatusChanged(com.yadony.api.travelerstatus.events.TravelerStatusChangedEvent event) {
        log.info("Traveler status change for user {} (status={}) — announcements search cache evicted",
                event.userId(), event.status());
    }

    private Set<PaymentMethod> resolvePaymentMethods(Set<PaymentMethod> requested, UserEntity traveler,
                                                     String currency) {
        // Moyens retirés : refus explicite, comme BidService et PackageRequestService, plutôt
        // qu'un filtrage silencieux qui laissait croire au client que le choix était pris.
        if (requested != null
                && (requested.contains(PaymentMethod.WAVE) || requested.contains(PaymentMethod.ORANGE_MONEY))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-payment-retired", "problem.mobile-money-payment-retired");
        }
        // Liste explicitement vide : au moins un moyen de paiement doit rester actif
        // (FLUTTER-FT, la carte devient décochable). Absente (null) = défaut historique.
        if (requested != null && requested.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-required", "problem.payment-method-required");
        }
        Set<PaymentMethod> chosen;
        if (requested == null) {
            // Défaut aligné sur la capacité réelle : jamais STRIPE pour un
            // voyageur sans onboarding complet (le trajet serait invendable).
            chosen = traveler.hasActiveStripeConnect()
                    ? EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH)
                    : EnumSet.of(PaymentMethod.CASH);
        } else {
            // La vérification de la capacité de paiement de la commission (wallet ou carte)
            // est reportée à l'acceptation du bid (CashCommissionService.acceptCashBid).
            // Un voyageur peut offrir le cash dès lors qu'il a un compte Yadony,
            // même sans carte de commission enregistrée (le wallet prend en charge).
            chosen = EnumSet.copyOf(requested);
        }
        // La devise borne les rails (pas de carte en zone CFA, pas de mobile money ailleurs) :
        // une annonce n'enregistre jamais un moyen qu'elle ne pourra pas honorer. Recette du
        // 2026-09-09 : une annonce XOF acceptait la carte, et le séquestre Stripe partait en
        // euros pour un montant en francs CFA.
        return com.yadony.api.payments.currency.AnnouncementPaymentRails.restrictToCurrency(chosen, currency);
    }

    /**
     * Refus explicite de la carte (FLUTTER-FT) : le voyageur pouvait l'offrir (Stripe Connect
     * actif, devise qui l'autorise) et l'a décochée. Une liste absente n'est jamais un refus.
     */
    static boolean declinesCard(Set<PaymentMethod> requested, UserEntity traveler, String currency) {
        return requested != null
                && !requested.contains(PaymentMethod.STRIPE)
                && traveler.hasActiveStripeConnect()
                && com.yadony.api.payments.currency.CurrencyPaymentRails.allowsCode(currency, PaymentMethod.STRIPE);
    }

    /**
     * Refuse un trajet publié avec un départ ou une date limite de dépôt déjà passés.
     * Le contrôle de date seule laissait passer un départ du jour à une heure écoulée :
     * le trajet passait COMPLETED quelques secondes après sa publication et l'expéditeur
     * alerté restait bloqué au paiement (409 announcement-not-active, FLUTTER-NR).
     *
     * <p>Le départ (date + heure) est une heure murale du fuseau du trajet ; la date limite
     * de dépôt est stockée en UTC (YADONY-FLUTTER-PROD-1R : la lire dans le fuseau de Paris
     * refusait à tort une limite dans moins de deux heures).
     */
    static void assertNotAlreadyDeparted(LocalDate departureDate,
                                         LocalTime departureTime,
                                         LocalDateTime utcHandoverDeadline,
                                         ZoneId zone,
                                         Instant now) {
        if (departureDate != null && departureTime != null
                && !departureDate.atTime(departureTime).atZone(zone).toInstant().isAfter(now)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "departure-time-passed", "problem.departure-time-passed");
        }
        if (utcHandoverDeadline != null
                && !HandoverDeadlineRules.deadlineInstant(utcHandoverDeadline).isAfter(now)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "handover-deadline-in-past", "problem.handover-deadline-in-past");
        }
    }

    /**
     * Valide la date limite de dépôt saisie à la création/édition d'un trajet.
     * Règles : non nulle et <= départ (date+heure si présente, sinon fin du
     * jour de départ — on ne remet pas un colis après le départ du voyageur).
     * Il n'y a plus de borne basse : le trajet accepte les colis dès sa
     * publication, et jusqu'à cette date limite.
     *
     * <p>La date limite est en UTC, le départ en heure murale du fuseau {@code timezone} du
     * trajet : le départ est ramené en UTC avant la comparaison (YADONY-FLUTTER-PROD-1R).
     * Comparer les deux valeurs brutes décalait la borne du décalage horaire (Toronto :
     * une limite légitime à 20:00 locale, 00:00 UTC le lendemain, était refusée).
     */
    static void validateHandoverDeadline(LocalDateTime utcDeadline,
                                          LocalDate departureDate,
                                          LocalTime departureTime,
                                          String timezone) {
        if (utcDeadline == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "handover-deadline-required", "problem.handover-deadline-required");
        }
        LocalDateTime localBound = departureTime != null
                ? departureDate.atTime(departureTime)
                : departureDate.atTime(LocalTime.MAX);
        LocalDateTime departureBound = localBound.atZone(TripTimezones.zoneOf(timezone))
                .withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime deadline = utcDeadline;
        if (deadline.isAfter(departureBound)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "handover-after-departure", "problem.handover-after-departure");
        }
    }
}
