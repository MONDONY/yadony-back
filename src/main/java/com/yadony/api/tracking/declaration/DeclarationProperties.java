package com.yadony.api.tracking.declaration;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.LocalTime;
import java.util.List;

/**
 * Réglages des déclarations de remise et de livraison (§ 5.7 de la spec). Détecté par
 * {@code @ConfigurationPropertiesScan}. Une valeur absente prend celle de la spec.
 *
 * @param enabled                           interrupteur ; éteint, les points d'accès répondent 404 {@code feature-disabled}
 * @param firstAskBeforeDeadline            première question à l'expéditeur avant la date limite de dépôt
 * @param slowInterval                      intervalle des premières relances
 * @param slowCount                         nombre de relances à {@code slowInterval}
 * @param fastInterval                      intervalle des relances suivantes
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
                                    Duration slowInterval,
                                    int slowCount,
                                    Duration fastInterval,
                                    LocalTime quietStart,
                                    LocalTime quietEnd,
                                    Duration autoConfirmAfter,
                                    List<Duration> deliveryReminders,
                                    Duration unconfirmedHandoverAfterDeparture,
                                    String cron) {

    public DeclarationProperties {
        firstAskBeforeDeadline = firstAskBeforeDeadline != null ? firstAskBeforeDeadline : Duration.ofHours(2);
        slowInterval = slowInterval != null ? slowInterval : Duration.ofHours(2);
        slowCount = slowCount > 0 ? slowCount : 5;
        fastInterval = fastInterval != null ? fastInterval : Duration.ofHours(1);
        quietStart = quietStart != null ? quietStart : LocalTime.of(22, 0);
        quietEnd = quietEnd != null ? quietEnd : LocalTime.of(7, 0);
        autoConfirmAfter = autoConfirmAfter != null ? autoConfirmAfter : Duration.ofHours(48);
        deliveryReminders = deliveryReminders != null && !deliveryReminders.isEmpty()
                ? List.copyOf(deliveryReminders) : List.of(Duration.ofHours(24), Duration.ofHours(44));
        unconfirmedHandoverAfterDeparture = unconfirmedHandoverAfterDeparture != null
                ? unconfirmedHandoverAfterDeparture : Duration.ofHours(24);
        cron = cron != null && !cron.isBlank() ? cron : "0 0/15 * * * *";
    }

    /** Interrupteur éteint : 404 {@code feature-disabled} sur tous les points d'accès des déclarations. */
    public void requireEnabled() {
        if (!enabled) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.declarations");
        }
    }
}
