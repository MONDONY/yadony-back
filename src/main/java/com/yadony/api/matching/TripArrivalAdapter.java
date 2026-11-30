package com.yadony.api.matching;

import com.yadony.api.tracking.TripArrivalPort;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * « Je suis arrivé » sans magasin d'arrivée, vu depuis {@code tracking/} : l'arrivée de {@code mark-arrived}
 * ({@link AnnouncementService#markArrivedAndCount}), créateur ou porteur, mêmes contrôles et mêmes erreurs.
 */
@Component
class TripArrivalAdapter implements TripArrivalPort {

    private final AnnouncementService announcementService;

    TripArrivalAdapter(AnnouncementService announcementService) {
        this.announcementService = announcementService;
    }

    @Override
    public int markTripArrived(UUID announcementId, String firebaseUid, String arrivalInstructions) {
        return announcementService.markArrivedAndCount(announcementId, firebaseUid, arrivalInstructions);
    }
}
