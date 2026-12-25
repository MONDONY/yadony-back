package com.yadony.api.shopping;

import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageKeys;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.cancellation.CancellationGuard;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.dto.ReceptionConsentRequest;
import com.yadony.api.shopping.dto.ReceptionConsentResponse;
import com.yadony.api.shopping.dto.ReceptionRequest;
import com.yadony.api.shopping.dto.ShoppingOrderRequest;
import com.yadony.api.shopping.dto.StrayArrivalRequest;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import com.yadony.api.tracking.ParcelTransitions;
import com.yadony.api.tracking.ScanMethod;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Écritures sur un colis achat en ligne. Du voyageur : l'accord de réception (adresse chez lui où le marchand livre
 * l'achat, nom écrit sur le colis, case cochée), sans lequel il ne peut ni contre-proposer ni accepter
 * ({@code ShoppingGate.requireReceptionConsent}), puis la réception de l'achat (photos, poids réel, conformité), qui
 * remplace le scan DEPART. De l'expéditeur : les commandes passées chez le marchand, une fois le colis accepté et tant
 * que le voyageur ne l'a pas reçu.
 *
 * <p>Ces écritures portent sur un colis qui existe déjà : elles ne lisent pas le drapeau {@code yadony.shopping.enabled},
 * qui ne ferme que la création ({@code ShoppingGate#validateCreation}).
 */
@Service
public class ShoppingService {

    /** Tant que le colis n'est pas accepté, l'adresse reste modifiable (avant comme après le paiement). */
    private static final Set<BidStatus> CONSENT_EDITABLE = EnumSet.of(
            BidStatus.NEGOTIATING, BidStatus.PENDING, BidStatus.AWAITING_PAYMENT, BidStatus.PAYMENT_ESCROWED);

    /** Les commandes ne s'enregistrent qu'une fois le colis accepté (transport payé), jamais après. */
    private static final Set<BidStatus> ORDERS_EDITABLE = EnumSet.of(BidStatus.ACCEPTED);

    /** États de la fiche où le voyageur a reçu le colis (ou clos le dossier) : les commandes ne bougent plus. */
    private static final Set<ShoppingParcelState> PARCEL_RECEIVED = EnumSet.of(ShoppingParcelState.RECEIVED,
            ShoppingParcelState.PROBLEM, ShoppingParcelState.RECEIVED_DEFERRED, ShoppingParcelState.CLOSED);

    /** États de la fiche où le voyageur peut (re)faire sa réception : accord donné, problème à lever, colis reporté. */
    private static final Set<ShoppingParcelState> RECEPTION_OPEN = EnumSet.of(ShoppingParcelState.CONSENTED,
            ShoppingParcelState.PROBLEM, ShoppingParcelState.DEFERRED);

    /** Motifs d'un problème signalé à la réception. */
    static final Set<String> PROBLEM_REASONS = Set.of("FORBIDDEN_CONTENT", "MISSING_OR_DIFFERENT", "DAMAGED", "OTHER");

    private static final String DUPLICATE_DEPART_CONSTRAINT = "uq_tracking_one_depart_per_bid";

    private static final Logger log = LoggerFactory.getLogger(ShoppingService.class);

    static final int MAX_ORDERS = 10;
    /** Délai pendant lequel la même commande renvoyée est un geste répété, pas un second achat. */
    static final Duration REPEAT_WINDOW = Duration.ofMinutes(10);

    /**
     * Photos de réception gardées au plus (toutes réceptions confondues : problèmes signalés puis réception conforme) :
     * deux envois complets de quatre. Au-delà, les plus anciennes tombent ; la dernière réception reste entière.
     */
    static final int MAX_STORED_PHOTO_KEYS = 8;

    /** Longueurs des colonnes {@code shopping_orders.tracking_url} et {@code capture_key} (V430). */
    private static final int LINK_MAX = 500;
    private static final int CAPTURE_KEY_MAX = 300;

    private static final int STREET_MAX = 200;

    /**
     * Date de livraison d'une commande : au plus un an avant et deux ans après aujourd'hui (UTC). Au-delà, une faute de
     * frappe ; une date hors de la plage d'une colonne {@code DATE} ({@code +999999999-12-31}) ferait un 500.
     */
    static final int ORDER_DATE_PAST_YEARS = 1;
    static final int ORDER_DATE_FUTURE_YEARS = 2;

    private static final java.util.regex.Pattern CURRENCY_CODE = java.util.regex.Pattern.compile("[A-Z]{3}");

    private final ShoppingParcelRepository parcels;
    private final ShoppingOrderRepository orders;
    private final BidRepository bids;
    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final PickupAddressRepository pickupAddresses;
    private final AuditService auditService;
    private final ApplicationEventPublisher events;
    private final ParcelTransitions parcelTransitions;
    private final TrackingEventRepository trackingEvents;
    /** Horloge UTC, figée par les tests : date du jour des bornes d'une commande, départ du trajet à la réception. */
    private Clock clock = Clock.systemUTC();

    public ShoppingService(ShoppingParcelRepository parcels,
                           ShoppingOrderRepository orders, BidRepository bids,
                           AnnouncementRepository announcements, UserRepository users,
                           PickupAddressRepository pickupAddresses, AuditService auditService,
                           ApplicationEventPublisher events, ParcelTransitions parcelTransitions,
                           TrackingEventRepository trackingEvents) {
        this.parcels = parcels;
        this.orders = orders;
        this.bids = bids;
        this.announcements = announcements;
        this.users = users;
        this.pickupAddresses = pickupAddresses;
        this.auditService = auditService;
        this.events = events;
        this.parcelTransitions = parcelTransitions;
        this.trackingEvents = trackingEvents;
    }

    /** Horloge des tests ({@code today} figé), comme {@code ShoppingTripSearch}. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Enregistre (ou remplace) l'accord de réception du voyageur du trajet. Refus : 404 {@code user-not-found}, {@code bid-not-found}, {@code shopping-parcel-not-found} (colis ordinaire),
     * {@code shopping-pickup-address-not-found} (carnet d'un autre) ; 403 (pas le voyageur du trajet) ;
     * 409 {@code shopping-consent-locked} (colis déjà accepté ou clos) ; 422
     * {@code shopping-reception-address-required}, {@code shopping-invalid-phone}.
     */
    @Transactional
    public ReceptionConsentResponse recordConsent(UUID bidId, String firebaseUid, ReceptionConsentRequest request) {
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        // Verrou du colis : sérialise l'accord avec l'acceptation du voyageur (qui relit l'accord sous le même verrou).
        BidEntity bid = bids.findByIdForUpdate(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        UUID travelerId = announcements.findById(bid.getAnnouncementId())
                .map(trip -> trip.getTravelerId()).orElse(null);
        if (!userId.equals(travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.autorise-effectuer-action");
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-parcel-not-found",
                        "problem.shopping-parcel-not-found"));
        if (!CONSENT_EDITABLE.contains(bid.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-consent-locked",
                    "problem.shopping-consent-locked");
        }

        // Nom écrit sur le colis, numéro et adresse saisie : montrés à l'expéditeur, contrôlés avant toute écriture.
        String recipientName = requiredText(request.recipientName(), "recipientName");
        String phone = ShoppingInputs.deliveryPhoneOrNull(request.phone());
        boolean fromAddressBook = request.pickupAddressId() != null;
        if (fromAddressBook) {
            copyFromAddressBook(parcel, userId, request.pickupAddressId());
        } else {
            copyFromRequest(parcel, request);
        }
        parcel.setReceptionRecipientName(recipientName);
        parcel.setReceptionPhone(phone);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        parcel.setConsentAt(now);
        if (parcel.getState() == ShoppingParcelState.AWAITING_CONSENT) {
            parcel.setState(ShoppingParcelState.CONSENTED);
        }
        parcels.save(parcel);

        // Jamais d'adresse, de nom ni de téléphone dans l'audit : il est immuable.
        auditService.log("BID", bidId, "SHOPPING_RECEPTION_CONSENTED", userId, Map.of(
                "announcementId", bid.getAnnouncementId().toString(),
                "bidStatus", bid.getStatus().name(),
                "source", fromAddressBook ? "ADDRESS_BOOK" : "MANUAL"));
        return new ReceptionConsentResponse(bidId, parcel.getState().name(), now);
    }

    // ── Réception par le voyageur ────────────────────────────────────────────

    /**
     * Le voyageur a reçu l'achat chez lui : photos, poids réel, conformité. Sous le verrou du colis.
     *
     * <ul>
     *   <li><b>Conforme, trajet pas parti, colis pas reporté</b> : fiche {@code RECEIVED}, puis la même remise qu'un scan
     *       DEPART ({@link ParcelTransitions#markHandedOver} : étape DEPART {@code SHOPPING_RECEPTION}, colis
     *       {@code HANDED_OVER}, code de retrait, événements), sous les mêmes gardes ({@code assertHandoverNotBlocked}).</li>
     *   <li><b>Conforme, colis reporté ou trajet parti</b> : fiche {@code RECEIVED_DEFERRED}, aucune remise.</li>
     *   <li><b>Non conforme</b> : fiche {@code PROBLEM}, motif et commentaire enregistrés, colis toujours
     *       {@code ACCEPTED}. Un nouvel appel conforme reste possible et efface le problème.</li>
     * </ul>
     *
     * Refus : 404 {@code user-not-found}, {@code bid-not-found},
     * {@code shopping-parcel-not-found} (colis ordinaire) ; 403 (pas le voyageur du trajet) ; 409
     * {@code shopping-already-received} (déjà reçu conforme, étape DEPART déjà présente),
     * {@code shopping-reception-not-allowed} (colis pas accepté, ou dossier clos) ; 422 {@code invalid-photo-url} (clé
     * hors {@code tracking/{bidId}/}), {@code shopping-problem-reason-required}. Les clés de photos sont contrôlées
     * avant toute écriture : {@code ShoppingViewService} signe les clés stockées.
     */
    @Transactional
    public void confirmReception(UUID bidId, String firebaseUid, ReceptionRequest request) {
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        // Verrou du colis : sérialise deux envois simultanés (la seconde relit l'état commité de la première).
        BidEntity bid = bids.findByIdForUpdate(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId()).orElse(null);
        if (trip == null || !userId.equals(trip.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.autorise-effectuer-action");
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-parcel-not-found",
                        "problem.shopping-parcel-not-found"));
        // Reçu conforme, fiche close comprise (colis annulé après la réception) : « déjà reçu », jamais une seconde fois.
        if (parcel.isReceivedConform() || parcel.getState() == ShoppingParcelState.RECEIVED
                || parcel.getState() == ShoppingParcelState.RECEIVED_DEFERRED) {
            throw alreadyReceived();
        }
        if (bid.getStatus() != BidStatus.ACCEPTED || !RECEPTION_OPEN.contains(parcel.getState())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-reception-not-allowed",
                    "problem.shopping-reception-not-allowed");
        }

        List<String> photoKeys = validPhotoKeys(bid, request.photoKeys());
        boolean conform = Boolean.TRUE.equals(request.conform());
        String problemReason = conform ? null : validProblemReason(request.problemReason());
        String problemComment = conform ? null : optionalText(request.problemComment(), "problemComment");

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        parcel.setReceivedAt(now);
        // Un problème se signale sans peser : jamais un poids prévu montré à l'expéditeur comme un poids réel.
        if (conform || !Boolean.FALSE.equals(request.weighed())) {
            parcel.setReceivedWeightKg(request.weightKg().setScale(2, RoundingMode.HALF_UP));
        }
        // Ajoutées, jamais remplacées : les photos d'un problème signalé restent la preuve de ce qui est arrivé, et le
        // rapprochement R2 supprimerait un fichier plus référencé.
        parcel.setReceivedPhotoKeys(String.join(",", mergedPhotoKeys(parcel.getReceivedPhotoKeys(), photoKeys)));
        parcel.setReceivedConform(conform);

        if (!conform) {
            parcel.setState(ShoppingParcelState.PROBLEM);
            parcel.setProblemReason(problemReason);
            parcel.setProblemComment(problemComment);
            parcels.save(parcel);
            // Ni commentaire libre, ni adresse, ni nom dans l'audit : il est immuable.
            auditService.log("BID", bidId, "SHOPPING_PROBLEM_REPORTED", userId, Map.of(
                    "announcementId", bid.getAnnouncementId().toString(),
                    "reason", problemReason,
                    "photoKeys", photoKeys));
            events.publishEvent(new ShoppingProblemReportedEvent(bidId, bid.getSenderId(), userId, problemReason));
            return;
        }

        // Réception conforme : un éventuel problème précédent est levé (l'audit garde sa trace).
        parcel.setProblemReason(null);
        parcel.setProblemComment(null);
        // Remise au transport seulement si le trajet est encore à venir (ACTIVE ou FULL, pas IN_PROGRESS : un autre
        // colis scanné en TRANSIT le fait passer en cours avant l'heure prévue), pas parti (hasDeparted ne lit que
        // l'heure ou la date) et si le colis n'a jamais été reporté. deferredAt est la vérité du report, quel que soit l'état : un problème signalé entre-temps écrase l'état DEFERRED, pas ce repère.
        boolean deferred = parcel.getDeferredAt() != null || parcel.getState() == ShoppingParcelState.DEFERRED;
        boolean tripOpen = trip.getStatus() == AnnouncementStatus.ACTIVE || trip.getStatus() == AnnouncementStatus.FULL;
        boolean handOver = !deferred && tripOpen && !CancellationGuard.hasDeparted(trip, clock);
        if (handOver) {
            // Mêmes gardes que le scan DEPART, avant toute écriture : supplément, modification ou déclaration en
            // attente, dont une absence de l'expéditeur contestée ou confirmée (409 handover-sender-noshow-pending).
            parcelTransitions.assertHandoverNotBlocked(bid);
        } else if (parcel.getDeferredAt() == null) {
            // Reçu mais pas remis (trajet parti ou en cours) : l'achat est resté chez le voyageur, c'est un report.
            // Seul deferred_at est posé ici (la vérité du report, lue par la réception et par les frais) : ni le
            // trajet d'origine, ni le compteur, ni l'audit, ni l'événement. Le report complet est écrit par
            // ShoppingDeferralService (départ du trajet ou rattrapage horaire), qui complète alors la fiche en gardant
            // cette date ; poser l'origine ici le ferait croire déjà fait et le sauterait.
            parcel.setDeferredAt(now);
        }
        parcel.setState(handOver ? ShoppingParcelState.RECEIVED : ShoppingParcelState.RECEIVED_DEFERRED);
        parcels.save(parcel);
        if (handOver) {
            handOver(bid, trip, userId, photoKeys.get(0));
        }
        auditService.log("BID", bidId, "SHOPPING_RECEIVED", userId, Map.of(
                "announcementId", bid.getAnnouncementId().toString(),
                "handedOver", String.valueOf(handOver),
                "weightKg", parcel.getReceivedWeightKg().toPlainString(),
                "photoKeys", photoKeys));
        events.publishEvent(new ShoppingParcelReceivedEvent(bidId, bid.getSenderId(), userId,
                parcel.getReceivedWeightKg(), bid.getWeightKg()));
    }

    /**
     * Le voyageur déclare qu'un carton est arrivé chez lui alors que le colis est annulé ou refusé : photos
     * facultatives (zéro à quatre, sous {@code tracking/{bidId}/}) et commentaire. Pose {@code stray_arrival_at}, audit
     * {@code SHOPPING_STRAY_ARRIVAL}, puis {@link ShoppingStrayArrivalEvent} (push à l'expéditeur avec le délai de
     * retrait, alerte au support). Refus : 404 {@code user-not-found}, {@code bid-not-found},
     * {@code shopping-parcel-not-found} ; 403 (pas le voyageur du trajet) ; 409 {@code shopping-stray-not-allowed}
     * (colis ordinaire, offre ni annulée ni refusée, ou adresse jamais révélée à l'expéditeur), {@code shopping-stray-already-declared} ; 422 {@code invalid-photo-url}.
     */
    @Transactional
    public void declareStrayArrival(UUID bidId, String firebaseUid, StrayArrivalRequest request) {
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        // Verrou du colis : deux déclarations simultanées se sérialisent, la seconde lit l'état commité de la première.
        BidEntity bid = bids.findByIdForUpdate(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        AnnouncementEntity trip = announcements.findById(bid.getAnnouncementId()).orElse(null);
        if (trip == null || !userId.equals(trip.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.autorise-effectuer-action");
        }
        // Un colis ordinaire n'a pas de fiche : 409 (pas de carton orphelin possible), jamais un 404 trompeur.
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            throw strayNotAllowed();
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-parcel-not-found",
                        "problem.shopping-parcel-not-found"));
        // Le statut de l'offre dit si le colis ne partira plus (jamais l'état de la fiche, close à la fin du colis). Et
        // seule une adresse déjà montrée à l'expéditeur (offre acceptée et payée) peut avoir reçu un carton : annulée en
        // négociation, l'offre n'a jamais eu d'adresse à livrer. Règle partagée avec la vue (ShoppingStrayRules).
        if (!ShoppingStrayRules.declarationAllowed(bid, parcel)) {
            throw strayNotAllowed();
        }
        if (parcel.getStrayArrivalAt() != null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-stray-already-declared",
                    "problem.shopping-stray-already-declared");
        }
        List<String> photoKeys = validPhotoKeys(bid, request.photoKeys() == null ? List.of() : request.photoKeys());

        parcel.setStrayArrivalAt(LocalDateTime.now(ZoneOffset.UTC));
        parcel.setStrayPhotoKeys(photoKeys.isEmpty() ? null : String.join(",", photoKeys));
        parcel.setStrayComment(blankToNull(request.comment()));
        parcels.save(parcel);
        // Ni commentaire libre, ni adresse, ni nom dans l'audit : il est immuable.
        auditService.log("BID", bidId, "SHOPPING_STRAY_ARRIVAL", userId, Map.of(
                "announcementId", bid.getAnnouncementId().toString(),
                "bidStatus", bid.getStatus().name(),
                "photoCount", photoKeys.size()));
        events.publishEvent(new ShoppingStrayArrivalEvent(bidId, bid.getSenderId(), userId));
    }

    /**
     * Remise au transport : celle du scan DEPART, preuve = la réception. L'index unique d'une seule étape DEPART par
     * colis est le dernier rempart : sa violation (autre chemin passé entre-temps) devient un 409. Toute autre violation
     * d'intégrité est journalisée (identifiant du colis seul) et relancée telle quelle.
     */
    private void handOver(BidEntity bid, AnnouncementEntity trip, UUID travelerId, String firstPhotoKey) {
        if (trackingEvents.existsByBidIdAndEventType(bid.getId(), TrackingEventType.DEPART)) {
            throw alreadyReceived();
        }
        try {
            parcelTransitions.markHandedOver(new ParcelTransitions.HandoverInput(bid, trip, travelerId,
                    ScanMethod.SHOPPING_RECEPTION, firstPhotoKey, null, null, null, null, "SHOPPING_RECEPTION"));
        } catch (DataIntegrityViolationException e) {
            if (!isDuplicateDepart(e)) {
                // Autre contrainte (longueur, clé étrangère...) : un vrai défaut, pas un « déjà reçu ».
                log.error("Shopping: violation d'intégrité à la remise du colis {}", bid.getId());
                throw e;
            }
            throw alreadyReceived();
        }
    }

    /** Seule l'unicité de l'étape DEPART (V48) dit « déjà reçu » : même reconnaissance que {@code TrackingController}. */
    static boolean isDuplicateDepart(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (current.getMessage() != null && current.getMessage().contains(DUPLICATE_DEPART_CONSTRAINT)) {
                return true;
            }
        }
        return false;
    }

    private static YadonyBusinessException strayNotAllowed() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-stray-not-allowed",
                "problem.shopping-stray-not-allowed");
    }

    private static YadonyBusinessException alreadyReceived() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-already-received",
                "problem.shopping-already-received");
    }

    /**
     * Une à quatre clés du colis ({@code tracking/{bidId}/...}), sans doublon : règle des photos de suivi
     * ({@link ParcelTransitions#validatedPhotoKey}), plus un chemin sûr sous le préfixe exact du colis et pas de
     * virgule (les clés sont stockées séparées par des virgules).
     */
    private static List<String> validPhotoKeys(BidEntity bid, List<String> raw) {
        String prefix = "tracking/" + bid.getId() + "/";
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String candidate : raw) {
            String key = candidate == null ? null : candidate.strip();
            if (isBlank(key)) {
                throw invalidPhotoKey();
            }
            ParcelTransitions.validatedPhotoKey(bid, key);
            if (key.indexOf(',') >= 0 || !StorageKeys.isOwnedKey(key, prefix)) {
                throw invalidPhotoKey();
            }
            keys.add(key);
        }
        return List.copyOf(keys);
    }

    /**
     * Clés déjà stockées puis celles de cet envoi, sans doublon, au plus {@link #MAX_STORED_PHOTO_KEYS} : les plus
     * récentes. Une clé renvoyée prend sa place dans cet envoi (retirée des anciennes, ajoutée à la fin) : la coupe des
     * plus anciennes ne fait jamais tomber une photo de l'envoi courant, la dernière réception reste entière.
     */
    static List<String> mergedPhotoKeys(String stored, List<String> added) {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        if (stored != null) {
            for (String key : stored.split(",")) {
                if (!key.isBlank()) {
                    keys.add(key.strip());
                }
            }
        }
        added.forEach(keys::remove);
        keys.addAll(added);
        List<String> all = List.copyOf(keys);
        return all.size() <= MAX_STORED_PHOTO_KEYS ? all : all.subList(all.size() - MAX_STORED_PHOTO_KEYS, all.size());
    }

    private static YadonyBusinessException invalidPhotoKey() {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-url",
                "problem.invalid-photo-url.l-url-de-la-photo-doit-etre-une");
    }

    private static String validProblemReason(String reason) {
        String value = isBlank(reason) ? null : reason.strip().toUpperCase(Locale.ROOT);
        if (value == null || !PROBLEM_REASONS.contains(value)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-problem-reason-required", "problem.shopping-problem-reason-required",
                    Map.of("violations", Map.of("problemReason", "required")));
        }
        return value;
    }

    // ── Commandes de l'expéditeur ────────────────────────────────────────────

    /**
     * Enregistre une commande passée chez le marchand. Refus : 404 {@code user-not-found},
     * {@code bid-not-found}, {@code shopping-parcel-not-found} (colis ordinaire) ; 403 (pas l'expéditeur du colis) ;
     * 409 {@code shopping-orders-locked} (colis pas accepté, ou déjà reçu) ; 422 {@code shopping-too-many-orders}
     * (dix au plus), {@code shopping-invalid-tracking-url}, {@code invalid-photo-key}, {@code validation} (numéro de
     * commande porteur d'un caractère de contrôle, date de livraison hors bornes). La première
     * commande du colis publie {@link ShoppingFirstOrderRecordedEvent} (push au voyageur après le commit).
     *
     * <p>Le numéro est facultatif : « C'est commandé » suffit, il s'ajoute plus tard par {@link #updateOrder}. La même
     * commande renvoyée dans les {@link #REPEAT_WINDOW} est le même geste répété (double appui, réponse perdue) : elle
     * n'est pas doublée, au plus sa capture complète la première. Un autre montant est l'achat fait dans une deuxième
     * boutique.
     */
    @Transactional
    public void addOrder(UUID bidId, String firebaseUid, ShoppingOrderRequest request) {
        OrderContext ctx = lockForOrders(bidId, firebaseUid);
        String orderNumber = optionalText(request.orderNumber(), "orderNumber");
        LocalDate expectedDeliveryDate = validOrderDate(request.expectedDeliveryDate());
        String trackingUrl = validTrackingUrl(request.trackingUrl());
        String captureKey = validCaptureKey(request.captureKey(), ctx.senderId());
        ShoppingOrderEntity order = new ShoppingOrderEntity(bidId, orderNumber, request.amount(),
                normalizedCurrency(request.currency()));
        order.setExpectedDeliveryDate(expectedDeliveryDate);
        order.setTrackingUrl(trackingUrl);
        order.setCaptureKey(captureKey);
        Optional<ShoppingOrderEntity> sent = alreadySent(order);
        if (sent.isPresent()) {
            if (captureKey != null && sent.get().getCaptureKey() == null) {
                sent.get().setCaptureKey(captureKey);
                orders.save(sent.get());
            }
            return;
        }
        long existing = orders.countByBidId(bidId);
        if (existing >= MAX_ORDERS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-too-many-orders",
                    "problem.shopping-too-many-orders", MAX_ORDERS);
        }

        orders.save(order);

        // Ni numéro de commande, ni montant, ni lien dans l'audit : il est immuable.
        auditService.log("BID", bidId, "SHOPPING_ORDER_RECORDED", ctx.senderId(), Map.of(
                "orderId", order.getId().toString(),
                "bidStatus", ctx.bid().getStatus().name()));
        if (existing == 0) {
            events.publishEvent(new ShoppingFirstOrderRecordedEvent(bidId, ctx.senderId(), ctx.travelerId()));
        }
    }

    private Optional<ShoppingOrderEntity> alreadySent(ShoppingOrderEntity order) {
        LocalDateTime since = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).minus(REPEAT_WINDOW);
        return orders.findByBidIdOrderByCreatedAtAsc(order.getBidId()).stream()
                .filter(sent -> sent.getCreatedAt().isAfter(since) && sent.isSamePurchase(order)).findFirst();
    }

    /**
     * Remplace les champs d'une commande. Mêmes refus que {@link #addOrder}, hors la limite de dix, plus 404
     * {@code shopping-order-not-found} (commande d'un autre colis, ou supprimée).
     */
    @Transactional
    public void updateOrder(UUID bidId, UUID orderId, String firebaseUid, ShoppingOrderRequest request) {
        OrderContext ctx = lockForOrders(bidId, firebaseUid);
        ShoppingOrderEntity order = findOrder(bidId, orderId);
        String orderNumber = optionalText(request.orderNumber(), "orderNumber");
        LocalDate expectedDeliveryDate = validOrderDate(request.expectedDeliveryDate());
        String trackingUrl = validTrackingUrl(request.trackingUrl());
        String captureKey = validCaptureKey(request.captureKey(), ctx.senderId());
        String currency = normalizedCurrency(request.currency());

        order.setOrderNumber(orderNumber);
        order.setAmount(request.amount());
        order.setCurrency(currency);
        order.setExpectedDeliveryDate(expectedDeliveryDate);
        order.setTrackingUrl(trackingUrl);
        if (!java.util.Objects.equals(order.getCaptureKey(), captureKey)) {
            order.setCaptureKey(captureKey);
            order.setCapturePurgedAt(null);
        }
        orders.save(order);
    }

    /** Retire une commande (suppression logique). Mêmes refus que {@link #updateOrder}. */
    @Transactional
    public void deleteOrder(UUID bidId, UUID orderId, String firebaseUid) {
        lockForOrders(bidId, firebaseUid);
        ShoppingOrderEntity order = findOrder(bidId, orderId);
        order.softDelete();
        orders.save(order);
    }

    private record OrderContext(BidEntity bid, UUID senderId, UUID travelerId) {
    }

    /**
     * Verrouille le colis (sérialise deux commandes simultanées, donc la limite de dix et la « première commande »)
     * et vérifie que l'appelant en est l'expéditeur, que c'est un colis achat en ligne, accepté et pas encore reçu.
     */
    private OrderContext lockForOrders(UUID bidId, String firebaseUid) {
        UUID userId = users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        BidEntity bid = bids.findByIdForUpdate(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        if (!userId.equals(bid.getSenderId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.shopping-sender-only");
        }
        ShoppingParcelEntity parcel = parcels.findByBidId(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-parcel-not-found",
                        "problem.shopping-parcel-not-found"));
        if (!ORDERS_EDITABLE.contains(bid.getStatus()) || parcel.getReceivedAt() != null
                || PARCEL_RECEIVED.contains(parcel.getState())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-orders-locked",
                    "problem.shopping-orders-locked");
        }
        UUID travelerId = announcements.findById(bid.getAnnouncementId())
                .map(trip -> trip.getTravelerId()).orElse(null);
        return new OrderContext(bid, userId, travelerId);
    }

    private ShoppingOrderEntity findOrder(UUID bidId, UUID orderId) {
        return orders.findByIdAndBidId(orderId, bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-order-not-found",
                        "problem.shopping-order-not-found"));
    }

    /**
     * Lien de suivi du transporteur, ouvert par le voyageur : vide = aucun ; sinon une URL HTTPS avec un hôte, sans
     * identifiant ni fragment ({@link ShoppingInputs#publicHttpsUrlOrNull}).
     */
    private static String validTrackingUrl(String raw) {
        return ShoppingInputs.publicHttpsUrlOrNull(raw, LINK_MAX, "shopping-invalid-tracking-url");
    }

    /**
     * Date de livraison prévue d'une commande : absente = aucune ; sinon entre aujourd'hui moins
     * {@link #ORDER_DATE_PAST_YEARS} an et aujourd'hui plus {@link #ORDER_DATE_FUTURE_YEARS} ans (UTC), bornes
     * comprises. Refus : 422 {@code validation} ({@code violations.expectedDeliveryDate}), jamais un 500 de la base.
     */
    private LocalDate validOrderDate(LocalDate date) {
        if (date == null) {
            return null;
        }
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        if (date.isBefore(today.minusYears(ORDER_DATE_PAST_YEARS))
                || date.isAfter(today.plusYears(ORDER_DATE_FUTURE_YEARS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "validation",
                    "problem.validation.shopping-order-date",
                    Map.of("violations", Map.of("expectedDeliveryDate", "invalid")),
                    ORDER_DATE_PAST_YEARS, ORDER_DATE_FUTURE_YEARS);
        }
        return date;
    }

    /**
     * Clé de la capture d'écran : produite par le serveur pour cet expéditeur, donc sous {@code bids/{senderId}/},
     * avant toute écriture ({@link ShoppingInputs#ownedCaptureKeyOrNull}).
     */
    private static String validCaptureKey(String raw, UUID senderId) {
        return ShoppingInputs.ownedCaptureKeyOrNull(raw, senderId, CAPTURE_KEY_MAX);
    }

    /**
     * Code ISO à trois lettres, contrôlé APRÈS normalisation : {@code @Size(3)} sur la requête laisse passer
     * {@code "eu "}, qui serait stocké « EU ». Refus : 422 {@code shopping-invalid-currency}, même forme que la
     * validation du corps ({@code violations.currency}).
     */
    private static String normalizedCurrency(String currency) {
        String code = currency.strip().toUpperCase(Locale.ROOT);
        if (!CURRENCY_CODE.matcher(code).matches()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-currency",
                    "problem.shopping-invalid-currency", Map.of("violations", Map.of("currency", "invalid")));
        }
        return code;
    }

    private void copyFromAddressBook(ShoppingParcelEntity parcel, UUID userId, UUID pickupAddressId) {
        PickupAddressEntity address = pickupAddresses.findByUserIdAndId(userId, pickupAddressId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "shopping-pickup-address-not-found",
                        "problem.shopping-pickup-address-not-found"));
        parcel.setReceptionLabel(address.getLabel());
        parcel.setReceptionStreet(truncate(address.getStreet(), STREET_MAX));
        parcel.setReceptionExtra(blankToNull(address.getFloorApartment()));
        parcel.setReceptionPostalCode(address.getPostalCode());
        parcel.setReceptionCity(address.getCity());
        parcel.setReceptionCountry(address.getCountry());
    }

    /**
     * Adresse saisie par le voyageur, montrée à l'expéditeur : chaque champ nettoyé comme le nom d'un article
     * ({@link ShoppingInputs#visibleText}) et contrôlé avant toute écriture. Rue, code postal, ville ou pays vides une
     * fois nettoyés : 422 {@code shopping-reception-address-required} ; caractère de contrôle : 422 {@code validation}
     * sur ce champ.
     */
    private void copyFromRequest(ShoppingParcelEntity parcel, ReceptionConsentRequest request) {
        String label = optionalText(request.label(), "label");
        String street = optionalText(request.street(), "street");
        String extra = optionalText(request.extra(), "extra");
        String postalCode = optionalText(request.postalCode(), "postalCode");
        String city = optionalText(request.city(), "city");
        if (street == null || postalCode == null || city == null || isBlank(request.country())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-reception-address-required", "problem.shopping-reception-address-required");
        }
        parcel.setReceptionLabel(label);
        parcel.setReceptionStreet(street);
        parcel.setReceptionExtra(extra);
        parcel.setReceptionPostalCode(postalCode);
        parcel.setReceptionCity(city);
        parcel.setReceptionCountry(request.country().strip().toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * Texte libre facultatif montré à l'autre partie : nettoyé ({@link ShoppingInputs#visibleText}), vide = aucun ;
     * caractère de contrôle (NUL refusé par la base, jamais montré) : 422 {@code validation} sur {@code field}.
     */
    private static String optionalText(String raw, String field) {
        String text = ShoppingInputs.visibleText(raw);
        if (ShoppingInputs.hasControlCharacter(text)) {
            throw invalidField(field);
        }
        return text.isEmpty() ? null : text;
    }

    /** Texte libre obligatoire : comme {@link #optionalText}, et vide une fois nettoyé : 422 {@code validation}. */
    private static String requiredText(String raw, String field) {
        String text = optionalText(raw, field);
        if (text == null) {
            throw invalidField(field);
        }
        return text;
    }

    /** 422 {@code validation}, même forme que la validation du corps ({@code violations.<champ>}). */
    private static YadonyBusinessException invalidField(String field) {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "validation", "problem.validation",
                Map.of("violations", Map.of(field, "invalid")));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String blankToNull(String value) {
        return isBlank(value) ? null : value.strip();
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
