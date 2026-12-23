package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingDeparturesResponse;
import com.yadony.api.matching.dto.ShoppingShopDelay;
import com.yadony.api.matching.dto.ShoppingTripsResponse;
import com.yadony.api.matching.dto.TripSearchPageResponse;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Trajets compatibles avec une commande en ligne ({@code GET /announcements/shopping-trips}, lot 3 shopping) : ceux
 * sur lesquels la proposition de l'expéditeur réussira, et seulement eux.
 *
 * <p>La date de livraison chez le voyageur vient du port {@link ShoppingGate} (fenêtre des boutiques, fin du délai
 * retenue pour toutes, lot 4) ; le premier départ accepté est cette date + la marge de la création
 * ({@link ShoppingGate#minDaysBeforeDeparture()}) : un trajet qui part avant n'est jamais listé. Filtres : ouvert dans
 * la recherche (réservable, visible, remise non close, pas encore parti), avion, sans magasin de départ, places
 * restantes, parti du pays de livraison de la boutique la plus lente, arrivé dans le pays demandé (sinon le pays par
 * défaut du lecteur, voir {@link #defaultArrivalCountry}) et la ville demandée, payable par carte ou mobile money, ni
 * bloqué ni le sien. {@code tripId} réduit la recherche à ce trajet : l'app s'en sert pour revérifier le voyageur choisi
 * sur l'accueil Shopping au moment de réserver.
 *
 * <p>{@link #departures} part dans l'autre sens ({@code GET /announcements/shopping-departures}, Shopping en 3 étapes) :
 * les mêmes trajets d'abord, puis le dernier jour pour commander dans chaque boutique.
 *
 * <p>Espèces seules (lot 4, espèces à la livraison) : listées seulement si l'app le demande ({@code includeCash}, la
 * nouvelle app qui sait les proposer) ET si l'interrupteur {@link ShoppingGate#cashAllowed()} l'autorise, et jamais vers
 * un magasin d'arrivée (la proposition y serait refusée, 422 {@code shopping-cash-not-allowed}). Sans {@code includeCash}
 * (app 1190 et avant), la liste reste celle du lot 3 : un trajet espèces seules n'y figure pas.
 */
@Service
public class ShoppingTripSearch {

    /** Boutiques d'une même commande : au plus. */
    static final int MAX_MERCHANTS = 10;
    /** Taille de page maximale. */
    static final int MAX_PAGE_SIZE = 50;
    /**
     * Numéro de page maximal (le premier vaut 0) : au-delà, ramené ici. Un numéro énorme ferait un décalage SQL au-delà
     * d'{@code Integer.MAX_VALUE}, que Spring Data refuse (500). 10 000 pages de 50 trajets suffisent largement.
     */
    static final int MAX_PAGE = 10_000;
    /** Date de livraison choisie : au plus aujourd'hui + ce nombre de jours. */
    static final int MAX_DELIVERY_DAYS = 365;
    /**
     * Demandes vivantes du lecteur : un trajet qui en porte une est écarté, une nouvelle demande y serait refusée en 409
     * {@code already-bid} ({@code BidService.assertCanBidOn}, mêmes statuts, à faire évoluer ensemble). S'y ajoute
     * {@code AWAITING_PAYMENT} payée par mobile money ({@code BidService.abandonUnpaidCardBid} la refuse aussi) ; une
     * demande carte {@code AWAITING_PAYMENT} n'écarte pas le trajet : la nouvelle demande l'abandonne et la remplace, sauf
     * une commande en ligne dont le voyageur a accepté le prix (409 {@code shopping-agreement-pending}, écartée).
     */
    static final List<BidStatus> LIVE_BID_STATUSES = List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
            BidStatus.ACCEPTED, BidStatus.NEGOTIATING);

    /** Les voyageurs qui ont dit recevoir des achats d'abord : ils répondent plus vite, et sans rien ressaisir. */
    private static final Sort RECEIVERS_THEN_NEAREST = Sort.by(Sort.Direction.DESC, "shoppingEnabled")
            .and(Sort.by(Sort.Direction.ASC, "departureDate"))
            .and(Sort.by(Sort.Direction.ASC, "pricePerKgEur"))
            .and(Sort.by(Sort.Direction.ASC, "id"));

    private final ShoppingGate shoppingGate;
    private final AnnouncementRepository announcementRepository;
    private final AnnouncementService announcementService;
    private final UserRepository userRepository;
    private Clock clock = Clock.systemUTC();

    public ShoppingTripSearch(ShoppingGate shoppingGate, AnnouncementRepository announcementRepository,
                              AnnouncementService announcementService, UserRepository userRepository) {
        this.shoppingGate = shoppingGate;
        this.announcementRepository = announcementRepository;
        this.announcementService = announcementService;
        this.userRepository = userRepository;
    }

    /** Horloge des tests ({@code today} figé). */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Lecteur identifié par son compte Firebase : son id et son pays (destination par défaut). Drapeau d'abord (404
     * {@code feature-disabled}, aussi pour un compte hors du drapeau PostHog quand le filtre des comptes est allumé),
     * puis lecteur : un compte introuvable en base répond 401, jamais une recherche aux filtres du lecteur coupés
     * (blocages, demandes en cours, ses propres trajets).
     */
    @Transactional(readOnly = true)
    public ShoppingTripsResponse search(String viewerFirebaseUid, List<String> merchantCodes, LocalDate deliveryDate,
                                        Arrival arrival, UUID tripId, int page, int size, boolean includeCash) {
        UserEntity viewer = requireViewer(viewerFirebaseUid);
        return search(viewer.getId(), viewer.getCountry(), viewer.getIntentDestinationCountry(), merchantCodes,
                deliveryDate, arrival, tripId, PageRequest.of(boundedPage(page), boundedSize(size)), includeCash);
    }

    /**
     * Destination demandée par l'app, chaque champ facultatif : pays (ISO alpha-2) et ville. Une ville sans pays suffit :
     * le pays par défaut du lecteur ne s'y ajoute pas.
     */
    public record Arrival(String country, String city) {
    }

    /**
     * Prochains départs vers une ville ({@code GET /announcements/shopping-departures}), avec le dernier jour pour
     * commander dans chaque boutique ({@link ShoppingDepartures}). Mêmes gardes et mêmes trajets que {@link #search} ; un
     * trajet sans aucune boutique à temps n'est pas renvoyé.
     */
    @Transactional(readOnly = true)
    public ShoppingDeparturesResponse departures(String viewerFirebaseUid, Arrival arrival, int page, int size,
                                                 boolean includeCash) {
        UserEntity viewer = requireViewer(viewerFirebaseUid);
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        int margin = shoppingGate.minDaysBeforeDeparture();
        List<ShoppingShopDelay> shops = shoppingGate.shopDelays();
        Specification<AnnouncementEntity> someShopOnTime = ShoppingDepartures.fastestByCountry(shops).entrySet().stream()
                .map(fastest -> AnnouncementSpecification.hasDepartureCountry(fastest.getKey())
                        .and(AnnouncementSpecification.departureDateFrom(
                                today.plusDays((long) margin + fastest.getValue()))))
                .reduce(Specification::or)
                .orElseThrow();
        String country = arrivalCountry(arrival, ShoppingGate.DEFAULT_DEPARTURE_COUNTRY, viewer.getCountry(),
                viewer.getIntentDestinationCountry());
        Page<AnnouncementEntity> trips = announcementRepository.findAll(
                openTo(viewer.getId(), today, country, arrival.city(), includeCash).and(someShopOnTime),
                PageRequest.of(boundedPage(page), boundedSize(size), RECEIVERS_THEN_NEAREST));
        Map<UUID, AnnouncementEntity> byId = new HashMap<>();
        trips.forEach(trip -> byId.put(trip.getId(), trip));
        List<ShoppingDeparturesResponse.Departure> departures = announcementService
                .searchCardsWithoutAddresses(trips.getContent(), viewer.getId()).stream()
                .map(card -> {
                    AnnouncementEntity trip = byId.get(card.id());
                    ShoppingDepartures.Deadlines deadlines = ShoppingDepartures.deadlines(shops,
                            trip.getDepartureCountryCode(), card.departureDate(), margin, today);
                    return new ShoppingDeparturesResponse.Departure(card, deadlines.onTime(), deadlines.late(),
                            trip.isShoppingEnabled(), trip.isShoppingEnabled() ? trip.getShoppingMaxKg() : null);
                })
                .toList();
        return new ShoppingDeparturesResponse(departures, trips.getNumber(), trips.hasNext());
    }

    private UserEntity requireViewer(String viewerFirebaseUid) {
        shoppingGate.requireEnabledFor(viewerFirebaseUid);
        UserEntity viewer = viewerFirebaseUid == null ? null
                : userRepository.findByFirebaseUid(viewerFirebaseUid).orElse(null);
        if (viewer == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                    "problem.auth.token-required");
        }
        return viewer;
    }

    /**
     * Recherche pour un lecteur connu ; page bornée (numéro de 0 à {@link #MAX_PAGE}, taille 1 à
     * {@link #MAX_PAGE_SIZE}), jamais d'erreur pour une page hors bornes.
     */
    @Transactional(readOnly = true)
    ShoppingTripsResponse search(UUID viewerId, String viewerCountry, String viewerIntentDestination,
                                 List<String> merchantCodes, LocalDate requested, Arrival arrival, UUID tripId,
                                 Pageable pageable, boolean includeCash) {
        shoppingGate.requireEnabled();
        List<String> codes = merchantCodes == null ? List.of() : merchantCodes;
        if (codes.size() > MAX_MERCHANTS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-request",
                    "problem.shopping-too-many-merchants", MAX_MERCHANTS);
        }
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        // Date lointaine refusée avant tout calcul (une date géante ferait déborder date + marge en 500).
        if (requested != null && requested.isAfter(today.plusDays(MAX_DELIVERY_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-far",
                    "problem.shopping-delivery-too-far", MAX_DELIVERY_DAYS);
        }
        ShoppingDeliveryWindow window = shoppingGate.deliveryWindow(codes, today);
        LocalDate date = shoppingGate.checkDeliveryDate(window, requested);
        LocalDate earliestDeparture = date.plusDays(shoppingGate.minDaysBeforeDeparture());
        String country = arrivalCountry(arrival, window.deliveryCountry(), viewerCountry, viewerIntentDestination);

        Specification<AnnouncementEntity> spec = openTo(viewerId, today, country, arrival.city(), includeCash)
                .and(AnnouncementSpecification.hasDepartureCountry(window.deliveryCountry()))
                .and(AnnouncementSpecification.departureDateFrom(earliestDeparture));
        if (tripId != null) {
            spec = spec.and(AnnouncementSpecification.idIn(List.of(tripId)));
        }
        Page<AnnouncementEntity> trips = announcementRepository.findAll(spec, PageRequest.of(
                boundedPage(pageable.getPageNumber()), boundedSize(pageable.getPageSize()), RECEIVERS_THEN_NEAREST));
        List<AnnouncementSearchResponse> cards =
                announcementService.searchCardsWithoutAddresses(trips.getContent(), viewerId);
        return new ShoppingTripsResponse(date, window.min(), window.max(), earliestDeparture, window.slow(),
                TripSearchPageResponse.from(new PageImpl<>(cards, trips.getPageable(), trips.getTotalElements())),
                trips.stream().filter(AnnouncementEntity::isShoppingEnabled)
                        .map(trip -> new ShoppingTripsResponse.Option(trip.getId(), trip.getShoppingMaxKg()))
                        .toList());
    }

    /**
     * Trajets ouverts à une commande en ligne de {@code viewerId}, avant toute date de boutique : la seule liste de
     * règles, partagée par {@link #search} et {@link #departures}.
     */
    private Specification<AnnouncementEntity> openTo(UUID viewerId, LocalDate today, String arrivalCountry,
                                                     String arrivalCity, boolean includeCash) {
        Specification<AnnouncementEntity> spec = AnnouncementSpecification
                .openInSearch(today, LocalDateTime.now(clock.withZone(ZoneOffset.UTC)))
                .and(AnnouncementSpecification.hasTransportMode(TransportMode.PLANE))
                .and(AnnouncementSpecification.withoutDepartureStore())
                .and(AnnouncementSpecification.hasKgLeft())
                .and(AnnouncementSpecification.hasArrivalCountry(arrivalCountry))
                .and(payable(includeCash && shoppingGate.cashAllowed()))
                .and(AnnouncementSpecification.notBlockedBy(viewerId))
                .and(AnnouncementSpecification.notTraveledBy(viewerId))
                .and(AnnouncementSpecification.noBidFrom(viewerId, LIVE_BID_STATUSES))
                .and(AnnouncementSpecification.noBidFrom(viewerId, BidStatus.AWAITING_PAYMENT,
                        PaymentMethod.MOBILE_MONEY))
                .and(AnnouncementSpecification.noAgreedShoppingBidFrom(viewerId));
        if (shoppingGate.tripOptionRequired()) {
            spec = spec.and(AnnouncementSpecification.receivesShopping());
        }
        return blankToNull(arrivalCity) == null ? spec
                : spec.and(AnnouncementSpecification.hasArrivalCity(arrivalCity.strip()));
    }

    /** Pays demandé ; à défaut celui du lecteur ({@link #defaultArrivalCountry}), sauf si une ville est donnée. */
    private static String arrivalCountry(Arrival arrival, String departureCountry, String residenceCountry,
                                         String intentDestination) {
        if (blankToNull(arrival.country()) != null || blankToNull(arrival.city()) != null) {
            return arrival.country();
        }
        return defaultArrivalCountry(departureCountry, residenceCountry, intentDestination);
    }

    private static int boundedPage(int page) {
        return Math.min(Math.max(page, 0), MAX_PAGE);
    }

    private static int boundedSize(int size) {
        return Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    }

    /**
     * Moyens de paiement sur lesquels la proposition réussira : carte ou mobile money offerts ; avec {@code withCash},
     * aussi les espèces, hors trajet avec magasin d'arrivée (même règle que {@code ShoppingGate#validateCreation}).
     */
    private static Specification<AnnouncementEntity> payable(boolean withCash) {
        Specification<AnnouncementEntity> online = AnnouncementSpecification.offersAnyPaymentMethod(
                EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.MOBILE_MONEY));
        if (!withCash) {
            return online;
        }
        return online.or(AnnouncementSpecification.offersAnyPaymentMethod(EnumSet.of(PaymentMethod.CASH))
                .and(AnnouncementSpecification.withoutArrivalStore()));
    }

    /**
     * Pays d'arrivée quand l'app n'en donne pas : le pays de résidence, sauf s'il est le pays de départ (un expéditeur
     * de la diaspora vit en France, d'où partent les trajets : filtrer FR → FR viderait la liste) ; sinon la destination
     * déclarée à l'inscription ({@code intentDestinationCountry}), sous la même condition ; sinon aucun filtre.
     */
    static String defaultArrivalCountry(String departureCountry, String residenceCountry, String intentDestination) {
        for (String candidate : new String[] {residenceCountry, intentDestination}) {
            String country = blankToNull(candidate);
            if (country != null && !country.strip().equalsIgnoreCase(departureCountry)) {
                return country;
            }
        }
        return null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
