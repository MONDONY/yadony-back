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

import java.time.Duration;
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
 * différent, côté déjà pris par un autre compte) rend le même 403 {@code external-parcel-not-yours} : aucun oracle
 * d'existence. Le numéro de confiance est résolu avant la recherche du colis, pour que le temps de réponse ne dise
 * pas non plus si le numéro existe. Le point d'accès est borné par compte ({@code RateLimitRule}).
 *
 * <p>Contrairement au rattrapage automatique ({@link ExternalParcelLinker#catchUp}), le rattachement par numéro vaut
 * pour tout âge et tout état : un colis livré se retrouve dans l'historique.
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

    public MyExternalParcelsService(ExternalParcelRepository parcels, ExternalParcelLinker linker,
                                    ExternalParcelTimeline timeline, ExternalParcelsProperties properties,
                                    PhonePort phones, TripPort trips, UserRepository users, StorageService storage,
                                    MessagesResolver messagesResolver) {
        this.parcels = parcels;
        this.linker = linker;
        this.timeline = timeline;
        this.properties = properties;
        this.phones = phones;
        this.trips = trips;
        this.users = users;
        this.storage = storage;
        this.messagesResolver = messagesResolver;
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
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(found.get().getId()).orElseThrow(
                MyExternalParcelsService::notYours);
        linker.linkFreeSides(parcel, userId, key, "CLAIM");
        boolean mine = userId.equals(parcel.getSenderUserId()) || userId.equals(parcel.getRecipientUserId());
        if (!mine || parcel.getAnonymizedAt() != null) {
            throw notYours();
        }
        return toResponse(parcel, userId, messagesResolver.forRequest(), new HashMap<>(), new HashMap<>());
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
