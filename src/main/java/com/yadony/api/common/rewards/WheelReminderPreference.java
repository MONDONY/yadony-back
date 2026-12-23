package com.yadony.api.common.rewards;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Le rappel « roue prête » dans les réglages de notification. Éteint tant que la personne ne l'a pas choisi. Tenu par
 * le paquet {@code notifications}, lu et changé par la roue.
 */
public interface WheelReminderPreference {

    boolean isWheelReminderEnabled(UUID userId);

    /** Date du choix (UTC) ; vide si le rappel est éteint. */
    Optional<LocalDateTime> wheelReminderSince(UUID userId);

    /** Idempotent : rallumer un rappel déjà allumé garde sa date. {@code now} : heure UTC. */
    void setWheelReminder(UUID userId, boolean enabled, LocalDateTime now);
}
