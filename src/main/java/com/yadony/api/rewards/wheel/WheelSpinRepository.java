package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.WheelKind;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WheelSpinRepository extends JpaRepository<WheelSpinEntity, UUID> {

    Optional<WheelSpinEntity> findByUserIdAndIdempotencyKey(UUID userId, UUID idempotencyKey);

    List<WheelSpinEntity> findByUserIdOrderByPlayedAt(UUID userId);

    /** Le tour gagnant d'une série : elle finit au premier gain, il est donc seul. */
    Optional<WheelSpinEntity> findBySeriesIdAndWonTrue(UUID seriesId);

    /** Gains d'une roue entre {@code from} inclus et {@code to} exclu. */
    @Query("SELECT COUNT(s) FROM WheelSpinEntity s WHERE s.userId = :userId AND s.wheel = :wheel AND s.won = true "
            + "AND s.playedAt >= :from AND s.playedAt < :to")
    long countWins(@Param("userId") UUID userId, @Param("wheel") WheelKind wheel,
                   @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
