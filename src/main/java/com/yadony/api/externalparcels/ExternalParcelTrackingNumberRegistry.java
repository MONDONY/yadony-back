package com.yadony.api.externalparcels;

import com.yadony.api.common.tracking.TrackingNumberRegistry;
import org.springframework.stereotype.Component;

/**
 * Déclare à l'allocateur partagé les numéros de suivi déjà portés par un colis hors Yadony. Les lignes supprimées en
 * douceur sont invisibles ({@code @Where}) : leur numéro redevient libre, comme l'index unique partiel de V421.
 */
@Component
class ExternalParcelTrackingNumberRegistry implements TrackingNumberRegistry {

    private final ExternalParcelRepository repository;

    ExternalParcelTrackingNumberRegistry(ExternalParcelRepository repository) {
        this.repository = repository;
    }

    @Override
    public boolean isTaken(String trackingNumber) {
        return repository.existsByTrackingNumber(trackingNumber);
    }
}
