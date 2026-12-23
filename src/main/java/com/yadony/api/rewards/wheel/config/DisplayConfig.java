package com.yadony.api.rewards.wheel.config;

import java.util.List;

/**
 * Affichage de la roue en modal : limites par jour et pause, et une ligne par moment. Ce n'est pas une
 * campagne vidéo : seuls l'hôte et les protections de l'app sont partagés avec elles.
 */
public record DisplayConfig(Integer maxPerDay, Integer laterBeforePause, Integer pauseDays,
                            List<MomentConfig> moments) {

    public enum Moment {
        APP_OPEN, PARCEL_ACCEPTED, DELIVERY_CONFIRMED, KYC_VERIFIED, TRIP_PUBLISHED, REQUEST_PUBLISHED,
        SEARCH_NO_TRIP_RESULTS
    }

    /** {@code NORMAL} / {@code GOLD} : jouer ; {@code OBJECTIVE} : rien à jouer encore, objectif à atteindre. */
    public enum Content {
        NORMAL, GOLD, OBJECTIVE
    }

    public enum Frequency {
        DAILY, WEEKLY, ALWAYS
    }

    public record MomentConfig(Moment moment, Content content, Integer delaySeconds, Frequency frequency,
                               Boolean active) {
    }

    /**
     * 2 modals par jour, pause de 7 jours après 3 « Plus tard ». Jouer à l'ouverture, au colis confirmé, à
     * l'identité vérifiée ; roue en or au colis livré ; objectif au trajet et à la demande publiés ; la
     * recherche sans résultat est prévue mais éteinte.
     */
    static DisplayConfig defaults() {
        return new DisplayConfig(2, 3, 7, List.of(
                new MomentConfig(Moment.APP_OPEN, Content.NORMAL, 3, Frequency.DAILY, true),
                new MomentConfig(Moment.PARCEL_ACCEPTED, Content.NORMAL, 2, Frequency.ALWAYS, true),
                new MomentConfig(Moment.DELIVERY_CONFIRMED, Content.GOLD, 2, Frequency.ALWAYS, true),
                new MomentConfig(Moment.KYC_VERIFIED, Content.NORMAL, 2, Frequency.ALWAYS, true),
                new MomentConfig(Moment.TRIP_PUBLISHED, Content.OBJECTIVE, 2, Frequency.ALWAYS, true),
                new MomentConfig(Moment.REQUEST_PUBLISHED, Content.OBJECTIVE, 2, Frequency.ALWAYS, true),
                new MomentConfig(Moment.SEARCH_NO_TRIP_RESULTS, Content.OBJECTIVE, 2, Frequency.DAILY, false)));
    }
}
