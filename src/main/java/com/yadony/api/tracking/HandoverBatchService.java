package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.dto.HandoverBatchResponse;
import com.yadony.api.tracking.events.TripHandoverBatchEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.UUID;

/**
 * Passage 2 en lot (spec §6) : le magasinier du magasin de départ « Remettre les N colis », ou le voyageur « J'ai pris
 * les colis », remet au voyageur tous les colis du trajet reçus au départ (HANDED_OVER). Un TRANSIT par colis, celui de
 * {@link TrackingService#recordScan} (mêmes contrôles et effets, rien de recopié), dans une seule transaction.
 *
 * <p>Ordre et contrôles du squelette commun ({@link TripParcelBatch}) : le droit de l'appelant est vérifié une fois,
 * du côté du départ (créateur, porteur ou magasinier du magasin de départ). Ouvert aussi aux trajets sans magasin
 * (« J'ai pris les colis ») ; drapeau éteint, l'endpoint n'existe pas (404).
 *
 * <p>Chaque lot passé publie {@link TripHandoverBatchEvent}, même sans colis Yadony à remettre : les colis hors Yadony
 * du magasin de départ suivent ({@code externalparcels/}, après le commit). Un refus (403, 422) ne publie rien.
 */
@Service
public class HandoverBatchService {

    /** Colis qu'un lot regarde : à remettre (HANDED_OVER) ou déjà en route (IN_TRANSIT). */
    private static final TripParcelBatch.Spec SPEC = new TripParcelBatch.Spec(TrackingSide.DEPARTURE,
            EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT), trip -> { }, actor -> { },
            "STORE_HANDOVER_BATCH", "handedOver");

    private final TripParcelBatch batch;
    private final TrackingService trackingService;
    private final ApplicationEventPublisher eventPublisher;

    public HandoverBatchService(TripParcelBatch batch, TrackingService trackingService,
                                ApplicationEventPublisher eventPublisher) {
        this.batch = batch;
        this.trackingService = trackingService;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public HandoverBatchResponse handOver(UUID announcementId, LocalDateTime offlineTimestamp, String firebaseUid) {
        UserEntity user = batch.caller(firebaseUid);
        TripParcelBatch.Result result = batch.run(announcementId, null, user, offlineTimestamp, SPEC,
                trackingService::handOverToCarrier);
        eventPublisher.publishEvent(new TripHandoverBatchEvent(announcementId, user.getId()));
        return new HandoverBatchResponse(result.done(), result.alreadyDone());
    }
}
