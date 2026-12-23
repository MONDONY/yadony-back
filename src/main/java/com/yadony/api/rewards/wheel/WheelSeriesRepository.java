package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.WheelKind;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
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

    /** Séries ouvertes d'un compte, les deux roues, dans l'ordre des ids comme {@link #lockOpen}. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.userId = :userId AND " + OPEN + " ORDER BY s.id")
    List<WheelSeriesEntity> lockAllOpen(@Param("userId") UUID userId);

    List<WheelSeriesEntity> findByUserIdOrderByCreatedAt(UUID userId);

    /**
     * Séries ouvertes nées d'un même fait, toutes sources en UNE requête et dans l'ordre des ids, celui de
     * {@link #lockOpen} : un compte peut en avoir deux pour un colis (voyageur et parrain).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.source IN :sources AND s.reference = :reference AND " + OPEN
            + " ORDER BY s.id")
    List<WheelSeriesEntity> lockOpenByReference(@Param("sources") Collection<WheelSeriesSource> sources,
                                                @Param("reference") String reference);

    /** Séries gagnées de cette origine, verrouillées : leur code peut être retiré. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM WheelSeriesEntity s WHERE s.source IN :sources AND s.reference = :reference "
            + "AND s.status = com.yadony.api.rewards.wheel.WheelSeriesStatus.WON ORDER BY s.id")
    List<WheelSeriesEntity> lockWon(@Param("sources") Collection<WheelSeriesSource> sources,
                                    @Param("reference") String reference);

    /**
     * Une série déjà donnée, dont la référence commence par {@code prefix}. Ne compte pas une série annulée
     * intacte, ni annulée parce que son code a été retiré (elle a alors un tour gagnant) : l'objectif se regagne.
     */
    @Query("SELECT COUNT(s) > 0 FROM WheelSeriesEntity s WHERE s.userId = :userId AND s.source = :source "
            + "AND s.reference LIKE CONCAT(:prefix, '%') "
            + "AND NOT (s.status = com.yadony.api.rewards.wheel.WheelSeriesStatus.CANCELLED "
            + "AND (s.chancesLeft = s.chancesTotal OR EXISTS (SELECT t.id FROM WheelSpinEntity t "
            + "WHERE t.seriesId = s.id AND t.won = true)))")
    boolean existsNotGivenBack(@Param("userId") UUID userId, @Param("source") WheelSeriesSource source,
                               @Param("prefix") String prefix);

    Optional<WheelSeriesEntity> findByUserIdAndWheelAndSourceAndReference(
            UUID userId, WheelKind wheel, WheelSeriesSource source, String reference);

    boolean existsByUserIdAndWheelAndSource(UUID userId, WheelKind wheel, WheelSeriesSource source);

    /** Sources déjà données à ce compte, quel que soit l'état de la série. */
    @Query("SELECT DISTINCT s.source FROM WheelSeriesEntity s WHERE s.userId = :userId AND s.wheel = :wheel")
    Set<WheelSeriesSource> findGrantedSources(@Param("userId") UUID userId, @Param("wheel") WheelKind wheel);
}
