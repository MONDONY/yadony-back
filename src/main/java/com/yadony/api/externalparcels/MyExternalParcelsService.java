package com.yadony.api.externalparcels;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.externalparcels.dto.MyExternalParcelResponse;
import com.yadony.api.externalparcels.dto.MyExternalParcelResponse.StepDto;
import com.yadony.api.externalparcels.port.PhonePort;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * « Mes colis » hors Yadony : les colis rattachés au compte (expéditeur ou destinataire) et « Ajouter à mes colis »
 * par numéro de suivi.
 *
 * <p>Rattachement par numéro : le numéro de suivi ne suffit jamais, le numéro de confiance du compte doit être celui
 * du côté demandé. Tout refus (numéro mal formé ou inconnu, colis anonymisé, compte sans numéro de confiance, numéro
 * différent, côté déjà pris par un autre compte, colis trop ancien ou clos depuis trop longtemps) rend le même 403
 * {@code external-parcel-not-yours} : le corps ne dit jamais si le numéro existe. Le numéro de confiance est résolu
 * avant la recherche du colis, et un colis sans rapport avec ce numéro est refusé avant tout verrou, ce qui réduit
 * l'écart de temps entre les refus sans le supprimer (un colis qui correspond prend un verrou de plus) ; la limite
 * par compte ({@code RateLimitRule}) borne ce qu'un essai répété pourrait en tirer.
 *
 * <p>Fenêtre : un numéro de téléphone réattribué à une autre personne ne doit pas lui rendre les colis de l'ancien
 * titulaire. Un nouveau rattachement n'est donc accepté que pour un colis créé depuis moins de
 * {@code claimMaxAge} (90 jours) et ouvert, ou clos depuis moins de {@code claimClosedGrace} (30 jours). Instant de
 * clôture : celui de la dernière étape {@code DELIVERED} / {@code RETURNED} / {@code CANCELLED} (la table des étapes),
 * à défaut {@code delivered_at}, à défaut {@code updated_at}. Pas {@code updated_at} d'abord : un rattachement le
 * ferait avancer et prolongerait la fenêtre à chaque essai. Un compte déjà rattaché au colis le retrouve toujours
 * (idempotent). Le rattrapage automatique ({@link ExternalParcelLinker#catchUp}) est plus strict : colis ouverts de
 * moins de 30 jours.
 */
@Service
public class MyExternalParcelsService {

    static final String NOT_YOURS = "external-parcel-not-yours";
    private static final int MAX_LISTED = 100;
    private static final Duration PHOTO_TTL = Duration.ofHours(1);
    /** « DON-ABCD1234 » ; le tiret peut manquer (« DONABCD1234 »). */
    private static final Pattern TRACKING_NUMBER = Pattern.compile("DON-?([A-Z0-9]{8})");

    private final ExternalParcelRepository parcels;
    private final ExternalParcelLinker linker;
    private final ExternalParcelTimeline timeline;
    private final ExternalParcelsProperties properties;
    private final PhonePort phones;
    private final TripPort trips;
    private final UserRepository users;
    private final StorageService storage;
    private final MessagesResolver messagesResolver;
    private final ExternalParcelEventRepository events;
    private final Clock clock;

    public MyExternalParcelsService(ExternalParcelRepository parcels, ExternalParcelLinker linker,
                                    ExternalParcelTimeline timeline, ExternalParcelsProperties properties,
                                    PhonePort phones, TripPort trips, UserRepository users, StorageService storage,
                                    MessagesResolver messagesResolver, ExternalParcelEventRepository events,
                                    Clock clock) {
        this.parcels = parcels;
        this.linker = linker;
        this.timeline = timeline;
        this.properties = properties;
        this.phones = phones;
        this.trips = trips;
        this.users = users;
        this.storage = storage;
        this.messagesResolver = messagesResolver;
        this.events = events;
        this.clock = clock;
    }

    /** Identifiant de l'appelant ; compte inconnu : 404 {@code user-not-found}. */
    public UUID callerId(String firebaseUid) {
        return users.findIdByFirebaseUid(firebaseUid).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    /** Les colis du compte, le plus récent d'abord. */
    @Transactional(readOnly = true)
    public List<MyExternalParcelResponse> list(UUID userId) {
        Messages messages = messagesResolver.forRequest();
        Map<UUID, Optional<TripView>> tripCache = new HashMap<>();
        Map<UUID, Optional<String>> travelerCache = new HashMap<>();
        return parcels.findLinkedTo(userId, PageRequest.of(0, MAX_LISTED)).stream()
                .map(p -> toResponse(p, userId, messages, tripCache, travelerCache)).toList();
    }

    /**
     * Rattache au compte les côtés du colis qui portent son numéro de confiance. Idempotent. Refus : 403
     * {@code external-parcel-not-yours}, toujours la même réponse.
     */
    @Transactional
    public MyExternalParcelResponse claim(UUID userId, String rawTrackingNumber) {
        Optional<String> trusted = phones.trustedPhoneOf(userId);
        String key = trusted.map(phones::digitsKey).orElse(null);
        Optional<String> number = normalize(rawTrackingNumber);
        Optional<ExternalParcelEntity> found = number.flatMap(parcels::findByTrackingNumber);
        if (key == null || key.isBlank() || found.isEmpty() || found.get().getAnonymizedAt() != null) {
            throw notYours();
        }
        // Refus avant le verrou : aucune clé du colis ne correspond au numéro de confiance et le compte n'y est pas.
        ExternalParcelEntity seen = found.get();
        if (!key.equals(seen.getSenderPhoneKey()) && !key.equals(seen.getRecipientPhoneKey())
                && !isLinkedTo(seen, userId)) {
            throw notYours();
        }
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(seen.getId()).orElseThrow(
                MyExternalParcelsService::notYours);
        if (parcel.getAnonymizedAt() != null) {
            throw notYours();
        }
        // Un compte déjà rattaché retrouve son colis quel que soit son âge ; un nouveau rattachement a sa fenêtre.
        if (claimable(parcel)) {
            linker.linkFreeSides(parcel, userId, key, "CLAIM");
        }
        if (!isLinkedTo(parcel, userId)) {
            throw notYours();
        }
        return toResponse(parcel, userId, messagesResolver.forRequest(), new HashMap<>(), new HashMap<>());
    }

    private static boolean isLinkedTo(ExternalParcelEntity parcel, UUID userId) {
        return userId.equals(parcel.getSenderUserId()) || userId.equals(parcel.getRecipientUserId());
    }

    /** Colis créé depuis moins de {@code claimMaxAge} et ouvert, ou clos depuis moins de {@code claimClosedGrace}. */
    private boolean claimable(ExternalParcelEntity parcel) {
        LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
        if (parcel.getCreatedAt() == null || parcel.getCreatedAt().isBefore(now.minus(properties.claimMaxAge()))) {
            return false;
        }
        if (!ExternalParcelLinker.CLOSED.contains(parcel.getStatus())) {
            return true;
        }
        return !closedAt(parcel).isBefore(now.minus(properties.claimClosedGrace()));
    }

    private LocalDateTime closedAt(ExternalParcelEntity parcel) {
        ExternalParcelEventType closing = ExternalParcelEventType.valueOf(parcel.getStatus().name());
        return events.findFirstByExternalParcelIdAndTypeOrderByOccurredAtDesc(parcel.getId(), closing)
                .map(ExternalParcelEventEntity::getOccurredAt)
                .orElseGet(() -> parcel.getStatus() == ExternalParcelStatus.DELIVERED
                        && parcel.getDeliveredAt() != null ? parcel.getDeliveredAt() : parcel.getUpdatedAt());
    }

    /** « don 77b1mn3p » → {@code DON-77B1MN3P} ; vide si ce n'est pas un numéro de suivi. */
    static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        Matcher m = TRACKING_NUMBER.matcher(raw.replaceAll("\\s+", "").toUpperCase(Locale.ROOT));
        return m.matches() ? Optional.of("DON-" + m.group(1)) : Optional.empty();
    }

    private MyExternalParcelResponse toResponse(ExternalParcelEntity p, UUID userId, Messages messages,
                                                Map<UUID, Optional<TripView>> tripCache,
                                                Map<UUID, Optional<String>> travelerCache) {
        boolean sender = userId.equals(p.getSenderUserId());
        Optional<TripView> trip = tripCache.computeIfAbsent(p.getAnnouncementId(), trips::findForPublicPage);
        Optional<String> traveler = travelerCache.computeIfAbsent(p.getAnnouncementId(), trips::travelerFirstName);
        String photoUrl = p.getAnonymizedAt() == null && p.getPhotoKey() != null && !p.getPhotoKey().isBlank()
                ? storage.generatePresignedUrl(p.getPhotoKey(), PHOTO_TTL) : null;
        List<StepDto> steps = timeline.of(p.getId(), messages).stream()
                .map(e -> new StepDto(e.type(), e.label(), e.at())).toList();
        return new MyExternalParcelResponse(p.getId(), p.getTrackingNumber(), sender ? "SENDER" : "RECIPIENT",
                p.getStatus().name(), trip.map(TripView::departureCity).orElse(null),
                trip.map(TripView::arrivalCity).orElse(null), trip.map(TripView::departureAt).orElse(null),
                p.getWeightKg(), p.getContentCategory(), photoUrl,
                ExternalParcelPageController.firstName(sender ? p.getRecipientName() : p.getSenderName()),
                traveler.orElse(null), properties.trackingUrl(p.getPublicToken()), steps);
    }

    private static YadonyBusinessException notYours() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, NOT_YOURS, "problem.external-parcel-not-yours");
    }
}
