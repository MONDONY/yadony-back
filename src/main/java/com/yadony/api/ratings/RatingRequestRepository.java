package com.yadony.api.ratings;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RatingRequestRepository extends JpaRepository<RatingRequestEntity, UUID> {

    Optional<RatingRequestEntity> findByRaterIdAndRatedUserIdAndAnnouncementId(
            UUID raterId, UUID ratedUserId, UUID announcementId);

    /**
     * Verrou de ligne sur la demande de cette paire, tenu jusqu'à la fin de la transaction, par un UPDATE neutre
     * (exécutable sous H2, comme {@code BidRepository.lockForUpdate}). À appeler AVANT de lire la demande : deux
     * colis de la même paire livrés en même temps se sérialisent au lieu de s'écraser l'un l'autre. Renvoie 0 si la
     * demande n'existe pas encore (la création concurrente est alors départagée par l'index unique).
     */
    @Modifying
    @Query("UPDATE RatingRequestEntity r SET r.status = r.status WHERE r.raterId = :raterId "
            + "AND r.ratedUserId = :ratedUserId AND r.announcementId = :announcementId")
    int lockByTriple(@Param("raterId") UUID raterId, @Param("ratedUserId") UUID ratedUserId,
                     @Param("announcementId") UUID announcementId);

    /** La demande de ce noteur qui couvre ce colis (liaison {@code rating_request_bids}). */
    @Query("SELECT r FROM RatingRequestEntity r JOIN r.bidIds b WHERE b = :bidId AND r.raterId = :raterId")
    Optional<RatingRequestEntity> findByBidIdAndRaterId(@Param("bidId") UUID bidId, @Param("raterId") UUID raterId);

    /** Les demandes (une par sens) qui couvrent ce colis. */
    @Query("SELECT r FROM RatingRequestEntity r JOIN r.bidIds b WHERE b = :bidId")
    List<RatingRequestEntity> findAllByBidId(@Param("bidId") UUID bidId);

    /** Demandes en attente d'un noteur, non échues, la livraison la plus ancienne (donc la plus pressée) d'abord. */
    @Query("SELECT r FROM RatingRequestEntity r WHERE r.raterId = :raterId "
            + "AND r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING AND r.expiresAt > :now "
            + "ORDER BY r.lastDeliveredAt ASC, r.id ASC")
    List<RatingRequestEntity> findPendingForRater(@Param("raterId") UUID raterId, @Param("now") LocalDateTime now);
    /**
     * Verrou de ligne sur une demande de ce noteur (jamais celle d'un tiers), tenu jusqu'à la fin de la transaction (UPDATE neutre, comme
     * {@link #lockByTriple}) : deux soumissions simultanées de la même demande se sérialisent.
     */
    @Modifying
    @Query("UPDATE RatingRequestEntity r SET r.status = r.status WHERE r.id = :id AND r.raterId = :raterId")
    int lockByIdAndRaterId(@Param("id") UUID id, @Param("raterId") UUID raterId);

    /** Statut lu en base, hors cache de session : à relire après {@link #lockByIdAndRaterId}. */
    @Query("SELECT r.status FROM RatingRequestEntity r WHERE r.id = :id")
    Optional<RatingRequestStatus> findStatusById(@Param("id") UUID id);

    // --- Ordonnanceur du cycle de vie (RatingLifecycleScheduler) ---
    // Toutes ces requêtes se parcourent par identifiant croissant ({@code after} = dernier identifiant vu) : une
    // demande qui échoue à chaque passage ne bloque jamais celles qui la suivent.

    /** Colis livré sans demande d'avis : identifiant et date de livraison. */
    interface LostDelivery {
        UUID getBidId();
        LocalDateTime getDeliveredAt();
    }

    /**
     * Colis livrés depuis {@code since}, non supprimés, sans aucune demande d'avis (événement perdu). Mêmes
     * exclusions que {@code RatingRequestService.recordDelivery} (expéditeur absent, trajet absent ou supprimé,
     * voyageur absent ou égal à l'expéditeur) : un colis sélectionné produit toujours ses demandes, sinon il
     * reviendrait à chaque passage. Parcours par identifiant croissant au-delà de {@code after}.
     */
    @Query("SELECT b.id AS bidId, b.deliveredAt AS deliveredAt FROM BidEntity b "
            + "WHERE b.status = com.yadony.api.matching.BidStatus.COMPLETED AND b.deletedAt IS NULL "
            + "AND b.deliveredAt IS NOT NULL AND b.deliveredAt >= :since AND b.senderId IS NOT NULL "
            + "AND EXISTS (SELECT 1 FROM AnnouncementEntity a WHERE a.id = b.announcementId "
            + "AND a.deletedAt IS NULL AND a.travelerId IS NOT NULL AND a.travelerId <> b.senderId) "
            + "AND NOT EXISTS (SELECT 1 FROM RatingRequestEntity r JOIN r.bidIds rb WHERE rb = b.id) "
            + "AND b.id > :after ORDER BY b.id ASC")
    List<LostDelivery> findLostDeliveries(@Param("since") LocalDateTime since, @Param("after") UUID after,
                                          Pageable page);

    /** Demandes suspendues dont aucun colis n'a plus de litige ouvert. */
    @Query("SELECT r.id FROM RatingRequestEntity r WHERE r.onHold = true AND NOT EXISTS ("
            + "SELECT 1 FROM RatingRequestEntity r2 JOIN r2.bidIds b2, DisputeEntity d "
            + "WHERE r2.id = r.id AND d.bidId = b2 AND d.deletedAt IS NULL AND d.status <> :resolved) "
            + "AND r.id > :after ORDER BY r.id ASC")
    List<UUID> findReleasableHoldIds(@Param("resolved") String resolved,
                         @Param("after") UUID after, Pageable page);

    /**
     * Demandes non suspendues encore actives (en attente, ou avis donné mais pas publié) dont un colis a un litige
     * ouvert : elles auraient dû être suspendues (événement de litige perdu).
     */
    @Query("SELECT r.id FROM RatingRequestEntity r WHERE r.onHold = false "
            + "AND (r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING "
            + "OR (r.status = com.yadony.api.ratings.RatingRequestStatus.DONE AND EXISTS ("
            + "SELECT 1 FROM RatingEntity x WHERE x.id = r.ratingId AND x.publishedAt IS NULL))) "
            + "AND EXISTS (SELECT 1 FROM RatingRequestEntity r2 JOIN r2.bidIds b2, DisputeEntity d "
            + "WHERE r2.id = r.id AND d.bidId = b2 AND d.deletedAt IS NULL AND d.status <> :resolved) "
            + "AND r.id > :after ORDER BY r.id ASC")
    List<UUID> findHoldableIds(@Param("resolved") String resolved,
                         @Param("after") UUID after, Pageable page);

    /** Demandes échues, non suspendues : en attente, ou avis donné dont la note n'est pas publiée. */
    @Query("SELECT r.id FROM RatingRequestEntity r WHERE r.onHold = false AND r.expiresAt <= :now "
            + "AND (r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING "
            + "OR (r.status = com.yadony.api.ratings.RatingRequestStatus.DONE AND EXISTS ("
            + "SELECT 1 FROM RatingEntity x WHERE x.id = r.ratingId AND x.publishedAt IS NULL))) "
            + "AND r.id > :after ORDER BY r.id ASC")
    List<UUID> findExpiredIds(@Param("now") LocalDateTime now,
                         @Param("after") UUID after, Pageable page);

    /**
     * Avis donnés, non échus, dont la note n'est pas publiée alors que rien ne la retient : ni suspension, ni miroir
     * en suspens ou encore en attente dans son délai. Filet après une publication manquée.
     */
    @Query("SELECT r.id FROM RatingRequestEntity r WHERE r.onHold = false "
            + "AND r.status = com.yadony.api.ratings.RatingRequestStatus.DONE AND r.expiresAt > :now "
            + "AND EXISTS (SELECT 1 FROM RatingEntity x WHERE x.id = r.ratingId AND x.publishedAt IS NULL) "
            + "AND NOT EXISTS (SELECT 1 FROM RatingRequestEntity m WHERE m.raterId = r.ratedUserId "
            + "AND m.ratedUserId = r.raterId AND m.announcementId = r.announcementId AND (m.onHold = true "
            + "OR (m.status = com.yadony.api.ratings.RatingRequestStatus.PENDING AND m.expiresAt > :now))) "
            + "AND r.id > :after ORDER BY r.id ASC")
    List<UUID> findPublishableIds(@Param("now") LocalDateTime now,
                         @Param("after") UUID after, Pageable page);

    // --- Rappels (RatingReminderScheduler) ---

    /**
     * Noteurs ayant au moins une demande peut-être à rappeler (en attente, non suspendue, non échue, moins de
     * {@code max} rappels, livrée avant {@code deliveredBefore}), par identifiant croissant au-delà de {@code after}.
     */
    @Query("SELECT DISTINCT r.raterId FROM RatingRequestEntity r WHERE r.onHold = false "
            + "AND r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING AND r.expiresAt > :now "
            + "AND r.reminderCount < :max AND r.lastDeliveredAt <= :deliveredBefore "
            + "AND r.raterId > :after ORDER BY r.raterId ASC")
    List<UUID> findRaterIdsToRemind(@Param("now") LocalDateTime now,
                                    @Param("deliveredBefore") LocalDateTime deliveredBefore,
                                    @Param("max") short max, @Param("after") UUID after, Pageable page);

    /** Ce noteur a-t-il reçu un rappel après {@code since}, quelle que soit la demande ? */
    boolean existsByRaterIdAndLastReminderAtAfter(UUID raterId, LocalDateTime since);

    /**
     * Réserve un rappel : n'écrit que si la demande est toujours à rappeler (en attente, non suspendue, non échue,
     * compteur inchangé, dernière livraison avant {@code deliveredBefore}). Renvoie 1 si réservé, 0 sinon. Seules les
     * colonnes de suivi (et {@code updatedAt}) sont écrites : un avis donné au même moment n'est jamais écrasé.
     */
    @Modifying
    @Query("UPDATE RatingRequestEntity r SET r.reminderCount = :next, r.lastReminderAt = :now, "
            + "r.updatedAt = :now WHERE r.id = :id "
            + "AND r.deletedAt IS NULL AND r.onHold = false "
            + "AND r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING AND r.expiresAt > :now "
            + "AND r.reminderCount = :current AND r.lastDeliveredAt <= :deliveredBefore")
    int reserveReminder(@Param("id") UUID id, @Param("current") short current, @Param("next") short next,
                        @Param("now") LocalDateTime now, @Param("deliveredBefore") LocalDateTime deliveredBefore);
}
