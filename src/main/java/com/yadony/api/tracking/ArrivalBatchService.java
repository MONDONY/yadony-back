package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.tracking.dto.ArrivalBatchResponse;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/**
 * « Je suis arrivé » du voyageur (spec §6, passage 3) : créateur ou porteur, jamais un magasinier (lui scanne chaque
 * colis).
 *
 * <ul>
 *   <li><b>Avec magasin d'arrivée</b> (drapeau allumé) : un {@code STORE_ARRIVAL} par colis HANDED_OVER ou IN_TRANSIT,
 *       celui de {@link TrackingService#recordScan} (mêmes contrôles et effets), dans une seule transaction, dans
 *       l'ordre du squelette commun ({@link TripParcelBatch}) ; un seul push d'arrivée groupé et une seule clôture du
 *       trajet pour le lot ({@link TrackingService#publishBatchArrivals}). Rejouable. Lot sans colis Yadony passé
 *       ARRIVED : un {@link TripArrivedEvent} sans cible, pour que les colis hors Yadony du trajet arrivent aussi
 *       ({@code externalparcels/}) ; sans cible, aucun push ni message n'en part.</li>
 *   <li><b>Sans</b> : l'arrivée de {@code mark-arrived} ({@link TripArrivalPort}), sans verrou des colis pris ici
 *       (markArrived verrouille le trajet puis ses colis : jamais l'ordre inverse).</li>
 * </ul>
 */
@Service
public class ArrivalBatchService {

    private final TripParcelBatch batch;
    private final TrackingActorPolicy actorPolicy;
    private final TrackingService trackingService;
    private final TripArrivalPort tripArrivalPort;
    private final ApplicationEventPublisher eventPublisher;
    /** Colis qu'un « Je suis arrivé » regarde : partis (HANDED_OVER, IN_TRANSIT) ou déjà arrivés. */
    private final TripParcelBatch.Spec spec;

    public ArrivalBatchService(TripParcelBatch batch, TrackingActorPolicy actorPolicy,
                               TrackingService trackingService, TripArrivalPort tripArrivalPort,
                               ApplicationEventPublisher eventPublisher) {
        this.batch = batch;
        this.eventPublisher = eventPublisher;
        this.actorPolicy = actorPolicy;
        this.trackingService = trackingService;
        this.tripArrivalPort = tripArrivalPort;
        this.spec = new TripParcelBatch.Spec(TrackingSide.ARRIVAL,
                EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED),
                this::requireArrivalStoreStill, ArrivalBatchService::refuseStorekeeper,
                "STORE_ARRIVAL_BATCH", "arrived");
    }

    @Transactional
    public ArrivalBatchResponse arrive(UUID announcementId, LocalDateTime offlineTimestamp,
                                       String arrivalInstructions, String firebaseUid) {
        UserEntity user = batch.caller(firebaseUid);
        AnnouncementEntity trip = batch.loadTrip(announcementId);

        if (!actorPolicy.usesArrivalStore(trip)) {
            // Le droit (créateur ou porteur) est vérifié par markArrived ; l'heure hors ligne n'y sert pas, mais un
            // geste daté du futur est refusé partout de la même façon.
            trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());
            int arrived = tripArrivalPort.markTripArrived(announcementId, firebaseUid, arrivalInstructions);
            return new ArrivalBatchResponse(arrived, 0, false);
        }

        List<BidEntity> arrivedBids = new ArrayList<>();
        TripParcelBatch.Result result = batch.run(announcementId, trip, user, offlineTimestamp, spec,
                (bid, t, u, actor, offline) -> trackingService.receiveAtArrivalStore(bid, t, u, actor, offline,
                        arrivedBids));
        trackingService.publishBatchArrivals(result.trip(), result.actor(), arrivedBids);
        if (arrivedBids.isEmpty()) {
            // publishBatchArrivals n'a rien publié : l'arrivée du trajet reste annoncée, sans cible.
            eventPublisher.publishEvent(new TripArrivedEvent(announcementId, List.of()));
        }
        return new ArrivalBatchResponse(result.done(), result.alreadyDone(), true);
    }

    /** Magasin d'arrivée retiré entre-temps (avant toute arrivée), vu sur le trajet relu : l'appelant relance. */
    private void requireArrivalStoreStill(AnnouncementEntity trip) {
        if (!actorPolicy.usesArrivalStore(trip)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, TrackingService.NO_ARRIVAL_STORE,
                    "problem.no-arrival-store");
        }
    }

    /** Le magasinier scanne chaque colis : jamais « Je suis arrivé ». */
    private static void refuseStorekeeper(TrackingActorPolicy.ScanActor actor) {
        if (actor.kind() == TrackingActorPolicy.ActorKind.STOREKEEPER) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        }
    }
}
