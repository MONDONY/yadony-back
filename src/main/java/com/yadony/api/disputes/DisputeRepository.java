package com.yadony.api.disputes;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DisputeRepository extends JpaRepository<DisputeEntity, UUID> {

    /**
     * Litige lu sous verrou de ligne ({@code SELECT ... FOR UPDATE}), tenu jusqu'à la fin de la transaction : deux
     * décisions admin concurrentes sur le même litige (résolution, partage, décision sur le colis, fonds de garantie)
     * se sérialisent, la seconde relit le statut commité. Ordre des verrous : litige, puis colis.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM DisputeEntity d WHERE d.id = :id")
    Optional<DisputeEntity> findByIdForUpdate(@Param("id") UUID id);

    // Préserve le comportement existant (seul type en usage avant cette feature) —
    // aucun appelant existant à modifier. Délègue à la version paramétrée par
    // type pour éviter de dupliquer le JPQL (même filtre).
    default Optional<DisputeEntity> findByBidId(UUID bidId) {
        return findByBidIdAndType(bidId, "SENDER_NO_SHOW_CONTESTED");
    }

    /** Un litige existe pour le bid, ouvert ou résolu, quel que soit son type. */
    boolean existsByBidId(UUID bidId);

    /**
     * Un litige du bid tient l'argent du colis : ouvert (tout statut autre que {@code RESOLVED}), ou résolu par une
     * résolution hors de {@code withoutMoneyDecision} (résolution vide comprise). Le passage « non réclamé » ne verse
     * alors rien seul : la contestation suspend tout, la décision de l'admin (partage, remboursement, livraison…)
     * fait foi. Appelé avec {@link DisputeTypes#RESOLUTIONS_WITHOUT_MONEY_DECISION} (retrait d'une partie, colis
     * décidé remis).
     */
    @Query("""
            SELECT COUNT(d) > 0 FROM DisputeEntity d
            WHERE d.bidId = :bidId
              AND (d.status <> 'RESOLVED'
                   OR d.resolutionType IS NULL
                   OR d.resolutionType NOT IN :withoutMoneyDecision)
            """)
    boolean existsHoldingParcelMoney(@Param("bidId") UUID bidId,
                                     @Param("withoutMoneyDecision") java.util.Collection<String> withoutMoneyDecision);

    /** Litiges d'un statut donné où ce compte est le voyageur (fiche GP Pro de l'admin). */
    long countByTravelerIdAndStatus(UUID travelerId, String status);

    boolean existsByTravelerIdAndStatus(UUID travelerId, String status);

    // Nouveau — idempotence par type pour les litiges d'arrivée. Jamais pour un type renouvelable
    // (DisputeTypes.isRenewable) : il peut y en avoir plusieurs, voir findOpenByBidIdAndType.
    Optional<DisputeEntity> findByBidIdAndType(UUID bidId, String type);

    /**
     * Litige non résolu de ce colis et de ce type. Pour un type renouvelable ({@code DisputeTypes.isRenewable}),
     * l'index unique partiel de V408 en garantit au plus un ; les litiges résolus du même type sont ignorés.
     */
    @Query("SELECT d FROM DisputeEntity d WHERE d.bidId = :bidId AND d.type = :type AND d.status <> 'RESOLVED'")
    Optional<DisputeEntity> findOpenByBidIdAndType(@Param("bidId") UUID bidId, @Param("type") String type);

    /**
     * Un litige de l'un de ces types a été tranché par l'admin sur ce colis : résolu par une décision (résolution,
     * partage, fonds de garantie, décision sur le colis, résolution vide), pas par le retrait d'une partie
     * ({@code withdrawn}).
     */
    @Query("""
            SELECT COUNT(d) > 0 FROM DisputeEntity d
            WHERE d.bidId = :bidId
              AND d.type IN :types
              AND d.status = 'RESOLVED'
              AND (d.resolutionType IS NULL OR d.resolutionType <> :withdrawn)
            """)
    boolean existsDecidedByAdmin(@Param("bidId") UUID bidId,
                                 @Param("types") java.util.Collection<String> types,
                                 @Param("withdrawn") String withdrawn);

    /**
     * Verrou de ligne du litige de ce colis et de ce type, tenu jusqu'à la fin de la transaction, par un UPDATE neutre
     * (exécutable sous H2, comme {@code BidRepository.lockForUpdate} ; {@code FOR NO KEY UPDATE} y est refusé). Sous
     * PostgreSQL il entre en conflit avec {@link #findByIdForUpdate} des décisions admin : les deux se sérialisent. À
     * appeler AVANT de charger le litige, dans une transaction dont le contexte de persistance ne le contient pas
     * encore : la lecture qui suit rend alors l'état commité.
     *
     * @return 1 si le litige existe, 0 sinon
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE DisputeEntity d SET d.status = d.status WHERE d.bidId = :bidId AND d.type = :type")
    int lockByBidIdAndType(@Param("bidId") UUID bidId, @Param("type") String type);

    /** Litiges d'une page de bids en une requête (file admin des no-shows). */
    List<DisputeEntity> findByBidIdIn(java.util.Collection<UUID> bidIds);

    /** Litige non clos sur ce bid (rétention des photos de messagerie, FLUTTER-B4). */
    boolean existsByBidIdAndStatusNot(UUID bidId, String status);

    /** Litige de ce statut dont le type commence par ce préfixe (litiges admin : {@code ADMIN_}). */
    boolean existsByBidIdAndStatusAndTypeStartingWith(UUID bidId, String status, String typePrefix);

    List<DisputeEntity> findBySenderIdOrTravelerIdOrderByCreatedAtDesc(UUID senderId, UUID travelerId);

    @Query("SELECT d FROM DisputeEntity d WHERE (:status IS NULL OR d.status = :status) ORDER BY d.createdAt DESC")
    Page<DisputeEntity> findAdminFiltered(@Param("status") String status, Pageable pageable);

    /** Fiche admin d'un utilisateur : litiges où il est expéditeur, voyageur ou déclarant, du plus récent au plus ancien. */
    @Query(value = "SELECT d FROM DisputeEntity d WHERE d.senderId = :userId OR d.travelerId = :userId "
            + "OR d.reporterId = :userId ORDER BY d.createdAt DESC, d.id DESC",
            countQuery = "SELECT COUNT(d) FROM DisputeEntity d WHERE d.senderId = :userId "
                    + "OR d.travelerId = :userId OR d.reporterId = :userId")
    Page<DisputeEntity> findAdminByParty(@Param("userId") UUID userId, Pageable pageable);

    /** Frise : litiges de l'utilisateur ouverts depuis {@code since}, du plus récent au plus ancien (Pageable borné, non trié). */
    @Query("SELECT d FROM DisputeEntity d WHERE (d.senderId = :userId OR d.travelerId = :userId "
            + "OR d.reporterId = :userId) AND d.createdAt >= :since ORDER BY d.createdAt DESC, d.id DESC")
    List<DisputeEntity> findAdminOpenedSince(@Param("userId") UUID userId,
                                             @Param("since") java.time.LocalDateTime since, Pageable pageable);

    /** Frise : litiges de l'utilisateur résolus depuis {@code since}, du plus récent au plus ancien (Pageable borné, non trié). */
    @Query("SELECT d FROM DisputeEntity d WHERE (d.senderId = :userId OR d.travelerId = :userId "
            + "OR d.reporterId = :userId) AND d.resolvedAt >= :since ORDER BY d.resolvedAt DESC, d.id DESC")
    List<DisputeEntity> findAdminResolvedSince(@Param("userId") UUID userId,
                                               @Param("since") java.time.OffsetDateTime since, Pageable pageable);

    @Query("SELECT COUNT(d) FROM DisputeEntity d WHERE (d.senderId = :userId OR d.travelerId = :userId "
            + "OR d.reporterId = :userId) AND (:status IS NULL OR d.status = :status)")
    long countByPartyAndStatus(@Param("userId") UUID userId, @Param("status") String status);

    List<DisputeEntity> findAllByCreatedAtBetweenOrderByCreatedAtAsc(
            java.time.LocalDateTime from, java.time.LocalDateTime to);

    List<DisputeEntity> findAllByResolutionTypeAndResolvedAtBetweenOrderByResolvedAtAsc(
            String resolutionType, java.time.OffsetDateTime from, java.time.OffsetDateTime to);
}
