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
 * départ), avant toute écriture : 403 sinon. L'heure hors ligne est contrôlée elle aussi avant toute écriture (422
 * {@code invalid-timestamp}). Les colis vivants du trajet sont verrouillés AVANT d'être lus, comme le changement de
 * porteur ({@code CarrierAssignmentService}) : les deux se sérialisent.
 */
@Service
public class HandoverBatchService {

    /** Colis qu'un lot regarde : à remettre (HANDED_OVER) ou déjà en route (IN_TRANSIT). */
    private static final EnumSet<BidStatus> CONCERNED = EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT);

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
        AnnouncementEntity announcement = announcementRepository.findById(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.announcement-not-found"));
        UserEntity user = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "user-not-found",
                        "problem.user-not-found"));
        TrackingActorPolicy.ScanActor actor = actorPolicy.assertCanScan(announcement, user, TrackingSide.DEPARTURE,
                "forbidden", "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner");
        trackingService.assertOfflineTimestampNotFuture(offlineTimestamp, announcementId, user.getId());

        bidRepository.lockByAnnouncementIdAndStatusIn(announcementId, CONCERNED);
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
