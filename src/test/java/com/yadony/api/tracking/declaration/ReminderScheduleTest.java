package com.yadony.api.tracking.declaration;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Rythme des relances (§ 5.7) : 2 h ×5, puis 1 h, pause de nuit 22 h → 7 h à l'heure locale. */
class ReminderScheduleTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final ZoneId ABIDJAN = ZoneId.of("Africa/Abidjan");

    private static final DeclarationProperties PROPS = new DeclarationProperties(true,
            Duration.ofHours(2), Duration.ofHours(2), 5, Duration.ofHours(1),
            LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
            List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");

    @Test
    void firstFiveRemindersAreTwoHoursApart() {
        // 08:00 UTC en juin = 10:00 à Paris : loin de la pause de nuit.
        LocalDateTime last = LocalDateTime.of(2026, 6, 10, 8, 0);
        for (int sent = 0; sent < 5; sent++) {
            assertThat(ReminderSchedule.nextAfter(last, sent, PROPS, PARIS))
                    .as("relance %d → %d", sent, sent + 1)
                    .isEqualTo(last.plusHours(2));
        }
    }

    @Test
    void fromSixthReminderOnIntervalIsOneHour() {
        LocalDateTime last = LocalDateTime.of(2026, 6, 10, 8, 0);
        assertThat(ReminderSchedule.nextAfter(last, 5, PROPS, PARIS)).isEqualTo(last.plusHours(1));
        assertThat(ReminderSchedule.nextAfter(last, 12, PROPS, PARIS)).isEqualTo(last.plusHours(1));
    }

    @Test
    void reminderFallingAt2330Paris_movesTo0700NextDay() {
        // 20:30 UTC en janvier = 21:30 Paris ; + 2 h = 23:30 Paris → 07:00 Paris le lendemain = 06:00 UTC.
        LocalDateTime last = LocalDateTime.of(2026, 1, 15, 20, 30);
        assertThat(ReminderSchedule.nextAfter(last, 0, PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 1, 16, 6, 0));
        // Appel direct : 22:30 UTC en janvier = 23:30 Paris.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 1, 15, 22, 30), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 1, 16, 6, 0));
    }

    @Test
    void reminderAt0630_movesTo0700SameDay() {
        // 05:30 UTC en janvier = 06:30 Paris → 07:00 Paris le même jour = 06:00 UTC.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 1, 16, 5, 30), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 1, 16, 6, 0));
    }

    @Test
    void outsideQuietHours_isUnchanged() {
        LocalDateTime noon = LocalDateTime.of(2026, 1, 16, 11, 0);
        assertThat(ReminderSchedule.outOfQuietHours(noon, PARIS, LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(noon);
        // 07:00 pile est hors pause, 22:00 pile est dans la pause.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 1, 16, 6, 0), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0))).isEqualTo(LocalDateTime.of(2026, 1, 16, 6, 0));
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 1, 16, 21, 0), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0))).isEqualTo(LocalDateTime.of(2026, 1, 17, 6, 0));
    }

    @Test
    void dstNightOct2026_paris_stillLandsAt0700Local() {
        // Nuit du 24 au 25/10/2026 : 03:00 CEST → 02:00 CET. 21:30 UTC le 24 = 23:30 CEST.
        // 07:00 CET le 25 = 06:00 UTC (et non 05:00 UTC, l'heure d'été de la veille).
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 24, 21, 30), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
        // 01:30 UTC le 25 = 02:30 CET (après le changement) → 07:00 CET = 06:00 UTC.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 25, 1, 30), PARIS,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
    }

    @Test
    void abidjanZone_utcPlus0_quietHoursComputedInLocalTime() {
        // Abidjan = UTC+0 toute l'année : 21:30 UTC est 21:30 locale, hors pause.
        LocalDateTime evening = LocalDateTime.of(2026, 6, 10, 21, 30);
        assertThat(ReminderSchedule.outOfQuietHours(evening, ABIDJAN, LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(evening);
        // Même instant à Paris (23:30 CEST) : repoussé à 07:00 Paris = 05:00 UTC.
        assertThat(ReminderSchedule.outOfQuietHours(evening, PARIS, LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 6, 11, 5, 0));
        // 22:30 UTC à Abidjan → 07:00 locale le lendemain = 07:00 UTC.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 6, 10, 22, 30), ABIDJAN,
                LocalTime.of(22, 0), LocalTime.of(7, 0)))
                .isEqualTo(LocalDateTime.of(2026, 6, 11, 7, 0));
    }

    @Test
    void daytimeQuietWindow_notWrappingMidnight_movesToEndSameDay() {
        // Fenêtre qui ne traverse pas minuit (12:00 → 14:00), par robustesse du réglage.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 6, 10, 12, 30), ABIDJAN,
                LocalTime.of(12, 0), LocalTime.of(14, 0)))
                .isEqualTo(LocalDateTime.of(2026, 6, 10, 14, 0));
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 6, 10, 15, 0), ABIDJAN,
                LocalTime.of(12, 0), LocalTime.of(14, 0)))
                .isEqualTo(LocalDateTime.of(2026, 6, 10, 15, 0));
    }

    @Test
    void properties_missingValues_fallBackToSpecDefaults() {
        DeclarationProperties p = new DeclarationProperties(false, null, null, 0, null, null, null, null,
                null, null, null);
        assertThat(p.firstAskBeforeDeadline()).isEqualTo(Duration.ofHours(2));
        assertThat(p.slowInterval()).isEqualTo(Duration.ofHours(2));
        assertThat(p.slowCount()).isEqualTo(5);
        assertThat(p.fastInterval()).isEqualTo(Duration.ofHours(1));
        assertThat(p.quietStart()).isEqualTo(LocalTime.of(22, 0));
        assertThat(p.quietEnd()).isEqualTo(LocalTime.of(7, 0));
        assertThat(p.autoConfirmAfter()).isEqualTo(Duration.ofHours(48));
        assertThat(p.deliveryReminders()).containsExactly(Duration.ofHours(24), Duration.ofHours(44));
        assertThat(p.unconfirmedHandoverAfterDeparture()).isEqualTo(Duration.ofHours(24));
        assertThat(p.cron()).isEqualTo("0 0/15 * * * *");
    }
}
