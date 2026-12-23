package com.yadony.api.rewards.wheel;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface WheelReminderRepository extends JpaRepository<WheelReminderEntity, UUID> {

    /** @param since moment où la personne a choisi le rappel */
    record Due(UUID seriesId, UUID userId, LocalDateTime availableAt, LocalDateTime since) {
    }

    /**
     * Séries rouvertes après une attente, dont aucune chance n'est jouée, d'un compte actif qui a choisi le rappel et
     * n'a pas encore été prévenu. Rappel choisi après la réouverture : gardé seulement s'il date d'avant ce mois.
     *
     * <p>Jointure assumée sur {@code NotificationPrefsEntity}, une entité d'un autre paquet : la préférence est le
     * filtre le plus sélectif (index partiel de V446). La lire par {@code WheelReminderPreference}, une personne à la
     * fois, obligerait à parcourir toutes les séries rouvertes. Lecture seule : elle ne s'écrit que par l'interface.
     */
    String DUE = "SELECT new com.yadony.api.rewards.wheel.WheelReminderRepository$Due(s.id, s.userId, s.availableAt, "
            + "p.wheelReminderSince) FROM WheelSeriesEntity s, NotificationPrefsEntity p, UserEntity u "
            + "WHERE p.userId = s.userId AND u.id = s.userId AND u.deletedAt IS NULL "
            + "AND u.status = com.yadony.api.auth.UserStatus.ACTIVE "
            + "AND s.wheel = com.yadony.api.rewards.wheel.config.WheelKind.NORMAL "
            + "AND s.source = com.yadony.api.rewards.wheel.WheelSeriesSource.COOLDOWN "
            + "AND s.status = com.yadony.api.rewards.wheel.WheelSeriesStatus.ACTIVE "
            + "AND s.createdAt < s.availableAt AND s.availableAt <= :now AND s.expiresAt > :now "
            + "AND s.chancesLeft = s.chancesTotal "
            + "AND (p.wheelReminderSince <= s.availableAt OR p.wheelReminderSince <= :monthStart) "
            + "AND NOT EXISTS (SELECT r.seriesId FROM WheelReminderEntity r WHERE r.seriesId = s.id) ";

    /** Page suivante, par id croissant après {@code after}. */
    @Query(DUE + "AND s.id > :after ORDER BY s.id")
    List<Due> findDue(@Param("now") LocalDateTime now, @Param("monthStart") LocalDateTime monthStart,
                      @Param("after") UUID after, Limit limit);

    /** La même condition, relue pour une série. */
    @Query(DUE + "AND s.id = :seriesId")
    List<Due> findDue(@Param("now") LocalDateTime now, @Param("monthStart") LocalDateTime monthStart,
                      @Param("seriesId") UUID seriesId);

    List<WheelReminderEntity> findByUserIdOrderByClaimedAt(UUID userId);

    /** Réserve le rappel de cette attente : 1 pour l'appel qui l'obtient, 0 pour tous les autres. */
    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO reward_wheel_reminders (series_id, user_id, claimed_at) "
            + "VALUES (:seriesId, :userId, :now) ON CONFLICT (series_id) DO NOTHING", nativeQuery = true)
    int claim(@Param("seriesId") UUID seriesId, @Param("userId") UUID userId, @Param("now") LocalDateTime now);
}
