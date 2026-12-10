package com.yadony.api.ratings;

import com.yadony.api.common.AuditService;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Cycle de vie des demandes d'avis, toutes les 15 minutes, en quatre étapes dans cet ordre :
 * <ol>
 *   <li>rattrapage des demandes perdues : colis livrés depuis moins de 14 jours sans demande
 *       ({@link RatingRequestListener} en échec) ;</li>
 *   <li>réconciliation des suspensions dans les deux sens : levée (puis publication tentée) quand plus aucun colis de
 *       la demande n'a de litige ouvert, suspension d'une demande active dont un colis a un litige ouvert ;</li>
 *   <li>échéance, hors demandes suspendues : une demande en attente passe {@code EXPIRED} (audit
 *       {@code RATING_REQUEST_EXPIRED}), un avis donné mais caché est publié sans attendre l'autre partie ;</li>
 *   <li>filet de publication : avis donnés non échus que rien ne retient plus mais restés cachés.</li>
 * </ol>
 *
 * <p>Idempotent : chaque requête ne sélectionne que ce qui reste à faire, et chaque demande est revérifiée dans sa
 * propre transaction ({@code REQUIRES_NEW}) : un échec est journalisé et n'arrête ni l'étape ni le passage. Lots
 * bornés : le reste passe au passage suivant. Cron externalisé, {@code "-"} en profil test.
 */
@Component
public class RatingLifecycleScheduler {

    private static final Logger log = LoggerFactory.getLogger(RatingLifecycleScheduler.class);

    /** Taille maximale de chaque lot par passage. */
    static final int BATCH_SIZE = 200;

    private final RatingRequestRepository requestRepository;
    private final DisputeRepository disputeRepository;
    private final RatingRequestService requestService;
    private final RatingPublicationService publicationService;
    private final AuditService auditService;
    private final TransactionTemplate tx;
    private final Clock clock;

    public RatingLifecycleScheduler(RatingRequestRepository requestRepository, DisputeRepository disputeRepository,
                                    RatingRequestService requestService, RatingPublicationService publicationService,
                                    AuditService auditService, PlatformTransactionManager transactionManager,
                                    Clock clock) {
        this.requestRepository = requestRepository;
        this.disputeRepository = disputeRepository;
        this.requestService = requestService;
        this.publicationService = publicationService;
        this.auditService = auditService;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    @Scheduled(cron = "${yadony.ratings.lifecycle.cron:0 */15 * * * *}", zone = "UTC")
    public void run() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        step("rattrapage des demandes perdues", () -> catchUpLostRequests(now));
        step("levée des suspensions", this::releaseHolds);
        step("suspension sur litige ouvert", this::applyHolds);
        step("échéance", () -> expire(now));
        step("publication en attente", () -> retryPublication(now));
    }

    private void catchUpLostRequests(LocalDateTime now) {
        var lost = requestRepository.findLostDeliveries(now.minusDays(RatingRequestService.DEADLINE_DAYS), batch());
        for (var delivery : lost) {
            try {
                requestService.recordDelivery(delivery.getBidId(), delivery.getDeliveredAt());
            } catch (Exception e) {
                log.error("Demande d'avis non rattrapée, bidId={}", delivery.getBidId(), e);
            }
        }
        if (!lost.isEmpty()) {
            log.info("Demandes d'avis rattrapées : {} colis", lost.size());
        }
    }

    private void releaseHolds() {
        List<UUID> ids = requestRepository.findReleasableHoldIds(DisputeTypes.STATUS_RESOLVED, batch());
        for (UUID id : ids) {
            Boolean released = inTransaction(id, "levée de suspension", r -> {
                if (!r.isOnHold() || r.getBidIds().stream().anyMatch(this::hasOpenDispute)) {
                    return false;
                }
                r.setOnHold(false);
                requestRepository.save(r);
                return true;
            });
            // Publication dans sa propre transaction : la levée reste commitée même si elle échoue.
            if (Boolean.TRUE.equals(released)) {
                inTransaction(id, "publication après levée", publicationService::tryPublish);
            }
        }
    }

    private void applyHolds() {
        for (UUID id : requestRepository.findHoldableIds(DisputeTypes.STATUS_RESOLVED, batch())) {
            inTransaction(id, "suspension", r -> {
                if (r.isOnHold() || r.getBidIds().stream().noneMatch(this::hasOpenDispute)) {
                    return false;
                }
                r.setOnHold(true);
                requestRepository.save(r);
                return true;
            });
        }
    }

    private void expire(LocalDateTime now) {
        for (UUID id : requestRepository.findExpiredIds(now, batch())) {
            inTransaction(id, "échéance", r -> {
                if (r.isOnHold() || r.getExpiresAt().isAfter(now)) {
                    return false;
                }
                if (r.getStatus() == RatingRequestStatus.PENDING) {
                    r.setStatus(RatingRequestStatus.EXPIRED);
                    requestRepository.save(r);
                    auditService.log("RATING_REQUEST", r.getId(), "RATING_REQUEST_EXPIRED", null, Map.of(
                            "raterId", r.getRaterId().toString(),
                            "ratedUserId", r.getRatedUserId().toString(),
                            "announcementId", r.getAnnouncementId().toString(),
                            "expiresAt", r.getExpiresAt().toString()));
                    return true;
                }
                if (r.getStatus() == RatingRequestStatus.DONE) {
                    publicationService.forcePublish(r);
                    return true;
                }
                return false;
            });
        }
    }

    private void retryPublication(LocalDateTime now) {
        for (UUID id : requestRepository.findPublishableIds(now, batch())) {
            inTransaction(id, "publication", publicationService::tryPublish);
        }
    }

    /**
     * Relit la demande et applique {@code action} dans une transaction neuve. Renvoie le résultat de l'action (false
     * si la demande a disparu ou n'est plus concernée), null en cas d'échec (journalisé, transaction annulée).
     */
    private Boolean inTransaction(UUID requestId, String what, Predicate<RatingRequestEntity> action) {
        try {
            return tx.execute(status -> requestRepository.findById(requestId).map(action::test).orElse(false));
        } catch (Exception e) {
            log.error("Cycle de vie des avis, « {} » en échec, requestId={}", what, requestId, e);
            return null;
        }
    }

    private boolean hasOpenDispute(UUID bidId) {
        return disputeRepository.existsByBidIdAndStatusNot(bidId, DisputeTypes.STATUS_RESOLVED);
    }

    private static Pageable batch() {
        return PageRequest.of(0, BATCH_SIZE);
    }

    private static void step(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.error("Cycle de vie des avis, étape « {} » échouée", name, e);
        }
    }
}
