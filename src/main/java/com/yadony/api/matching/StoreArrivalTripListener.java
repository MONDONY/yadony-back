package com.yadony.api.matching;

import com.yadony.api.tracking.events.StoreArrivalRecordedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Colis reçu au magasin d'arrivée (point tranché 3) : la première arrivée fait au trajet ce que fait
 * {@code markArrived} (instructions du magasin si vides, trajet fermé aux nouveaux colis), les suivantes ne changent
 * plus rien ({@link AnnouncementService#closeOnArrival}, idempotent). Après le commit du scan, dans sa propre
 * transaction, comme {@link TripUnderwayListener}.
 */
@Component
public class StoreArrivalTripListener {

    private static final Logger log = LoggerFactory.getLogger(StoreArrivalTripListener.class);

    private final AnnouncementService announcementService;

    public StoreArrivalTripListener(AnnouncementService announcementService) {
        this.announcementService = announcementService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onStoreArrival(StoreArrivalRecordedEvent event) {
        try {
            announcementService.closeOnArrival(event.announcementId());
        } catch (RuntimeException e) {
            // L'arrivée du colis est enregistrée : le départ horaire fermera le trajet, les instructions restent
            // modifiables par le créateur.
            log.error("Clôture du trajet {} après arrivée au magasin en échec : {}", event.announcementId(),
                    e.getMessage(), e);
        }
    }
}
