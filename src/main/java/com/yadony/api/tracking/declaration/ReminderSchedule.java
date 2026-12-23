package com.yadony.api.tracking.declaration;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * Rythme des relances d'une déclaration (§ 5.7) : une première notification, puis un nombre fini de rappels, aux
 * attentes réglées par étape ({@link DeclarationProperties#reminderGaps}), puis plus rien. Un rappel qui tombe dans
 * la pause de nuit (heure locale) part à la fin de la pause, et compte. Dates en UTC, calcul de la pause dans le
 * fuseau donné (changements d'heure compris).
 */
public final class ReminderSchedule {

    private ReminderSchedule() {
    }

    /**
     * Prochaine échéance après la notification n° {@code sent} (la première compte) : le rappel suivant de cette étape,
     * ou, après le dernier, le moment de constater le silence ({@code unansweredAfter}, voir {@link #exhausted}).
     */
    static LocalDateTime afterSent(LocalDateTime lastUtc, int sent, DeclarationStage stage, DeclarationProperties p,
                                   ZoneId zone) {
        List<Duration> gaps = p.reminderGaps(stage);
        int reminders = Math.max(sent - 1, 0);
        return nextAfter(lastUtc, reminders < gaps.size() ? gaps.get(reminders) : p.unansweredAfter(), p, zone);
    }

    /** La première notification et tous les rappels de cette étape sont partis : plus rien à envoyer. */
    static boolean exhausted(int sent, DeclarationStage stage, DeclarationProperties p) {
        return sent > p.reminderGaps(stage).size();
    }

    /** {@code lastUtc} plus {@code gap}, reporté à la fin de la pause de nuit s'il y tombe. */
    static LocalDateTime nextAfter(LocalDateTime lastUtc, Duration gap, DeclarationProperties p, ZoneId zone) {
        return outOfQuietHours(lastUtc.plus(gap), zone, p.quietStart(), p.quietEnd());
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
