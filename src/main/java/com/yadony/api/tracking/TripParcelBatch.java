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
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Squelette commun des lots du suivi (spec §6) : « Remettre les colis » / « J'ai pris les colis »
 * ({@link HandoverBatchService}) et « Je suis arrivé » ({@link ArrivalBatchService}). Dans la transaction de
 * l'appelant, toujours dans le même ordre : verrou des colis vivants du trajet, trajet relu, contrôles propres au lot,
 * droit de l'appelant du côté du lot (403 avant tout contrôle de l'heure), heure hors ligne (422
 * {@code invalid-timestamp}), puis les colis concernés par ordre d'identifiant et l'audit du lot. Un changement de
 * porteur ({@code CarrierAssignmentService}, qui verrouille les mêmes colis) passe donc entièrement avant ou après ; un
 * ancien porteur qui attendait est refusé sur le trajet relu. Refus avant toute écriture métier.
 */
@Component
class TripParcelBatch {

    /**
     * Colis verrouillés avant tout : les mêmes que {@code CarrierAssignmentService.SCANNABLE}, ACCEPTED compris. Un
     * colis qu'un DEPART concurrent fait passer HANDED_OVER est donc soit vu avec son nouveau statut, soit attendu ;
     * jamais traité sans verrou (sinon un scan unitaire concurrent pourrait créer une seconde étape).
     */
    static final EnumSet<BidStatus> LOCKED = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT);

    private static final String FORBIDDEN_KEY = "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner";

    /** Geste du lot sur un colis concerné, trajet relu et droit de l'auteur déjà vérifiés. */
    @FunctionalInterface
    interface ParcelAction {
        BatchOutcome apply(BidEntity bid, AnnouncementEntity trip, UserEntity user,
                           TrackingActorPolicy.ScanActor actor, LocalDateTime offlineTimestamp);
    }

    /**
     * Un lot : son côté du trajet, les statuts des colis qu'il regarde, ses contrôles du trajet relu et de l'auteur
     * (refus par exception), l'action d'audit et la clé du compte des colis traités.
     */
    record Spec(TrackingSide side, Set<BidStatus> concerned, Consumer<AnnouncementEntity> tripCheck,
                Consumer<TrackingActorPolicy.ScanActor> actorCheck, String auditAction, String doneKey) {
    }

    /** Trajet relu, auteur contrôlé, colis traités et déjà traités. */
    record Result(AnnouncementEntity trip, TrackingActorPolicy.ScanActor actor, int done, int alreadyDone) {
    }

    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final TrackingActorPolicy actorPolicy;
    private final TrackingService trackingService;
    private final AuditService auditService;
    /** Relecture du trajet après le verrou des colis (le contexte garde sinon la lecture d'avant le verrou). */
    private final EntityManager entityManager;

    TripParcelBatch(AnnouncementRepository announcementRepository, BidRepository bidRepository,
                    UserRepository userRepository, TrackingActorPolicy actorPolicy, TrackingService trackingService,
                    AuditService auditService, EntityManager entityManager) {
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.actorPolicy = actorPolicy;
        this.trackingService = trackingService;
        this.auditService = auditService;
        this.entityManager = entityManager;
    }

    /** L'appelant d'un lot. Drapeau éteint : l'endpoint n'existe pas (404), avant toute lecture ni verrou. */
    UserEntity caller(String firebaseUid) {
        if (!actorPolicy.storesEnabled()) {
            throw com.yadony.api.company.StoreRules.storeNotFound();
        }
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
    }

    AnnouncementEntity loadTrip(UUID announcementId) {
        return announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
    }

    /**
     * Le lot, de son verrou à son audit. {@code tripReadBefore} : le trajet déjà lu avant le verrou (relu ici), ou
     * {@code null}.
     */
    Result run(UUID announcementId, AnnouncementEntity tripReadBefore, UserEntity user,
               LocalDateTime offlineTimestamp, Spec spec, ParcelAction action) {
        bidRepository.lockByAnnouncementIdAndStatusIn(announcementId, LOCKED);
        AnnouncementEntity trip = reread(announcementId, tripReadBefore);
        spec.tripCheck().accept(trip);
        TrackingActorPolicy.ScanActor actor = actorPolicy.assertCanScan(trip, user, spec.side(), "forbidden",
                FORBIDDEN_KEY);
        spec.actorCheck().accept(actor);
        // Après le droit : un tiers sans droit reçoit 403, jamais 422, et ne laisse aucune trace FRAUD_FUTURE_TIMESTAMP.
        trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());

        List<BidEntity> bids = bidRepository.findByAnnouncementId(announcementId).stream()
                .filter(b -> spec.concerned().contains(b.getStatus()))
                .sorted(Comparator.comparing(BidEntity::getId))
                .toList();
        int done = 0;
        int alreadyDone = 0;
        for (BidEntity bid : bids) {
            switch (action.apply(bid, trip, user, actor, offlineTimestamp)) {
                case DONE -> done++;
                case ALREADY_DONE -> alreadyDone++;
                case SKIPPED -> { }
            }
        }
        if (done > 0) {
            Map<String, Object> payload = actor.auditFields();
            payload.put(spec.doneKey(), String.valueOf(done));
            payload.put("alreadyDone", String.valueOf(alreadyDone));
            payload.put("offline", String.valueOf(offlineTimestamp != null));
            auditService.log("ANNOUNCEMENT", announcementId, spec.auditAction(), user.getId(), payload);
        }
        return new Result(trip, actor, done, alreadyDone);
    }

    /** Lecture d'après le verrou : rafraîchit le trajet déjà chargé, sinon le lit. */
    private AnnouncementEntity reread(UUID announcementId, AnnouncementEntity tripReadBefore) {
        if (tripReadBefore != null && entityManager.contains(tripReadBefore)) {
            entityManager.refresh(tripReadBefore);
            return tripReadBefore;
        }
        return loadTrip(announcementId);
    }
}
