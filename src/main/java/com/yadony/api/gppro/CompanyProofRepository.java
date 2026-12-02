package com.yadony.api.gppro;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

public interface CompanyProofRepository extends JpaRepository<CompanyProofEntity, UUID> {

    boolean existsByUserIdAndStatus(UUID userId, CompanyProofStatus status);

    Optional<CompanyProofEntity> findFirstByUserIdOrderByCreatedAtDesc(UUID userId);

    Page<CompanyProofEntity> findByStatusOrderByCreatedAtAsc(CompanyProofStatus status, Pageable pageable);

    /**
     * Décide un dépôt en attente. Renvoie 1 au seul appelant qui l'a décidé : deux décisions concurrentes ne
     * s'appliquent qu'une fois.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
        UPDATE CompanyProofEntity p
        SET p.status = :newStatus, p.decidedBy = :adminId, p.decisionReason = :reason,
            p.decidedAt = :now, p.updatedAt = :now
        WHERE p.id = :id AND p.status = com.yadony.api.gppro.CompanyProofStatus.PENDING AND p.deletedAt IS NULL
    """)
    int decide(@Param("id") UUID id,
               @Param("newStatus") CompanyProofStatus newStatus,
               @Param("adminId") UUID adminId,
               @Param("reason") String reason,
               @Param("now") LocalDateTime now);

    /**
     * Retire (suppression logique) tous les justificatifs de l'utilisateur quand son identité de société est effacée
     * (retrait du badge, sortie volontaire) : une preuve de l'ancienne identité ne vaut pas pour une nouvelle, et un
     * dépôt en attente périmé libère l'index « en attente ». Pas de vidage du contexte : l'appelant garde son entité.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
        UPDATE CompanyProofEntity p SET p.deletedAt = :now, p.updatedAt = :now
        WHERE p.userId = :userId AND p.deletedAt IS NULL
    """)
    int softDeleteByUserId(@Param("userId") UUID userId, @Param("now") LocalDateTime now);

    /** RGPD : efface le numéro et le motif de tous les dépôts de l'utilisateur (la décision reste). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE company_proofs SET business_registration_number = NULL, decision_reason = NULL, "
            + "updated_at = CURRENT_TIMESTAMP WHERE user_id = :userId", nativeQuery = true)
    int clearPersonalDataByUserId(@Param("userId") UUID userId);
}
