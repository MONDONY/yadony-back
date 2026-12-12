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
import java.net.URI;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    /**
     * Photos de réception gardées au plus (toutes réceptions confondues : problèmes signalés puis réception conforme) :
     * deux envois complets de quatre. Au-delà, les plus anciennes tombent ; la dernière réception reste entière.
     */
    static final int MAX_STORED_PHOTO_KEYS = 8;

    /**
     * Préfixe des clés de captures : le même que les photos de colis ({@code BidPhotoService}), rangées par
     * l'expéditeur sous {@code bids/{senderId}/}.
     */
    private static final String CAPTURE_PREFIX = "bids/";

    private static final int STREET_MAX = 200;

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

    /**
     * Enregistre (ou remplace) l'accord de réception du voyageur du trajet. Refus : 404 {@code user-not-found}, {@code bid-not-found}, {@code shopping-parcel-not-found} (colis ordinaire),
     * {@code shopping-pickup-address-not-found} (carnet d'un autre) ; 403 (pas le voyageur du trajet) ;
     * 409 {@code shopping-consent-locked} (colis déjà accepté ou clos) ; 422
     * {@code shopping-reception-address-required}.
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

        boolean fromAddressBook = request.pickupAddressId() != null;
        if (fromAddressBook) {
            copyFromAddressBook(parcel, userId, request.pickupAddressId());
        } else {
            copyFromRequest(parcel, request);
        }
        parcel.setReceptionRecipientName(request.recipientName().strip());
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

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        parcel.setReceivedAt(now);
        parcel.setReceivedWeightKg(request.weightKg().setScale(2, RoundingMode.HALF_UP));
        // Ajoutées, jamais remplacées : les photos d'un problème signalé restent la preuve de ce qui est arrivé, et le
        // rapprochement R2 supprimerait un fichier plus référencé.
        parcel.setReceivedPhotoKeys(String.join(",", mergedPhotoKeys(parcel.getReceivedPhotoKeys(), photoKeys)));
        parcel.setReceivedConform(conform);

        if (!conform) {
            parcel.setState(ShoppingParcelState.PROBLEM);
            parcel.setProblemReason(problemReason);
            parcel.setProblemComment(blankToNull(request.problemComment()));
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
        boolean handOver = !deferred && tripOpen && !CancellationGuard.hasDeparted(trip);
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
     * Clés déjà stockées puis celles de cet envoi, sans doublon (première position gardée), dans l'ordre d'arrivée, au
     * plus {@link #MAX_STORED_PHOTO_KEYS} : les plus récentes.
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
     * (dix au plus), {@code shopping-invalid-tracking-url}, {@code invalid-photo-key}. La première commande du colis
     * publie {@link ShoppingFirstOrderRecordedEvent} (push au voyageur après le commit).
     */
    @Transactional
    public void addOrder(UUID bidId, String firebaseUid, ShoppingOrderRequest request) {
        OrderContext ctx = lockForOrders(bidId, firebaseUid);
        String trackingUrl = validTrackingUrl(request.trackingUrl());
        String captureKey = validCaptureKey(request.captureKey(), ctx.senderId());
        long existing = orders.countByBidId(bidId);
        if (existing >= MAX_ORDERS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-too-many-orders",
                    "problem.shopping-too-many-orders", MAX_ORDERS);
        }

        ShoppingOrderEntity order = new ShoppingOrderEntity(bidId, request.orderNumber().strip(),
                request.amount(), normalizedCurrency(request.currency()));
        order.setExpectedDeliveryDate(request.expectedDeliveryDate());
        order.setTrackingUrl(trackingUrl);
        order.setCaptureKey(captureKey);
        orders.save(order);

        // Ni numéro de commande, ni montant, ni lien dans l'audit : il est immuable.
        auditService.log("BID", bidId, "SHOPPING_ORDER_RECORDED", ctx.senderId(), Map.of(
                "orderId", order.getId().toString(),
                "bidStatus", ctx.bid().getStatus().name()));
        if (existing == 0) {
            events.publishEvent(new ShoppingFirstOrderRecordedEvent(bidId, ctx.senderId(), ctx.travelerId()));
        }
    }

    /**
     * Remplace les champs d'une commande. Mêmes refus que {@link #addOrder}, hors la limite de dix, plus 404
     * {@code shopping-order-not-found} (commande d'un autre colis, ou supprimée).
     */
    @Transactional
    public void updateOrder(UUID bidId, UUID orderId, String firebaseUid, ShoppingOrderRequest request) {
        OrderContext ctx = lockForOrders(bidId, firebaseUid);
        ShoppingOrderEntity order = findOrder(bidId, orderId);
        String trackingUrl = validTrackingUrl(request.trackingUrl());
        String captureKey = validCaptureKey(request.captureKey(), ctx.senderId());

        order.setOrderNumber(request.orderNumber().strip());
        order.setAmount(request.amount());
        order.setCurrency(normalizedCurrency(request.currency()));
        order.setExpectedDeliveryDate(request.expectedDeliveryDate());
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

    /** Lien de suivi du transporteur : vide = aucun ; sinon une URL HTTPS avec un hôte (jamais {@code http:} ni {@code javascript:}). */
    private static String validTrackingUrl(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        String url = raw.strip();
        boolean valid = false;
        if (url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            try {
                URI uri = new URI(url);
                valid = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
            } catch (java.net.URISyntaxException e) {
                valid = false;
            }
        }
        if (!valid) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-tracking-url",
                    "problem.shopping-invalid-tracking-url");
        }
        return url;
    }

    /**
     * Clé de la capture d'écran : produite par le serveur pour cet expéditeur, donc sous {@code bids/{senderId}/}
     * (même contrôle que {@code BidPhotoService.attachPhotos}), avant toute écriture : {@code ShoppingViewService}
     * signe la clé stockée, elle ne doit jamais pointer sur l'objet d'un autre (KYC, suivi, photos d'autrui).
     */
    private static String validCaptureKey(String raw, UUID senderId) {
        if (isBlank(raw)) {
            return null;
        }
        String key = raw.strip();
        if (!StorageKeys.isOwnedKey(key, CAPTURE_PREFIX + senderId + "/")) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key",
                    "problem.invalid-photo-key");
        }
        return key;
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

    private void copyFromRequest(ShoppingParcelEntity parcel, ReceptionConsentRequest request) {
        if (isBlank(request.street()) || isBlank(request.postalCode()) || isBlank(request.city())
                || isBlank(request.country())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-reception-address-required", "problem.shopping-reception-address-required");
        }
        parcel.setReceptionLabel(blankToNull(request.label()));
        parcel.setReceptionStreet(request.street().strip());
        parcel.setReceptionExtra(blankToNull(request.extra()));
        parcel.setReceptionPostalCode(request.postalCode().strip());
        parcel.setReceptionCity(request.city().strip());
        parcel.setReceptionCountry(request.country().strip().toUpperCase(java.util.Locale.ROOT));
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
