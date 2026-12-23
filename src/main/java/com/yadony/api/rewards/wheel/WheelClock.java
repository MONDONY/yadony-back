package com.yadony.api.rewards.wheel;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/** L'heure de la roue : à la seconde, en UTC en base, au calendrier de Paris pour le mois et l'âge. */
@Component
public class WheelClock {

    static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    private final Clock clock;

    @Autowired
    public WheelClock() {
        this(Clock.systemUTC());
    }

    public WheelClock(Clock clock) {
        this.clock = clock;
    }

    public LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    }

    static Instant instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC);
    }

    static LocalDate parisDate(LocalDateTime utc) {
        return utc.atZone(ZoneOffset.UTC).withZoneSameInstant(PARIS).toLocalDate();
    }

    /** Début (UTC) du mois de Paris qui contient {@code utc}, décalé de {@code plusMonths} mois. */
    static LocalDateTime parisMonthStart(LocalDateTime utc, int plusMonths) {
        return parisDate(utc).withDayOfMonth(1).plusMonths(plusMonths).atStartOfDay(PARIS)
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }
}
