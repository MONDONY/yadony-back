package com.yadony.api.rewards.wheel.config;

import java.util.List;

/** Chances de la roue normale données pour un objectif atteint. Une seule ligne par type. */
public record ObjectiveConfig(ObjectiveType type, Integer chances, Boolean active) {

    /** Compte, colis et trajet actifs à 3 chances ; moyen de paiement inactif à 1 chance. */
    static List<ObjectiveConfig> defaults() {
        return List.of(
                new ObjectiveConfig(ObjectiveType.ACCOUNT_COMPLETED, 3, true),
                new ObjectiveConfig(ObjectiveType.PAYMENT_METHOD_ADDED, 1, false),
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 3, true),
                new ObjectiveConfig(ObjectiveType.TRIP_FIRST_PARCEL, 3, true));
    }
}
