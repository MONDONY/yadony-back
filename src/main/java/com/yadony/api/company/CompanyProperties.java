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

    /**
     * Règles du magasin de départ (spec §6, points tranchés 2 et 5) : le DEPART est la réception au magasin, le
     * TRANSIT la remise au voyageur, unique et qui fige le porteur. Seulement drapeau allumé ET magasin de départ sur
     * le trajet ; sinon, règles d'avant (gel au DEPART, TRANSIT répétable, libellés d'avant). Prédicat unique partagé
     * par le suivi ({@code TrackingActorPolicy}) et le porteur ({@code CarrierAssignmentService}).
     */
    public boolean usesDepartureStore(com.yadony.api.matching.AnnouncementEntity trip) {
        return storesEnabled() && trip != null && trip.getDepartureStoreId() != null;
    }

    /**
     * Règles du magasin d'arrivée (spec §6, passage 3) : {@code STORE_ARRIVAL} permis, « Je suis arrivé » crée une
     * arrivée au magasin par colis, libellé « Arrivé au magasin de … ». Seulement drapeau allumé ET magasin d'arrivée
     * sur le trajet ; sinon {@code STORE_ARRIVAL} est refusé (422 {@code no-arrival-store}) et « Je suis arrivé »
     * retombe sur {@code mark-arrived}.
     */
    public boolean usesArrivalStore(com.yadony.api.matching.AnnouncementEntity trip) {
        return storesEnabled() && trip != null && trip.getArrivalStoreId() != null;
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
