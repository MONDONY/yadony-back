package com.yadony.api.ratings;

import com.yadony.api.common.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Publication en double aveugle : la note d'une demande reste cachée au noté tant que l'autre partie du même trajet
 * n'a pas donné la sienne. Les deux notes paraissent alors ensemble. Une demande en suspens ({@code onHold},
 * litige) bloque la publication des deux côtés.
 */
@Service
public class RatingPublicationService {

    private static final Logger log = LoggerFactory.getLogger(RatingPublicationService.class);

    private final RatingRequestRepository requestRepository;
    private final RatingRepository ratingRepository;
    private final RatingService ratingService;
    private final AuditService auditService;

    public RatingPublicationService(RatingRequestRepository requestRepository,
                                    RatingRepository ratingRepository,
                                    RatingService ratingService,
                                    AuditService auditService) {
        this.requestRepository = requestRepository;
        this.ratingRepository = ratingRepository;
        this.ratingService = ratingService;
        this.auditService = auditService;
    }

    /**
     * Publie la note de {@code r} et celle de sa demande miroir (noteur et noté inversés, même trajet) si aucune des
     * deux n'est en suspens et si le miroir a reçu son avis, n'existe pas ou est échu.
     *
     * @return true si la note de {@code r} est publiée à l'issue de l'appel
     */
    @Transactional
    public boolean tryPublish(RatingRequestEntity r) {
        if (r.getStatus() != RatingRequestStatus.DONE || r.getRatingId() == null || r.isOnHold()) {
            return false;
        }
        Optional<RatingRequestEntity> mirror = requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(
                r.getRatedUserId(), r.getRaterId(), r.getAnnouncementId());
        if (mirror.isPresent() && mirror.get().isOnHold()) {
            return false;
        }
        // Un miroir échu (EXPIRED, ou PENDING au-delà de son échéance mais pas encore balayé) compte comme absent :
        // l'autre partie n'a plus le droit de donner son avis, on n'attend plus.
        if (mirror.isPresent() && mirror.get().getStatus() == RatingRequestStatus.PENDING
                && mirror.get().getExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return false;
        }
        List<UUID> ratingIds = new ArrayList<>();
        ratingIds.add(r.getRatingId());
        mirror.filter(m -> m.getStatus() == RatingRequestStatus.DONE)
                .map(RatingRequestEntity::getRatingId).ifPresent(ratingIds::add);
        publish(ratingIds);
        ratingService.recalculateAverageRating(r.getRatedUserId());
        ratingService.recalculateAverageRating(r.getRaterId());
        return true;
    }

    /** Échéance : publie la note de {@code r} sans attendre l'autre partie, sauf si la demande est en suspens. */
    @Transactional
    public void forcePublish(RatingRequestEntity r) {
        if (r.isOnHold() || r.getRatingId() == null) {
            return;
        }
        if (publish(List.of(r.getRatingId())) > 0) {
            ratingService.recalculateAverageRating(r.getRatedUserId());
        }
    }

    private int publish(List<UUID> ratingIds) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        int published = 0;
        for (UUID ratingId : ratingIds) {
            RatingEntity rating = ratingRepository.findById(ratingId).orElse(null);
            if (rating == null || rating.getPublishedAt() != null) {
                continue;
            }
            rating.setPublishedAt(now);
            ratingRepository.save(rating);
            auditService.log("RATING", rating.getId(), "RATING_PUBLISHED", null,
                    Map.of("ratingRequestId", String.valueOf(rating.getRatingRequestId()),
                            "ratedUserId", rating.getRatedUserId().toString()));
            published++;
            log.info("Rating published: rating={} request={}", rating.getId(), rating.getRatingRequestId());
        }
        return published;
    }
}
