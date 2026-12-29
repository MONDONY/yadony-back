package com.yadony.api.matching;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.PageResponse;
import com.yadony.api.matching.dto.AnnouncementDetailResponse;
import com.yadony.api.matching.dto.AnnouncementRequest;
import com.yadony.api.matching.dto.AnnouncementResponse;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.ArrivalInstructionsRequest;
import com.yadony.api.matching.dto.IncreaseCapacityRequest;
import com.yadony.api.matching.dto.MarkArrivedRequest;
import com.yadony.api.matching.events.TripSearchPerformedEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.yadony.api.tracking.SampleSource;
import com.yadony.api.tracking.TripPositionService;
import com.yadony.api.tracking.dto.PositionRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import com.yadony.api.matching.dto.TripLegsResponse;
import com.yadony.api.matching.dto.TripRequest;
import com.yadony.api.matching.dto.TripResponse;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.yadony.api.matching.dto.CorridorDto;
import com.yadony.api.matching.dto.ShoppingDeparturesResponse;
import com.yadony.api.matching.dto.ShoppingTripsResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/announcements")
public class AnnouncementController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AnnouncementController.class);

    private final AnnouncementService announcementService;
    private final TripGroupService tripGroupService;
    private final TripSeriesService tripSeriesService;
    private final TripPositionService tripPositionService;
    private final ApplicationEventPublisher eventPublisher;
    private final TripCreationIdempotency tripCreationIdempotency;
    private final ShoppingTripSearch shoppingTripSearch;

    public AnnouncementController(AnnouncementService announcementService,
                                  TripGroupService tripGroupService,
                                  TripSeriesService tripSeriesService,
                                  TripPositionService tripPositionService,
                                  ApplicationEventPublisher eventPublisher,
                                  TripCreationIdempotency tripCreationIdempotency,
                                  ShoppingTripSearch shoppingTripSearch) {
        this.announcementService = announcementService;
        this.tripGroupService = tripGroupService;
        this.tripSeriesService = tripSeriesService;
        this.tripPositionService = tripPositionService;
        this.eventPublisher = eventPublisher;
        this.tripCreationIdempotency = tripCreationIdempotency;
        this.shoppingTripSearch = shoppingTripSearch;
    }

    @GetMapping
    public ResponseEntity<com.yadony.api.matching.dto.TripSearchPageResponse<AnnouncementSearchResponse>> searchAnnouncements(
            @RequestParam(required = false) String departureCity,
            @RequestParam(required = false) String arrivalCity,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate departureDateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate departureDateTo,
            @RequestParam(required = false) BigDecimal minAvailableKg,
            @RequestParam(required = false) BigDecimal maxAvailableKg,
            @RequestParam(required = false) BigDecimal maxPricePerKg,
            @RequestParam(required = false) BigDecimal minRating,
            @RequestParam(required = false) Boolean gpProOnly,
            // Alias déprécié de gpProOnly (anciennes versions de l'app).
            @Deprecated @RequestParam(required = false) Boolean kiloProOnly,
            @RequestParam(required = false) Boolean weekendOnly,
            @RequestParam(required = false) Boolean urgent,
            @RequestParam(required = false) String transportMode,
            @RequestParam(required = false) Boolean kycVerifiedOnly,
            @RequestParam(required = false) String contentType,
            // FLUTTER-GD : 0 = direct uniquement, 1 = au plus une escale, absent = peu importe.
            @RequestParam(required = false) Integer maxStops,
            // FLUTTER-G0 : moyens de paiement acceptés (STRIPE ou CARD, CASH, MOBILE_MONEY),
            // répétés ou séparés par des virgules. Garde les trajets qui en offrent au moins un.
            @RequestParam(required = false) List<String> paymentMethods,
            // FLUTTER-JH : ajoute les trajets complets à venir, après les réservables.
            // Absent (ancienne app, compteur « N trajets ») : réservables seuls.
            @RequestParam(defaultValue = "false") boolean includeFull,
            // Route : taille minimale que le trajet doit accepter (S, M, L, XL). Strict : un trajet
            // sans taille max n'apparaît pas. Valeur inconnue : ignorée.
            @RequestParam(required = false) String minItemSize,
            // « Passe par » : trajets des voyages qui s'arrêtent dans cette ville. Vide : ignoré.
            @RequestParam(required = false) String viaCity,
            // Bateau : volume restant minimal (m³), prix au m³ maximal (devise du lecteur) et arrivée
            // estimée au plus tard (fin de fourchette). Stricts : un trajet au kilo n'y passe pas.
            @RequestParam(required = false) BigDecimal minVolumeM3,
            @RequestParam(required = false) BigDecimal maxPricePerM3,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate arrivalBefore,
            @RequestParam(required = false) Double userLat,
            @RequestParam(required = false) Double userLng,
            @RequestParam(required = false) Double radiusKm,
            // Pays de départ et d'arrivée (ISO alpha-2, casse ignorée) ; absent ou vide = aucun filtre.
            @RequestParam(required = false) String departureCountry,
            @RequestParam(required = false) String arrivalCountry,
            // score (défaut) : classement interne ; date, price : tri manuel dans chaque bloc.
            @RequestParam(defaultValue = "score") String sortBy,
            @RequestParam(defaultValue = "asc") String sortDir,
            // false : simple lecture d'une route (accueil), rien n'est retenu comme recherche.
            @RequestParam(defaultValue = "true") boolean recordSearch,
            Pageable pageable
    ) {
        // null (et non false) quand aucun filtre : même valeur, donc même clé de cache,
        // que les appels internes qui ne passent pas le paramètre.
        Boolean gp = Boolean.TRUE.equals(gpProOnly) || Boolean.TRUE.equals(kiloProOnly) ? Boolean.TRUE : null;
        String firebaseUid = currentFirebaseUidOrNull();
        Page<AnnouncementSearchResponse> page = announcementService.searchAnnouncements(
                departureCity, arrivalCity, departureDateFrom, departureDateTo,
                minAvailableKg, maxAvailableKg, maxPricePerKg, minRating, gp, weekendOnly,
                transportMode, kycVerifiedOnly, contentType,
                userLat, userLng, radiusKm,
                sortBy, sortDir, pageable, firebaseUid, urgent,
                new AnnouncementSearchExtras(maxStops, PaymentMethodFilter.parse(paymentMethods), includeFull,
                        false, ItemSize.parseOrNull(minItemSize), viaCity,
                        minVolumeM3, maxPricePerM3, arrivalBefore, departureCountry, arrivalCountry));
        // La page vient peut-être du cache (5 min) : l'état des j'aime est relu à chaque requête.
        var response = com.yadony.api.matching.dto.TripSearchPageResponse.from(
                announcementService.withFreshLikes(page, firebaseUid));
        if (recordSearch) {
            publishSearch(firebaseUid, departureCity, arrivalCity, departureDateFrom, departureDateTo, pageable,
                    response.bookableElements() != null ? response.bookableElements() : response.totalElements());
        }
        return ResponseEntity.ok(response);
    }

    /**
     * Trajets compatibles avec une commande en ligne (lot 3 shopping) : boutiques de la commande ({@code merchantCodes},
     * 0 à 10, aucune = « Autre site »), date de livraison choisie (facultative, fin de fourchette par défaut), pays
     * d'arrivée (facultatif, pays du profil par défaut), ville d'arrivée et trajet précis ({@code arrivalCity},
     * {@code tripId}, facultatifs : revérifier le voyageur choisi), trajets en espèces seules ({@code includeCash}, lot 4 : vrai
     * pour l'app qui sait proposer les espèces à la livraison ; absent = liste du lot 3). Authentifié (règle finale de
     * la sécurité, invités exclus) ; 404 {@code feature-disabled} drapeau éteint ; 422 {@code shopping-delivery-fixed}
     * (date antérieure à la fin du délai, lot 4) ou {@code invalid-request} (plus de 10 boutiques). Voir
     * {@link ShoppingTripSearch}.
     */
    @GetMapping("/shopping-trips")
    public ResponseEntity<ShoppingTripsResponse> searchShoppingTrips(
            @RequestParam(required = false) List<String> merchantCodes,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate deliveryDate,
            @RequestParam(required = false) String arrivalCountry,
            @RequestParam(required = false) String arrivalCity,
            @RequestParam(required = false) UUID tripId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "false") boolean includeCash) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(shoppingTripSearch.search(firebaseUid, merchantCodes, deliveryDate,
                new ShoppingTripSearch.Arrival(arrivalCountry, arrivalCity), tripId, page, size, includeCash));
    }

    /**
     * Prochains départs vers une ville (Shopping en 3 étapes, lot 2), avec le dernier jour pour commander dans chaque
     * boutique : l'accueil Shopping fait choisir le voyageur avant la boutique. Mêmes trajets et mêmes gardes que
     * {@code /shopping-trips} (404 {@code feature-disabled}, 401 sans compte) ; un trajet sans aucune boutique à temps
     * n'est pas renvoyé. Voir {@link ShoppingTripSearch#departures}.
     */
    @GetMapping("/shopping-departures")
    public ResponseEntity<ShoppingDeparturesResponse> searchShoppingDepartures(
            @RequestParam(required = false) String arrivalCountry,
            @RequestParam(required = false) String arrivalCity,
            @RequestParam(defaultValue = "false") boolean includeCash,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ResponseEntity.ok(shoppingTripSearch.departures(requireFirebaseUid(),
                new ShoppingTripSearch.Arrival(arrivalCountry, arrivalCity), page, size, includeCash));
    }

    /**
     * Retient la recherche d'un utilisateur connecté pour lui suggérer plus tard un trajet
     * (package {@code alerts}). Seulement la première page d'une vraie liste sur un corridor
     * complet : l'app appelle aussi cet endpoint avec {@code size=1} pour de simples compteurs,
     * qui ne sont pas des recherches. Pas appelée avec {@code recordSearch=false} (l'app lit
     * d'elle-même les départs d'une route). Ne fait jamais échouer la recherche.
     */
    private void publishSearch(String firebaseUid, String departureCity, String arrivalCity,
                               LocalDate dateFrom, LocalDate dateTo, Pageable pageable, long bookable) {
        if (firebaseUid == null || departureCity == null || departureCity.isBlank()
                || arrivalCity == null || arrivalCity.isBlank()) {
            return;
        }
        if (pageable.isPaged() && (pageable.getPageNumber() != 0 || pageable.getPageSize() <= 1)) {
            return;
        }
        try {
            eventPublisher.publishEvent(new TripSearchPerformedEvent(firebaseUid,
                    departureCity.trim(), arrivalCity.trim(), dateFrom, dateTo, bookable));
        } catch (RuntimeException e) {
            log.warn("Recherche non retenue pour les suggestions : {}", e.getClass().getSimpleName());
        }
    }

    /**
     * En-tête facultatif {@code Idempotency-Key} (8 à 64 caractères {@code [A-Za-z0-9_-]}) : la même clé
     * renvoyée par le même compte rend le trajet déjà créé (201 + {@code Idempotent-Replayed: true}) au lieu
     * d'en créer un second. Voir {@link TripCreationIdempotency}.
     */
    @PostMapping
    public ResponseEntity<AnnouncementResponse> createAnnouncement(
            @RequestHeader(value = TripCreationIdempotency.KEY_HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody AnnouncementRequest request) {
        String firebaseUid = requireFirebaseUid();
        return created(tripCreationIdempotency.createAnnouncement(firebaseUid, request, idempotencyKey));
    }

    /**
     * Voyage à plusieurs étapes (FLUTTER-4D) : publie 2 à 5 annonces chaînées en une seule
     * transaction. Un trajet simple continue de passer par {@code POST /announcements}.
     * Même en-tête {@code Idempotency-Key} que la création d'un trajet direct, porté par la première étape.
     */
    @PostMapping("/trips")
    public ResponseEntity<TripResponse> createTrip(
            @RequestHeader(value = TripCreationIdempotency.KEY_HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody TripRequest request) {
        String firebaseUid = requireFirebaseUid();
        return created(tripCreationIdempotency.createTrip(firebaseUid, request, idempotencyKey));
    }

    private static <T> ResponseEntity<T> created(TripCreationIdempotency.Outcome<T> outcome) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (outcome.replayed()) {
            response.header(TripCreationIdempotency.REPLAYED_HEADER, "true");
        }
        return response.body(outcome.body());
    }

    /**
     * Trajet récurrent par dates précises : répète ce trajet direct à d'autres dates, en
     * brouillons ou publiés. Une date refusée n'empêche pas les autres (détail par date).
     */
    @PostMapping("/{id}/series")
    public ResponseEntity<com.yadony.api.matching.dto.TripSeriesResponse> createSeries(
            @PathVariable UUID id,
            @Valid @RequestBody com.yadony.api.matching.dto.TripSeriesRequest request) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(tripSeriesService.createSeries(firebaseUid, id, request));
    }

    /** Étapes du voyage d'une annonce ; liste vide pour un trajet isolé (FLUTTER-4D). */
    @GetMapping("/{id}/trip-legs")
    public ResponseEntity<TripLegsResponse> getTripLegs(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(tripGroupService.getTripLegs(id, firebaseUid));
    }

    @GetMapping("/my/corridors")
    public ResponseEntity<List<CorridorDto>> getMyCorridors() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.getMyCorridors(firebaseUid));
    }

    @GetMapping("/my")
    public ResponseEntity<PageResponse<AnnouncementResponse>> getMyAnnouncements(
            @RequestParam(required = false) AnnouncementStatus status,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(required = false) String departure,
            @RequestParam(required = false) String arrival,
            Pageable pageable) {
        String firebaseUid = requireFirebaseUid();
        // « En cours » dès l'ouverture de l'écran, sans attendre le scheduler horaire. Dans sa
        // propre transaction : une transition ratée ne doit pas empêcher d'afficher la liste.
        try {
            announcementService.triggerInProgressTransitionsForTraveler(firebaseUid);
        } catch (RuntimeException e) {
            log.warn("Transition « En cours » à l'ouverture de Mes trajets impossible : {}", e.toString());
        }
        Page<AnnouncementResponse> page = announcementService.getMyAnnouncements(
                firebaseUid, status, q, date, dateFrom, dateTo, departure, arrival, pageable);
        return ResponseEntity.ok(PageResponse.from(page));
    }

    @GetMapping("/{id}")
    public ResponseEntity<AnnouncementDetailResponse> getAnnouncementDetail(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.getAnnouncementDetail(id, firebaseUid));
    }

    @PutMapping("/{id}")
    public ResponseEntity<AnnouncementDetailResponse> updateAnnouncement(
            @PathVariable UUID id,
            @Valid @RequestBody AnnouncementRequest request
    ) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.updateAnnouncement(id, firebaseUid, request));
    }

    @PostMapping("/{id}/publish")
    public ResponseEntity<AnnouncementDetailResponse> publishAnnouncement(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.publishAnnouncement(id, firebaseUid));
    }

    @PostMapping("/{id}/unpublish")
    public ResponseEntity<AnnouncementDetailResponse> unpublishAnnouncement(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.unpublishAnnouncement(id, firebaseUid));
    }

    /** Cache le trajet (recherche et listes publiques) sans changer son statut ni toucher aux colis. */
    @PostMapping("/{id}/hide")
    public ResponseEntity<AnnouncementDetailResponse> hideAnnouncement(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.hideAnnouncement(id, firebaseUid));
    }

    /** Augmente la capacité totale du trajet (kilos) pour pouvoir accepter une demande plus lourde que les kilos restants. */
    @PostMapping("/{id}/capacity")
    public ResponseEntity<AnnouncementDetailResponse> increaseCapacity(
            @PathVariable UUID id, @Valid @RequestBody IncreaseCapacityRequest request) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.increaseCapacity(id, firebaseUid, request.totalKg()));
    }

    /** Réaffiche un trajet caché. */
    @PostMapping("/{id}/show")
    public ResponseEntity<AnnouncementDetailResponse> showAnnouncement(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(announcementService.showAnnouncement(id, firebaseUid));
    }

    @PostMapping("/{id}/mark-arrived")
    public ResponseEntity<AnnouncementDetailResponse> markArrived(
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) MarkArrivedRequest request) {
        String firebaseUid = requireFirebaseUid();
        String instructions = request != null ? request.arrivalInstructions() : null;
        AnnouncementDetailResponse response = announcementService.markArrived(id, firebaseUid, instructions);
        PositionRequest position = request != null ? request.position() : null;
        if (position != null) {
            // L'arrivée est déjà enregistrée : la position floue ne doit jamais la faire échouer.
            try {
                tripPositionService.recordForFirebaseUid(
                        id, firebaseUid, position.lat(), position.lon(), SampleSource.ARRIVEE);
            } catch (RuntimeException e) {
                log.warn("Position d'arrivée non enregistrée ({})", e.getClass().getSimpleName());
            }
        }
        return ResponseEntity.ok(response);
    }

    /** Position floue du voyageur ; 200 même quand rien n'est enregistré (fenêtre fermée, etc.). */
    @PostMapping("/{id}/position")
    @PreAuthorize("hasRole('TRAVELER')")
    public ResponseEntity<Void> recordPosition(@PathVariable UUID id,
                                               @Valid @RequestBody PositionRequest request) {
        tripPositionService.recordForFirebaseUid(
                id, requireFirebaseUid(), request.lat(), request.lon(), SampleSource.OUVERTURE);
        return ResponseEntity.ok().build();
    }

    /** « Je pars » : marque le départ ; la position est facultative. */
    @PostMapping("/{id}/depart")
    @PreAuthorize("hasRole('TRAVELER')")
    public ResponseEntity<Void> depart(@PathVariable UUID id,
                                       @Valid @RequestBody(required = false) PositionRequest request) {
        tripPositionService.depart(id, requireFirebaseUid(),
                request != null ? request.lat() : null, request != null ? request.lon() : null);
        return ResponseEntity.ok().build();
    }

    @PatchMapping("/{id}/arrival-instructions")
    public ResponseEntity<AnnouncementDetailResponse> updateArrivalInstructions(
            @PathVariable UUID id,
            @Valid @RequestBody ArrivalInstructionsRequest request) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(
                announcementService.updateArrivalInstructions(id, firebaseUid, request.arrivalInstructions()));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteAnnouncement(@PathVariable UUID id) {
        String firebaseUid = requireFirebaseUid();
        announcementService.deleteAnnouncement(id, firebaseUid);
        return ResponseEntity.noContent().build();
    }

    /**
     * Returns the current user's Firebase UID, or {@code null} if the request is
     * unauthenticated. Search is publicly accessible, but when a user is logged in
     * we use their UID to filter out announcements from blocked travelers (both directions).
     */
    private String currentFirebaseUidOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            return null;
        }
        Object principal = auth.getPrincipal();
        return principal instanceof String s ? s : null;
    }

    private String requireFirebaseUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized", "problem.auth.token-required");
        }
        return (String) auth.getPrincipal();
    }
}
