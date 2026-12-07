package com.yadony.api.billing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingPropertiesTest {

    @Test
    @DisplayName("tous les défauts : null, null, null → false, 60, 5")
    void returnsDefaultsWhenAllNull() {
        BillingProperties props = new BillingProperties(null, null, null, null, null, null, null, null, null, null);

        assertThat(props.schedulerEnabledOrDefault()).isFalse();
        assertThat(props.legacyGraceDaysOrDefault()).isEqualTo(60);
        assertThat(props.dunningGraceDaysOrDefault()).isEqualTo(5);
    }

    @Test
    @DisplayName("valeurs explicites priment sur les défauts")
    void overridesDefaultsWithExplicitValues() {
        BillingProperties props = new BillingProperties(true, 30, 3, null, null, null, null, null, null, null);

        assertThat(props.schedulerEnabledOrDefault()).isTrue();
        assertThat(props.legacyGraceDaysOrDefault()).isEqualTo(30);
        assertThat(props.dunningGraceDaysOrDefault()).isEqualTo(3);
    }

    @Test
    @DisplayName("le scheduler peut être explicitement désactivé")
    void schedulerCanBeExplicitlyDisabled() {
        BillingProperties props = new BillingProperties(false, 60, 5, null, null, null, null, null, null, null);

        assertThat(props.schedulerEnabledOrDefault()).isFalse();
    }

    @Test
    @DisplayName("Price monthly et yearly renseignés : configuré")
    void stripePricesConfiguredWhenBothSet() {
        BillingProperties props = new BillingProperties(null, null, null,
                "price_m", "price_y", null, null, null, null, null);

        assertThat(props.stripePricesConfigured()).isTrue();
    }

    @Test
    @DisplayName("Price manquants ou vides : non configuré")
    void stripePricesNotConfiguredWhenMissing() {
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, null)
                .stripePricesConfigured()).isFalse();
        assertThat(new BillingProperties(null, null, null, "price_m", null, null, null, null, null, null)
                .stripePricesConfigured()).isFalse();
        assertThat(new BillingProperties(null, null, null, null, "price_y", null, null, null, null, null)
                .stripePricesConfigured()).isFalse();
        assertThat(new BillingProperties(null, null, null, "  ", "price_y", null, null, null, null, null)
                .stripePricesConfigured()).isFalse();
        assertThat(new BillingProperties(null, null, null, "price_m", "  ", null, null, null, null, null)
                .stripePricesConfigured()).isFalse();
    }

    @Test
    @DisplayName("priceFor choisit le bon identifiant selon le cycle")
    void priceForSelectsRightIdentifier() {
        BillingProperties props = new BillingProperties(null, null, null,
                "price_m", "price_y", null, null, null, null, null);

        assertThat(props.priceFor(BillingCycle.MONTHLY)).isEqualTo("price_m");
        assertThat(props.priceFor(BillingCycle.YEARLY)).isEqualTo("price_y");
    }

    @Test
    @DisplayName("essai : absent, nul ou négatif vaut « pas d'essai »")
    void trialDaysAbsentOrNonPositiveMeansNoTrial() {
        // Stripe refuse un trial_period_days <= 0 : la seule façon de dire « pas d'essai »
        // est d'omettre le champ, donc de rendre null ici.
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, null)
                .trialDaysOrNull()).isNull();
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, 0, null)
                .trialDaysOrNull()).isNull();
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, -3, null)
                .trialDaysOrNull()).isNull();
    }

    @Test
    @DisplayName("essai : une durée positive est rendue telle quelle")
    void positiveTrialDaysIsReturned() {
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, 14, null)
                .trialDaysOrNull()).isEqualTo(14L);
    }

    @Test
    void companyTrialDaysOrNull_absentNulOuNegatif_neDonnePasDessai() {
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, null)
                .companyTrialDaysOrNull()).isNull();
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, 0)
                .companyTrialDaysOrNull()).isNull();
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, -5)
                .companyTrialDaysOrNull()).isNull();
    }

    @Test
    void companyTrialDaysOrNull_valeurPositive_estRendueEnLong() {
        assertThat(new BillingProperties(null, null, null, null, null, null, null, null, null, 90)
                .companyTrialDaysOrNull()).isEqualTo(90L);
    }

    @Test
    void companyTrialDaysOrNull_estIndependantDeLEssaiStandard() {
        BillingProperties props = new BillingProperties(null, null, null, null, null, null, null, null, 7, null);
        assertThat(props.trialDaysOrNull()).isEqualTo(7L);
        assertThat(props.companyTrialDaysOrNull()).isNull();
    }

    @Test
    void essaiAuDessusDuMaximumStripe_estRefuseAuDemarrageAvecUnMessageClair() {
        assertThatThrownBy(() -> new BillingProperties(null, null, null, null, null, null, null, null, 731, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("YADONY_BILLING_TRIAL_DAYS")
                .hasMessageContaining("731")
                .hasMessageContaining("730");
        assertThatThrownBy(() -> new BillingProperties(null, null, null, null, null, null, null, null, null, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("YADONY_BILLING_COMPANY_TRIAL_DAYS")
                .hasMessageContaining("730");
    }

    @Test
    void essaiEgalAuMaximumStripe_estAccepte() {
        BillingProperties props = new BillingProperties(null, null, null, null, null, null, null, null, 730, 730);
        assertThat(props.trialDaysOrNull()).isEqualTo(730L);
        assertThat(props.companyTrialDaysOrNull()).isEqualTo(730L);
    }
}
