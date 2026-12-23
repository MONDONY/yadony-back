package com.yadony.api.notifications;

import com.yadony.api.auth.UserEntity;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PushQuietHoursTest {

    private static UserEntity user(String country) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setCountry(country);
        return u;
    }

    private static PushQuietHours at(String isoUtc) {
        return new PushQuietHours(true, Clock.fixed(Instant.parse(isoUtc), ZoneOffset.UTC));
    }

    /** 21 h UTC = 23 h à Paris (été) mais 21 h à Dakar : le calme suit l'heure locale. */
    @Test
    void nightIsJudgedAtTheUsersLocalTime() {
        PushQuietHours quiet = at("2026-07-10T21:00:00Z");

        assertThat(quiet.hold(user("FR"), "NEW_MESSAGE")).isTrue();
        assertThat(quiet.hold(user("SN"), "NEW_MESSAGE")).isFalse();
    }

    @Test
    void heldPushesAreCountedForTheMorningDigest() {
        PushQuietHours quiet = at("2026-07-10T01:00:00Z");
        UserEntity awa = user("SN");

        quiet.hold(awa, "NEW_MESSAGE");
        quiet.hold(awa, "BID_CREATED");

        assertThat(quiet.usersWithHeldPushes()).containsExactly(awa.getId());
        assertThat(quiet.isMorning(awa)).isFalse();
        assertThat(quiet.takeHeld(awa.getId())).isEqualTo(2);
        assertThat(quiet.takeHeld(awa.getId())).isZero();
    }

    @Test
    void criticalAndDigestTypes_alwaysRing() {
        PushQuietHours quiet = at("2026-07-10T01:00:00Z");
        UserEntity awa = user("SN");

        assertThat(quiet.hold(awa, "DELIVERY_CONFIRMED")).isFalse();
        assertThat(quiet.hold(awa, "HANDOVER_REMINDER_H2")).isFalse();
        assertThat(quiet.hold(awa, PushQuietHours.NIGHT_DIGEST_TYPE)).isFalse();
        assertThat(quiet.usersWithHeldPushes()).isEmpty();
    }

    /** Rappel de la roue : le job tient sa propre plage (9 h à 21 h, indicatif), et un push retenu serait perdu. */
    @Test
    void wheelReady_hasItsOwnHours_andIsNeverHeldNorCounted() {
        UserEntity awa = user("SN");
        PushQuietHours night = at("2026-07-10T01:00:00Z");
        assertThat(night.hold(awa, NotificationTypes.WHEEL_READY)).isFalse();
        assertThat(night.usersWithHeldPushes()).isEmpty();
        PushQuietHours day = at("2026-07-10T12:00:00Z");
        for (int i = 0; i <= PushQuietHours.DAILY_CAP; i++) {
            day.hold(awa, "NEW_MESSAGE");
        }
        assertThat(day.hold(awa, NotificationTypes.WHEEL_READY)).isFalse();
    }

    @Test
    void daytime_capsAtTenNonCriticalPushes() {
        PushQuietHours quiet = at("2026-07-10T12:00:00Z");
        UserEntity awa = user("SN");

        for (int i = 0; i < PushQuietHours.DAILY_CAP; i++) {
            assertThat(quiet.hold(awa, "NEW_MESSAGE")).isFalse();
        }
        assertThat(quiet.hold(awa, "NEW_MESSAGE")).isTrue();
        assertThat(quiet.hold(awa, "PAYMENT_RELEASED")).isFalse();
        assertThat(quiet.hold(user("SN"), "NEW_MESSAGE")).isFalse();
        assertThat(quiet.isMorning(awa)).isTrue();
    }

    /** Une contrepartie qui enchaîne les messages ne doit pas faire taire une alerte de compte. */
    @Test
    void daytime_alwaysOnTypesEscapeTheCapAndDoNotCount() {
        PushQuietHours quiet = at("2026-07-10T12:00:00Z");
        UserEntity awa = user("SN");

        for (int i = 0; i < PushQuietHours.DAILY_CAP + 3; i++) {
            quiet.hold(awa, "NEW_MESSAGE");
        }
        assertThat(quiet.hold(awa, "ACCOUNT_SUSPENDED")).isFalse();
        assertThat(quiet.hold(awa, "KYC_ACTION_REQUIRED")).isFalse();
        assertThat(quiet.hold(awa, "DISPUTE_OPENED")).isFalse();

        UserEntity moussa = user("SN");
        for (int i = 0; i < 5; i++) {
            quiet.hold(moussa, "WALLET_ADJUSTED");
        }
        for (int i = 0; i < PushQuietHours.DAILY_CAP; i++) {
            assertThat(quiet.hold(moussa, "NEW_MESSAGE")).isFalse();
        }
    }

    /** Une réponse du support n'est pas étouffée par dix autres notifications de la journée. */
    @Test
    void daytime_supportMessagesEscapeTheCapAndDoNotCount() {
        PushQuietHours quiet = at("2026-07-10T12:00:00Z");
        UserEntity awa = user("SN");

        for (int i = 0; i < 5; i++) {
            assertThat(quiet.hold(awa, "SUPPORT_MESSAGE")).isFalse();
        }
        for (int i = 0; i < PushQuietHours.DAILY_CAP; i++) {
            assertThat(quiet.hold(awa, "NEW_MESSAGE")).isFalse();
        }
        assertThat(quiet.hold(awa, "NEW_MESSAGE")).isTrue();
        assertThat(quiet.hold(awa, "SUPPORT_MESSAGE")).isFalse();
    }

    /** La nuit reste silencieuse : le message du support attend le récapitulatif du matin. */
    @Test
    void night_supportMessagesWaitForTheDigest() {
        PushQuietHours quiet = at("2026-07-10T01:00:00Z");
        UserEntity awa = user("SN");

        assertThat(quiet.hold(awa, "SUPPORT_MESSAGE")).isTrue();
        assertThat(quiet.takeHeld(awa.getId())).isEqualTo(1);
    }

    /**
     * Revue finale, Important 5 : les relances de remise et de livraison ont leur propre pause (22 h - 7 h, fuseau du
     * trajet). La relance de 7 h doit sonner, pas attendre le récapitulatif de 8 h ; elle n'est pas comptée.
     */
    @Test
    void night_handoverConfirmationPending_ringsAndIsNotHeld() {
        PushQuietHours quiet = at("2026-07-10T07:00:00Z"); // 7 h à Dakar
        UserEntity awa = user("SN");

        assertThat(quiet.hold(awa, "HANDOVER_CONFIRMATION_PENDING")).isFalse();
        assertThat(quiet.usersWithHeldPushes()).isEmpty();
        assertThat(quiet.takeHeld(awa.getId())).isZero();
    }

    /** Revue finale, Important 5 : relances horaires de confirmation hors plafond du jour, et non comptées. */
    @Test
    void daytime_handoverConfirmationPending_escapesTheCapAndDoesNotCount() {
        PushQuietHours quiet = at("2026-07-10T12:00:00Z");
        UserEntity awa = user("SN");

        for (int i = 0; i < PushQuietHours.DAILY_CAP + 2; i++) {
            assertThat(quiet.hold(awa, "HANDOVER_CONFIRMATION_PENDING")).isFalse();
        }
        for (int i = 0; i < PushQuietHours.DAILY_CAP; i++) {
            assertThat(quiet.hold(awa, "NEW_MESSAGE")).isFalse();
        }
        assertThat(quiet.hold(awa, "NEW_MESSAGE")).isTrue();
        assertThat(quiet.hold(awa, "HANDOVER_CONFIRMATION_PENDING")).isFalse();
    }

    /** La nuit, un type toujours actif attend le matin comme les autres : rien n'est urgent. */
    @Test
    void night_alwaysOnTypesWaitForTheDigest() {
        PushQuietHours quiet = at("2026-07-10T01:00:00Z");

        assertThat(quiet.hold(user("SN"), "KYC_VERIFIED")).isTrue();
    }

    @Test
    void disabled_neverHolds() {
        PushQuietHours quiet = new PushQuietHours(false,
                Clock.fixed(Instant.parse("2026-07-10T01:00:00Z"), ZoneOffset.UTC));

        assertThat(quiet.hold(user("SN"), "NEW_MESSAGE")).isFalse();
    }

    @Test
    void quietWindowRunsFromTenPmToEightAm() {
        assertThat(PushQuietHours.isQuietHour(22)).isTrue();
        assertThat(PushQuietHours.isQuietHour(3)).isTrue();
        assertThat(PushQuietHours.isQuietHour(7)).isTrue();
        assertThat(PushQuietHours.isQuietHour(8)).isFalse();
        assertThat(PushQuietHours.isQuietHour(21)).isFalse();
    }
}
