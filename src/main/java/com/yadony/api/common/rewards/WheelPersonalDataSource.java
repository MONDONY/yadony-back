package com.yadony.api.common.rewards;

import java.util.UUID;

/** Données personnelles de la roue, tenues par {@code rewards/wheel} et lues par l'export RGPD. */
public interface WheelPersonalDataSource {

    /** Les données de ce compte, et d'aucun autre. */
    WheelPersonalData export(UUID userId);
}
