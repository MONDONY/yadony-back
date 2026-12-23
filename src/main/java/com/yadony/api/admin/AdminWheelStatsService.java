package com.yadony.api.admin;

import com.yadony.api.admin.dto.WheelStatsResponse;
import com.yadony.api.admin.dto.WheelStatsResponse.MomentStats;
import com.yadony.api.admin.dto.WheelStatsResponse.SuspiciousPair;
import com.yadony.api.promo.PromoRedemptionRepository;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.wheel.config.DisplayConfig.Moment;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * Suivi mensuel des roues (page Récompenses de la console). Tout est compté par la base ; seuls les frais abandonnés
 * passent par {@link RewardBudgetService}, qui les recalcule colis par colis, un par code utilisé dans le mois.
 */
@Service
public class AdminWheelStatsService {

    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final RewardBudgetService budget;
    private final PromoRedemptionRepository redemptions;

    public AdminWheelStatsService(EntityManager entityManager, JdbcTemplate jdbc, RewardBudgetService budget,
                                  PromoRedemptionRepository redemptions) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.budget = budget;
        this.redemptions = redemptions;
    }

    /** Suivi du mois calendaire {@code month}, heure de Paris ; {@code null} = le mois en cours. */
    public WheelStatsResponse stats(YearMonth month) {
        ParisMonth m = month != null ? new ParisMonth(month) : ParisMonth.current();
        LocalDateTime from = m.startUtc();
        LocalDateTime to = m.endUtc();
        Object[] spins = between("""
                SELECT COUNT(DISTINCT user_id), COUNT(*), COUNT(*) FILTER (WHERE won)
                  FROM reward_wheel_spins WHERE played_at >= :from AND played_at < :to""", from, to).get(0);
        Object[] grants = between("""
                SELECT COUNT(*) FILTER (WHERE type = 'FEE_CODE'), COALESCE(SUM(amount) FILTER (WHERE type = 'WALLET'), 0)
                  FROM reward_grants WHERE obtained_at >= :from AND obtained_at < :to""", from, to).get(0);
        return new WheelStatsResponse(m.month().toString(), number(spins[0]), number(spins[1]),
                number(spins[2]), number(grants[0]),
                (int) redemptions.countActiveRedemptions(RewardBudgetService.WHEEL_ORIGINS, from, to),
                ((BigDecimal) grants[1]).setScale(2, RoundingMode.HALF_UP), budget.wheelWaivedFees(m), moments(m.month()),
                suspicious(from, to));
    }

    /**
     * Requête native par Hibernate, pas par {@link JdbcTemplate} : ces dates ont été écrites par des entités, et
     * Hibernate les convertit ({@code jdbc.time_zone}) quand le serveur ne tourne pas en UTC, un poste de travail.
     */
    @SuppressWarnings("unchecked")
    private List<Object[]> between(String sql, LocalDateTime from, LocalDateTime to) {
        return entityManager.createNativeQuery(sql).setParameter("from", from).setParameter("to", to).getResultList();
    }

    private static int number(Object count) {
        return ((Number) count).intValue();
    }

    private List<MomentStats> moments(YearMonth month) {
        return jdbc.query("""
                SELECT moment, COALESCE(SUM(times) FILTER (WHERE action = 'SHOWN'), 0),
                       COALESCE(SUM(times) FILTER (WHERE action = 'PLAYED'), 0),
                       COALESCE(SUM(times) FILTER (WHERE action = 'LATER'), 0)
                  FROM reward_wheel_displays WHERE paris_day BETWEEN ? AND ? GROUP BY moment""",
                (rs, i) -> new MomentStats(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)),
                month.atDay(1), month.atEndOfMonth()).stream()
                .sorted(Comparator.comparing(s -> Moment.valueOf(s.moment()))).toList();
    }

    /**
     * Paires expéditeur et voyageur, dans les deux sens, avec au moins 4 colis livrés en 30 jours glissants dont le
     * dernier est dans le mois : une série à cheval sur deux mois est vue. Que des identifiants, 100 paires
     * au plus, les plus actives d'abord.
     */
    private List<SuspiciousPair> suspicious(LocalDateTime from, LocalDateTime to) {
        return between("""
                WITH deliveries AS (
                    SELECT LEAST(b.sender_id, a.traveler_id) AS user_a, GREATEST(b.sender_id, a.traveler_id) AS user_b,
                           b.delivered_at
                      FROM bids b JOIN announcements a ON a.id = b.announcement_id
                     WHERE b.status = 'COMPLETED' AND b.sender_id <> a.traveler_id
                       AND b.delivered_at >= CAST(:from AS TIMESTAMP) - INTERVAL '30 days' AND b.delivered_at < :to
                ), counted AS (
                    SELECT user_a, user_b, delivered_at,
                           COUNT(*) OVER (PARTITION BY user_a, user_b ORDER BY delivered_at
                                          RANGE BETWEEN INTERVAL '30 days' PRECEDING AND CURRENT ROW) AS in_window
                      FROM deliveries
                )
                SELECT user_a, user_b, MAX(in_window) FROM counted WHERE delivered_at >= :from
                 GROUP BY user_a, user_b HAVING MAX(in_window) >= 4 ORDER BY 3 DESC, 1, 2 LIMIT 100""", from, to).stream()
                .map(r -> new SuspiciousPair((UUID) r[0], (UUID) r[1], number(r[2]))).toList();
    }
}
