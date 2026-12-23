package com.yadony.api.tracking.declaration;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Rythme des relances (§ 5.7) : la question, trois rappels, puis plus rien ; pause de nuit 22 h → 7 h à l'heure locale. */
class ReminderScheduleTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final ZoneId ABIDJAN = ZoneId.of("Africa/Abidjan");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalTime QUIET_START = LocalTime.of(22, 0);
    private static final LocalTime QUIET_END = LocalTime.of(7, 0);

    private static final DeclarationProperties PROPS = new DeclarationProperties(true,
            Duration.ofHours(2), List.of(Duration.ofHours(2), Duration.ofHours(4), Duration.ofHours(18)),
            List.of(Duration.ofHours(24), Duration.ofHours(24), Duration.ofHours(24)), Duration.ofHours(24),
            LocalTime.of(22, 0), LocalTime.of(7, 0), Duration.ofHours(48),
            List.of(Duration.ofHours(24), Duration.ofHours(44)), Duration.ofHours(24), "0 0/15 * * * *");

    @Test
    void handover_threeRemindersCloserAndCloserToTheDeparture_thenOneDayToAnswer() {
        // 06:00 UTC en juin = 08:00 à Paris : +2 h et +4 h restent loin de la pause de nuit.
        LocalDateTime last = LocalDateTime.of(2026, 6, 10, 6, 0);
        assertThat(ReminderSchedule.afterSent(last, 1, DeclarationStage.HANDOVER, PROPS, PARIS))
                .isEqualTo(last.plusHours(2));
        assertThat(ReminderSchedule.afterSent(last, 2, DeclarationStage.HANDOVER, PROPS, PARIS))
                .isEqualTo(last.plusHours(4));
        // + 18 h = 02:00 à Paris le lendemain : 07:00.
        assertThat(ReminderSchedule.afterSent(last, 3, DeclarationStage.HANDOVER, PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 6, 11, 5, 0));
        // Dernier rappel parti : un jour pour répondre avant de constater le silence.
        assertThat(ReminderSchedule.afterSent(last, 4, DeclarationStage.HANDOVER, PROPS, PARIS))
                .isEqualTo(last.plusHours(24));
    }

    @Test
    void deliveryQuestion_oneReminderADay() {
        LocalDateTime last = LocalDateTime.of(2026, 6, 10, 8, 0);
        for (int sent = 1; sent <= 4; sent++) {
            assertThat(ReminderSchedule.afterSent(last, sent, DeclarationStage.DELIVERY, PROPS, PARIS))
                    .as("après l'envoi n° %d", sent)
                    .isEqualTo(last.plusHours(24));
        }
    }

    @Test
    void exhausted_onlyOnceTheQuestionAndItsThreeRemindersAreSent() {
        for (DeclarationStage stage : DeclarationStage.values()) {
            assertThat(ReminderSchedule.exhausted(0, stage, PROPS)).isFalse();
            assertThat(ReminderSchedule.exhausted(3, stage, PROPS)).isFalse();
            assertThat(ReminderSchedule.exhausted(4, stage, PROPS)).isTrue();
            // Déclaration relancée sans fin par l'ancien rythme.
            assertThat(ReminderSchedule.exhausted(60, stage, PROPS)).isTrue();
        }
    }

    @Test
    void reminderFallingAt2330Paris_movesTo0700NextDay() {
        // 20:30 UTC en janvier = 21:30 Paris ; + 2 h = 23:30 Paris → 07:00 Paris le lendemain = 06:00 UTC.
        LocalDateTime last = LocalDateTime.of(2026, 1, 15, 20, 30);
        assertThat(ReminderSchedule.nextAfter(last, Duration.ofHours(2), PROPS, PARIS))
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

    // ── Recette T6 : changements d'heure, fuseau du trajet (UTC en entrée et en sortie) ─────────────

    @Test
    void dstSpringForward_paris_2026_03_29_landsAt0700Cest() {
        // Nuit du 28 au 29/03/2026 : 02:00 CET → 03:00 CEST à 01:00 UTC. 07:00 locale tombe APRÈS le changement :
        // c'est 07:00 CEST = 05:00 UTC (et non 06:00 UTC, l'heure d'hiver de la veille).
        for (LocalDateTime quiet : List.of(
                LocalDateTime.of(2026, 3, 28, 22, 30),   // 23:30 CET, avant le changement
                LocalDateTime.of(2026, 3, 29, 0, 30),    // 01:30 CET, juste avant le saut
                LocalDateTime.of(2026, 3, 29, 1, 30),    // 03:30 CEST, juste après le saut
                LocalDateTime.of(2026, 3, 29, 4, 59))) { // 06:59 CEST
            assertThat(ReminderSchedule.outOfQuietHours(quiet, PARIS, QUIET_START, QUIET_END))
                    .as("relance à %s UTC", quiet)
                    .isEqualTo(LocalDateTime.of(2026, 3, 29, 5, 0));
        }
        // 07:00 CEST pile (05:00 UTC) part tel quel ; la veille à 06:00 UTC (07:00 CET) on aurait été trop tard.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 3, 29, 5, 0), PARIS, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 3, 29, 5, 0));
    }

    @Test
    void dstAutumn_paris_2026_10_25_lastQuietMomentAndFirstOpenMoment() {
        // 05:59 UTC = 06:59 CET : encore dans la pause ; 06:00 UTC = 07:00 CET : hors pause.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 25, 5, 59), PARIS, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 25, 6, 0), PARIS, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
        // Le 24/10 à 19:59 UTC (21:59 CEST) la relance part ; à 20:00 UTC (22:00 CEST) elle est repoussée.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 24, 19, 59), PARIS, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 10, 24, 19, 59));
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 10, 24, 20, 0), PARIS, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
    }

    @Test
    void nextAfter_acrossParisDstChanges_followsLocalTime() {
        // Printemps : dernière relance 21:30 CET (20:30 UTC) le 28/03, +2 h = 23:30 CET → 07:00 CEST = 05:00 UTC.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 3, 28, 20, 30), Duration.ofHours(2), PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 3, 29, 5, 0));
        // Rythme d'1 h (6e relance et suivantes) : 21:45 CET + 1 h = 22:45 CET → même heure locale le lendemain.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 3, 28, 20, 45), Duration.ofHours(1), PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 3, 29, 5, 0));
        // Automne : 21:30 CEST (19:30 UTC) le 24/10, +2 h = 23:30 CEST → 07:00 CET = 06:00 UTC.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 10, 24, 19, 30), Duration.ofHours(2), PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 10, 24, 20, 45), Duration.ofHours(1), PROPS, PARIS))
                .isEqualTo(LocalDateTime.of(2026, 10, 25, 6, 0));
    }

    @Test
    void dstAutumn_newYork_2026_11_01_landsAt0700Est() {
        // 02:00 EDT → 01:00 EST à 06:00 UTC le 01/11/2026. 07:00 EST = 12:00 UTC (et non 11:00 UTC, l'heure d'été).
        for (LocalDateTime quiet : List.of(
                LocalDateTime.of(2026, 11, 1, 2, 0),     // 22:00 EDT, début de la pause
                LocalDateTime.of(2026, 11, 1, 5, 30),    // 01:30 EDT, avant la répétition de l'heure
                LocalDateTime.of(2026, 11, 1, 6, 30),    // 01:30 EST, heure répétée
                LocalDateTime.of(2026, 11, 1, 11, 30),   // 06:30 EST : serait 07:30 si l'on gardait l'heure d'été
                LocalDateTime.of(2026, 11, 1, 11, 59))) {
            assertThat(ReminderSchedule.outOfQuietHours(quiet, NEW_YORK, QUIET_START, QUIET_END))
                    .as("relance à %s UTC", quiet)
                    .isEqualTo(LocalDateTime.of(2026, 11, 1, 12, 0));
        }
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 11, 1, 12, 0), NEW_YORK, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 11, 1, 12, 0));
        // La veille, 21:59 EDT part ; le soir du 01/11 la pause reprend à 22:00 EST = 03:00 UTC le 02/11.
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 11, 1, 1, 59), NEW_YORK, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 11, 1, 1, 59));
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 11, 2, 3, 0), NEW_YORK, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 11, 2, 12, 0));
    }

    @Test
    void dstSpring_newYork_2026_03_08_landsAt0700Edt() {
        // 02:00 EST → 03:00 EDT à 07:00 UTC le 08/03/2026. 07:00 EDT = 11:00 UTC (et non 12:00 UTC).
        for (LocalDateTime quiet : List.of(
                LocalDateTime.of(2026, 3, 8, 3, 0),      // 22:00 EST le 07/03, début de la pause
                LocalDateTime.of(2026, 3, 8, 6, 59),     // 01:59 EST, juste avant le saut
                LocalDateTime.of(2026, 3, 8, 7, 30),     // 03:30 EDT, juste après le saut
                LocalDateTime.of(2026, 3, 8, 10, 59))) { // 06:59 EDT
            assertThat(ReminderSchedule.outOfQuietHours(quiet, NEW_YORK, QUIET_START, QUIET_END))
                    .as("relance à %s UTC", quiet)
                    .isEqualTo(LocalDateTime.of(2026, 3, 8, 11, 0));
        }
        assertThat(ReminderSchedule.outOfQuietHours(LocalDateTime.of(2026, 3, 8, 11, 0), NEW_YORK, QUIET_START, QUIET_END))
                .isEqualTo(LocalDateTime.of(2026, 3, 8, 11, 0));
    }

    @Test
    void nextAfter_acrossNewYorkDstChanges_followsLocalTime() {
        // Automne : 20:30 EDT (00:30 UTC le 01/11) + 2 h = 22:30 EDT → 07:00 EST = 12:00 UTC.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 11, 1, 0, 30), Duration.ofHours(2), PROPS, NEW_YORK))
                .isEqualTo(LocalDateTime.of(2026, 11, 1, 12, 0));
        // Hors pause : 19:45 EDT + 2 h = 21:45 EDT, la relance part à l'heure.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 10, 31, 23, 45), Duration.ofHours(2), PROPS, NEW_YORK))
                .isEqualTo(LocalDateTime.of(2026, 11, 1, 1, 45));
        // Printemps : 20:30 EST le 07/03 (01:30 UTC le 08/03) + 2 h = 22:30 EST → 07:00 EDT = 11:00 UTC.
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 3, 8, 1, 30), Duration.ofHours(2), PROPS, NEW_YORK))
                .isEqualTo(LocalDateTime.of(2026, 3, 8, 11, 0));
        assertThat(ReminderSchedule.nextAfter(LocalDateTime.of(2026, 3, 8, 2, 15), Duration.ofHours(1), PROPS, NEW_YORK))
                .isEqualTo(LocalDateTime.of(2026, 3, 8, 11, 0));
    }

    @Test
    void properties_missingValues_fallBackToSpecDefaults() {
        DeclarationProperties p = new DeclarationProperties(false, null, null, null, null, null, null, null,
                null, null, null);
        assertThat(p.firstAskBeforeDeadline()).isEqualTo(Duration.ofHours(2));
        assertThat(p.handoverReminderGaps())
                .containsExactly(Duration.ofHours(2), Duration.ofHours(4), Duration.ofHours(18));
        assertThat(p.deliveryQuestionGaps())
                .containsExactly(Duration.ofHours(24), Duration.ofHours(24), Duration.ofHours(24));
        assertThat(p.unansweredAfter()).isEqualTo(Duration.ofHours(24));
        assertThat(p.quietStart()).isEqualTo(LocalTime.of(22, 0));
        assertThat(p.quietEnd()).isEqualTo(LocalTime.of(7, 0));
        assertThat(p.autoConfirmAfter()).isEqualTo(Duration.ofHours(48));
        assertThat(p.deliveryReminders()).containsExactly(Duration.ofHours(24), Duration.ofHours(44));
        assertThat(p.unconfirmedHandoverAfterDeparture()).isEqualTo(Duration.ofHours(24));
        assertThat(p.cron()).isEqualTo("0 0/15 * * * *");
    }
}
