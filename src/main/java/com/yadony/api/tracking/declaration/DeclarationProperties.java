package com.yadony.api.tracking.declaration;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.stream.LongStream;

/**
 * Réglages des déclarations de remise et de livraison (§ 5.7 de la spec). Détecté par
 * {@code @ConfigurationPropertiesScan}. Une valeur absente prend celle de la spec.
 *
 * @param enabled                           interrupteur ; éteint, les points d'accès répondent 404 {@code feature-disabled}
 * @param firstAskBeforeDeadline            première question à l'expéditeur avant la date limite de dépôt
 * @param handoverReminderGaps              remise (question ou « J'ai donné ») : attente avant chaque rappel, depuis la
 *                                          notification précédente ; autant de rappels que d'éléments, puis plus rien
 * @param deliveryQuestionGaps              même chose pour la question « Avez-vous livré ? »
 * @param unansweredAfter                   attente après le dernier rappel avant de constater le silence
 * @param quietStart                        début de la pause de nuit (heure locale)
 * @param quietEnd                          fin de la pause de nuit (heure locale)
 * @param autoConfirmAfter                  validation automatique d'une livraison déclarée
 * @param deliveryReminders                 rappels à l'expéditeur après une livraison déclarée
 * @param unconfirmedHandoverAfterDeparture litige si la remise n'est toujours pas confirmée après le départ
 * @param cron                              rythme de la tâche des relances
 */
@ConfigurationProperties(prefix = "yadony.handover-declarations")
public record DeclarationProperties(boolean enabled,
                                    Duration firstAskBeforeDeadline,
                                    List<Duration> handoverReminderGaps,
                                    List<Duration> deliveryQuestionGaps,
                                    Duration unansweredAfter,
                                    LocalTime quietStart,
                                    LocalTime quietEnd,
                                    Duration autoConfirmAfter,
                                    List<Duration> deliveryReminders,
                                    Duration unconfirmedHandoverAfterDeparture,
                                    String cron) {

    public DeclarationProperties {
        firstAskBeforeDeadline = firstAskBeforeDeadline != null ? firstAskBeforeDeadline : Duration.ofHours(2);
        handoverReminderGaps = orDefault(handoverReminderGaps, 2, 4, 18);
        deliveryQuestionGaps = orDefault(deliveryQuestionGaps, 24, 24, 24);
        unansweredAfter = unansweredAfter != null ? unansweredAfter : Duration.ofHours(24);
        quietStart = quietStart != null ? quietStart : LocalTime.of(22, 0);
        quietEnd = quietEnd != null ? quietEnd : LocalTime.of(7, 0);
        autoConfirmAfter = autoConfirmAfter != null ? autoConfirmAfter : Duration.ofHours(48);
        deliveryReminders = orDefault(deliveryReminders, 24, 44);
        unconfirmedHandoverAfterDeparture = unconfirmedHandoverAfterDeparture != null
                ? unconfirmedHandoverAfterDeparture : Duration.ofHours(24);
        cron = cron != null && !cron.isBlank() ? cron : "0 0/15 * * * *";
    }

    /** Attentes avant chaque rappel d'une question ou d'une remise déclarée de cette étape. */
    List<Duration> reminderGaps(DeclarationStage stage) {
        return stage == DeclarationStage.HANDOVER ? handoverReminderGaps : deliveryQuestionGaps;
    }

    private static List<Duration> orDefault(List<Duration> configured, long... hours) {
        return configured != null && !configured.isEmpty() ? List.copyOf(configured)
                : LongStream.of(hours).mapToObj(Duration::ofHours).toList();
    }

    /** Interrupteur éteint : 404 {@code feature-disabled} sur tous les points d'accès des déclarations. */
    public void requireEnabled() {
        if (!enabled) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.declarations");
        }
    }
}
