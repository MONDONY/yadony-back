package com.yadony.api.rewards.wheel;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.rewards.wheel.config.DisplayConfig;
import com.yadony.api.rewards.wheel.config.DisplayConfig.Moment;
import com.yadony.api.rewards.wheel.config.DisplayConfig.MomentConfig;
import com.yadony.api.rewards.wheel.config.ObjectiveType;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.dto.MyWheelsResponse;
import com.yadony.api.rewards.wheel.dto.WheelStateResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fenêtres de la roue : à quels moments l'app peut en ouvrir une, et combien. Ne touche jamais aux chances : une
 * limite d'affichage n'en fait perdre aucune.
 *
 * <p>Ce qui est montré est compté par jour de Paris, moment et action ({@code reward_wheel_displays}), par des
 * écritures atomiques : deux téléphones du même compte ne perdent aucun affichage.
 */
@Service
public class WheelDisplayService {

    /** @param modalAllowed faux quand une limite est atteinte, ou quand il n'y a rien à montrer */
    record Offer(boolean modalAllowed, List<MyWheelsResponse.Moment> moments) {
    }

    private final WheelConfigService config;
    private final WheelEligibility eligibility;
    private final JdbcTemplate jdbc;
    private final WheelClock clock;

    public WheelDisplayService(WheelConfigService config, WheelEligibility eligibility, JdbcTemplate jdbc,
                               WheelClock clock) {
        this.config = config;
        this.eligibility = eligibility;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Moments utiles à cette personne, d'après l'état des deux roues qui lui est rendu. */
    Offer offer(UUID userId, WheelStateResponse normal, WheelStateResponse gold, LocalDateTime now) {
        DisplayConfig display = config.display();
        List<MyWheelsResponse.Moment> moments = display.moments().stream()
                .filter(m -> Boolean.TRUE.equals(m.active()) && useful(m, normal, gold))
                .map(m -> new MyWheelsResponse.Moment(m.moment().name(), m.content().name(), m.delaySeconds(),
                        m.frequency().name())).toList();
        return new Offer(!moments.isEmpty() && withinLimits(userId, display, now), moments);
    }

    private static boolean useful(MomentConfig moment, WheelStateResponse normal, WheelStateResponse gold) {
        return switch (moment.content()) {
            case NORMAL -> normal.status() == WheelStatus.READY;
            case GOLD -> gold.status() == WheelStatus.READY;
            // Au plafond, majorité à confirmer ou roue fermée : une chance de plus ne se jouerait pas.
            case OBJECTIVE -> (normal.status() == WheelStatus.READY || normal.status() == WheelStatus.WAITING)
                    && normal.objectives().stream().anyMatch(o -> o.type() == objective(moment.moment()) && !o.done());
        };
    }

    /** L'objectif que l'app montre à ce moment (même choix que {@code wheelOfferFor} côté app). */
    private static ObjectiveType objective(Moment moment) {
        return moment == Moment.TRIP_PUBLISHED ? ObjectiveType.TRIP_FIRST_PARCEL : ObjectiveType.PARCEL_SENT;
    }

    private boolean withinLimits(UUID userId, DisplayConfig display, LocalDateTime now) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT (SELECT COALESCE(SUM(times), 0) FROM reward_wheel_displays
                         WHERE user_id = ? AND paris_day = ? AND action = 'SHOWN') < ?
                   AND NOT EXISTS (SELECT 1 FROM reward_wheel_display_states WHERE user_id = ? AND paused_until > ?)""",
                Boolean.class, userId, WheelClock.parisDate(now), display.maxPerDay(), userId, now));
    }

    /**
     * Compte une fenêtre. « Plus tard » autant de fois de suite que réglé ouvre la pause ; jouer remet la suite à zéro,
     * fermer sans répondre ne change rien. Pendant une pause, rien ne la prolonge.
     *
     * @throws YadonyBusinessException 422 {@code wheel-display-invalid}, propriété {@code field}
     */
    @Transactional
    public void record(String firebaseUid, String moment, String action) {
        Moment shown = parse(Moment.values(), moment, "moment");
        WheelDisplayAction done = parse(WheelDisplayAction.values(), action, "action");
        UUID userId = eligibility.user(firebaseUid).getId();
        LocalDateTime now = clock.now();
        jdbc.update("""
                INSERT INTO reward_wheel_displays AS d (user_id, paris_day, moment, action, times) VALUES (?, ?, ?, ?, 1)
                ON CONFLICT (user_id, paris_day, moment, action) DO UPDATE SET times = d.times + 1""",
                userId, WheelClock.parisDate(now), shown.name(), done.name());
        if (done == WheelDisplayAction.LATER) {
            later(userId, now);
        } else if (done == WheelDisplayAction.PLAYED) {
            jdbc.update("UPDATE reward_wheel_display_states SET later_streak = 0 WHERE user_id = ?", userId);
        }
    }

    private void later(UUID userId, LocalDateTime now) {
        DisplayConfig display = config.display();
        int limit = display.laterBeforePause();
        jdbc.update("INSERT INTO reward_wheel_display_states (user_id, later_streak) VALUES (?, 0) "
                + "ON CONFLICT (user_id) DO NOTHING", userId);
        jdbc.update("""
                UPDATE reward_wheel_display_states
                   SET later_streak = CASE WHEN later_streak + 1 >= ? THEN 0 ELSE later_streak + 1 END,
                       paused_until = CASE WHEN later_streak + 1 >= ? THEN ? ELSE paused_until END
                 WHERE user_id = ? AND (paused_until IS NULL OR paused_until <= ?)""",
                limit, limit, now.plusDays(display.pauseDays()), userId, now);
    }

    private static <E extends Enum<E>> E parse(E[] values, String raw, String field) {
        return Arrays.stream(values).filter(v -> v.name().equals(raw)).findFirst()
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "wheel-display-invalid", "problem.wheel-display-invalid", Map.of("field", field)));
    }
}
