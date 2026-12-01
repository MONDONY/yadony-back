package com.yadony.api.tracking.declaration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Tâche des relances des déclarations de remise et de livraison (§ 5.7), toutes les 15 minutes : validation d'office
 * des livraisons à 48 h, litige des remises non confirmées 24 h après le départ, première question à l'expéditeur
 * 2 h avant la date limite de dépôt, question de livraison au voyageur une fois le jour d'arrivée passé, puis les
 * relances échues (donc aussi les questions posées dans ce passage, au passage suivant).
 *
 * <p>Sans effet drapeau {@code yadony.handover-declarations.enabled} éteint. <b>Pas</b> de {@code @Transactional}
 * ici : chaque colis vit dans sa propre transaction ({@link DeclarationReminderRunner}). Une étape en échec ne
 * bloque pas les suivantes. Cron externalisé, {@code "-"} en profil test.
 */
@Component
public class DeclarationReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(DeclarationReminderScheduler.class);

    private final DeclarationReminderRunner runner;
    private final DeclarationProperties properties;

    public DeclarationReminderScheduler(DeclarationReminderRunner runner, DeclarationProperties properties) {
        this.runner = runner;
        this.properties = properties;
    }

    @Scheduled(cron = "${yadony.handover-declarations.cron}", zone = "UTC")
    public void run() {
        runAt(Instant.now());
    }

    /** Un passage, à l'instant {@code now} : testable sans dépendre de l'horloge. */
    void runAt(Instant now) {
        if (!properties.enabled()) {
            return;
        }
        step("validation de livraison", () -> runner.autoConfirmDue(now));
        step("litige de remise non confirmée", () -> runner.escalateUnconfirmedHandovers(now));
        step("question à l'expéditeur", () -> runner.askSendersDue(now));
        step("question au voyageur", () -> runner.askTravelersDeliveryDue(now));
        step("relances", () -> runner.remindDue(now));
    }

    private static void step(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.error("Tâche des relances, étape « {} » échouée : {}", name, e.toString());
        }
    }
}
