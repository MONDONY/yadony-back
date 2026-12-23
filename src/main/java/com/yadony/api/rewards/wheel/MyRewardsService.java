package com.yadony.api.rewards.wheel;

import com.yadony.api.common.PageResponse;
import com.yadony.api.rewards.wheel.dto.MyRewardResponse;
import com.yadony.api.rewards.wheel.dto.MyRewardResponse.Status;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import org.hibernate.query.NativeQuery;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Récompenses d'un compte, toutes origines réunies : codes personnels (roue, parrainage, bienvenue) et crédits
 * de solde. Une seule requête paginée ; l'état d'un code vient de son rachat : actif = utilisé, rendu après
 * annulation = de nouveau à utiliser s'il est encore valable.
 *
 * <p>Requête Hibernate et non {@code JdbcTemplate} : les dates y suivent {@code hibernate.jdbc.time_zone}, comme
 * à l'écriture.
 */
@Service
public class MyRewardsService {

    private static final int MAX_PAGE_SIZE = 50;

    private static final String REWARDS = """
            FROM (
              SELECT COALESCE(g.id, c.id) AS id,
                     CASE WHEN c.origin = 'REFERRAL_REWARD' THEN 'REFERRAL' ELSE c.origin END AS origin,
                     CASE WHEN c.discount_kind = 'COMMISSION_PERCENT' THEN 'FEE_CODE' ELSE 'PRICE_CODE' END AS type,
                     c.code AS code,
                     CAST(c.rate * 100 AS INTEGER) AS percent,
                     CAST(NULL AS NUMERIC(8,2)) AS amount,
                     COALESCE(g.obtained_at, c.created_at) AS obtained_at,
                     c.valid_to AS expires_at,
                     r.used_at AS used_at,
                     CASE WHEN r.used_at IS NOT NULL THEN 'USED'
                          WHEN c.status <> 'ACTIVE' OR c.deleted_at IS NOT NULL OR c.valid_to < :now THEN 'EXPIRED'
                          ELSE 'TO_USE' END AS status
                FROM promo_codes c
                LEFT JOIN reward_grants g ON g.promo_code_id = c.id
                LEFT JOIN (SELECT promo_code_id, MIN(redeemed_at) AS used_at FROM promo_redemptions
                            WHERE user_id = :userId AND released_at IS NULL GROUP BY promo_code_id) r
                       ON r.promo_code_id = c.id
               WHERE c.owner_user_id = :userId
                 AND c.origin IN ('REFERRAL_REWARD', 'REFERRAL_WELCOME', 'WHEEL', 'WHEEL_GOLD')
              UNION ALL
              SELECT g.id, g.source, 'WALLET', NULL, NULL, g.amount, g.obtained_at, NULL, g.obtained_at, 'USED'
                FROM reward_grants g
               WHERE g.user_id = :userId AND g.type = 'WALLET'
              UNION ALL
              SELECT i.id, 'REFERRAL', 'WALLET', NULL, NULL, CAST(i.credit_amount_cents / 100.0 AS NUMERIC(8,2)),
                     i.reward_chosen_at, NULL, i.reward_chosen_at, 'USED'
                FROM referral_invitations i
               WHERE i.referrer_user_id = :userId AND i.reward_choice = 'WALLET_CREDIT' AND i.deleted_at IS NULL
            ) rewards
            WHERE (:status = 'ALL' OR status = :status)
            """;

    private final EntityManager entityManager;
    private final WheelClock clock;
    private final WheelEligibility eligibility;

    public MyRewardsService(EntityManager entityManager, WheelClock clock, WheelEligibility eligibility) {
        this.entityManager = entityManager;
        this.clock = clock;
        this.eligibility = eligibility;
    }

    /** Du plus récent au plus ancien ; {@code status} nul : toutes. Taille de page bornée à {@value #MAX_PAGE_SIZE}. */
    public PageResponse<MyRewardResponse> list(String firebaseUid, Status status, int page, int size) {
        UUID userId = eligibility.user(firebaseUid).getId();
        LocalDateTime now = clock.now();
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        // Au-delà de ce que Hibernate sait sauter, la page est forcément vide.
        List<MyRewardResponse> content = pageable.getOffset() > Integer.MAX_VALUE ? List.of()
                : query("SELECT * " + REWARDS + " ORDER BY obtained_at DESC, id", userId, status, now)
                        .addScalar("id", UUID.class).addScalar("origin", String.class)
                        .addScalar("type", String.class).addScalar("code", String.class)
                        .addScalar("percent", Integer.class).addScalar("amount", BigDecimal.class)
                        .addScalar("obtained_at", LocalDateTime.class).addScalar("expires_at", LocalDateTime.class)
                        .addScalar("used_at", LocalDateTime.class).addScalar("status", String.class)
                        .setFirstResult((int) pageable.getOffset()).setMaxResults(pageable.getPageSize())
                        .getResultList().stream().map(MyRewardsService::toResponse).toList();
        return PageResponse.from(new PageImpl<>(content, pageable, count(userId, status, now)));
    }

    long countToUse(UUID userId, LocalDateTime now) {
        return count(userId, Status.TO_USE, now);
    }

    /** Au moins un gain, toutes origines et tous états confondus. */
    boolean hasAny(UUID userId, LocalDateTime now) {
        return count(userId, null, now) > 0;
    }

    private long count(UUID userId, Status status, LocalDateTime now) {
        return query("SELECT COUNT(*) AS total " + REWARDS, userId, status, now)
                .addScalar("total", Long.class).getSingleResult().get("total", Long.class);
    }

    @SuppressWarnings("unchecked")
    private NativeQuery<Tuple> query(String sql, UUID userId, Status status, LocalDateTime now) {
        NativeQuery<Tuple> query = entityManager.createNativeQuery(sql, Tuple.class).unwrap(NativeQuery.class);
        query.setParameter("userId", userId);
        query.setParameter("status", status == null ? "ALL" : status.name());
        query.setParameter("now", now);
        return query;
    }

    private static MyRewardResponse toResponse(Tuple t) {
        String type = t.get("type", String.class);
        Integer percent = t.get("percent", Integer.class);
        BigDecimal amount = t.get("amount", BigDecimal.class);
        return new MyRewardResponse(t.get("id", UUID.class), t.get("origin", String.class), type,
                t.get("code", String.class), "FEE_CODE".equals(type) ? percent : null,
                "PRICE_CODE".equals(type) ? percent : null, amount, amount == null ? null : "EUR",
                WheelClock.instant(t.get("obtained_at", LocalDateTime.class)),
                WheelClock.instant(t.get("expires_at", LocalDateTime.class)),
                WheelClock.instant(t.get("used_at", LocalDateTime.class)),
                Status.valueOf(t.get("status", String.class)));
    }
}
