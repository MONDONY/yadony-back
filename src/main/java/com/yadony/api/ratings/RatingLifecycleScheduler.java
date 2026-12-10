package com.yadony.api.ratings;

import com.yadony.api.common.AuditService;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.function.Consumer;
import java.util.function.Function;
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
 * propre transaction ({@code REQUIRES_NEW}) : un échec est journalisé et n'arrête ni l'étape ni le passage. Chaque
 * étape parcourt ses candidats par pages, par identifiant croissant : un élément irrécupérable ne bloque jamais les
 * suivants. Au plus {@link #MAX_PAGES} pages par étape et par passage. Cron externalisé, {@code "-"} en profil test.
 */
@Component
public class RatingLifecycleScheduler {

    private static final Logger log = LoggerFactory.getLogger(RatingLifecycleScheduler.class);

    /** Taille d'une page : chaque étape parcourt ses candidats page par page, par identifiant croissant. */
    static final int BATCH_SIZE = 200;
    /** Plafond de pages par étape et par passage (borne le travail d'un passage ; le reste attend le suivant). */
    static final int MAX_PAGES = 50;
    private static final UUID FIRST = new UUID(0L, 0L);

    private final RatingRequestRepository requestRepository;
    private final RatingRepository ratingRepository;
    private final DisputeRepository disputeRepository;
    private final RatingRequestService requestService;
    private final RatingPublicationService publicationService;
    private final AuditService auditService;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int batchSize;

    @Autowired
    public RatingLifecycleScheduler(RatingRequestRepository requestRepository, RatingRepository ratingRepository,
                                    DisputeRepository disputeRepository, RatingRequestService requestService,
                                    RatingPublicationService publicationService, AuditService auditService,
                                    PlatformTransactionManager transactionManager, Clock clock) {
        this(requestRepository, ratingRepository, disputeRepository, requestService, publicationService, auditService,
                transactionManager, clock, BATCH_SIZE);
    }

    RatingLifecycleScheduler(RatingRequestRepository requestRepository, RatingRepository ratingRepository,
                             DisputeRepository disputeRepository, RatingRequestService requestService,
                             RatingPublicationService publicationService, AuditService auditService,
                             PlatformTransactionManager transactionManager, Clock clock, int batchSize) {
        this.requestRepository = requestRepository;
        this.ratingRepository = ratingRepository;
        this.disputeRepository = disputeRepository;
        this.requestService = requestService;
        this.publicationService = publicationService;
        this.auditService = auditService;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.batchSize = batchSize;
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
        LocalDateTime since = now.minusDays(RatingRequestService.DEADLINE_DAYS);
        int count = forEachPage(after -> requestRepository.findLostDeliveries(since, after, page()),
                RatingRequestRepository.LostDelivery::getBidId, delivery -> {
                    try {
                        if (requestService.recordDelivery(delivery.getBidId(), delivery.getDeliveredAt()).isEmpty()) {
                            // La requête reprend les exclusions de recordDelivery : ne devrait jamais arriver.
                            log.warn("Colis sélectionné pour le rattrapage sans demande d'avis créée, bidId={}",
                                    delivery.getBidId());
                        }
                    } catch (Exception e) {
                        log.error("Demande d'avis non rattrapée, bidId={}", delivery.getBidId(), e);
                    }
                });
        if (count > 0) {
            log.info("Demandes d'avis rattrapées : {} colis", count);
        }
    }

    private void releaseHolds() {
        forEachPage(after -> requestRepository.findReleasableHoldIds(DisputeTypes.STATUS_RESOLVED, after, page()),
                id -> id, id -> {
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
                });
    }

    private void applyHolds() {
        forEachPage(after -> requestRepository.findHoldableIds(DisputeTypes.STATUS_RESOLVED, after, page()),
                id -> id, id -> inTransaction(id, "suspension", r -> {
                    if (!shouldHold(r)) {
                        return false;
                    }
                    r.setOnHold(true);
                    requestRepository.save(r);
                    return true;
                }));
    }

    /**
     * Revérification, dans la transaction, du prédicat de {@code findHoldableIds} : demande non suspendue, en attente
     * ou avis donné dont la note n'est pas publiée, et dont un colis a un litige ouvert.
     */
    boolean shouldHold(RatingRequestEntity r) {
        if (r.isOnHold()) {
            return false;
        }
        boolean active = r.getStatus() == RatingRequestStatus.PENDING
                || (r.getStatus() == RatingRequestStatus.DONE && r.getRatingId() != null
                    && ratingRepository.findById(r.getRatingId()).map(x -> x.getPublishedAt() == null).orElse(false));
        return active && r.getBidIds().stream().anyMatch(this::hasOpenDispute);
    }

    private void expire(LocalDateTime now) {
        forEachPage(after -> requestRepository.findExpiredIds(now, after, page()),
                id -> id, id -> inTransaction(id, "échéance", r -> {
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
                }));
    }

    private void retryPublication(LocalDateTime now) {
        forEachPage(after -> requestRepository.findPublishableIds(now, after, page()),
                id -> id, id -> inTransaction(id, "publication", publicationService::tryPublish));
    }

    /**
     * Parcourt les candidats page par page, chaque page reprenant après le dernier identifiant vu : un élément qui
     * échoue à chaque passage ne bloque jamais ceux qui le suivent. Renvoie le nombre d'éléments traités.
     */
    private <T> int forEachPage(Function<UUID, List<T>> fetch, Function<T, UUID> idOf, Consumer<T> handle) {
        UUID after = FIRST;
        int count = 0;
        for (int p = 0; p < MAX_PAGES; p++) {
            List<T> items = fetch.apply(after);
            items.forEach(handle);
            count += items.size();
            if (items.size() < batchSize) {
                break;
            }
            after = idOf.apply(items.get(items.size() - 1));
        }
        return count;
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

    private Pageable page() {
        return PageRequest.of(0, batchSize);
    }

    private static void step(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.error("Cycle de vie des avis, étape « {} » échouée", name, e);
        }
    }
}
