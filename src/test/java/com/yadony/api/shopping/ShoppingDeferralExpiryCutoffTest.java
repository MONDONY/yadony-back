package com.yadony.api.shopping;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Le vrai calcul de la date limite d'un report : {@code now} moins {@code deferralMaxDays} jours, jamais une constante. */
class ShoppingDeferralExpiryCutoffTest {

    private final LocalDateTime now = LocalDateTime.of(2026, 12, 12, 10, 30, 15);

    private static ShoppingDeferralExpiryService serviceWith(int deferralMaxDays) {
        return new ShoppingDeferralExpiryService(null, null, null, null, null,
                new ShoppingProperties(true, 2, deferralMaxDays, 30, 10, 25, true, true), null, null);
    }

    @Test
    void cutoffIsNowMinusTheConfiguredDeferralMaxDays() {
        assertThat(serviceWith(60).cutoff(now)).isEqualTo(LocalDateTime.of(2026, 10, 13, 10, 30, 15));
    }

    @Test
    void cutoffFollowsTheSetting() {
        assertThat(serviceWith(10).cutoff(now)).isEqualTo(LocalDateTime.of(2026, 12, 2, 10, 30, 15));
    }
}
