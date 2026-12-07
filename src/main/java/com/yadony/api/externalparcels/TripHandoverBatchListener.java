package com.yadony.api.externalparcels;

import com.yadony.api.tracking.events.TripHandoverBatchEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Lot « Remettre les N colis » / « J'ai pris les colis » ({@link TripHandoverBatchEvent}) : les colis hors Yadony du
 * magasin de départ passent chez le voyageur ({@link ExternalParcelService#handOverWithBatch}).
 *
 * <p>Après le commit du lot, dans sa propre transaction, comme {@link TripArrivedListener} : la remise des colis payés
 * ne dépend jamais des colis hors Yadony. Un échec est journalisé ; le lot est rejouable et chaque colis se remet
 * aussi seul ({@code POST /external-parcels/{id}/handover}). Asynchrone pour la même raison que
 * {@link TripArrivedListener} : jamais deux connexions du pool tenues par la requête du lot.
 */
@Component
class TripHandoverBatchListener {

    private static final Logger log = LoggerFactory.getLogger(TripHandoverBatchListener.class);

    private final ExternalParcelService service;

    TripHandoverBatchListener(ExternalParcelService service) {
        this.service = service;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onHandoverBatch(TripHandoverBatchEvent event) {
        try {
            service.handOverWithBatch(event.announcementId(), event.actorId());
        } catch (RuntimeException e) {
            log.error("Remise des colis hors Yadony du trajet {} en échec : {}", event.announcementId(),
                    e.getMessage(), e);
        }
    }
}
