package com.yadony.api.rewards.wheel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Rappel « roue prête » : de 9 h à 21 h à l'heure du pays de l'indicatif")
class WheelReminderHoursTest {

    @ParameterizedTest(name = "{0} à {1} : {2}")
    @CsvSource({
            // Paris en hiver (UTC+1)
            "FR, 2026-12-23T07:59:59Z, false", "FR, 2026-12-23T08:00:00Z, true",
            "FR, 2026-12-23T19:59:59Z, true", "FR, 2026-12-23T20:00:00Z, false",
            // Passage à l'heure d'été le 29/03/2026 : 9 h passe de 08:00Z à 07:00Z
            "FR, 2026-03-28T07:00:00Z, false", "FR, 2026-03-29T06:59:59Z, false", "FR, 2026-03-29T07:00:00Z, true",
            "FR, 2026-03-28T19:30:00Z, true", "FR, 2026-03-29T19:00:00Z, false",
            // Retour à l'heure d'hiver le 25/10/2026
            "FR, 2026-10-24T07:00:00Z, true", "FR, 2026-10-25T07:00:00Z, false", "FR, 2026-10-25T08:00:00Z, true",
            "SN, 2026-12-23T08:59:59Z, false", "SN, 2026-12-23T09:00:00Z, true", "SN, 2026-12-23T20:59:59Z, true",
            "CM, 2026-12-23T08:00:00Z, true", "GB, 2026-07-01T08:00:00Z, true", "GB, 2026-12-23T08:00:00Z, false",
            // Un indicatif, quatre fuseaux : 9 h à Los Angeles, 21 h à New York
            "US/CA, 2026-12-23T16:59:59Z, false", "US/CA, 2026-12-23T17:00:00Z, true",
            "US/CA, 2026-12-24T01:59:59Z, true", "US/CA, 2026-12-24T02:00:00Z, false"
    })
    void window(String country, Instant now, boolean open) {
        assertThat(WheelReminderHours.open(country, now)).isEqualTo(open);
    }
}
