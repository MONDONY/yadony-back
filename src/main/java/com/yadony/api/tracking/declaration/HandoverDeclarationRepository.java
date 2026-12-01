package com.yadony.api.tracking.declaration;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface HandoverDeclarationRepository extends JpaRepository<HandoverDeclarationEntity, UUID> {

    /** La déclaration en cours (ASKED, PENDING ou DENIED) du colis pour l'étape : au plus une (index unique). */
    @Query("""
            SELECT d FROM HandoverDeclarationEntity d
            WHERE d.bidId = :bidId AND d.stage = :stage
              AND d.status IN (com.yadony.api.tracking.declaration.DeclarationStatus.ASKED,
                               com.yadony.api.tracking.declaration.DeclarationStatus.PENDING,
                               com.yadony.api.tracking.declaration.DeclarationStatus.DENIED)
            """)
    Optional<HandoverDeclarationEntity> findOpenByBidIdAndStage(@Param("bidId") UUID bidId,
                                                                @Param("stage") DeclarationStage stage);

    List<HandoverDeclarationEntity> findByIdIn(Collection<UUID> ids);

    /** Déclarations du colis pour l'étape dans ce statut (plusieurs possibles hors statuts ouverts). */
    List<HandoverDeclarationEntity> findByBidIdAndStageAndStatus(UUID bidId, DeclarationStage stage,
                                                                 DeclarationStatus status);

    /**
     * Colis d'une déclaration en projection scalaire (rien dans le cache de premier niveau) : contrôle de
     * propriété AVANT le verrou du colis, la déclaration étant relue après.
     */
    @Query("SELECT d.bidId FROM HandoverDeclarationEntity d WHERE d.id = :id")
    Optional<UUID> findBidIdById(@Param("id") UUID id);

    /** Déclarations en cours dont la prochaine relance est échue. */
    @Query("""
            SELECT d FROM HandoverDeclarationEntity d
            WHERE d.nextReminderAt <= :now
              AND d.status IN (com.yadony.api.tracking.declaration.DeclarationStatus.ASKED,
                               com.yadony.api.tracking.declaration.DeclarationStatus.PENDING,
                               com.yadony.api.tracking.declaration.DeclarationStatus.DENIED)
            """)
    List<HandoverDeclarationEntity> findDueReminders(@Param("now") LocalDateTime now);

    /** Livraisons déclarées restées sans réponse jusqu'à l'échéance : confirmées d'office. */
    @Query("""
            SELECT d FROM HandoverDeclarationEntity d
            WHERE d.stage = com.yadony.api.tracking.declaration.DeclarationStage.DELIVERY
              AND d.status = com.yadony.api.tracking.declaration.DeclarationStatus.PENDING
              AND d.autoConfirmAt <= :now
            """)
    List<HandoverDeclarationEntity> findDueAutoConfirm(@Param("now") LocalDateTime now);
}
