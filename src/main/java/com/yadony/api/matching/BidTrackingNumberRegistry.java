package com.yadony.api.matching;

import com.yadony.api.common.tracking.TrackingNumberRegistry;
import org.springframework.stereotype.Component;

/** Déclare à l'allocateur partagé les numéros de suivi déjà portés par un bid. */
@Component
class BidTrackingNumberRegistry implements TrackingNumberRegistry {

    private final BidRepository bidRepository;

    BidTrackingNumberRegistry(BidRepository bidRepository) {
        this.bidRepository = bidRepository;
    }

    @Override
    public boolean isTaken(String trackingNumber) {
        return bidRepository.existsByTrackingNumber(trackingNumber);
    }
}
