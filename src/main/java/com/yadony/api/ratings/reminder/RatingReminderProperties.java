package com.yadony.api.ratings.reminder;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Rappels d'avis à donner (J+1 et J+3 après la dernière livraison). Détecté par
 * {@code @ConfigurationPropertiesScan}.
 *
 * <p>{@code delays} : un délai par rappel, compté depuis la livraison ; sa taille fixe le nombre de rappels.
 * {@code windowStartHour}/{@code windowEndHour} : plage d'envoi, à l'heure locale du destinataire.
 */
@ConfigurationProperties(prefix = "yadony.ratings.reminders")
public record RatingReminderProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue({"1d", "3d"}) List<Duration> delays,
        @DefaultValue("10") int windowStartHour,
        @DefaultValue("20") int windowEndHour) {

    public RatingReminderProperties {
        if (windowStartHour < 0 || windowEndHour > 24 || windowStartHour >= windowEndHour) {
            throw new IllegalArgumentException("yadony.ratings.reminders : fenêtre horaire invalide ("
                    + windowStartHour + "h-" + windowEndHour + "h)");
        }
        if (delays == null || delays.isEmpty()) {
            throw new IllegalArgumentException("yadony.ratings.reminders : au moins un délai");
        }
        Duration previous = Duration.ZERO;
        for (Duration delay : delays) {
            if (delay.compareTo(previous) <= 0) {
                throw new IllegalArgumentException(
                        "yadony.ratings.reminders : les délais doivent être positifs et strictement croissants");
            }
            previous = delay;
        }
        delays = List.copyOf(delays);
    }
}
