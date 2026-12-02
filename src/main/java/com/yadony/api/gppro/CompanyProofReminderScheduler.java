package com.yadony.api.gppro;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Relance hebdomadaire des sociétés sans justificatif accepté ni en attente. Idempotente : chaque société n'est
 * relancée qu'une fois par {@code yadony.company.proof-reminder-days} (7) jours, d'après
 * {@code company_proof_reminders.last_reminder_at}, tous rappels confondus (admin et espèces compris). Chaque
 * société passe dans sa propre transaction : un échec n'empêche pas les suivantes.
 */
@Component
public class CompanyProofReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(CompanyProofReminderScheduler.class);

    private final CompanyProofService service;

    CompanyProofReminderScheduler(CompanyProofService service) {
        this.service = service;
    }

    @Scheduled(cron = "${yadony.company.proof-reminder-cron:0 0 10 * * MON}", zone = "Europe/Paris")
    public void run() {
        int sent = 0;
        for (UUID userId : service.companiesDueForReminder()) {
            try {
                if (service.remindIfDue(userId)) {
                    sent++;
                }
            } catch (RuntimeException e) {
                log.warn("Rappel de justificatif de société ignoré pour {} : {}", userId, e.getClass().getSimpleName());
            }
        }
        if (sent > 0) {
            log.info("Rappels de justificatif de société envoyés : {}", sent);
        }
    }
}
