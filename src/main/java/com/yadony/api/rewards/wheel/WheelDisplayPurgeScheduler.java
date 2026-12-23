package com.yadony.api.rewards.wheel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * Chaque nuit : supprime physiquement les compteurs de fenêtres ({@code reward_wheel_displays}) de plus de 13 mois.
 * Seul le jour courant sert aux limites, et l'admin compare un mois à celui de l'année précédente ; sans purge, la
 * table grossit de quelques lignes par compte actif et par jour. Table technique, pas une entité métier : pas de soft
 * delete, comme {@code AssistantUserDailyUsageCleanupScheduler}. Idempotent, sans risque à rejouer.
 */
@Component
public class WheelDisplayPurgeScheduler {

    private static final Logger log = LoggerFactory.getLogger(WheelDisplayPurgeScheduler.class);
    static final int RETENTION_MONTHS = 13;

    private final JdbcTemplate jdbc;
    private final WheelClock clock;

    public WheelDisplayPurgeScheduler(JdbcTemplate jdbc, WheelClock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Par mois entiers : le suivi d'un mois encore gardé n'est jamais amputé. */
    @Scheduled(cron = "0 45 3 * * *", zone = "UTC")
    public void purgeOldDays() {
        LocalDate before = WheelClock.parisDate(clock.now()).withDayOfMonth(1).minusMonths(RETENTION_MONTHS);
        int deleted = jdbc.update("DELETE FROM reward_wheel_displays WHERE paris_day < ?", before);
        if (deleted > 0) {
            log.info("Roue : {} compteurs de fenêtres antérieurs au {} purgés", deleted, before);
        }
    }
}
