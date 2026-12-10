package com.yadony.api.ratings;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.ratings.dto.RatingRequestResponse;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * File des avis à donner d'un utilisateur : ses demandes {@code PENDING} non échues, la plus ancienne livraison
 * d'abord. Une demande dont l'autre partie est supprimée, bloquée ou qui a bloqué le lecteur n'apparaît pas
 * (même règle silencieuse que le profil public), ni celle dont le trajet a disparu.
 */
@Service
public class RatingRequestQueryService {

    private static final Logger log = LoggerFactory.getLogger(RatingRequestQueryService.class);

    /** Durée de validité de l'URL signée de la photo de livraison. */
    static final Duration PHOTO_TTL = Duration.ofHours(1);

    private final UserRepository userRepository;
    private final RatingRequestRepository requestRepository;
    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final TrackingEventRepository trackingEventRepository;
    private final BlockVisibility blockVisibility;
    private final StorageService storageService;

    public RatingRequestQueryService(UserRepository userRepository,
                                     RatingRequestRepository requestRepository,
                                     AnnouncementRepository announcementRepository,
                                     BidRepository bidRepository,
                                     TrackingEventRepository trackingEventRepository,
                                     BlockVisibility blockVisibility,
                                     StorageService storageService) {
        this.userRepository = userRepository;
        this.requestRepository = requestRepository;
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.trackingEventRepository = trackingEventRepository;
        this.blockVisibility = blockVisibility;
        this.storageService = storageService;
    }

    @Transactional(readOnly = true)
    public List<RatingRequestResponse> listForUser(String firebaseUid) {
        UserEntity caller = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // Le repository filtre déjà ; on garde le filtre ici pour que la règle tienne même si la requête change.
        List<RatingRequestEntity> requests = requestRepository.findPendingForRater(caller.getId(), now).stream()
                .filter(r -> r.getStatus() == RatingRequestStatus.PENDING && r.getExpiresAt().isAfter(now))
                .sorted(Comparator.comparing(RatingRequestEntity::getLastDeliveredAt))
                .toList();
        if (requests.isEmpty()) {
            return List.of();
        }

        Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(caller.getId());
        Map<UUID, UserEntity> others = userRepository.findAllById(
                        requests.stream().map(RatingRequestEntity::getRatedUserId).distinct().toList()).stream()
                .filter(u -> u.getDeletedAt() == null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        Map<UUID, AnnouncementEntity> trips = announcementRepository.findAllById(
                        requests.stream().map(RatingRequestEntity::getAnnouncementId).distinct().toList()).stream()
                .collect(Collectors.toMap(AnnouncementEntity::getId, Function.identity(), (a, b) -> a));

        List<RatingRequestEntity> candidates = requests.stream()
                .filter(r -> others.containsKey(r.getRatedUserId()) && !hidden.contains(r.getRatedUserId()))
                .filter(r -> trips.containsKey(r.getAnnouncementId()))
                .toList();
        if (candidates.isEmpty()) {
            return List.of();
        }

        // Colis et photos de toute la file en une requête chacun : le coût ne dépend pas du nombre de demandes.
        List<UUID> allBidIds = candidates.stream().flatMap(r -> r.getBidIds().stream()).distinct().toList();
        Map<UUID, BidEntity> bids = allBidIds.isEmpty() ? Map.of()
                : bidRepository.findAllById(allBidIds).stream()
                        .collect(Collectors.toMap(BidEntity::getId, Function.identity(), (a, b) -> a));
        // Une demande dont tous les colis ont disparu (supprimés) ne se note plus : elle n'apparaît pas.
        List<RatingRequestEntity> kept = candidates.stream()
                .filter(r -> r.getBidIds().stream().anyMatch(bids::containsKey))
                .toList();
        if (kept.isEmpty()) {
            return List.of();
        }
        List<TrackingEventEntity> photos = bids.isEmpty() ? List.of()
                : trackingEventRepository.findLivePhotosByBidIdsAndType(bids.keySet(), TrackingEventType.ARRIVEE);

        return kept.stream()
                .map(r -> toResponse(r, others.get(r.getRatedUserId()), trips.get(r.getAnnouncementId()), bids, photos))
                .toList();
    }

    /**
     * {@code bidIds}, nombre de colis et poids ne portent que sur les colis effectivement chargés (un colis supprimé
     * n'est compté nulle part), pour que {@code parcelCount == bidIds.size()}.
     */
    private RatingRequestResponse toResponse(RatingRequestEntity r, UserEntity other, AnnouncementEntity trip,
                                             Map<UUID, BidEntity> allBids, List<TrackingEventEntity> photos) {
        List<UUID> bidIds = r.getBidIds().stream().filter(allBids::containsKey).sorted().toList();
        BigDecimal totalWeight = bidIds.stream()
                .map(id -> allBids.get(id).getWeightKg())
                .filter(w -> w != null)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return new RatingRequestResponse(
                r.getId(),
                r.getRaterRole().name(),
                new RatingRequestResponse.OtherParty(other.getId(), other.publicDisplayName(),
                        other.getAvatarUrl(), other.getKycStatus() == KycStatus.VERIFIED),
                new RatingRequestResponse.Trip(trip.getDepartureCity(), trip.getArrivalCity(),
                        trip.getDepartureDate()),
                bidIds.size(),
                totalWeight,
                r.getLastDeliveredAt(),
                r.getExpiresAt(),
                deliveryPhotoUrl(Set.copyOf(bidIds), photos),
                bidIds);
    }

    /** Photo de livraison la plus récente parmi ces colis, signée ; null sans photo ou si le stockage échoue. */
    private String deliveryPhotoUrl(Set<UUID> bidIds, List<TrackingEventEntity> photos) {
        String key = photos.stream()
                .filter(e -> bidIds.contains(e.getBidId()))
                .map(TrackingEventEntity::getPhotoUrl)
                .findFirst()
                .orElse(null);
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            return storageService.generatePresignedUrl(key, PHOTO_TTL);
        } catch (RuntimeException e) {
            // Seul le type d'erreur est journalisé : un message de stockage peut citer l'URL signée.
            log.warn("Photo de livraison non signable pour la file des avis : {}", e.getClass().getSimpleName());
            return null;
        }
    }
}
