package com.yadony.api.externalparcels;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageKeys;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.media.MediaPurpose;
import com.yadony.api.common.tracking.TrackingNumberAllocator;
import com.yadony.api.config.ContentCategoryNormalizer;
import com.yadony.api.externalparcels.dto.CreateExternalParcelRequest;
import com.yadony.api.externalparcels.dto.DeliveryAnswer;
import com.yadony.api.externalparcels.dto.ExternalParcelPhotoResponse;
import com.yadony.api.externalparcels.dto.ExternalParcelResponse;
import com.yadony.api.externalparcels.dto.ShareLinksResponse;
import com.yadony.api.externalparcels.events.ExternalParcelClosedEvent;
import com.yadony.api.externalparcels.events.ExternalParcelStepEvent;
import com.yadony.api.externalparcels.port.PhonePort;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.ScanRight;
import com.yadony.api.externalparcels.port.TripPort.Side;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Colis confiés hors Yadony, côté transport : création, liste, liens de partage et étapes (remise au voyageur,
 * arrivée, livraison, retour à l'expéditeur, annulation), unitaires ou par lot du trajet.
 *
 * <p>Qui peut agir ({@link TripPort#assertCanAct}, mêmes règles que le suivi des colis) : le créateur du trajet (la
 * société), le porteur, et le magasinier du magasin du côté concerné. À la création, un créateur ou un porteur a le
 * colis en main ({@code WITH_TRAVELER}) ; un magasinier le reçoit au magasin de départ ({@code AT_DEPARTURE_STORE}).
 *
 * <p>La création tient le verrou du trajet de bout en bout : contrôle d'éligibilité, plafond de colis, kilos pris et
 * écriture se font sous le même verrou, donc deux créations simultanées sur les derniers kilos ne passent pas
 * toutes les deux. Les téléphones et les noms ne sont jamais écrits dans l'audit ni dans les journaux.
 */
@Service
public class ExternalParcelService {

    static final String ENTITY = "EXTERNAL_PARCEL";
    static final String PHOTO_PREFIX = "external_parcels/";

    static final String INVALID_TRANSITION = "external-parcel-invalid-transition";
    private static final String STOREKEEPER = "STOREKEEPER";

    private static final Set<String> ELIGIBLE_TRIP_STATUSES = Set.of("ACTIVE", "FULL", "IN_PROGRESS");
    /** Étapes qui closent un colis : le trajet peut alors se terminer ({@link ExternalParcelClosedEvent}). */
    private static final Set<ExternalParcelEventType> CLOSING_STEPS = Set.of(ExternalParcelEventType.DELIVERED,
            ExternalParcelEventType.RETURNED, ExternalParcelEventType.CANCELLED);
    /** Trajet parti : un colis ne s'y annule plus (il se rend à l'expéditeur). */
    private static final Set<String> DEPARTED_TRIP_STATUSES = Set.of("IN_PROGRESS", "COMPLETED");
    private static final int MAX_CATEGORY_LENGTH = 40;
    private static final Duration PHOTO_TTL = Duration.ofHours(1);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelEventRepository events;
    private final TripPort trips;
    private final PhonePort phones;
    private final TrackingNumberAllocator trackingNumbers;
    private final AuditService audit;
    private final StorageService storage;
    private final UserRepository users;
    private final ExternalParcelsProperties properties;
    private final MessagesResolver messagesResolver;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    public ExternalParcelService(ExternalParcelRepository parcels, ExternalParcelEventRepository events,
                                 TripPort trips, PhonePort phones, TrackingNumberAllocator trackingNumbers,
                                 AuditService audit, StorageService storage, UserRepository users,
                                 ExternalParcelsProperties properties, MessagesResolver messagesResolver,
                                 ApplicationEventPublisher eventPublisher, Clock clock) {
        this.eventPublisher = eventPublisher;
        this.parcels = parcels;
        this.events = events;
        this.trips = trips;
        this.phones = phones;
        this.trackingNumbers = trackingNumbers;
        this.audit = audit;
        this.storage = storage;
        this.users = users;
        this.properties = properties;
        this.messagesResolver = messagesResolver;
        this.clock = clock;
    }

    /** Identifiant de l'appelant ; compte inconnu : 404 {@code user-not-found}. */
    public UUID callerId(String firebaseUid) {
        return users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    /**
     * Enregistre un colis sur le trajet. Refus : 403 (hors équipe de départ), 404 (trajet), 422
     * {@code external-parcel-trip-not-eligible}, {@code external-parcel-trip-limit}, {@code invalid-photo-key},
     * {@code invalid-content-category}, {@code invalid-phone}, {@code weight-exceeds-capacity}.
     */
    @Transactional
    public ExternalParcelResponse create(UUID announcementId, UUID userId, CreateExternalParcelRequest request) {
        // Droits avant le verrou : un tiers non autorisé ne tient jamais le verrou du trajet. Le port relit le trajet
        // après son verrou, donc cet ordre ne périme pas les kilos.
        ScanRight right = trips.assertCanAct(announcementId, userId, Side.DEPARTURE);
        TripView trip = trips.lockForExternalParcel(announcementId);
        assertEligible(trip);
        if (parcels.countByAnnouncementIdAndStatusNot(announcementId, ExternalParcelStatus.CANCELLED)
                >= properties.maxPerTrip()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "external-parcel-trip-limit",
                    "problem.external-parcel-trip-limit", properties.maxPerTrip());
        }
        String photoKey = request.photoKey().trim();
        if (!StorageKeys.isOwnedKey(photoKey, PHOTO_PREFIX + announcementId + "/")) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key",
                    "problem.invalid-photo-key");
        }
        String category = ContentCategoryNormalizer.normalizeOne(request.contentCategory());
        if (category == null || category.isBlank() || category.length() > MAX_CATEGORY_LENGTH) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-content-category",
                    "problem.invalid-content-category");
        }
        String senderPhone = e164(request.senderPhone(), trip.departureCountryCode());
        String recipientPhone = e164(request.recipientPhone(), trip.arrivalCountryCode());
        // Poids arrondi comme la colonne (2 décimales) : les kilos pris sur le trajet sont ceux du colis.
        BigDecimal weight = request.weightKg().setScale(2, RoundingMode.HALF_UP);
        trips.reserveKg(announcementId, weight);

        String token = ExternalParcelTokens.newToken();
        ExternalParcelEntity parcel = new ExternalParcelEntity(announcementId, userId, trip.creatorId(),
                trackingNumbers.allocate(), token, ExternalParcelTokens.hash(token), photoKey, weight, category);
        parcel.setSender(request.senderName().trim(), senderPhone, phones.digitsKey(senderPhone));
        parcel.setRecipient(request.recipientName().trim(), recipientPhone, phones.digitsKey(recipientPhone));
        parcel.setStatus(initialStatus(right));
        parcel = parcels.saveAndFlush(parcel);

        events.save(new ExternalParcelEventEntity(parcel.getId(), ExternalParcelEventType.CREATED, userId,
                right.storeIdOrNull(), now()));
        Map<String, Object> payload = new HashMap<>();
        payload.put("announcementId", announcementId.toString());
        payload.put("trackingNumber", parcel.getTrackingNumber());
        payload.put("weightKg", weight.toPlainString());
        payload.put("status", parcel.getStatus().name());
        payload.put("actorKind", right.kind());
        if (right.storeIdOrNull() != null) {
            payload.put("storeId", right.storeIdOrNull().toString());
        }
        audit.log(ENTITY, parcel.getId(), "CREATED", userId, payload);
        return toResponse(parcel);
    }

    /** Les colis du trajet pour son équipe ; 403 pour tout autre. */
    public List<ExternalParcelResponse> list(UUID announcementId, UUID userId) {
        assertTeamMember(announcementId, userId);
        return parcels.findByAnnouncementIdOrderByCreatedAtDesc(announcementId).stream()
                .map(this::toResponse).toList();
    }

    /**
     * Lien public de suivi, lien de l'app et textes à envoyer, dans la langue de la requête. Réservé à l'équipe du
     * trajet ; un colis inconnu donne 404 {@code external-parcel-not-found}, un colis anonymisé 410
     * {@code external-parcel-anonymized} (son lien n'existe plus).
     */
    public ShareLinksResponse share(UUID parcelId, UUID userId) {
        ExternalParcelEntity parcel = parcels.findById(parcelId).orElseThrow(ExternalParcelService::notFound);
        assertTeamMember(parcel.getAnnouncementId(), userId);
        if (parcel.getAnonymizedAt() != null || parcel.getPublicToken() == null) {
            // Jeton effacé avec le reste à l'anonymisation : pas de lien « /c/null », même famille que la page (410).
            throw YadonyBusinessException.localized(HttpStatus.GONE, "external-parcel-anonymized",
                    "problem.external-parcel-anonymized");
        }
        String trackingUrl = properties.trackingUrl(parcel.getPublicToken());
        String appUrl = properties.appDownloadUrl();
        Messages messages = messagesResolver.forRequest();
        return new ShareLinksResponse(trackingUrl, appUrl,
                messages.get("externalparcel.share.sender", nameOf(parcel.getSenderName()),
                        parcel.getTrackingNumber(), trackingUrl, appUrl),
                messages.get("externalparcel.share.recipient-arrival", nameOf(parcel.getRecipientName()),
                        parcel.getTrackingNumber(), trackingUrl, appUrl),
                parcel.getSenderPhone(), parcel.getRecipientPhone());
    }

    /** Photo d'un colis à venir, rangée sous {@code external_parcels/{trajet}/} ; réservée à l'équipe de départ. */
    public ExternalParcelPhotoResponse uploadPhoto(UUID announcementId, UUID userId, MultipartFile file) {
        trips.assertCanAct(announcementId, userId, Side.DEPARTURE);
        String key = storage.storeImage(file, StorageService.MediaUpload.of(
                PHOTO_PREFIX + announcementId + "/", userId, MediaPurpose.EXTERNAL_PARCEL));
        return new ExternalParcelPhotoResponse(key, storage.generatePresignedUrl(key, PHOTO_TTL));
    }

    // ── Étapes ──────────────────────────────────────────────────────────────
    //
    // Ordre des verrous, le même partout : la ligne du colis d'abord (findByIdForUpdate), puis le trajet (seulement
    // quand des kilos sont rendus, par TripPort). La création verrouille le trajet seul et n'attend jamais un colis ;
    // les lots verrouillent leurs colis par identifiant croissant et jamais le trajet. Aucun cycle d'attente possible.

    /** Remis au voyageur : {@code AT_DEPARTURE_STORE} → {@code WITH_TRAVELER}, côté départ. */
    @Transactional
    public ExternalParcelResponse handOver(UUID parcelId, UUID userId) {
        ScanRight right = rightFor(parcelId, userId, Side.DEPARTURE);
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.AT_DEPARTURE_STORE));
        handOverLocked(parcel, right);
        return toResponse(parcel);
    }

    /**
     * Arrivé : {@code WITH_TRAVELER} → {@code ARRIVED}, côté arrivée. La question « le colis est-il livré ? » est
     * due {@code deliveryQuestionDelay} après l'arrivée.
     */
    @Transactional
    public ExternalParcelResponse arrive(UUID parcelId, UUID userId) {
        ScanRight right = rightFor(parcelId, userId, Side.ARRIVAL);
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.WITH_TRAVELER));
        arriveLocked(parcel, now(), right.actorId(), right);
        return toResponse(parcel);
    }

    /** « J'ai livré » : {@code ARRIVED} → {@code DELIVERED}, côté arrivée ; la question en attente disparaît. */
    @Transactional
    public ExternalParcelResponse deliver(UUID parcelId, UUID userId) {
        ScanRight right = rightFor(parcelId, userId, Side.ARRIVAL);
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.ARRIVED));
        deliverLocked(parcel, right);
        return toResponse(parcel);
    }

    /** {@code ARRIVED} → {@code DELIVERED} sous le verrou du colis ; la question en attente disparaît. */
    private void deliverLocked(ExternalParcelEntity parcel, ScanRight right) {
        ExternalParcelStatus from = parcel.getStatus();
        LocalDateTime at = now();
        parcel.setStatus(ExternalParcelStatus.DELIVERED);
        parcel.setDeliveredAt(at);
        parcel.setDeliveryQuestionDueAt(null);
        parcels.save(parcel);
        recordStep(parcel, from, ExternalParcelEventType.DELIVERED, right.actorId(), right, at,
                ExternalParcelStepEvent.DELIVERED);
    }

    /**
     * Rendu à l'expéditeur : depuis le magasin de départ, chez le voyageur ou arrivé → {@code RETURNED}, côté arrivée
     * ({@link TripPort#assertCanAct}). Avant l'arrivée, les kilos reviennent au trajet, et seuls le créateur et le
     * porteur peuvent le rendre (spec : « voyageur, porteur, société ») : un magasinier d'arrivée n'a jamais eu ce
     * colis en main, 403.
     */
    @Transactional
    public ExternalParcelResponse returnToSender(UUID parcelId, UUID userId) {
        ScanRight right = rightFor(parcelId, userId, Side.ARRIVAL);
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.AT_DEPARTURE_STORE, ExternalParcelStatus.WITH_TRAVELER,
                ExternalParcelStatus.ARRIVED));
        returnLocked(parcel, right);
        return toResponse(parcel);
    }

    /** Colis rendu à l'expéditeur sous le verrou du colis, depuis un état qui le permet (déjà vérifié). */
    private void returnLocked(ExternalParcelEntity parcel, ScanRight right) {
        ExternalParcelStatus from = parcel.getStatus();
        boolean beforeArrival = from != ExternalParcelStatus.ARRIVED;
        if (beforeArrival && STOREKEEPER.equals(right.kind())) {
            throw forbidden();
        }
        parcel.setStatus(ExternalParcelStatus.RETURNED);
        parcel.setDeliveryQuestionDueAt(null);
        parcels.save(parcel);
        if (beforeArrival) {
            trips.releaseKg(parcel.getAnnouncementId(), parcel.getWeightKg());
        }
        recordStep(parcel, from, ExternalParcelEventType.RETURNED, right.actorId(), right, now(),
                ExternalParcelStepEvent.RETURNED);
    }

    /**
     * Réponse à la question « Avez-vous livré le colis ? » : seulement le créateur du trajet et le porteur (403 pour
     * un magasinier, qui n'est jamais interrogé), seulement sur un colis arrivé (409
     * {@code external-parcel-invalid-transition} sinon : celui qui répond ferme la question pour l'autre).
     * {@code DELIVERED} et {@code RETURNED} font ce que font « J'ai livré » et « Rendu à l'expéditeur » ;
     * {@code NOT_YET} repousse l'échéance de {@code deliveryQuestionDelay}, la tâche reposera alors la question.
     */
    @Transactional
    public ExternalParcelResponse answerDeliveryQuestion(UUID parcelId, UUID userId, DeliveryAnswer answer) {
        ScanRight right = rightFor(parcelId, userId, Side.ARRIVAL);
        if (STOREKEEPER.equals(right.kind())) {
            throw forbidden();
        }
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.ARRIVED));
        switch (answer) {
            case DELIVERED -> deliverLocked(parcel, right);
            case RETURNED -> returnLocked(parcel, right);
            case NOT_YET -> postponeQuestion(parcel, right);
        }
        return toResponse(parcel);
    }

    private void postponeQuestion(ExternalParcelEntity parcel, ScanRight right) {
        LocalDateTime dueAt = now().plus(properties.deliveryQuestionDelay());
        parcel.setDeliveryQuestionDueAt(dueAt);
        parcels.save(parcel);
        Map<String, Object> payload = new HashMap<>();
        payload.put("announcementId", parcel.getAnnouncementId().toString());
        payload.put("trackingNumber", parcel.getTrackingNumber());
        payload.put("dueAt", dueAt.toString());
        payload.put("actorKind", right.kind());
        audit.log(ENTITY, parcel.getId(), "DELIVERY_QUESTION_POSTPONED", right.actorId(), payload);
    }

    /**
     * Annulé : depuis le magasin de départ ou chez le voyageur, avant le départ du trajet → {@code CANCELLED}, côté
     * départ ; les kilos reviennent au trajet. « Parti » : trajet {@code IN_PROGRESS} ou {@code COMPLETED} (« Je
     * pars », premier transit, tâche horaire du départ), ou jour du départ passé. Le jour même, sans heure connue, le
     * colis s'annule encore : l'heure de départ est souvent absente et un colis enregistré le matin doit pouvoir être
     * rendu avant de partir. Sinon 409 {@code external-parcel-invalid-transition}.
     */
    @Transactional
    public ExternalParcelResponse cancel(UUID parcelId, UUID userId) {
        ScanRight right = rightFor(parcelId, userId, Side.DEPARTURE);
        ExternalParcelEntity parcel = lockParcel(parcelId);
        requireStatus(parcel, Set.of(ExternalParcelStatus.AT_DEPARTURE_STORE, ExternalParcelStatus.WITH_TRAVELER));
        // Colis puis trajet : l'ordre unique des verrous.
        TripView trip = trips.lockForExternalParcel(parcel.getAnnouncementId());
        if (departed(trip)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, INVALID_TRANSITION,
                    "problem.external-parcel-invalid-transition.trip-departed");
        }
        ExternalParcelStatus from = parcel.getStatus();
        parcel.setStatus(ExternalParcelStatus.CANCELLED);
        parcels.save(parcel);
        trips.releaseKg(parcel.getAnnouncementId(), parcel.getWeightKg());
        recordStep(parcel, from, ExternalParcelEventType.CANCELLED, right.actorId(), right, now(),
                ExternalParcelStepEvent.CANCELLED);
        return toResponse(parcel);
    }

    /**
     * Arrivée du trajet ({@code TripArrivedEvent}) : tous les colis du trajet encore chez le voyageur passent
     * {@code ARRIVED}, avec le même horodatage. Idempotent : un colis déjà arrivé (ou dans un autre état) n'est pas
     * touché. Transaction propre, ouverte après le commit de l'arrivée : un échec ici ne défait jamais l'arrivée des
     * colis Yadony. Drapeau éteint : rien n'est lu.
     *
     * @return nombre de colis passés {@code ARRIVED}
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int arriveWithTrip(UUID announcementId) {
        if (!properties.enabled()) {
            return 0;
        }
        LocalDateTime at = now();
        int arrived = 0;
        for (ExternalParcelEntity candidate : parcels.findByAnnouncementIdAndStatusOrderByIdAsc(announcementId,
                ExternalParcelStatus.WITH_TRAVELER)) {
            ExternalParcelEntity parcel = parcels.findByIdForUpdate(candidate.getId()).orElse(null);
            if (parcel == null || parcel.getStatus() != ExternalParcelStatus.WITH_TRAVELER) {
                continue;
            }
            arriveLocked(parcel, at, null, null);
            arrived++;
        }
        return arrived;
    }

    /**
     * Lot « Remettre les N colis » / « J'ai pris les colis » ({@code TripHandoverBatchEvent}) : les colis du trajet
     * au magasin de départ passent chez le voyageur, au nom de l'auteur du lot (son magasin dans l'étape). Le droit de
     * l'auteur est relu côté départ. Idempotent ; transaction propre après le commit du lot ; drapeau éteint : rien.
     *
     * @return nombre de colis passés {@code WITH_TRAVELER}
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int handOverWithBatch(UUID announcementId, UUID actorId) {
        if (!properties.enabled()) {
            return 0;
        }
        List<ExternalParcelEntity> atStore = parcels.findByAnnouncementIdAndStatusOrderByIdAsc(announcementId,
                ExternalParcelStatus.AT_DEPARTURE_STORE);
        if (atStore.isEmpty()) {
            return 0;
        }
        ScanRight right = trips.assertCanAct(announcementId, actorId, Side.DEPARTURE);
        int handed = 0;
        for (ExternalParcelEntity candidate : atStore) {
            ExternalParcelEntity parcel = parcels.findByIdForUpdate(candidate.getId()).orElse(null);
            if (parcel == null || parcel.getStatus() != ExternalParcelStatus.AT_DEPARTURE_STORE) {
                continue;
            }
            handOverLocked(parcel, right);
            handed++;
        }
        return handed;
    }

    private void handOverLocked(ExternalParcelEntity parcel, ScanRight right) {
        ExternalParcelStatus from = parcel.getStatus();
        parcel.setStatus(ExternalParcelStatus.WITH_TRAVELER);
        parcels.save(parcel);
        recordStep(parcel, from, ExternalParcelEventType.HANDED_TO_TRAVELER, right.actorId(), right, now(),
                ExternalParcelStepEvent.HANDED_OVER);
    }

    /** {@code right} nul : arrivée du trajet entier, sans auteur ni magasin connus. */
    private void arriveLocked(ExternalParcelEntity parcel, LocalDateTime at, UUID actorId, ScanRight right) {
        ExternalParcelStatus from = parcel.getStatus();
        parcel.setStatus(ExternalParcelStatus.ARRIVED);
        parcel.setArrivedAt(at);
        parcel.setDeliveryQuestionDueAt(at.plus(properties.deliveryQuestionDelay()));
        parcels.save(parcel);
        recordStep(parcel, from, ExternalParcelEventType.ARRIVED, actorId, right, at, ExternalParcelStepEvent.ARRIVED);
    }

    /** Étape en table, audit (sans nom ni téléphone) et push aux comptes rattachés, s'il y en a. */
    private void recordStep(ExternalParcelEntity parcel, ExternalParcelStatus from, ExternalParcelEventType type,
                            UUID actorId, ScanRight right, LocalDateTime at, String step) {
        UUID storeId = right != null ? right.storeIdOrNull() : null;
        events.save(new ExternalParcelEventEntity(parcel.getId(), type, actorId, storeId, at));
        Map<String, Object> payload = new HashMap<>();
        payload.put("announcementId", parcel.getAnnouncementId().toString());
        payload.put("trackingNumber", parcel.getTrackingNumber());
        payload.put("from", from.name());
        payload.put("status", parcel.getStatus().name());
        payload.put("actorKind", right != null ? right.kind() : "TRIP_ARRIVAL");
        if (storeId != null) {
            payload.put("storeId", storeId.toString());
        }
        audit.log(ENTITY, parcel.getId(), type.name(), actorId, payload);
        if (CLOSING_STEPS.contains(type)) {
            // Le trajet parti se termine quand son dernier colis, Yadony ou hors Yadony, est clos (matching/).
            eventPublisher.publishEvent(new ExternalParcelClosedEvent(parcel.getAnnouncementId(), parcel.getId()));
        }
        if (parcel.getSenderUserId() != null || parcel.getRecipientUserId() != null) {
            eventPublisher.publishEvent(new ExternalParcelStepEvent(parcel.getId(), parcel.getTrackingNumber(), step,
                    parcel.getSenderUserId(), parcel.getRecipientUserId()));
        }
    }

    /**
     * Droit d'agir sur le colis, du côté demandé, lu avant le verrou du colis : un tiers ne tient jamais le verrou.
     * Le colis est relu sous verrou ensuite ({@link #lockParcel}).
     */
    private ScanRight rightFor(UUID parcelId, UUID userId, Side side) {
        ExternalParcelEntity parcel = parcels.findById(parcelId).orElseThrow(ExternalParcelService::notFound);
        return trips.assertCanAct(parcel.getAnnouncementId(), userId, side);
    }

    private ExternalParcelEntity lockParcel(UUID parcelId) {
        return parcels.findByIdForUpdate(parcelId).orElseThrow(ExternalParcelService::notFound);
    }

    /**
     * 409 {@code external-parcel-invalid-transition} si le colis n'est pas dans un état qui permet l'étape. Le détail
     * dit l'état en clair, dans la langue de la requête (« le colis est encore chez le voyageur »), une clé par état ;
     * l'état brut part dans la propriété {@code parcelStatus} pour l'app, jamais dans le texte montré.
     */
    private static void requireStatus(ExternalParcelEntity parcel, Set<ExternalParcelStatus> allowed) {
        if (!allowed.contains(parcel.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, INVALID_TRANSITION,
                    "problem.external-parcel-invalid-transition." + parcel.getStatus().name(),
                    Map.of("parcelStatus", parcel.getStatus().name()));
        }
    }

    private boolean departed(TripView trip) {
        if (DEPARTED_TRIP_STATUSES.contains(trip.status())) {
            return true;
        }
        return trip.departureAt() != null && trip.departureAt().toLocalDate().isBefore(now().toLocalDate());
    }

    /**
     * Équipe du trajet : droit du côté départ, sinon du côté arrivée (le magasinier d'arrivée voit les colis qu'il
     * recevra). Le premier refus est celui rendu. Appelé hors transaction : un refus attrapé ici ne doit pas marquer
     * une transaction englobante en échec.
     */
    private void assertTeamMember(UUID announcementId, UUID userId) {
        try {
            trips.assertCanAct(announcementId, userId, Side.DEPARTURE);
        } catch (YadonyBusinessException departureRefusal) {
            if (departureRefusal.getStatus() != HttpStatus.FORBIDDEN) {
                throw departureRefusal;
            }
            try {
                trips.assertCanAct(announcementId, userId, Side.ARRIVAL);
            } catch (YadonyBusinessException arrivalRefusal) {
                throw departureRefusal;
            }
        }
    }

    private static void assertEligible(TripView trip) {
        if (!ELIGIBLE_TRIP_STATUSES.contains(trip.status()) || !trip.perKg() || trip.dedicated()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                    "external-parcel-trip-not-eligible", "problem.external-parcel-trip-not-eligible");
        }
    }

    private static ExternalParcelStatus initialStatus(ScanRight right) {
        return STOREKEEPER.equals(right.kind())
                ? ExternalParcelStatus.AT_DEPARTURE_STORE : ExternalParcelStatus.WITH_TRAVELER;
    }

    private String e164(String raw, String countryCodeOrNull) {
        return phones.toE164(raw, countryCodeOrNull).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-phone",
                        "problem.invalid-phone"));
    }

    private ExternalParcelResponse toResponse(ExternalParcelEntity p) {
        String photoUrl = p.getAnonymizedAt() == null && p.getPhotoKey() != null && !p.getPhotoKey().isBlank()
                ? storage.generatePresignedUrl(p.getPhotoKey(), PHOTO_TTL) : null;
        return new ExternalParcelResponse(p.getId(), p.getAnnouncementId(), p.getTrackingNumber(),
                p.getStatus().name(), p.getWeightKg(), p.getContentCategory(), photoUrl, p.getSenderName(),
                p.getSenderPhone(), p.getRecipientName(), p.getRecipientPhone(), p.getCreatedAt(), p.getArrivedAt(),
                p.getDeliveredAt());
    }

    private static String nameOf(String name) {
        return name == null ? "" : name;
    }

    private static YadonyBusinessException forbidden() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                "problem.forbidden.autorise-effectuer-action");
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "external-parcel-not-found",
                "problem.external-parcel-not-found");
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
