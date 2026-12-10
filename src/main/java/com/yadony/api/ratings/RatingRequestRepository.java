package com.yadony.api.ratings;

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
}
