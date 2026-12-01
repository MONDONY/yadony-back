package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.tracking.dto.ArrivalBatchResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * « Je suis arrivé » du voyageur (spec §6, passage 3) : créateur ou porteur, jamais un magasinier (lui scanne chaque
 * colis).
 *
 * <ul>
 *   <li><b>Avec magasin d'arrivée</b> (drapeau allumé) : un {@code STORE_ARRIVAL} par colis HANDED_OVER ou IN_TRANSIT,
 *       celui de {@link TrackingService#recordScan} (mêmes contrôles et effets), dans une seule transaction. Même ordre
 *       que le lot du passage 2 ({@link HandoverBatchService}) : verrou des colis vivants du trajet, trajet relu, droit
 *       du côté de l'arrivée (un tiers reçoit 403 avant tout contrôle de l'heure), heure hors ligne (422
 *       {@code invalid-timestamp}), puis les colis par ordre d'identifiant. Rejouable.</li>
 *   <li><b>Sans</b> : l'arrivée de {@code mark-arrived} ({@link TripArrivalPort}), sans verrou des colis pris ici
 *       (markArrived verrouille le trajet puis ses colis : jamais l'ordre inverse).</li>
 * </ul>
 */
@Service
public class ArrivalBatchService {

    /** Colis verrouillés avant tout : les mêmes que le lot du passage 2 et le changement de porteur. */
    private static final EnumSet<BidStatus> LOCKED = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT);

    /** Colis qu'un « Je suis arrivé » regarde : partis (HANDED_OVER, IN_TRANSIT) ou déjà arrivés. */
    private static final EnumSet<BidStatus> CONCERNED = EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT,
            BidStatus.ARRIVED);

    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final TrackingActorPolicy actorPolicy;
    private final TrackingService trackingService;
    private final AuditService auditService;
    private final TripArrivalPort tripArrivalPort;

    /** Relecture du trajet après le verrou des colis (le contexte garde sinon la lecture d'avant le verrou). */
    private final jakarta.persistence.EntityManager entityManager;

    public ArrivalBatchService(AnnouncementRepository announcementRepository, BidRepository bidRepository,
                               UserRepository userRepository, TrackingActorPolicy actorPolicy,
                               TrackingService trackingService, AuditService auditService,
                               TripArrivalPort tripArrivalPort, jakarta.persistence.EntityManager entityManager) {
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.actorPolicy = actorPolicy;
        this.trackingService = trackingService;
        this.auditService = auditService;
        this.tripArrivalPort = tripArrivalPort;
        this.entityManager = entityManager;
    }

    @Transactional
    public ArrivalBatchResponse arrive(UUID announcementId, LocalDateTime offlineTimestamp,
                                       String arrivalInstructions, String firebaseUid) {
        // Drapeau éteint : l'endpoint n'existe pas (404), avant toute lecture ni verrou.
        if (!actorPolicy.storesEnabled()) {
            throw TrackingActorPolicy.storesDisabled();
        }
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
        AnnouncementEntity trip = loadTrip(announcementId);

        if (!actorPolicy.usesArrivalStore(trip)) {
            // Le droit (créateur ou porteur) est vérifié par markArrived ; l'heure hors ligne n'y sert pas, mais un
            // geste daté du futur est refusé partout de la même façon.
            trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());
            int arrived = tripArrivalPort.markTripArrived(announcementId, firebaseUid, arrivalInstructions);
            return new ArrivalBatchResponse(arrived, 0, false);
        }

        // Verrou d'abord, puis le trajet relu, puis le droit : un changement de porteur passe entièrement avant ou
        // après, un ancien porteur qui attendait est refusé sur le trajet relu. Refus avant toute écriture métier.
        bidRepository.lockByAnnouncementIdAndStatusIn(announcementId, LOCKED);
        if (entityManager.contains(trip)) {
            entityManager.refresh(trip);
        } else {
            trip = loadTrip(announcementId);
        }
        if (!actorPolicy.usesArrivalStore(trip)) {
            // Magasin d'arrivée retiré entre-temps (avant toute arrivée) : l'appelant relance.
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, TrackingService.NO_ARRIVAL_STORE,
                    "problem.no-arrival-store");
        }
        TrackingActorPolicy.ScanActor actor = actorPolicy.assertCanScan(trip, user, TrackingSide.ARRIVAL,
                "forbidden", "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        if (actor.kind() == TrackingActorPolicy.ActorKind.STOREKEEPER) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        }
        // Après le droit : un tiers sans droit reçoit 403, jamais 422, et ne laisse aucune trace FRAUD_FUTURE_TIMESTAMP.
        trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());

        List<BidEntity> bids = bidRepository.findByAnnouncementId(announcementId).stream()
                .filter(b -> CONCERNED.contains(b.getStatus()))
                .sorted(Comparator.comparing(BidEntity::getId))
                .toList();
        int arrived = 0;
        int alreadyDone = 0;
        for (BidEntity bid : bids) {
            switch (trackingService.receiveAtArrivalStore(bid, trip, user, actor, offlineTimestamp)) {
                case ARRIVED -> arrived++;
                case ALREADY_DONE -> alreadyDone++;
                case SKIPPED -> { }
            }
        }
        if (arrived > 0) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("arrived", String.valueOf(arrived));
            payload.put("alreadyDone", String.valueOf(alreadyDone));
            payload.put("actorKind", actor.kind().name());
            payload.put("offline", String.valueOf(offlineTimestamp != null));
            if (actor.storeIdOrNull() != null) {
                payload.put("storeId", actor.storeIdOrNull().toString());
            }
            auditService.log("ANNOUNCEMENT", announcementId, "STORE_ARRIVAL_BATCH", user.getId(), payload);
        }
        return new ArrivalBatchResponse(arrived, alreadyDone, true);
    }

    private AnnouncementEntity loadTrip(UUID announcementId) {
        return announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
    }
}
