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
import com.yadony.api.tracking.dto.HandoverBatchResponse;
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
 * Passage 2 en lot (spec §6) : le magasinier du magasin de départ « Remettre les N colis », ou le voyageur « J'ai pris
 * les colis », remet au voyageur tous les colis du trajet reçus au départ (HANDED_OVER). Un TRANSIT par colis, celui de
 * {@link TrackingService#recordScan} (mêmes contrôles et effets, rien de recopié), dans une seule transaction.
 *
 * <p>Le droit de l'appelant est vérifié une fois, du côté du départ (créateur, porteur ou magasinier du magasin de
 * départ), avant toute écriture métier : 403 sinon. L'heure hors ligne est contrôlée elle aussi avant (422
 * {@code invalid-timestamp}). Les colis vivants du trajet (ACCEPTED compris) sont verrouillés AVANT la lecture du
 * trajet et le contrôle du droit, comme le changement de porteur ({@code CarrierAssignmentService}) : les deux se
 * sérialisent. Ouvert aussi aux trajets sans magasin (« J'ai pris les colis »), drapeau éteint compris.
 */
@Service
public class HandoverBatchService {

    /** Colis qu'un lot regarde : à remettre (HANDED_OVER) ou déjà en route (IN_TRANSIT). */
    private static final EnumSet<BidStatus> CONCERNED = EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT);

    /**
     * Colis verrouillés avant tout : les mêmes que {@code CarrierAssignmentService.SCANNABLE}, ACCEPTED compris. Un
     * colis qu'un DEPART concurrent fait passer HANDED_OVER est donc soit vu avec son nouveau statut, soit attendu ;
     * jamais traité sans verrou (sinon un TRANSIT unitaire concurrent pourrait en créer un second).
     */
    private static final EnumSet<BidStatus> LOCKED = EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT);

    private final AnnouncementRepository announcementRepository;
    private final BidRepository bidRepository;
    private final UserRepository userRepository;
    private final TrackingActorPolicy actorPolicy;
    private final TrackingService trackingService;
    private final AuditService auditService;

    public HandoverBatchService(AnnouncementRepository announcementRepository, BidRepository bidRepository,
                                UserRepository userRepository, TrackingActorPolicy actorPolicy,
                                TrackingService trackingService, AuditService auditService) {
        this.announcementRepository = announcementRepository;
        this.bidRepository = bidRepository;
        this.userRepository = userRepository;
        this.actorPolicy = actorPolicy;
        this.trackingService = trackingService;
        this.auditService = auditService;
    }

    @Transactional
    public HandoverBatchResponse handOver(UUID announcementId, LocalDateTime offlineTimestamp, String firebaseUid) {
        // Drapeau éteint : l'endpoint n'existe pas (404), avant toute lecture ni verrou.
        if (!actorPolicy.storesEnabled()) {
            throw TrackingActorPolicy.storesDisabled();
        }
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
        // Verrou d'abord, puis le trajet relu, puis le droit (relecture tour 1) : un changement de porteur
        // (CarrierAssignmentService, qui verrouille les mêmes colis) passe entièrement avant ou après. Un ancien
        // porteur qui attendait est refusé sur le trajet relu. Même instruction de verrou des deux côtés : les
        // lignes sont prises dans le même ordre. Refus 403/422 avant toute écriture métier.
        bidRepository.lockByAnnouncementIdAndStatusIn(announcementId, LOCKED);
        AnnouncementEntity announcement = announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
        TrackingActorPolicy.ScanActor actor = actorPolicy.assertCanScan(announcement, user, TrackingSide.DEPARTURE,
                "forbidden", "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());

        List<BidEntity> bids = bidRepository.findByAnnouncementId(announcementId).stream()
                .filter(b -> CONCERNED.contains(b.getStatus()))
                .sorted(Comparator.comparing(BidEntity::getId))
                .toList();
        int handedOver = 0;
        int alreadyDone = 0;
        for (BidEntity bid : bids) {
            switch (trackingService.handOverToCarrier(bid, announcement, user, actor, offlineTimestamp)) {
                case HANDED_OVER -> handedOver++;
                case ALREADY_DONE -> alreadyDone++;
                case SKIPPED -> { }
            }
        }
        if (handedOver > 0) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("handedOver", String.valueOf(handedOver));
            payload.put("alreadyDone", String.valueOf(alreadyDone));
            payload.put("actorKind", actor.kind().name());
            payload.put("offline", String.valueOf(offlineTimestamp != null));
            if (actor.storeIdOrNull() != null) {
                payload.put("storeId", actor.storeIdOrNull().toString());
            }
            auditService.log("ANNOUNCEMENT", announcementId, "STORE_HANDOVER_BATCH", user.getId(), payload);
        }
        return new HandoverBatchResponse(handedOver, alreadyDone);
    }
}
