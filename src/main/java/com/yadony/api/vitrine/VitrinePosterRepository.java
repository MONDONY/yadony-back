package com.yadony.api.vitrine;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface VitrinePosterRepository extends JpaRepository<VitrinePosterEntity, UUID> {

    Optional<VitrinePosterEntity> findFirstByUserIdAndStatus(UUID userId, VitrinePosterStatus status);

    Optional<VitrinePosterEntity> findFirstByUserIdAndStatusOrderByReviewedAtDesc(UUID userId,
                                                                                VitrinePosterStatus status);

    Page<VitrinePosterEntity> findByStatusOrderByCreatedAtAsc(VitrinePosterStatus status, Pageable pageable);

    List<VitrinePosterEntity> findByUserIdInAndStatus(Collection<UUID> userIds, VitrinePosterStatus status);

    List<VitrinePosterEntity> findByUserId(UUID userId);

    /**
     * Passe en {@code REPLACED} l'affiche vivante de l'utilisateur dans l'état {@code from} (une au plus, index
     * unique partiel). À faire AVANT d'en poser une nouvelle dans cet état : l'index refuserait deux lignes.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
        UPDATE VitrinePosterEntity p
        SET p.status = com.yadony.api.vitrine.VitrinePosterStatus.REPLACED, p.updatedAt = :now
        WHERE p.userId = :userId AND p.status = :from AND p.deletedAt IS NULL
    """)
    int replace(@Param("userId") UUID userId, @Param("from") VitrinePosterStatus from,
                @Param("now") LocalDateTime now);

    /** Décide une affiche en attente. Renvoie 1 au seul appelant qui l'a décidée, 0 si elle ne l'est plus. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
        UPDATE VitrinePosterEntity p
        SET p.status = :newStatus, p.rejectReason = :reason, p.reviewedBy = :adminId,
            p.reviewedAt = :now, p.updatedAt = :now
        WHERE p.id = :id AND p.status = com.yadony.api.vitrine.VitrinePosterStatus.PENDING
          AND p.deletedAt IS NULL
    """)
    int decide(@Param("id") UUID id, @Param("newStatus") VitrinePosterStatus newStatus,
               @Param("reason") VitrinePosterRejectReason reason, @Param("adminId") UUID adminId,
               @Param("now") LocalDateTime now);

    /** Rapprochement R2 : toutes les clés d'affiches, lignes supprimées en douceur comprises. */
    @Query(value = "SELECT storage_key FROM traveler_posters WHERE storage_key IS NOT NULL "
            + "AND (storage_key LIKE CONCAT(:prefix, '%') OR storage_key LIKE CONCAT('%/', :prefix, '%'))",
            nativeQuery = true)
    List<String> findStorageKeysMatchingIncludingDeleted(@Param("prefix") String prefix);
}
