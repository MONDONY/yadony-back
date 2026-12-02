package com.yadony.api.company;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages des sociétés et de leurs porteurs. Détecté par {@code @ConfigurationPropertiesScan}.
 * {@code carrierUiEnabled} ({@code yadony.company.carrier-ui.enabled}, faux par défaut) : tant que l'app n'a pas les
 * écrans du porteur, aucun rappel ni repli annoncé ne part, et {@code carrier} / {@code carrierState} restent nuls
 * dans les réponses d'annonces.
 */
@ConfigurationProperties(prefix = "yadony.company")
public record CompanyProperties(@DefaultValue("48") int carrierDeadlineHours,
                                @DefaultValue("7") int proofReminderDays,
                                @DefaultValue("7") int invitationCooldownDays,
                                @DefaultValue("50") int maxPendingInvitations,
                                @DefaultValue CarrierUi carrierUi) {

    /** {@code yadony.company.carrier-ui.enabled}. */
    public record CarrierUi(@DefaultValue("false") boolean enabled) {
    }

    public boolean carrierUiEnabled() {
        return carrierUi != null && carrierUi.enabled();
    }

    /** Pour les tests : réglages par défaut, écrans du porteur allumés ou non. */
    public static CompanyProperties defaults(boolean carrierUi) {
        return new CompanyProperties(48, 7, 7, 50, new CarrierUi(carrierUi));
    }
}
