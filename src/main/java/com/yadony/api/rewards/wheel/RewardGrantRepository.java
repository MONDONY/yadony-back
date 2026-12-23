package com.yadony.api.rewards.wheel;

import com.yadony.api.promo.PromoCodeOrigin;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RewardGrantRepository extends JpaRepository<RewardGrantEntity, UUID> {

    List<RewardGrantEntity> findByUserIdOrderByObtainedAt(UUID userId);

    /** {@code reference} : l'id du tour gagnant. */
    Optional<RewardGrantEntity> findByReference(String reference);

    /** Soldes offerts par la roue (toujours en euros), {@code from} inclus et {@code to} exclu. */
    @Query("SELECT COALESCE(SUM(g.amount), 0) FROM RewardGrantEntity g "
            + "WHERE g.type = com.yadony.api.rewards.wheel.config.PrizeType.WALLET "
            + "AND g.obtainedAt >= :from AND g.obtainedAt < :to")
    BigDecimal sumWalletGranted(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /** Gains en solde de ce compte sur une roue, {@code from} inclus et {@code to} exclu. */
    @Query("SELECT COUNT(g) FROM RewardGrantEntity g WHERE g.userId = :userId AND g.source = :source "
            + "AND g.type = com.yadony.api.rewards.wheel.config.PrizeType.WALLET "
            + "AND g.obtainedAt >= :from AND g.obtainedAt < :to")
    long countWalletWins(@Param("userId") UUID userId, @Param("source") PromoCodeOrigin source,
                         @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
