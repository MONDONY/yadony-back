package com.yadony.api.ratings;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RatingRequestRepository extends JpaRepository<RatingRequestEntity, UUID> {

    Optional<RatingRequestEntity> findByRaterIdAndRatedUserIdAndAnnouncementId(
            UUID raterId, UUID ratedUserId, UUID announcementId);

    /** La demande de ce noteur qui couvre ce colis (liaison {@code rating_request_bids}). */
    @Query("SELECT r FROM RatingRequestEntity r JOIN r.bidIds b WHERE b = :bidId AND r.raterId = :raterId")
    Optional<RatingRequestEntity> findByBidIdAndRaterId(@Param("bidId") UUID bidId, @Param("raterId") UUID raterId);

    /** Demandes en attente d'un noteur, non échues, la plus pressée d'abord. */
    @Query("SELECT r FROM RatingRequestEntity r WHERE r.raterId = :raterId "
            + "AND r.status = com.yadony.api.ratings.RatingRequestStatus.PENDING AND r.expiresAt > :now "
            + "ORDER BY r.expiresAt ASC")
    List<RatingRequestEntity> findPendingForRater(@Param("raterId") UUID raterId, @Param("now") LocalDateTime now);
}
