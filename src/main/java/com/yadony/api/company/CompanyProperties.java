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
                                @DefaultValue CarrierUi carrierUi,
                                @DefaultValue Stores stores,
                                @DefaultValue InviteLinks inviteLinks) {

    /** {@code yadony.company.carrier-ui.enabled}. */
    public record CarrierUi(@DefaultValue("false") boolean enabled) {
    }

    /** {@code yadony.company.stores.enabled} (faux par défaut) et plafond de magasins actifs par société. */
    public record Stores(@DefaultValue("false") boolean enabled, @DefaultValue("20") int maxActive) {
    }

    /** {@code yadony.company.invite-links} : plafond de liens d'invitation actifs et durée de vie en jours. */
    public record InviteLinks(@DefaultValue("20") int maxActive, @DefaultValue("7") int ttlDays) {
    }

    public boolean carrierUiEnabled() {
        return carrierUi != null && carrierUi.enabled();
    }

    public boolean storesEnabled() {
        return stores != null && stores.enabled();
    }

    public int maxActiveStores() {
        return stores != null ? stores.maxActive() : 20;
    }

    public int maxActiveInviteLinks() {
        return inviteLinks != null ? inviteLinks.maxActive() : 20;
    }

    public int inviteLinkTtlDays() {
        return inviteLinks != null ? inviteLinks.ttlDays() : 7;
    }

    /** Pour les tests : réglages par défaut, écrans du porteur allumés ou non, magasins éteints. */
    public static CompanyProperties defaults(boolean carrierUi) {
        return defaults(carrierUi, false);
    }

    /** Pour les tests : réglages par défaut, écrans du porteur et magasins allumés ou non. */
    public static CompanyProperties defaults(boolean carrierUi, boolean stores) {
        return new CompanyProperties(48, 7, 7, 50, new CarrierUi(carrierUi), new Stores(stores, 20),
                new InviteLinks(20, 7));
    }
}
