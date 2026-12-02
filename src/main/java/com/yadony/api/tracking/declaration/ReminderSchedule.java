package com.yadony.api.tracking.declaration;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * Rythme des relances d'une déclaration (§ 5.7) : {@code slowInterval} tant que moins de {@code slowCount}
 * relances sont parties, puis {@code fastInterval} ; une relance qui tombe dans la pause de nuit (heure locale)
 * part à la fin de la pause, et compte. Dates en UTC, calcul de la pause dans le fuseau donné (changements
 * d'heure compris).
 */
public final class ReminderSchedule {

    private ReminderSchedule() {
    }

    /** Prochaine relance après celle (ou la réponse) de {@code lastUtc}, {@code remindersSent} relances déjà parties. */
    public static LocalDateTime nextAfter(LocalDateTime lastUtc, int remindersSent, DeclarationProperties p,
                                          ZoneId zone) {
        LocalDateTime next = lastUtc.plus(remindersSent < p.slowCount() ? p.slowInterval() : p.fastInterval());
        return outOfQuietHours(next, zone, p.quietStart(), p.quietEnd());
    }

    /**
     * {@code utc} s'il tombe hors de la pause {@code [start, end[} (heure locale de {@code zone}), sinon l'instant
     * UTC de {@code end} local du jour où la pause se termine.
     */
    public static LocalDateTime outOfQuietHours(LocalDateTime utc, ZoneId zone, LocalTime start, LocalTime end) {
        ZonedDateTime local = utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone);
        LocalTime time = local.toLocalTime();
        LocalDate day = local.toLocalDate();
        boolean wrapsMidnight = start.isAfter(end);
        boolean quiet = wrapsMidnight
                ? !time.isBefore(start) || time.isBefore(end)
                : !time.isBefore(start) && time.isBefore(end);
        if (!quiet) {
            return utc;
        }
        LocalDate endDay = wrapsMidnight && !time.isBefore(start) ? day.plusDays(1) : day;
        return ZonedDateTime.of(endDay, end, zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
