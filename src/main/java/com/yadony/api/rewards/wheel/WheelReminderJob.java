package com.yadony.api.rewards.wheel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Passage régulier du rappel « roue prête » ({@link WheelReminderService#remindDue}). {@code "-"} l'éteint. */
@Component
public class WheelReminderJob {

    private static final Logger log = LoggerFactory.getLogger(WheelReminderJob.class);

    private final WheelReminderService reminders;

    public WheelReminderJob(WheelReminderService reminders) {
        this.reminders = reminders;
    }

    @Scheduled(cron = "${yadony.rewards.wheel-reminder-cron:0 */10 * * * *}")
    public void run() {
        try {
            int sent = reminders.remindDue();
            if (sent > 0) {
                log.info("Rappels « roue prête » : {}", sent);
            }
        } catch (RuntimeException e) {
            log.error("Rappels « roue prête » en échec", e);
        }
    }
}
