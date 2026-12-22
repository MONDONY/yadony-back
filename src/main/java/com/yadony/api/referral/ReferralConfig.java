package com.yadony.api.referral;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Business configuration for the referral system.
 * All limits are externalized in application.yml under {@code yadony.referral}.
 *
 * <p>Les conditions des récompenses (montant, remises, validité, plafond de filleuls) ne sont plus ici :
 * elles se règlent dans l'admin ({@code reward_settings}) et se lisent par {@code ReferralTermsProvider}.
 */
@ConfigurationProperties(prefix = "yadony.referral")
@Configuration
public class ReferralConfig {

    /** Minimum days between two consecutive code regenerations. */
    private int codeRegenerationCooldownDays = 30;

    public int getCodeRegenerationCooldownDays() { return codeRegenerationCooldownDays; }
    public void setCodeRegenerationCooldownDays(int codeRegenerationCooldownDays) {
        this.codeRegenerationCooldownDays = codeRegenerationCooldownDays;
    }
}
