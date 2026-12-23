package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.WheelKind;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface WheelSeriesRepository extends JpaRepository<WheelSeriesEntity, UUID> {

    String OPEN = "s.status IN (com.yadony.api.rewards.wheel.WheelSeriesStatus.ACTIVE, "
            + "com.yadony.api.rewards.wheel.WheelSeriesStatus.SUSPENDED)";

    /** Séries ouvertes d'une roue : jouables, à venir ou suspendues. */
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.userId = :userId AND s.wheel = :wheel AND " + OPEN
            + " ORDER BY s.expiresAt, s.id")
    List<WheelSeriesEntity> findOpen(@Param("userId") UUID userId, @Param("wheel") WheelKind wheel);

    /** Comme {@link #findOpen}, lignes verrouillées : une annulation ou une suspension attend la fin du tour. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.userId = :userId AND s.wheel = :wheel AND " + OPEN
            + " ORDER BY s.id")
    List<WheelSeriesEntity> lockOpen(@Param("userId") UUID userId, @Param("wheel") WheelKind wheel);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.source = :source AND s.reference = :reference AND " + OPEN
            + " ORDER BY s.id")
    List<WheelSeriesEntity> lockOpenByReference(@Param("source") WheelSeriesSource source,
                                                @Param("reference") String reference);

    Optional<WheelSeriesEntity> findByUserIdAndWheelAndSourceAndReference(
            UUID userId, WheelKind wheel, WheelSeriesSource source, String reference);

    boolean existsByUserIdAndWheelAndSource(UUID userId, WheelKind wheel, WheelSeriesSource source);

    /** Sources déjà données à ce compte, quel que soit l'état de la série. */
    @Query("SELECT DISTINCT s.source FROM WheelSeriesEntity s WHERE s.userId = :userId AND s.wheel = :wheel")
    Set<WheelSeriesSource> findGrantedSources(@Param("userId") UUID userId, @Param("wheel") WheelKind wheel);
}
