package com.yadony.api.vitrine;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.vitrine.dto.AdminVitrinePosterRow;
import com.yadony.api.vitrine.events.VitrinePosterReviewedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * File « Affiches à vérifier » de l'admin : liste, validation et refus avec motif. Chaque décision verrouille la ligne
 * du GP Pro (comme l'envoi d'une affiche) puis décide par un UPDATE conditionnel : une affiche déjà traitée donne 409.
 */
@Service
public class VitrineAdminService {

    private static final String ENTITY = "VITRINE_POSTER";
    private static final Duration IMAGE_URL_TTL = Duration.ofHours(1);

    private final VitrinePosterRepository posters;
    private final UserRepository users;
    private final StorageService storage;
    private final AuditService audit;
    private final ApplicationEventPublisher events;

    public VitrineAdminService(VitrinePosterRepository posters, UserRepository users, StorageService storage,
                               AuditService audit, ApplicationEventPublisher events) {
        this.posters = posters;
        this.users = users;
        this.storage = storage;
        this.audit = audit;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public Page<AdminVitrinePosterRow> list(VitrinePosterStatus status, int page, int size) {
        Page<VitrinePosterEntity> result = posters.findByStatusOrderByCreatedAtAsc(status,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100)));
        List<UUID> userIds = result.stream().map(VitrinePosterEntity::getUserId).distinct().toList();
        Map<UUID, UserEntity> byId = users.findAllById(userIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));
        Map<UUID, VitrinePosterEntity> liveByUser = posters.findByUserIdInAndStatus(userIds,
                        VitrinePosterStatus.APPROVED).stream()
                .collect(Collectors.toMap(VitrinePosterEntity::getUserId, Function.identity(), (a, b) -> a));
        return result.map(p -> {
            UserEntity user = byId.get(p.getUserId());
            VitrinePosterEntity live = liveByUser.get(p.getUserId());
            return new AdminVitrinePosterRow(p.getId(), p.getUserId(),
                    user == null ? UserEntity.UNKNOWN_DISPLAY_NAME : user.adminDisplayName(),
                    user == null ? null : user.getBusinessName(),
                    imageUrl(p), p.getFocalY().doubleValue(), p.getCreatedAt(),
                    live == null ? null : imageUrl(live));
        });
    }

    /** Met l'affiche en ligne ; celle qui l'était passe {@code REPLACED} et son image est supprimée après commit. */
    @Transactional
    public void approve(UUID posterId, UUID adminId) {
        VitrinePosterEntity poster = pendingPoster(posterId, true);
        UUID userId = poster.getUserId();
        String previousKey = posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)
                .map(VitrinePosterEntity::getStorageKey).orElse(null);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // Avant la décision : l'index unique partiel refuse deux affiches en ligne.
        posters.replace(userId, VitrinePosterStatus.APPROVED, now);
        decideOrConflict(posterId, VitrinePosterStatus.APPROVED, null, adminId, now);
        audit.log(ENTITY, posterId, "VITRINE_POSTER_APPROVED", adminId, Map.of("userId", userId.toString()));
        events.publishEvent(new VitrinePosterReviewedEvent(userId, true, null));
        if (previousKey != null) {
            afterCommit(() -> storage.deleteQuietly(previousKey));
        }
    }

    /** Refuse l'affiche avec un motif ; l'affiche en ligne reste. L'image refusée est supprimée après commit. */
    @Transactional
    public void reject(UUID posterId, UUID adminId, VitrinePosterRejectReason reason) {
        if (reason == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "vitrine-reject-reason-required",
                    "problem.vitrine-reject-reason-required");
        }
        VitrinePosterEntity poster = pendingPoster(posterId, false);
        UUID userId = poster.getUserId();
        String key = poster.getStorageKey();
        decideOrConflict(posterId, VitrinePosterStatus.REJECTED, reason, adminId, LocalDateTime.now(ZoneOffset.UTC));
        audit.log(ENTITY, posterId, "VITRINE_POSTER_REJECTED", adminId,
                Map.of("userId", userId.toString(), "reason", reason.name()));
        events.publishEvent(new VitrinePosterReviewedEvent(userId, false, reason));
        afterCommit(() -> storage.deleteQuietly(key));
    }

    /**
     * Affiche en attente, ligne du GP Pro verrouillée. 404 si elle n'existe pas, 409 si elle est déjà traitée. Pour
     * une validation ({@code requireGpPro}), 409 aussi si le propriétaire n'est plus GP Pro : l'affiche ne serait
     * montrée nulle part. Un refus reste possible.
     */
    private VitrinePosterEntity pendingPoster(UUID posterId, boolean requireGpPro) {
        VitrinePosterEntity poster = posters.findById(posterId).orElseThrow(() -> YadonyBusinessException.localized(
                HttpStatus.NOT_FOUND, "vitrine-poster-not-found", "problem.vitrine-poster-not-found"));
        boolean ownerGpPro = users.findByIdForUpdate(poster.getUserId()).map(UserEntity::isGpPro).orElse(false);
        if (poster.getStatus() != VitrinePosterStatus.PENDING) {
            throw notPending();
        }
        if (requireGpPro && !ownerGpPro) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "vitrine-poster-owner-not-gp-pro",
                    "problem.vitrine-poster-owner-not-gp-pro");
        }
        return poster;
    }

    private void decideOrConflict(UUID posterId, VitrinePosterStatus status, VitrinePosterRejectReason reason,
                                  UUID adminId, LocalDateTime now) {
        if (posters.decide(posterId, status, reason, adminId, now) == 0) {
            throw notPending();
        }
    }

    private static YadonyBusinessException notPending() {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, "vitrine-poster-not-pending",
                "problem.vitrine-poster-not-pending");
    }

    private String imageUrl(VitrinePosterEntity poster) {
        return storage.generatePresignedUrl(poster.getStorageKey(), IMAGE_URL_TTL);
    }

    /** Une décision annulée ne supprime aucune image. Hors transaction (tests unitaires), tout de suite. */
    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
