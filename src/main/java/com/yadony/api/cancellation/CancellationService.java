package com.yadony.api.cancellation;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.dto.CancellationRequest;
import com.yadony.api.cancellation.dto.CancellationResponse;
import com.yadony.api.cancellation.dto.RematchSuggestionDto;
import com.yadony.api.cancellation.events.CancellationConfirmedEvent;
import com.yadony.api.cancellation.events.DeliveryNoShowReportedEvent;
import com.yadony.api.cancellation.events.SenderNoShowReportedEvent;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.cancellation.dto.ReturnCodeResponse;
import com.yadony.api.cancellation.events.ParcelReturnedEvent;
import com.yadony.api.cancellation.events.ParcelReturnToSenderRequestedEvent;
import com.yadony.api.cancellation.events.TripCancelRefusedDepositPaidEvent;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.cancellation.events.TravelerHighCancellationEvent;
import com.yadony.api.cancellation.events.TravelerNoShowReportedEvent;
import com.yadony.api.cancellation.fee.CancellationFeeReason;
import com.yadony.api.cancellation.fee.SenderCancellationFeeRecorder;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.TripCapacity;
import com.yadony.api.matching.HandoverDeadlineRules;
import com.yadony.api.payments.cash.CommissionProperties;
import com.yadony.api.requests.entity.NegotiationThreadStatus;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class CancellationService {

    private final CancellationRepository cancellationRepository;
    private final RematchSuggestionRepository rematchSuggestionRepository;
    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final CommissionProperties commissionProperties;
    private final RematchService rematchService;
    private final StorageService storageService;
    private final DeliveryNoShowProcedureService deliveryNoShowProcedure;
    private final NegotiationThreadRepository negotiationThreadRepository;
    private final SenderCancellationFeeRecorder feeRecorder;

    /**
     * Colis vivants d'un trajet que son annulation touche : ouverts (annulés) et déjà remis (procédure de retour).
     * Tous verrouillés par {@link #cancelTrip} avant d'être lus.
     */
    static final java.util.Set<BidStatus> TRIP_LIVE_STATUSES = java.util.EnumSet.of(BidStatus.PENDING,
            BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED, BidStatus.NEGOTIATING, BidStatus.HANDED_OVER,
            BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    /** Même code que le retrait d'offre et la suppression du trajet (FLUTTER-F9, PR #445). */
    static final String OFFER_ACCEPTED_AWAITING_PAYMENT = "offer-accepted-awaiting-payment";

    /** Annulation du trajet refusée tant qu'il porte des colis engagés ({@link BidStatus#IN_FLIGHT}). */
    static final String TRIP_HAS_PARCELS = "trip-has-parcels";

    static final int MAX_RETURN_CODE_ATTEMPTS = 3;

    /**
     * Versement au dépôt déjà parti ? Branché par Spring (implémentation du paquet {@code payments}) ; repli prudent
     * {@link DepositPayoutPort#ASSUME_PAID} sans implémentation (tests de tranche, hors Spring) : un colis payé au dépôt
     * et déposé n'est alors jamais remboursé automatiquement.
     */
    private DepositPayoutPort depositPayouts = DepositPayoutPort.ASSUME_PAID;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDepositPayoutPort(DepositPayoutPort depositPayouts) {
        this.depositPayouts = depositPayouts;
    }

    /**
     * Colis hors Yadony du trajet ({@code externalparcels/}, port défini dans {@code matching/port}). Branché par
     * Spring ; absent (tests de tranche, hors Spring) : aucun contrôle, le comportement d'avant.
     */
    private com.yadony.api.matching.port.ExternalParcelCounts externalParcels;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExternalParcels(com.yadony.api.matching.port.ExternalParcelCounts externalParcels) {
        this.externalParcels = externalParcels;
    }

    /**
     * Colis achat en ligne ({@code shopping/}, port défini dans {@code matching/}). Branché par Spring ; absent (tests de
     * tranche, hors Spring) : aucun contrôle, le comportement d'avant.
     */
    private com.yadony.api.matching.ShoppingGate shoppingGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShoppingGate(com.yadony.api.matching.ShoppingGate shoppingGate) {
        this.shoppingGate = shoppingGate;
    }

    public CancellationService(CancellationRepository cancellationRepository,
                                RematchSuggestionRepository rematchSuggestionRepository,
                                BidRepository bidRepository,
                                AnnouncementRepository announcementRepository,
                                UserRepository userRepository,
                                AuditService auditService,
                                ApplicationEventPublisher eventPublisher,
                                CommissionProperties commissionProperties,
                                RematchService rematchService,
                                StorageService storageService,
                                DeliveryNoShowProcedureService deliveryNoShowProcedure,
                                NegotiationThreadRepository negotiationThreadRepository,
                                SenderCancellationFeeRecorder feeRecorder) {
        this.cancellationRepository = cancellationRepository;
        this.rematchSuggestionRepository = rematchSuggestionRepository;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.commissionProperties = commissionProperties;
        this.rematchService = rematchService;
        this.storageService = storageService;
        this.deliveryNoShowProcedure = deliveryNoShowProcedure;
        this.negotiationThreadRepository = negotiationThreadRepository;
        this.feeRecorder = feeRecorder;
    }

    @Transactional
    public CancellationResponse cancelTrip(String firebaseUid, CancellationRequest request) {
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        AnnouncementEntity announcement = announcementRepository.findById(request.announcementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.not-found.announcement"));

        if (!announcement.getTravelerId().equals(traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.annuler-cette-annonce");
        }

        if (announcement.getStatus() == AnnouncementStatus.CANCELLED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-cancelled",
                    "problem.already-cancelled.trip");
        }
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-status",
                    "problem.invalid-status.trip-active-only");
        }

        // FLUTTER-F9 : un expéditeur a accepté l'offre liée à ce trajet et paie. Annuler le
        // trajet retirerait l'offre sous ses pieds (paiement sur un trajet annulé). Même garde
        // que le retrait d'offre et la suppression du trajet (#445), avant toute écriture :
        // ni modification, ni événement, ni audit. L'expiration du délai de paiement et le
        // retrait de l'expéditeur restent possibles et libèrent le trajet.
        List<NegotiationThreadStatus> awaitingPayment = negotiationThreadRepository
                .findAwaitingPaymentStatusesByTravelerAnnouncementId(announcement.getId());
        if (!awaitingPayment.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, OFFER_ACCEPTED_AWAITING_PAYMENT,
                    "problem.offer-accepted-awaiting-payment", Map.of("negotiationStatus", awaitingPayment.get(0).name()));
        }

        // Tous les colis vivants du trajet (acceptés compris) verrouillés AVANT d'être lus (ordre colis puis paiement).
        // Sans cela, un scan DEPART concurrent (ACCEPTED → HANDED_OVER, puis versement au dépôt) pouvait être écrasé
        // par l'annulation d'un colis lu ACCEPTED : colis annulé sans procédure de retour, transporteur payé. Le scan
        // verrouille le même colis : l'un attend l'autre et voit son état commité.
        bidRepository.lockByAnnouncementIdAndStatusIn(announcement.getId(), TRIP_LIVE_STATUSES);

        // Règle propriétaire : un trajet qui porte des colis ENGAGÉS (acceptés, remis, en transit, arrivés) ne
        // s'annule pas. Le voyageur annule d'abord les colis (quand c'est possible), puis le trajet. Lu sous le verrou
        // ci-dessus, avant toute écriture : ni statut modifié, ni événement, ni audit. Les simples demandes (PENDING,
        // PAYMENT_ESCROWED, NEGOTIATING, AWAITING_PAYMENT) ne bloquent pas : elles sont fermées plus bas, avec
        // remboursement. Seul cancelTrip est concerné (suppression de compte et admin gardent leur comportement).
        if (bidRepository.existsByAnnouncementIdAndStatusIn(announcement.getId(), List.copyOf(BidStatus.IN_FLIGHT))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, TRIP_HAS_PARCELS,
                    "problem.trip-has-parcels");
        }

        // Même règle pour les colis hors Yadony vivants (au magasin de départ, chez le voyageur, arrivés) : le voyageur
        // les rend à l'expéditeur ou les annule d'abord. Verrou du trajet pris ICI, après celui des colis : l'ordre
        // colis puis trajet que suivait déjà l'écriture du trajet plus bas, rien d'inversé. Une création de colis hors
        // Yadony (qui verrouille le trajet) passe donc entièrement avant (vue ici) ou après (trajet relu annulé, refusée).
        if (externalParcels != null) {
            announcementRepository.findByIdForUpdate(announcement.getId());
            if (externalParcels.blocksTripRemoval(announcement.getId())) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, TRIP_HAS_PARCELS,
                        "problem.trip-has-parcels.external");
            }
        }

        // Colis déjà remis, relus sous ce verrou, avant toute écriture. Un colis payé au dépôt dont le transporteur a
        // déjà reçu l'argent ne peut pas être remboursé automatiquement : l'annulation du trajet est refusée (409
        // deposit-paid-no-refund) et l'équipe est alertée, rien n'est modifié.
        List<BidEntity> handedOverBids = bidRepository.findHandedOverByAnnouncementIdForUpdate(announcement.getId());
        List<UUID> paidAtDeposit = handedOverBids.stream()
                .filter(bid -> CancellationGuard.depositPaid(bid, depositPayouts))
                .map(BidEntity::getId)
                .toList();
        if (!paidAtDeposit.isEmpty()) {
            eventPublisher.publishEvent(new TripCancelRefusedDepositPaidEvent(
                    announcement.getId(), traveler.getId(), paidAtDeposit));
            throw CancellationGuard.depositPaidNoRefund();
        }

        // Cancel the announcement
        announcement.setStatus(AnnouncementStatus.CANCELLED);
        announcementRepository.save(announcement);

        TripCancellationOutcome outcome =
                cancelBidsAndPublish(announcement, traveler.getId(), request.reason(), handedOverBids);
        List<CancellationEntity> cancellations = outcome.openCancellations();
        int parcelsToReturn = outcome.returnedBidIds().size();

        // Réputation : une annulation pour le trajet, plus une par colis déjà remis — exactement
        // ce que compterait l'annulation après remise de chacun de ces colis (FLUTTER-FH).
        traveler.setCancellationCount(traveler.getCancellationCount() + 1 + parcelsToReturn);
        userRepository.save(traveler);

        int cancellationCount = traveler.getCancellationCount();

        auditService.log("ANNOUNCEMENT", request.announcementId(), "TRIP_CANCELLED", traveler.getId(),
                Map.of("reason", request.reason(),
                       "affectedBids", String.valueOf(cancellations.size() + parcelsToReturn),
                       "parcelsToReturn", String.valueOf(parcelsToReturn),
                       "cancellationCount", String.valueOf(cancellationCount)));

        if (cancellationCount >= 3) {
            auditService.log("USER", traveler.getId(), "HIGH_CANCELLATION_ALERT", traveler.getId(),
                    Map.of("cancellationCount", String.valueOf(cancellationCount),
                           "triggeringAnnouncementId", request.announcementId().toString()));
            eventPublisher.publishEvent(new TravelerHighCancellationEvent(
                    traveler.getId(), cancellationCount, request.announcementId()));
        }

        // La réponse HTTP continue de renvoyer les suggestions du PREMIER expéditeur affecté
        // (comportement historique, consommé par l'écran voyageur post-annulation) ; les
        // autres expéditeurs récupèrent les leurs via GET /cancellations/{id}/rematch.
        List<RematchSuggestionDto> suggestions = cancellations.isEmpty()
                ? List.of()
                : buildRematchSuggestionDtos(cancellations.get(0).getId());

        return new CancellationResponse(
                request.announcementId(),
                cancellations.size() + parcelsToReturn,
                request.reason(),
                suggestions,
                LocalDateTime.now(ZoneOffset.UTC),
                parcelsToReturn
        );
    }

    /**
     * Annulation système d'un trajet suite à la suppression du compte du voyageur
     * (cf. {@code auth.AccountFinalizationService} → {@code AccountDeletionRequestedEvent}
     * → {@code AccountDeletionCancellationListener}). Même cœur que {@link #cancelTrip}
     * (bids ouverts annulés + CancellationEntity par bid + rematch + TripCancelledEvent, donc
     * refund/notif/rematch pour chaque sender affecté) mais SANS vérification
     * ownership/firebaseUid (acteur système) et SANS pénalité de réputation (le compte est de
     * toute façon banni). Contrairement à {@code cancelTrip}, cancelle aussi FULL — pas
     * seulement ACTIVE — puisqu'il n'y a plus personne pour rouvrir la capacité derrière.
     * Les colis déjà remis ne reçoivent pas de procédure de retour : le voyageur supprimé ne
     * pourrait plus saisir le code. Idempotent : no-op si l'annonce n'existe plus ou n'est déjà
     * plus ACTIVE/FULL.
     */
    @Transactional
    public void cancelAnnouncementForDeletedTraveler(UUID announcementId) {
        AnnouncementEntity announcement = announcementRepository.findById(announcementId).orElse(null);
        if (announcement == null
                || (announcement.getStatus() != AnnouncementStatus.ACTIVE
                    && announcement.getStatus() != AnnouncementStatus.FULL)) {
            return;
        }

        announcement.setStatus(AnnouncementStatus.CANCELLED);
        announcementRepository.save(announcement);

        List<CancellationEntity> cancellations = cancelBidsAndPublish(
                announcement, announcement.getTravelerId(), CancellationReason.TRAVELER_ACCOUNT_DELETED.name(),
                List.of()).openCancellations();

        auditService.log("ANNOUNCEMENT", announcementId, "TRIP_CANCELLED", announcement.getTravelerId(),
                Map.of("reason", CancellationReason.TRAVELER_ACCOUNT_DELETED.name(),
                       "affectedBids", String.valueOf(cancellations.size())));
    }

    /**
     * Issue de {@link #cancelBidsAndPublish} : annulations des bids ouverts (dans l'ordre des
     * bids, celui du rematch) et bids déjà remis passés en procédure de retour.
     */
    private record TripCancellationOutcome(List<CancellationEntity> openCancellations,
                                           List<UUID> returnedBidIds) {}

    /**
     * Cœur commun à {@link #cancelTrip} et {@link #cancelAnnouncementForDeletedTraveler} :
     * annule les bids ouverts (PENDING/PAYMENT_ESCROWED/ACCEPTED/NEGOTIATING) de l'annonce, crée
     * une CancellationEntity par bid, génère le rematch, publie {@link TripCancelledEvent}
     * (déclenche refund + notification + rematch côté listeners). L'annonce elle-même doit déjà
     * avoir été basculée à CANCELLED par l'appelant.
     *
     * <p>Les colis déjà remis au voyageur ({@code handedOverBids} : HANDED_OVER, IN_TRANSIT, ARRIVED, chargés et
     * verrouillés par l'appelant ; vide pour la suppression de compte) suivent la procédure de l'annulation après
     * remise par le voyageur
     * (FLUTTER-FH) : code de retour et délai de 3 jours, annulation
     * {@link CancellationReason#TRAVELER_CANCEL_AFTER_HANDOVER} confirmée, remboursement intégral
     * par le même {@link TripCancelledEvent}, notification de retour à l'expéditeur. Sans cela, ces
     * colis restaient orphelins sur un trajet annulé.
     */
    private TripCancellationOutcome cancelBidsAndPublish(
            AnnouncementEntity announcement, UUID actorId, String reason, List<BidEntity> handedOverBids) {
        // Cancel ALL in-progress bids on this trip (not just ACCEPTED) so each
        // sender's bid reflects the cancelled trip — sinon un bid PENDING /
        // PAYMENT_ESCROWED gardait son statut partout. Set « actif » canonique
        // (cf. BidCheckoutService). Les remboursements sont gérés par les
        // listeners de TripCancelledEvent, par bid, selon le statut du PAIEMENT :
        // un PAYMENT_ESCROWED (escrow détenu) est remboursé, un PENDING cash
        // (sans paiement) est simplement annulé.
        List<BidEntity> affectedBids = bidRepository.findByAnnouncementIdAndStatusIn(
                announcement.getId(),
                List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED,
                        BidStatus.NEGOTIATING));

        List<UUID> affectedSenderIds = new ArrayList<>();
        List<UUID> affectedBidIds = new ArrayList<>();
        List<CancellationEntity> cancellations = new ArrayList<>();

        for (BidEntity bid : affectedBids) {
            bid.setStatus(BidStatus.CANCELLED);
            bidRepository.save(bid);

            CancellationEntity cancellation = new CancellationEntity();
            cancellation.setBidId(bid.getId());
            cancellation.setCancelledBy(actorId);
            cancellation.setReason(reason);
            cancellations.add(cancellationRepository.save(cancellation));

            affectedSenderIds.add(bid.getSenderId());
            affectedBidIds.add(bid.getId());
        }

        // Build bidPaymentMethods so listeners (e.g. WalletCancellationListener) don't need BidRepository
        Map<UUID, String> bidPaymentMethods = new HashMap<>();
        Map<UUID, String> bidCommissionChargedVia = new HashMap<>();
        for (BidEntity bid : affectedBids) {
            String methodName = bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE";
            bidPaymentMethods.put(bid.getId(), methodName);
            if (bid.getCommissionChargedVia() != null) {
                bidCommissionChargedVia.put(bid.getId(), bid.getCommissionChargedVia().name());
            }
        }

        // Rematch : les colis ouverts, puis les colis à restituer qui reçoivent ici leur
        // annulation (alignés index à index, cf. RematchService#generateForCancellations).
        List<BidEntity> rematchBids = new ArrayList<>(affectedBids);
        List<CancellationEntity> rematchCancellations = new ArrayList<>(cancellations);

        // Colis déjà remis : même procédure que l'annulation après remise par le voyageur.
        List<UUID> returnedBidIds = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (BidEntity bid : handedOverBids) {
            String previousStatus = bid.getStatus().name();
            ParcelReturn.open(bid, now);
            bidRepository.save(bid);

            // UNIQUE(bid_id, scope) : une ligne HANDOVER déjà tranchée (no-show contesté puis
            // remise malgré tout) est conservée, le retour s'ouvre quand même.
            if (cancellationRepository.findByBidId(bid.getId()).isEmpty()) {
                CancellationEntity c = new CancellationEntity();
                c.setBidId(bid.getId());
                c.setCancelledBy(actorId);
                c.setReason(CancellationReason.TRAVELER_CANCEL_AFTER_HANDOVER.name());
                c.setNoShowStatus(CancellationStatus.CONFIRMED);
                rematchBids.add(bid);
                rematchCancellations.add(cancellationRepository.save(c));
            }

            auditService.log("BID", bid.getId(), "BID_CANCELLED_AFTER_HANDOVER", actorId,
                    Map.of("actor", CancellationActor.TRAVELER.name(),
                           "trigger", "TRIP_CANCELLED",
                           "previousStatus", previousStatus,
                           "paymentMethod",
                           bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE"));
            auditService.log("BID", bid.getId(), "RETURN_CODE_GENERATED", actorId,
                    Map.of("returnDeadline", String.valueOf(bid.getReturnDeadline())));

            affectedSenderIds.add(bid.getSenderId());
            affectedBidIds.add(bid.getId());
            returnedBidIds.add(bid.getId());
            String methodName = bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE";
            bidPaymentMethods.put(bid.getId(), methodName);
            if (bid.getCommissionChargedVia() != null) {
                bidCommissionChargedVia.put(bid.getId(), bid.getCommissionChargedVia().name());
            }
        }

        // Generate rematch suggestions for each affected sender's cancellation (one
        // RematchService call per bid, capacity-filtered per sender — fix du bug qui ne
        // générait des suggestions que pour le 1er expéditeur affecté). Un colis à restituer en
        // reçoit aussi (décision du propriétaire) : l'expéditeur pourra le renvoyer une fois
        // récupéré. Seule exception, une ligne HANDOVER déjà tranchée conservée plus haut :
        // elle porte un autre motif (no-show) et n'ouvre pas droit au rematch.
        Map<UUID, RematchService.RematchInfo> rematchBySender =
                rematchService.generateForCancellations(announcement, rematchBids, rematchCancellations);

        // Publish event for notifications (Epic 8) and payment refunds (Story 6.7) — après
        // la génération des suggestions rematch. rematchInfo permet à NotificationDispatcher
        // de rendre la notification TRIP_CANCELLED conditionnelle (deep link si suggestions).
        Map<UUID, TripCancelledEvent.RematchBySenderInfo> rematchInfo = new HashMap<>();
        rematchBySender.forEach((senderId, info) -> rematchInfo.put(senderId,
                new TripCancelledEvent.RematchBySenderInfo(info.cancellationId(), info.suggestionCount())));

        eventPublisher.publishEvent(new TripCancelledEvent(
                announcement.getId(), announcement.getTravelerId(), affectedSenderIds, reason,
                affectedBidIds, bidPaymentMethods, bidCommissionChargedVia, rematchInfo,
                java.util.Set.copyOf(returnedBidIds)));

        return new TripCancellationOutcome(cancellations, returnedBidIds);
    }

    @Transactional(readOnly = true)
    public List<RematchSuggestionDto> getRematchSuggestions(UUID cancellationId, String firebaseUid) {
        CancellationEntity cancellation = cancellationRepository.findById(cancellationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "cancellation-not-found",
                        "problem.not-found.cancellation"));

        UserEntity caller = userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized",
                        "problem.auth.user-not-found"));

        BidEntity bid = bidRepository.findById(cancellation.getBidId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.not-found.announcement"));

        boolean isParticipant = caller.getId().equals(bid.getSenderId())
                || caller.getId().equals(announcement.getTravelerId())
                || caller.getId().equals(cancellation.getCancelledBy());
        if (!isParticipant) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "not-participant",
                    "problem.forbidden.not-participant");
        }

        return buildRematchSuggestionDtos(cancellationId);
    }

    /** Mappe les {@link RematchSuggestionEntity} persistées d'une cancellation vers leurs DTOs
     *  (résolution de l'annonce alternative associée + infos voyageur). Réutilisé par
     *  {@code cancelTrip} (suggestions du 1er expéditeur affecté) et
     *  {@code getRematchSuggestions} (consultation par n'importe quel expéditeur affecté via
     *  son propre cancellationId). Annonces alternatives ET voyageurs sont chacun batch-chargés
     *  (un seul {@code findAllById} par type) — pas de {@code findById} par suggestion. */
    private List<RematchSuggestionDto> buildRematchSuggestionDtos(UUID cancellationId) {
        List<RematchSuggestionEntity> suggestionEntities =
                rematchSuggestionRepository.findByCancellationId(cancellationId);
        if (suggestionEntities.isEmpty()) {
            return List.of();
        }

        List<UUID> announcementIds = suggestionEntities.stream()
                .map(RematchSuggestionEntity::getAnnouncementId)
                .distinct()
                .toList();
        Map<UUID, AnnouncementEntity> announcementsById = announcementRepository.findAllById(announcementIds)
                .stream()
                .collect(java.util.stream.Collectors.toMap(AnnouncementEntity::getId, a -> a));

        List<UUID> travelerIds = announcementsById.values().stream()
                .map(AnnouncementEntity::getTravelerId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, UserEntity> travelersById = travelerIds.isEmpty()
                ? Map.of()
                : userRepository.findAllById(travelerIds).stream()
                        .collect(java.util.stream.Collectors.toMap(UserEntity::getId, u -> u));

        return suggestionEntities.stream()
                .map(s -> {
                    AnnouncementEntity a = announcementsById.get(s.getAnnouncementId());
                    if (a == null) return null;
                    UserEntity traveler = a.getTravelerId() != null
                            ? travelersById.get(a.getTravelerId())
                            : null;
                    String travelerFirstName = traveler != null ? traveler.getFirstName() : null;
                    java.math.BigDecimal travelerRating = traveler != null ? traveler.getAverageRating() : null;
                    Integer travelerRatingCount = traveler != null ? traveler.getRatingCount() : null;
                    String travelerAvatarUrl = traveler != null
                            ? storageService.avatarUrl(traveler.getAvatarUrl())
                            : null;
                    return new RematchSuggestionDto(s.getId(), a.getId(),
                            a.getDepartureCity(), a.getArrivalCity(),
                            a.getDepartureDate(), a.getAvailableKg(), a.getPricePerKg(),
                            travelerFirstName, travelerRating, travelerRatingCount,
                            travelerAvatarUrl);
                })
                .filter(s -> s != null)
                .toList();
    }

    @Transactional
    public CancellationEntity reportSenderNoShow(UUID bidId, UUID travelerId) {
        // Verrou du colis avant de lire son statut, le même que le scan de remise
        // (TrackingService.recordScan) : la déclaration et le DEPART se sérialisent. Sinon la
        // déclaration lisait ACCEPTED pendant que le scan, qui consulte SenderNoShowHandoverGate,
        // passait le colis HANDED_OVER, et une déclaration ouverte restait sur un colis parti.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        // Seul le voyageur du trajet peut déclarer l'expéditeur absent : le rôle TRAVELER est
        // attribué à tout compte, il ne prouve pas la participation au bid.
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.not-found.announcement"));
        if (!travelerId.equals(announcement.getTravelerId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-traveler-of-bid");
        }
        // Refus métier en 4xx localisés : ces IllegalStateException répondaient 500 (recette du 01/12).
        requireNoShowReportable(bid);
        if (cancellationRepository.existsByBidIdAndNoShowStatusIn(bidId,
                List.of(CancellationStatus.PENDING_CONFIRMATION, CancellationStatus.CONFIRMED))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "noshow-already-reported",
                    "problem.noshow-already-reported");
        }
        // Une ligne HANDOVER déjà tranchée (contestée, rejetée par l'admin, litige résolu)
        // violerait UNIQUE(bid_id, scope) : 409 lisible plutôt qu'une erreur SQL en 500.
        if (cancellationRepository.findByBidId(bidId).isPresent()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "noshow-already-reported",
                    "problem.noshow-already-reported");
        }
        int contestationHours = commissionProperties.noShowContestationHours();
        CancellationEntity c = new CancellationEntity();
        c.setBidId(bidId);
        c.setCancelledBy(travelerId);
        c.setReason(CancellationReason.SENDER_NO_SHOW.name());
        c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
        c.setContestationDeadline(OffsetDateTime.now().plusHours(contestationHours));
        CancellationEntity saved = cancellationRepository.save(c);
        auditService.log("BID", bidId, "SENDER_NO_SHOW_REPORTED", travelerId,
                Map.of("bidId", bidId.toString(), "cancellationId", String.valueOf(saved.getId())));
        // L'expéditeur est prévenu après commit (NoShowNotificationListener) : sans cela, il
        // découvrait la déclaration une fois le délai de contestation écoulé.
        eventPublisher.publishEvent(new SenderNoShowReportedEvent(
                bidId, c.getId(), bid.getSenderId(), travelerId, contestationHours));
        return saved;
    }

    /**
     * La date limite de remise du colis est-elle passée ? {@code handoverDeadline} est stockée
     * en UTC (copiée du trajet) et comparée en UTC, comme dans {@code NoShowScheduler}
     * ({@link HandoverDeadlineRules#deadlineInstant}). La lire comme une heure murale du fuseau
     * du trajet ouvrait le signalement deux heures trop tôt à Paris en été
     * (YADONY-FLUTTER-PROD-1R) : le fuseau du trajet n'entre plus dans le calcul.
     */
    static boolean handoverDeadlinePassed(BidEntity bid) {
        LocalDateTime deadline = bid.getHandoverDeadline();
        if (deadline == null) {
            return false;
        }
        return !Instant.now().isBefore(HandoverDeadlineRules.deadlineInstant(deadline));
    }

    /**
     * Absence à la remise signalable (par le voyageur ou l'expéditeur) : jamais un colis achat en ligne (409
     * {@code shopping-noshow-not-applicable}), colis {@code ACCEPTED} (422
     * {@code bid-not-accepted}) et date limite de remise passée (422 {@code noshow-too-early}). Ces deux refus
     * répondaient 500 ({@code IllegalStateException}).
     */
    private static void requireNoShowReportable(BidEntity bid) {
        // Colis achat en ligne : personne ne remet rien à une heure fixée, le marchand livre l'achat chez le voyageur.
        // Un achat pas encore arrivé n'est la faute de personne (il est reporté au départ du trajet) : ni l'expéditeur
        // ni le voyageur ne peut être déclaré absent (frais, réputation). Refusé avant toute écriture.
        if (bid.getParcelKind() == ParcelKind.SHOPPING) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-noshow-not-applicable",
                    "problem.shopping-noshow-not-applicable");
        }
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-accepted",
                    "problem.noshow-bid-not-accepted");
        }
        if (!handoverDeadlinePassed(bid)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "noshow-too-early",
                    "problem.noshow-too-early");
        }
    }

    /**
     * L'expéditeur signale un voyageur absent (no-show manuel). Vérifie l'ownership, le statut
     * ACCEPTED et que la date limite de dépôt est passée, puis publie
     * {@link TravelerNoShowReportedEvent} — écouté côté matching/ par {@code NoShowService}.
     */
    @Transactional
    public void reportTravelerNoShow(UUID bidId, UUID senderId) {
        // Même verrou que reportSenderNoShow : les deux signalements opposés se sérialisent.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-sender-of-bid");
        }
        requireNoShowReportable(bid);
        // Le voyageur a déjà déclaré l'expéditeur absent : la contestation (contest-noshow) est la seule réponse. Sans ce
        // refus, l'expéditeur mis en cause se faisait rembourser en accusant l'autre (même exclusion que le passage
        // automatique, BidRepository.findNoShowBids). Une déclaration rejetée (RESOLVED) ne bloque plus.
        if (cancellationRepository.existsByBidIdAndNoShowStatusIn(bidId, List.of(
                CancellationStatus.PENDING_CONFIRMATION, CancellationStatus.CONTESTED, CancellationStatus.CONFIRMED))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "noshow-already-reported",
                    "problem.noshow-already-reported");
        }
        auditService.log("BID", bidId, "TRAVELER_NO_SHOW_REPORTED", senderId,
                Map.of("bidId", bidId.toString()));
        eventPublisher.publishEvent(new TravelerNoShowReportedEvent(bidId, senderId));
    }

    /**
     * Le voyageur signale que le destinataire ne s'est pas présenté à la remise (arrivée).
     * Procédure encadrée (FLUTTER-E2) : arrivée déclarée, délai d'attente écoulé, preuve de
     * contact et confirmation du voyageur ({@link DeliveryNoShowProcedureService}). Le
     * signalement ouvre une garde du colis de {@code holdDays} jours.
     */
    @Transactional
    public CancellationEntity reportDeliveryNoShow(UUID bidId, UUID travelerId, boolean contactConfirmed) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        AnnouncementEntity announcement = assertDeliveryReportable(bid);
        if (!announcement.getTravelerId().equals(travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-traveler-of-bid");
        }

        DeliveryNoShowProcedureService.ReportPreconditions procedure =
                deliveryNoShowProcedure.checkReportPreconditions(bid, travelerId, contactConfirmed);

        CancellationEntity c = new CancellationEntity();
        c.setBidId(bidId);
        c.setCancelledBy(travelerId);
        c.setReason(DeliveryNoShowTypes.REASON_RECIPIENT_NO_SHOW);
        c.setScope(CancellationScope.DELIVERY);
        c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
        c.setContestationDeadline(
                OffsetDateTime.now().plusHours(commissionProperties.noShowContestationHours()));
        c.setContactProof(procedure.contactProof());
        c.setContactConfirmedAt(procedure.confirmedAt());
        c.setHoldUntil(procedure.holdUntil());
        CancellationEntity saved = cancellationRepository.save(c);

        auditService.log("BID", bidId, "DELIVERY_NOSHOW_REPORTED_BY_TRAVELER", travelerId,
                Map.of("bidId", bidId.toString(),
                        "contactProof", procedure.contactProof(),
                        "holdUntil", procedure.holdUntil().toString()));
        eventPublisher.publishEvent(new DeliveryNoShowReportedEvent(
                bidId, bid.getSenderId(), travelerId, true));

        return saved;
    }

    /** L'expéditeur signale que le voyageur ne livre pas / est injoignable à l'arrivée. */
    @Transactional
    public CancellationEntity reportTravelerDeliveryNoShow(UUID bidId, UUID senderId) {
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-sender-of-bid");
        }
        AnnouncementEntity announcement = assertDeliveryReportable(bid);

        CancellationEntity c = new CancellationEntity();
        c.setBidId(bidId);
        c.setCancelledBy(senderId);
        c.setReason(DeliveryNoShowTypes.REASON_TRAVELER_DELIVERY_NO_SHOW);
        c.setScope(CancellationScope.DELIVERY);
        c.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
        c.setContestationDeadline(
                OffsetDateTime.now().plusHours(commissionProperties.noShowContestationHours()));
        CancellationEntity saved = cancellationRepository.save(c);

        auditService.log("BID", bidId, "DELIVERY_NOSHOW_REPORTED_BY_SENDER", senderId,
                Map.of("bidId", bidId.toString()));
        eventPublisher.publishEvent(new DeliveryNoShowReportedEvent(
                bidId, senderId, announcement.getTravelerId(), false));

        return saved;
    }

    /** Garde commune aux deux signalements de livraison : bid récupéré (HANDED_OVER,
     *  IN_TRANSIT ou ARRIVED), trajet déjà parti, aucun signalement DELIVERY déjà en cours ou contesté sur ce bid.
     *  Retourne l'annonce chargée pour éviter un second fetch chez l'appelant (D8 :
     *  sert notamment à vérifier que l'appelant est bien le voyageur assigné).
     *
     *  <p>ARRIVED est indispensable : les signalements d'absence à la livraison ne se
     *  déclenchent qu'à destination, donc sur un bid que le voyageur a justement
     *  marqué comme arrivé. Le restreindre à IN_TRANSIT bloquerait tous les
     *  signalements réels. HANDED_OVER aussi : le scan TRANSIT est facultatif, un colis
     *  récupéré puis jamais marqué arrivé doit rester signalable une fois le trajet parti
     *  (l'annulation lui est alors fermée par CancellationGuard). */
    private AnnouncementEntity assertDeliveryReportable(BidEntity bid) {
        if (bid.getStatus() != BidStatus.HANDED_OVER
                && bid.getStatus() != BidStatus.IN_TRANSIT
                && bid.getStatus() != BidStatus.ARRIVED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "bid-not-in-transit",
                    "problem.bid-not-in-transit");
        }
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.not-found.announcement"));
        if (announcement.getDepartureDate() == null
                || !announcement.getDepartureDate().isBefore(LocalDate.now().plusDays(1))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "trip-not-departed",
                    "problem.trip-not-departed");
        }
        if (cancellationRepository.existsByBidIdAndScopeAndNoShowStatusIn(bid.getId(), CancellationScope.DELIVERY,
                List.of(CancellationStatus.PENDING_CONFIRMATION, CancellationStatus.CONTESTED))) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "delivery-noshow-in-progress",
                    "problem.delivery-noshow-in-progress");
        }
        // Signalement DELIVERY déjà tranché (confirmé, rejeté, résolu) : UNIQUE(bid_id, scope)
        // interdit une seconde ligne, 409 lisible plutôt qu'une erreur SQL en 500.
        if (cancellationRepository.findByBidIdAndScope(bid.getId(), CancellationScope.DELIVERY).isPresent()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "delivery-noshow-already-decided",
                    "problem.delivery-noshow-already-decided");
        }
        return announcement;
    }

    /** La partie adverse à celle qui a signalé conteste, avant la deadline.
     *  `reason` du signalement détermine le type de litige ouvert :
     *  RECIPIENT_NO_SHOW → contesté par le sender → RECIPIENT_NO_SHOW_CONTESTED ;
     *  TRAVELER_DELIVERY_NO_SHOW → contesté par le traveler → TRAVELER_DELIVERY_NO_SHOW_CONTESTED. */
    @Transactional
    public void contestDeliveryNoShow(UUID bidId, UUID callerId) {
        CancellationEntity c = cancellationRepository.findByBidIdAndScope(bidId, CancellationScope.DELIVERY)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "cancellation-not-found",
                        "problem.not-found.delivery-noshow-bid"));
        if (c.getContestationDeadline() == null
                || OffsetDateTime.now().isAfter(c.getContestationDeadline())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "contestation-deadline-passed",
                    "problem.contestation-deadline-passed");
        }

        BidEntity bid = bidRepository.findById(bidId).orElseThrow();
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElseThrow();

        boolean isRecipientNoShow = DeliveryNoShowTypes.isRecipientNoShow(c.getReason());
        if (isRecipientNoShow) {
            if (!bid.getSenderId().equals(callerId)) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.not-sender-of-bid");
            }
        } else {
            if (!announcement.getTravelerId().equals(callerId)) {
                throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.not-traveler-of-bid");
            }
        }

        c.setNoShowStatus(CancellationStatus.CONTESTED);
        cancellationRepository.save(c);

        String disputeType = DeliveryNoShowTypes.contestedDisputeType(c.getReason());

        eventPublisher.publishEvent(new DisputeOpenedEvent(
                bidId, bid.getSenderId(), announcement.getTravelerId(), disputeType));
        auditService.log("CANCELLATION", c.getId(), "DELIVERY_NOSHOW_CONTESTED", callerId,
                Map.of("bidId", bidId.toString(), "type", disputeType));
    }

    /**
     * Annulation après remise du colis (HANDED_OVER) par l'expéditeur OU le voyageur.
     * Verrou D3, restauration du kilo, remboursement (via per-bid
     * {@link TripCancelledEvent}), génération du code de retour (D7), suggestions de trajets
     * du même corridor pour renvoyer le colis une fois récupéré. L'expéditeur qui annule doit une
     * retenue selon le barème ({@link SenderCancellationFeeRecorder}) ; le voyageur, jamais.
     */
    @Transactional
    public void cancelAfterHandover(String firebaseUid, UUID bidId) {
        UserEntity caller = findUserByFirebaseUid(firebaseUid);
        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElse(null);

        boolean isSender = bid.getSenderId().equals(caller.getId());
        boolean isTraveler = announcement != null
                && announcement.getTravelerId() != null
                && announcement.getTravelerId().equals(caller.getId());
        if (!isSender && !isTraveler) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-party-of-bid");
        }

        if (bid.getStatus() != BidStatus.HANDED_OVER) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-status",
                    "problem.invalid-status.after-handover");
        }

        // Achat en ligne remis par sa réception conforme : l'expéditeur n'annule plus (409), il passe par « Signaler un
        // problème » ; le voyageur garde l'annulation après remise. Avant toute écriture.
        CancellationGuard.assertSenderMayCancelShopping(bid, isSender && !isTraveler, shoppingGate);
        CancellationGuard.assertCancellable(bid, announcement);
        // Colis payé au dépôt dont le transporteur a déjà reçu l'argent : aucun remboursement automatique (409
        // deposit-paid-no-refund), le support ouvre un litige.
        CancellationGuard.assertNoRefundAfterDepositPayout(bid, depositPayouts);

        // UNIQUE(bid_id, scope) : une seule ligne HANDOVER par colis. Une déclaration « expéditeur
        // absent » levée (RESOLVED, par le scan de remise ou par l'équipe) n'est plus une
        // annulation : sa ligne est réutilisée, l'historique de la déclaration reste dans audit_log.
        // Toute autre ligne (annulation, absence ouverte ou confirmée) reste un conflit.
        CancellationEntity liftedSenderNoShow = cancellationRepository.findByBidId(bidId)
                .map(existing -> {
                    if (CancellationReason.SENDER_NO_SHOW.name().equals(existing.getReason())
                            && existing.getNoShowStatus() == CancellationStatus.RESOLVED) {
                        return existing;
                    }
                    throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-cancelled",
                            "problem.already-cancelled.bid");
                })
                .orElse(null);

        CancellationActor actor = isSender ? CancellationActor.SENDER : CancellationActor.TRAVELER;
        CancellationReason reason = isSender
                ? CancellationReason.SENDER_CANCEL_AFTER_HANDOVER
                : CancellationReason.TRAVELER_CANCEL_AFTER_HANDOVER;

        // Rendre la place au voyageur (kilos sauf KG_FREE, volume d'un bateau au m³) + rouvrir l'annonce si
        // FULL : règle unique TripCapacity (un colis sans poids ni volume ne rouvre rien, il n'a rien pris).
        if (announcement != null) {
            TripCapacity.release(announcement, bid);
            announcementRepository.save(announcement);
        }

        // Code de retour : détenu par l'expéditeur, saisi par le voyageur (tranche C).
        ParcelReturn.open(bid, LocalDateTime.now());
        bidRepository.save(bid);

        CancellationEntity c = liftedSenderNoShow != null ? liftedSenderNoShow : new CancellationEntity();
        String previousReason = c.getReason();
        CancellationStatus previousStatus = liftedSenderNoShow != null ? c.getNoShowStatus() : null;
        c.setBidId(bidId);
        c.setCancelledBy(caller.getId());
        c.setReason(reason.name());
        c.setNoShowStatus(CancellationStatus.CONFIRMED);
        c.setContestationDeadline(null);
        c.setAdminDecision(null);
        c.setDecidedByAdminId(null);
        c.setDecidedAt(null);
        c.setDecisionReason(null);
        if (liftedSenderNoShow != null) {
            // Mêmes valeurs de départ qu'une ligne neuve pour les suivis de remboursement et de rematch.
            c.setRefundStatus("PENDING");
            c.setRematchStatus("NONE");
        }
        c = cancellationRepository.save(c);
        if (liftedSenderNoShow != null) {
            auditService.log("CANCELLATION", c.getId(), "SENDER_NO_SHOW_ROW_REUSED_AFTER_HANDOVER",
                    caller.getId(), Map.of("bidId", bidId.toString(), "previousReason", previousReason,
                            "previousStatus", previousStatus.name(), "newReason", reason.name()));
        }

        // Réputation (D8 : l'annulation après remise est immédiatement CONFIRMED).
        // Voyageur → compteur d'annulations existant ; expéditeur → compteur d'incidents
        // de remise dédié (distinct du no-show voyageur).
        if (actor == CancellationActor.TRAVELER) {
            caller.setCancellationCount(caller.getCancellationCount() + 1);
        } else {
            caller.setSenderHandoverIncidentCount(caller.getSenderHandoverIncidentCount() + 1);
        }
        userRepository.save(caller);

        auditService.log("BID", bidId, "BID_CANCELLED_AFTER_HANDOVER", caller.getId(),
                Map.of("actor", actor.name(),
                       "paymentMethod",
                       bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE"));
        auditService.log("BID", bidId, "RETURN_CODE_GENERATED", caller.getId(),
                Map.of("returnDeadline", String.valueOf(bid.getReturnDeadline())));

        // L'expéditeur annule après la remise : retenue due (carte ou mobile money, selon le barème),
        // écrite dans cette transaction pour que le remboursement AFTER_COMMIT la trouve. Le voyageur
        // qui annule ne paie jamais (Yadony absorbe).
        if (actor == CancellationActor.SENDER) {
            feeRecorder.record(bidId, CancellationFeeReason.SENDER_CANCEL_AFTER_HANDOVER);
        }

        // Remboursement réutilisant la matrice de TripCancelledEvent (per-bid).
        Map<UUID, String> bidPaymentMethods = new HashMap<>();
        Map<UUID, String> bidCommissionChargedVia = new HashMap<>();
        bidPaymentMethods.put(bidId,
                bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE");
        if (bid.getCommissionChargedVia() != null) {
            bidCommissionChargedVia.put(bidId, bid.getCommissionChargedVia().name());
        }
        // Trajets du même corridor à proposer à l'expéditeur pour renvoyer son colis une fois
        // récupéré (décision du propriétaire), quel que soit celui qui annule.
        Map<UUID, TripCancelledEvent.RematchBySenderInfo> rematchInfo = new HashMap<>();
        if (announcement != null) {
            rematchService.generateForCancellations(announcement, List.of(bid), List.of(c))
                    .forEach((senderId, info) -> rematchInfo.put(senderId,
                            new TripCancelledEvent.RematchBySenderInfo(info.cancellationId(), info.suggestionCount())));
        }

        // Colis à restituer : l'expéditeur reçoit PARCEL_RETURN_REQUIRED vers son colis
        // (code de retour, et les trajets proposés s'il y en a), jamais le « trajet annulé »
        // générique en plus (FLUTTER-FK, FLUTTER-F7).
        eventPublisher.publishEvent(new TripCancelledEvent(
                bid.getAnnouncementId(),
                announcement != null ? announcement.getTravelerId() : null,
                List.of(bid.getSenderId()), reason.name(),
                List.of(bidId), bidPaymentMethods, bidCommissionChargedVia, rematchInfo,
                java.util.Set.of(bidId)));

        // L'expéditeur annule : le voyageur, qui a le colis en main, doit le rendre avant le
        // délai et saisir le code que l'expéditeur lui donnera (PR #447). Quand c'est le
        // voyageur qui annule, l'expéditeur est prévenu par PARCEL_RETURN_REQUIRED ci-dessus.
        if (actor == CancellationActor.SENDER && announcement != null
                && announcement.getTravelerId() != null) {
            eventPublisher.publishEvent(new ParcelReturnToSenderRequestedEvent(
                    bidId, announcement.getTravelerId(), bid.getSenderId(),
                    bid.getReturnDeadline().toLocalDate()));
        }
    }

    /**
     * Le voyageur saisit le code de retour (détenu par l'expéditeur) pour confirmer
     * la restitution physique du colis (D7). Réutilise la plomberie du confirmationCode
     * en sens inverse (expiry / tentatives / égalité). Publie {@link ParcelReturnedEvent}.
     *
     * <p>Un code faux enregistre l'essai avant de lever l'erreur : sans noRollbackFor,
     * l'exception annulait la transaction, incrément compris, la limite de
     * trois essais ne s'appliquait jamais et le code à 6 chiffres
     * se devinait (colis marqué rendu sans restitution). Même parade que
     * {@code TrackingService.confirmDelivery}. Pas d'incrément en REQUIRES_NEW : la ligne du
     * bid est verrouillée par cette transaction, une seconde s'y bloquerait.
     */
    @Transactional(noRollbackFor = YadonyBusinessException.class)
    public ReturnCodeResponse confirmReturn(String firebaseUid, UUID bidId, String code) {
        UserEntity caller = findUserByFirebaseUid(firebaseUid);
        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found",
                        "problem.not-found.announcement"));

        if (announcement.getTravelerId() == null
                || !announcement.getTravelerId().equals(caller.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.return-traveler-only");
        }
        if (bid.getReturnCode() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-not-generated",
                    "problem.code-not-generated");
        }
        if (bid.getReturnedAt() != null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-returned",
                    "problem.already-returned");
        }
        if (bid.getReturnCodeExpiry() != null
                && LocalDateTime.now().isAfter(bid.getReturnCodeExpiry())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-expired",
                    "problem.code-expired");
        }
        if (bid.getReturnCodeAttempts() >= MAX_RETURN_CODE_ATTEMPTS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "too-many-attempts",
                    "problem.too-many-attempts");
        }
        if (!bid.getReturnCode().equals(code)) {
            bid.setReturnCodeAttempts(bid.getReturnCodeAttempts() + 1);
            bidRepository.save(bid);
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "code-incorrect",
                    "problem.code-incorrect");
        }

        bid.setReturnedAt(LocalDateTime.now());
        bid.setReturnCode(null);
        bid.setReturnCodeExpiry(null);
        bid.setReturnCodeAttempts(0);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "PARCEL_RETURNED", caller.getId(),
                Map.of("bidId", bidId.toString()));
        eventPublisher.publishEvent(
                new ParcelReturnedEvent(bidId, announcement.getTravelerId(), bid.getSenderId()));

        return new ReturnCodeResponse(null, bid.getReturnDeadline(), bid.getReturnedAt());
    }

    /** L'expéditeur consulte son code de retour (à communiquer au voyageur) + l'état du retour. */
    @Transactional(readOnly = true)
    public ReturnCodeResponse getReturnCode(String firebaseUid, UUID bidId) {
        UserEntity caller = findUserByFirebaseUid(firebaseUid);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        if (!bid.getSenderId().equals(caller.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.return-code-sender-only");
        }
        return new ReturnCodeResponse(bid.getReturnCode(), bid.getReturnDeadline(), bid.getReturnedAt());
    }

    /**
     * Sous le verrou du colis (pris par {@link #confirmSenderNoShow}, avant toute lecture : déclaration et colis sont
     * donc lus frais, sans course avec le scan de remise qui peut lever la déclaration).
     *
     * <p>Colis déjà remis ({@link BidStatus#SENDER_SHOWED_UP}) : une absence confirmée rembourserait
     * le séquestre et pénaliserait l'expéditeur d'un colis qui voyage. La déclaration est close en
     * RESOLVED sans {@link CancellationConfirmedEvent} ({@link SenderNoShowClosing}) ; reste des
     * déclarations ouvertes avant la porte de remise.
     *
     * @param actorId auteur de la confirmation : l'expéditeur
     * @return l'annulation confirmée, vide si le colis avait déjà été remis (déclaration close)
     * @throws YadonyBusinessException 409 {@code noshow-already-decided} si la déclaration n'attend
     *         plus la réponse de l'expéditeur
     */
    private Optional<CancellationEntity> applySenderNoShowConfirmation(UUID bidId, UUID actorId) {
        CancellationEntity c = cancellationRepository.findByBidId(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "cancellation-not-found",
                        "problem.not-found.pending-cancellation"));
        // Déclaration déjà levée (par le scan de remise ou l'équipe), contestée ou confirmée : 409,
        // comme la contestation. Un 200 sans effet faisait afficher « absence confirmée » par l'app.
        if (c.getNoShowStatus() != CancellationStatus.PENDING_CONFIRMATION) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "noshow-already-decided",
                    "problem.noshow-already-decided");
        }

        Optional<BidEntity> bid = bidRepository.findById(bidId);
        if (bid.isPresent() && BidStatus.SENDER_SHOWED_UP.contains(bid.get().getStatus())) {
            new SenderNoShowClosing(cancellationRepository, auditService)
                    .closeBecauseParcelHandedOver(c, bid.get().getStatus(), actorId);
            return Optional.empty();
        }

        c.setNoShowStatus(CancellationStatus.CONFIRMED);
        cancellationRepository.save(c);
        eventPublisher.publishEvent(
                new CancellationConfirmedEvent(bidId, c.getId(), CancellationReason.SENDER_NO_SHOW));
        return Optional.of(c);
    }

    /**
     * Variante côté expéditeur : il confirme lui-même son absence (le bid sera
     * annulé, pas de débit). Vérifie qu'il est bien l'expéditeur du bid avant de
     * réutiliser la logique de confirmation. Verrou du colis d'abord, comme le scan de remise.
     */
    @Transactional
    public void confirmSenderNoShow(UUID bidId, UUID senderId) {
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-sender-of-bid");
        }
        applySenderNoShowConfirmation(bidId, senderId);
    }

    /**
     * L'expéditeur conteste la déclaration d'absence : un litige s'ouvre, l'équipe tranche. Sous le
     * verrou du colis (le scan de remise peut lever la même déclaration au même instant), et
     * seulement si elle attend encore sa réponse : une déclaration déjà levée, contestée ou
     * confirmée répond 409 {@code noshow-already-decided}, comme l'arbitrage admin. Sans cette
     * garde, contester une déclaration levée par le scan la rouvrait (CONTESTED) sur un colis remis.
     */
    @Transactional
    public void contestSenderNoShow(UUID bidId, UUID senderId) {
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found",
                        "problem.not-found.bid"));
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                    "problem.forbidden.not-sender-of-bid");
        }

        CancellationEntity c = cancellationRepository.findByBidId(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "cancellation-not-found",
                        "problem.not-found.noshow-bid"));
        if (c.getNoShowStatus() != CancellationStatus.PENDING_CONFIRMATION) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "noshow-already-decided",
                    "problem.noshow-already-decided");
        }
        if (c.getContestationDeadline() == null
                || OffsetDateTime.now().isAfter(c.getContestationDeadline())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "noshow-contestation-closed",
                    "problem.noshow-contestation-closed");
        }
        c.setNoShowStatus(CancellationStatus.CONTESTED);
        cancellationRepository.save(c);

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElseThrow();
        eventPublisher.publishEvent(new DisputeOpenedEvent(
                bidId, bid.getSenderId(), announcement.getTravelerId()));
        auditService.log("CANCELLATION", c.getId(), "SENDER_NO_SHOW_CONTESTED", senderId,
                Map.of("bidId", bidId.toString()));
    }

    private UserEntity findUserByFirebaseUid(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found",
                        "problem.not-found.user"));
    }
}
