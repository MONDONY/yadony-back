package com.yadony.api.rewards;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Mois calendaire de Paris, début inclus et fin exclue ; dates en base stockées en UTC sans fuseau. */
public record ParisMonth(YearMonth month) {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    public static ParisMonth current() {
        return new ParisMonth(YearMonth.now(PARIS));
    }

    /** Le mois de Paris qui contient cet instant UTC. */
    public static ParisMonth of(LocalDateTime utc) {
        return new ParisMonth(YearMonth.from(utc.atZone(ZoneOffset.UTC).withZoneSameInstant(PARIS)));
    }

    public Instant start() {
        return month.atDay(1).atStartOfDay(PARIS).toInstant();
    }

    public Instant end() {
        return new ParisMonth(month.plusMonths(1)).start();
    }

    public LocalDateTime startUtc() {
        return LocalDateTime.ofInstant(start(), ZoneOffset.UTC);
    }

    public LocalDateTime endUtc() {
        return LocalDateTime.ofInstant(end(), ZoneOffset.UTC);
    }
}
