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
import com.yadony.api.externalparcels.dto.ExternalParcelPhotoResponse;
import com.yadony.api.externalparcels.dto.ExternalParcelResponse;
import com.yadony.api.externalparcels.dto.ShareLinksResponse;
import com.yadony.api.externalparcels.port.PhonePort;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.ScanRight;
import com.yadony.api.externalparcels.port.TripPort.Side;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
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
 * Colis confiés hors Yadony, côté transport : création, liste et liens de partage.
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

    private static final Set<String> ELIGIBLE_TRIP_STATUSES = Set.of("ACTIVE", "FULL", "IN_PROGRESS");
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
    private final Clock clock;

    public ExternalParcelService(ExternalParcelRepository parcels, ExternalParcelEventRepository events,
                                 TripPort trips, PhonePort phones, TrackingNumberAllocator trackingNumbers,
                                 AuditService audit, StorageService storage, UserRepository users,
                                 ExternalParcelsProperties properties, MessagesResolver messagesResolver,
                                 Clock clock) {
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
        ExternalParcelEntity parcel = new ExternalParcelEntity(announcementId, userId, trackingNumbers.allocate(),
                token, ExternalParcelTokens.hash(token), photoKey, weight, category);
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
     * trajet ; un colis inconnu donne 404 {@code external-parcel-not-found}.
     */
    public ShareLinksResponse share(UUID parcelId, UUID userId) {
        ExternalParcelEntity parcel = parcels.findById(parcelId).orElseThrow(ExternalParcelService::notFound);
        assertTeamMember(parcel.getAnnouncementId(), userId);
        String trackingUrl = trimTrailingSlash(properties.publicBaseUrl()) + "/c/" + parcel.getPublicToken();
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
        return "STOREKEEPER".equals(right.kind())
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

    private static String trimTrailingSlash(String base) {
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "external-parcel-not-found",
                "problem.external-parcel-not-found");
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
