package com.yadony.api.ratings;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.ratings.dto.RatingItemResponse;
import com.yadony.api.ratings.dto.RatingRequestSubmitRequest;
import com.yadony.api.ratings.dto.RatingSubmitResponse;
import com.yadony.api.ratings.dto.RatingRequest;
import com.yadony.api.ratings.dto.RatingResponse;
import com.yadony.api.ratings.dto.RecipientRatingRequest;
import com.yadony.api.ratings.dto.TravelerRatingRequest;
import com.yadony.api.ratings.dto.UserRatingsSummaryResponse;
import com.yadony.api.ratings.dto.PendingRatingResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import com.yadony.api.ratings.events.RatingCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class RatingService {

    private static final Logger log = LoggerFactory.getLogger(RatingService.class);
    private static final int RATING_WINDOW_DAYS = 7;

    private final RatingRepository ratingRepository;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final CancellationRepository cancellationRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final BlockVisibility blockVisibility;
    private final RatingRequestRepository requestRepository;
    private final RatingTagPolicy tagPolicy;
    private final RatingPublicationService publicationService;

    /**
     * {@code publicationService} est injecté en {@link Lazy} : il dépend lui-même de ce service pour recalculer les
     * moyennes, et le mandataire paresseux rompt le cycle.
     */
    public RatingService(RatingRepository ratingRepository,
                         BidRepository bidRepository,
                         AnnouncementRepository announcementRepository,
                         UserRepository userRepository,
                         CancellationRepository cancellationRepository,
                         AuditService auditService,
                         ApplicationEventPublisher eventPublisher,
                         BlockVisibility blockVisibility,
                         RatingRequestRepository requestRepository,
                         RatingTagPolicy tagPolicy,
                         @Lazy RatingPublicationService publicationService) {
        this.ratingRepository = ratingRepository;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.cancellationRepository = cancellationRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.blockVisibility = blockVisibility;
        this.requestRepository = requestRepository;
        this.tagPolicy = tagPolicy;
        this.publicationService = publicationService;
    }

    /**
     * L'expéditeur peut noter le voyageur si la livraison est confirmée (COMPLETED) OU si,
     * après une annulation post-remise par le voyageur (D5), le colis a bien été restitué
     * ({@code returnedAt != null}).
     */
    private boolean senderMayRate(BidEntity bid) {
        return bid.getStatus() == BidStatus.COMPLETED || bid.getReturnedAt() != null;
    }

    /**
     * Le voyageur peut noter l'expéditeur si la livraison est confirmée (COMPLETED) OU si un
     * no-show expéditeur a été confirmé pour ce bid (D6 : droit de notation/commentaire).
     */
    private boolean travelerMayRate(BidEntity bid) {
        if (bid.getStatus() == BidStatus.COMPLETED) {
            return true;
        }
        return cancellationRepository.findByBidId(bid.getId())
                .map(c -> CancellationReason.SENDER_NO_SHOW.name().equals(c.getReason())
                        && c.getNoShowStatus() == CancellationStatus.CONFIRMED)
                .orElse(false);
    }

    // Story 9.1 — Notation par l'expéditeur authentifié
    @Transactional
    public RatingResponse createRating(String firebaseUid, RatingRequest request) {
        UserEntity sender = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));

        BidEntity bid = bidRepository.findById(request.bidId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.shipment"));

        if (!bid.getSenderId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.rating-not-sender");
        }

        if (!senderMayRate(bid)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-delivered",
                    "problem.rating.not-delivered");
        }

        if (bid.getUpdatedAt().isBefore(LocalDateTime.now(ZoneOffset.UTC).minusDays(RATING_WINDOW_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "rating-window-expired",
                    "problem.rating.window-expired");
        }

        if (ratingRepository.existsByBidIdAndRaterId(bid.getId(), sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-rated",
                    "problem.rating.already-rated-traveler-shipment");
        }

        UUID travelerId = resolveTravelerId(bid);

        RatingEntity rating = new RatingEntity();
        rating.setRaterId(sender.getId());
        rating.setRatedUserId(travelerId);
        rating.setBidId(bid.getId());
        rating.setStars(request.stars());
        rating.setComment(request.comment());
        // Anciens parcours : pas de double aveugle, la note est publiée tout de suite.
        rating.setPublishedAt(LocalDateTime.now(ZoneOffset.UTC));
        ratingRepository.save(rating);

        recalculateAverageRating(travelerId);

        auditService.log("RATING", rating.getId(), "RATING_CREATED", sender.getId(),
                Map.of("bidId", bid.getId().toString(), "stars", request.stars()));

        eventPublisher.publishEvent(new RatingCreatedEvent(rating.getId(), travelerId, sender.getId(), request.stars()));

        log.info("Rating created: bid={} rater={} stars={}", bid.getId(), sender.getId(), request.stars());
        return toResponse(rating);
    }

    // Story 9.2 — Notation par le destinataire sans compte
    @Transactional
    public RatingResponse createRecipientRating(RecipientRatingRequest request) {
        BidEntity bid = bidRepository.findByTrackingToken(request.trackingToken())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.tracking-link"));

        if (bid.getStatus() != BidStatus.COMPLETED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-delivered",
                    "problem.rating.not-delivered-short");
        }

        if (ratingRepository.existsByBidIdAndTrackingToken(bid.getId(), request.trackingToken())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-rated",
                    "problem.rating.already-rated-traveler");
        }

        UUID travelerId = resolveTravelerId(bid);

        RatingEntity rating = new RatingEntity();
        rating.setRatedUserId(travelerId);
        rating.setBidId(bid.getId());
        rating.setTrackingToken(request.trackingToken());
        rating.setStars(request.stars());
        rating.setComment(request.comment());
        // Anciens parcours : pas de double aveugle, la note est publiée tout de suite.
        rating.setPublishedAt(LocalDateTime.now(ZoneOffset.UTC));
        ratingRepository.save(rating);

        recalculateAverageRating(travelerId);

        auditService.log("RATING", rating.getId(), "RECIPIENT_RATING_CREATED", null,
                Map.of("bidId", bid.getId().toString(), "stars", request.stars()));

        eventPublisher.publishEvent(new RatingCreatedEvent(rating.getId(), travelerId, null, request.stars()));

        log.info("Recipient rating created: bid={} stars={}", bid.getId(), request.stars());
        return toResponse(rating);
    }

    // Story 9.3 — Notation par le voyageur authentifié (expéditeur noté)
    @Transactional
    public RatingResponse createTravelerRating(String firebaseUid, TravelerRatingRequest request) {
        UserEntity traveler = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));

        BidEntity bid = bidRepository.findById(request.bidId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.shipment"));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "data-inconsistency",
                        "problem.data-inconsistency.announcement-shipment"));

        if (!announcement.getTravelerId().equals(traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.rating-not-traveler");
        }

        if (!travelerMayRate(bid)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-delivered",
                    "problem.rating.not-delivered");
        }

        if (bid.getUpdatedAt().isBefore(LocalDateTime.now(ZoneOffset.UTC).minusDays(RATING_WINDOW_DAYS))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "rating-window-expired",
                    "problem.rating.window-expired");
        }

        if (ratingRepository.existsByBidIdAndRaterId(bid.getId(), traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-rated",
                    "problem.rating.already-rated-sender");
        }

        UUID senderId = bid.getSenderId();

        RatingEntity rating = new RatingEntity();
        rating.setRaterId(traveler.getId());
        rating.setRatedUserId(senderId);
        rating.setBidId(bid.getId());
        rating.setStars(request.stars());
        rating.setComment(request.comment());
        // Anciens parcours : pas de double aveugle, la note est publiée tout de suite.
        rating.setPublishedAt(LocalDateTime.now(ZoneOffset.UTC));
        ratingRepository.save(rating);

        recalculateAverageRating(senderId);

        auditService.log("RATING", rating.getId(), "TRAVELER_RATING_CREATED", traveler.getId(),
                Map.of("bidId", bid.getId().toString(), "stars", request.stars()));

        eventPublisher.publishEvent(new RatingCreatedEvent(rating.getId(), senderId, traveler.getId(), request.stars()));

        log.info("Traveler rating created: bid={} rater={} stars={}", bid.getId(), traveler.getId(), request.stars());
        return toResponse(rating);
    }

    /**
     * Avis donné sur une demande de la file ({@code POST /ratings/requests/{id}}) : cases contrôlées selon le rôle et
     * les étoiles. 404 si la demande n'est pas celle de l'appelant (on ne révèle pas son existence).
     */
    @Transactional
    public RatingSubmitResponse submitForRequest(String firebaseUid, UUID requestId, RatingRequestSubmitRequest req) {
        UserEntity rater = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));
        // Verrou avant la lecture : la demande est chargée telle que la dernière soumission concurrente l'a laissée.
        requestRepository.lockByIdAndRaterId(requestId, rater.getId());
        RatingRequestEntity request = requestRepository.findById(requestId)
                .filter(r -> r.getRaterId().equals(rater.getId()))
                .orElseThrow(RatingService::requestNotFound);
        return submitForRequest(request, rater.getId(), req.stars(), req.tags(), req.comment(), true);
    }

    /**
     * Crée la note d'une demande, la passe à {@code DONE} puis tente la publication en double aveugle.
     * {@code validateTags} à false pour les anciens écrans (sans cases) qui passent par ce chemin.
     */
    RatingSubmitResponse submitForRequest(RatingRequestEntity request, UUID raterId, int stars, List<String> tags,
                                          String comment, boolean validateTags) {
        if (!request.getRaterId().equals(raterId)) {
            throw requestNotFound();
        }
        requestRepository.lockByIdAndRaterId(request.getId(), raterId);
        // Statut relu en base après le verrou : l'entité reçue a pu être chargée avant une soumission concurrente.
        RatingRequestStatus status = requestRepository.findStatusById(request.getId()).orElse(null);
        if (status != RatingRequestStatus.PENDING
                || !request.getExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw requestClosed();
        }
        List<String> safeTags = tags == null ? List.of() : List.copyOf(tags);
        if (validateTags) {
            tagPolicy.validate(request.getRaterRole(), stars, safeTags);
        }

        RatingEntity rating = new RatingEntity();
        rating.setRaterId(raterId);
        rating.setRatedUserId(request.getRatedUserId());
        rating.setBidId(latestDeliveredBidId(request));
        rating.setStars(stars);
        rating.setTags(new java.util.ArrayList<>(safeTags));
        rating.setComment(comment == null || comment.isBlank() ? null : comment.strip());
        rating.setRatingRequestId(request.getId());
        try {
            ratingRepository.saveAndFlush(rating);
        } catch (DataIntegrityViolationException e) {
            // Index unique « une note par demande » : une autre soumission est passée avant celle-ci.
            // Toute autre violation (colonne, clé étrangère) est un vrai défaut : on la laisse remonter.
            if (violates(e, RATING_PER_REQUEST_INDEX)) {
                throw requestClosed();
            }
            throw e;
        }

        request.setStatus(RatingRequestStatus.DONE);
        request.setRatingId(rating.getId());
        requestRepository.save(request);

        auditService.log("RATING", rating.getId(), "RATING_CREATED", raterId,
                Map.of("bidId", rating.getBidId().toString(),
                        "ratingRequestId", request.getId().toString(),
                        "stars", stars,
                        "tagsCount", safeTags.size()));
        // Seul écouteur : la détection de farming, qui ne publie rien (elle peut exclure la note de la moyenne).
        eventPublisher.publishEvent(new RatingCreatedEvent(rating.getId(), request.getRatedUserId(), raterId, stars));

        boolean published = publicationService.tryPublish(request);
        log.info("Rating submitted: request={} rater={} stars={} published={}",
                request.getId(), raterId, stars, published);
        return new RatingSubmitResponse(rating.getId(), published);
    }

    /** Le colis du groupe livré en dernier ; à date de livraison égale ou absente, le plus récemment modifié. */
    private UUID latestDeliveredBidId(RatingRequestEntity request) {
        return bidRepository.findAllById(request.getBidIds()).stream()
                .max(Comparator.comparing(BidEntity::getDeliveredAt,
                                Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder()))
                        .thenComparing(BidEntity::getUpdatedAt,
                                Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder())))
                .map(BidEntity::getId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR,
                        "data-inconsistency", "problem.data-inconsistency.announcement-shipment"));
    }

    private static final String RATING_PER_REQUEST_INDEX = "uq_ratings_rating_request";

    /** Vrai si la violation vient de cette contrainte (nom lu sur la cause Hibernate ou dans les messages, casse ignorée). */
    static boolean violates(Throwable e, String constraint) {
        String needle = constraint.toLowerCase(java.util.Locale.ROOT);
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException cve
                    && cve.getConstraintName() != null
                    && cve.getConstraintName().toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static YadonyBusinessException requestNotFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "rating-request-not-found",
                "problem.rating.request-not-found");
    }

    private static YadonyBusinessException requestClosed() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "rating-request-closed",
                "problem.rating.request-closed");
    }

    @Transactional(readOnly = true)
    public UserRatingsSummaryResponse getMyReceivedRatings(String firebaseUid, int page, int size) {
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));
        // Ses propres notes : l'utilisateur est son propre viewer, aucun masquage possible.
        return getUserRatings(user.getId(), page, size, user.getId());
    }

    /**
     * Notes reçues par {@code userId}, telles que les voit {@code viewerId}
     * ({@code null} pour un appelant anonyme, qui ne subit aucun masquage).
     *
     * <p>Si l'utilisateur noté est masqué pour le viewer, on lève un 404 avant toute
     * lecture : la fiche de réputation ne doit pas rester un moyen de consulter un
     * compte bloqué.
     *
     * <p><b>Décision produit assumée :</b> le masquage porte sur le profil noté, pas sur
     * l'historique de réputation. Les notes écrites par des utilisateurs bloqués restent
     * affichées et continuent de compter dans la moyenne et la distribution. Retirer ces
     * avis réécrirait la réputation publique d'un tiers au gré des blocages de chacun, et
     * donnerait deux moyennes différentes selon qui regarde : on préfère une réputation
     * stable, identique pour tout le monde.
     */
    @Transactional(readOnly = true)
    public UserRatingsSummaryResponse getUserRatings(UUID userId, int page, int size, UUID viewerId) {
        blockVisibility.assertVisible(viewerId, userId);

        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found",
                        "problem.not-found.user"));

        Page<RatingEntity> ratingsPage = ratingRepository.findByRatedUserId(
                userId, PageRequest.of(page, size, Sort.by("createdAt").descending()));

        Map<Integer, Long> distribution = new HashMap<>();
        for (int i = 1; i <= 5; i++) distribution.put(i, 0L);
        long included = 0;
        for (Object[] row : ratingRepository.countIncludedByStars(userId)) {
            long count = ((Number) row[1]).longValue();
            distribution.put(((Number) row[0]).intValue(), count);
            included += count;
        }
        int ratingCount = (int) included;

        // Auteurs, bids et trajets de la page chargés par lot : les findById ci-dessous
        // les trouvent dans le contexte de persistance (une requête par élément et par
        // entité sinon, chacune sur sa propre connexion hors transaction).
        prefetchItems(ratingsPage.getContent());

        List<RatingItemResponse> items = ratingsPage.getContent().stream().map(r -> {
            UserEntity author = r.getRaterId() != null
                    ? userRepository.findById(r.getRaterId()).orElse(null) : null;
            String dep = null, arr = null;
            BidEntity bid = bidRepository.findById(r.getBidId()).orElse(null);
            if (bid != null) {
                AnnouncementEntity ann = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
                if (ann != null) { dep = ann.getDepartureCity(); arr = ann.getArrivalCity(); }
            }
            return new RatingItemResponse(
                    r.getId(), r.getStars(), r.getComment(), r.getCreatedAt(), r.isExcludedFromAverage(),
                    authorShortName(author),
                    author != null ? author.getAvatarUrl() : null,
                    dep, arr);
        }).collect(Collectors.toList());

        return new UserRatingsSummaryResponse(
                user.getAverageRating(),
                ratingCount,
                distribution,
                items,
                page,
                ratingsPage.getTotalPages()
        );
    }

    private void prefetchItems(List<RatingEntity> ratings) {
        if (ratings.isEmpty()) {
            return;
        }
        List<UUID> raterIds = ratings.stream().map(RatingEntity::getRaterId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (!raterIds.isEmpty()) {
            userRepository.findAllById(raterIds);
        }
        List<UUID> bidIds = ratings.stream().map(RatingEntity::getBidId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (bidIds.isEmpty()) {
            return;
        }
        List<UUID> announcementIds = bidRepository.findAllById(bidIds).stream()
                .map(BidEntity::getAnnouncementId).filter(java.util.Objects::nonNull).distinct().toList();
        if (!announcementIds.isEmpty()) {
            announcementRepository.findAllById(announcementIds);
        }
    }

    public Optional<PendingRatingResponse> getPendingRating(String firebaseUid) {
        UserEntity caller = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));

        Optional<BidEntity> maybeBid = bidRepository.findPendingRatingForUser(
                caller.getId(), LocalDateTime.now(ZoneOffset.UTC).minusDays(RATING_WINDOW_DAYS));
        if (maybeBid.isEmpty()) return Optional.empty();

        BidEntity bid = maybeBid.get();
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "data-inconsistency",
                        "problem.data-inconsistency.announcement"));

        boolean isTravelerRating = announcement.getTravelerId().equals(caller.getId());
        UUID otherPartyId = isTravelerRating ? bid.getSenderId() : announcement.getTravelerId();

        UserEntity otherParty = userRepository.findById(otherPartyId).orElse(null);
        String otherPartyName = buildDisplayName(otherParty);

        return Optional.of(new PendingRatingResponse(
                bid.getId(), otherPartyName, otherPartyId, bid.getUpdatedAt(), isTravelerRating));
    }

    /** « Prénom + initiale » sans PII complète. null si auteur inconnu. */
    /**
     * Délègue à {@link UserEntity#publicDisplayName()}.
     *
     * <p>Rendait {@code null} pour un auteur sans prénom, laissant l'avis sans signature.
     */
    private String authorShortName(UserEntity author) {
        if (author == null) return null;
        return author.publicDisplayName();
    }

    /** Délègue à {@link UserEntity#publicDisplayName()} : repli sur le username du compte. */
    private String buildDisplayName(UserEntity user) {
        if (user == null) return "Utilisateur";
        return user.publicDisplayName();
    }

    @Transactional
    public void recalculateAverageRating(UUID userId) {
        List<RatingEntity> ratings = ratingRepository.findIncludedRatingsByRatedUserId(userId);

        userRepository.findById(userId).ifPresent(user -> {
            user.setRatingCount(ratings.size());
            if (!ratings.isEmpty()) {
                double avg = ratings.stream().mapToInt(RatingEntity::getStars).average().orElse(0.0);
                user.setAverageRating(BigDecimal.valueOf(avg).setScale(2, RoundingMode.HALF_UP));
            } else {
                // Le dernier avis compté vient d'être retiré (suppression, exclusion admin) :
                // l'ancienne moyenne ne décrit plus rien et ne doit pas survivre au décompte à 0.
                user.setAverageRating(null);
            }
            userRepository.save(user);
        });
    }

    // Traveler is the owner of the announcement this bid is placed on
    private UUID resolveTravelerId(BidEntity bid) {
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "data-inconsistency",
                        "problem.data-inconsistency.announcement-shipment"));
        return announcement.getTravelerId();
    }

    private RatingResponse toResponse(RatingEntity r) {
        return new RatingResponse(r.getId(), r.getRatedUserId(), r.getBidId(),
                r.getStars(), r.getComment(), r.getCreatedAt());
    }
}
