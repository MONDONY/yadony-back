package com.yadony.api.rewards.wheel;

import com.yadony.api.common.UserZones;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

/** Plage du rappel « roue prête » : de 9 h inclus à 21 h exclu, à l'heure du pays de l'indicatif. */
final class WheelReminderHours {

    private static final int FIRST_HOUR = 9;
    private static final int LAST_HOUR = 21;
    /** L'indicatif 1 ne dit pas le fuseau : il faut être dans la plage aux deux bouts, Hawaï et Terre-Neuve. */
    private static final List<ZoneId> NORTH_AMERICA =
            List.of(ZoneId.of("Pacific/Honolulu"), ZoneId.of("America/St_Johns"));

    private WheelReminderHours() {
    }

    /** @param country pays de l'indicatif, tel que le réglage le nomme ({@code US/CA} pour l'indicatif 1) */
    static boolean open(String country, Instant now) {
        List<ZoneId> zones = "US/CA".equals(country) ? NORTH_AMERICA : List.of(UserZones.zoneFor(country));
        return zones.stream().map(zone -> now.atZone(zone).getHour())
                .allMatch(hour -> hour >= FIRST_HOUR && hour < LAST_HOUR);
    }
}
