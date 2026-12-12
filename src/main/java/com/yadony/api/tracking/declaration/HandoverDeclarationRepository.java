package com.yadony.api.tracking.declaration;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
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

    /** Toutes les déclarations du colis, les plus récentes d'abord (fiche litige de l'admin). */
    List<HandoverDeclarationEntity> findByBidIdOrderByCreatedAtDesc(UUID bidId);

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

    /** Étape d'une déclaration en projection scalaire (même motif que {@link #findBidIdById}). */
    @Query("SELECT d.stage FROM HandoverDeclarationEntity d WHERE d.id = :id")
    Optional<DeclarationStage> findStageById(@Param("id") UUID id);

    /**
     * Déclarations qui attendent peut-être une action de l'utilisateur, expéditeur ou voyageur du colis : en cours
     * (question posée, déclarée, démentie), et les remises contestées sur démenti du voyageur ({@code HANDOVER_DENIED})
     * dont l'expéditeur n'a pas encore acquitté l'avis. Une remise escaladée faute de confirmation
     * ({@code HANDOVER_UNCONFIRMED}) n'est jamais listée : personne ne l'a démentie. Le statut exact attendu de chaque
     * partie est tranché par {@code PendingConfirmationsService}.
     */
    @Query("""
            SELECT d FROM HandoverDeclarationEntity d
            JOIN BidEntity b ON b.id = d.bidId
            JOIN AnnouncementEntity a ON a.id = b.announcementId
            WHERE (b.senderId = :userId OR a.travelerId = :userId)
              AND (d.status IN (com.yadony.api.tracking.declaration.DeclarationStatus.ASKED,
                                com.yadony.api.tracking.declaration.DeclarationStatus.PENDING,
                                com.yadony.api.tracking.declaration.DeclarationStatus.DENIED)
                   OR (d.status = com.yadony.api.tracking.declaration.DeclarationStatus.CONTESTED
                       AND d.stage = com.yadony.api.tracking.declaration.DeclarationStage.HANDOVER
                       AND d.disputeType = 'HANDOVER_DENIED'
                       AND d.noticeAcknowledgedAt IS NULL))
            """)
    List<HandoverDeclarationEntity> findPendingFor(@Param("userId") UUID userId);

    /**
     * Déclarations du colis dans l'un de ces statuts qui avaient ouvert un litige de ce type (colonne
     * {@code dispute_type}) : celles qu'une résolution du litige par l'admin rend sans objet.
     */
    List<HandoverDeclarationEntity> findByBidIdAndDisputeTypeAndStatusIn(UUID bidId, String disputeType,
                                                                          Collection<DeclarationStatus> statuses);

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

    /**
     * Colis à qui poser la première question « Avez-vous remis votre colis ? » : {@code ACCEPTED}, remise non
     * scannée (jamais un colis achat en ligne : il se remet par la réception du voyageur), date limite de dépôt connue
     * et échue à {@code deadlineBefore} (instant courant + délai de la première
     * question), et aucune déclaration de remise qui bloque : toute déclaration bloque (question posée, déclarée,
     * contestée…), sauf une déclaration retirée avant {@code withdrawnBefore} (24 h ; le retrait
     * date {@code respondedAt}). Trajet
     * non parti et exactitude de l'échéance : revérifiés par la tâche, colis par colis.
     */
    @Query("""
            SELECT b.id FROM BidEntity b
            WHERE b.status = com.yadony.api.matching.BidStatus.ACCEPTED
              AND b.deletedAt IS NULL
              AND b.parcelKind <> com.yadony.api.matching.ParcelKind.SHOPPING
              AND b.handoverDeadline IS NOT NULL
              AND b.handoverDeadline <= :deadlineBefore
              AND NOT EXISTS (SELECT t.id FROM TrackingEventEntity t WHERE t.bidId = b.id
                              AND t.eventType = com.yadony.api.tracking.TrackingEventType.DEPART)
              AND NOT EXISTS (SELECT d.id FROM HandoverDeclarationEntity d WHERE d.bidId = b.id
                              AND d.stage = com.yadony.api.tracking.declaration.DeclarationStage.HANDOVER
                              AND (d.status <> com.yadony.api.tracking.declaration.DeclarationStatus.WITHDRAWN
                                   OR d.respondedAt > :withdrawnBefore))
            """)
    List<UUID> findHandoverAskCandidates(@Param("deadlineBefore") LocalDateTime deadlineBefore,
                                         @Param("withdrawnBefore") LocalDateTime withdrawnBefore);

    /**
     * Colis {@code ACCEPTED} (jamais un colis achat en ligne : un achat non reçu est reporté, pas escaladé) sans scan
     * DEPART dont le trajet part au plus tard {@code departedOnOrBefore} (dates en
     * UTC, marge d'un jour sur les fuseaux : l'instant exact est revérifié sous verrou), sans litige de remise déjà
     * ouvert ({@code CONTESTED} ou {@code DENIED}).
     */
    @Query("""
            SELECT b.id FROM BidEntity b JOIN AnnouncementEntity a ON b.announcementId = a.id
            WHERE b.status = com.yadony.api.matching.BidStatus.ACCEPTED
              AND b.deletedAt IS NULL
              AND b.parcelKind <> com.yadony.api.matching.ParcelKind.SHOPPING
              AND a.departureDate IS NOT NULL
              AND a.departureDate <= :departedOnOrBefore
              AND NOT EXISTS (SELECT t.id FROM TrackingEventEntity t WHERE t.bidId = b.id
                              AND t.eventType = com.yadony.api.tracking.TrackingEventType.DEPART)
              AND NOT EXISTS (SELECT d.id FROM HandoverDeclarationEntity d WHERE d.bidId = b.id
                              AND d.stage = com.yadony.api.tracking.declaration.DeclarationStage.HANDOVER
                              AND d.status IN (com.yadony.api.tracking.declaration.DeclarationStatus.CONTESTED,
                                               com.yadony.api.tracking.declaration.DeclarationStatus.DENIED))
            """)
    List<UUID> findHandoverEscalationCandidates(@Param("departedOnOrBefore") LocalDate departedOnOrBefore);

    /**
     * Colis en route dont le jour d'arrivée est passé au plus tard {@code arrivedOnOrBefore} (date UTC du jour,
     * fuseaux revérifiés sous verrou) et sans déclaration de livraison qui bloque : toute déclaration bloque
     * (question posée, livraison déclarée, démentie, contestée…), sauf une déclaration retirée avant {@code withdrawnBefore}
     * (24 h ; le retrait date {@code respondedAt}).
     */
    @Query("""
            SELECT b.id FROM BidEntity b JOIN AnnouncementEntity a ON b.announcementId = a.id
            WHERE b.status IN (com.yadony.api.matching.BidStatus.HANDED_OVER,
                               com.yadony.api.matching.BidStatus.IN_TRANSIT,
                               com.yadony.api.matching.BidStatus.ARRIVED)
              AND b.deletedAt IS NULL
              AND COALESCE(a.arrivalDateMax, a.arrivalDate, a.departureDate) <= :arrivedOnOrBefore
              AND NOT EXISTS (SELECT d.id FROM HandoverDeclarationEntity d WHERE d.bidId = b.id
                              AND d.stage = com.yadony.api.tracking.declaration.DeclarationStage.DELIVERY
                              AND (d.status <> com.yadony.api.tracking.declaration.DeclarationStatus.WITHDRAWN
                                   OR d.respondedAt > :withdrawnBefore))
            """)
    List<UUID> findDeliveryAskCandidates(@Param("arrivedOnOrBefore") LocalDate arrivedOnOrBefore,
                                         @Param("withdrawnBefore") LocalDateTime withdrawnBefore);
}
