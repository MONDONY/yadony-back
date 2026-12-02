package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.dto.AdminDisputeDetailResponse;
import com.yadony.api.admin.dto.AdminDisputeListItemResponse;
import com.yadony.api.admin.dto.AdminGuaranteeFundRequest;
import com.yadony.api.admin.dto.AdminParcelDecisionRequest;
import com.yadony.api.admin.dto.AdminResolveDisputeRequest;
import com.yadony.api.admin.events.AdminParcelDecisionEvent;
import com.yadony.api.cancellation.AdminBidCancelReason;
import com.yadony.api.cancellation.AdminBidCancellationService;
import com.yadony.api.cancellation.dto.AdminBidCancelRequest;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationScope;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.MatchingTextUtil;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import com.yadony.api.auth.UserEntity;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@RestController
@PreAuthorize("hasRole('ADMIN')")
public class AdminDisputesController {

    private final DisputeRepository disputeRepo;
    private final CancellationRepository cancellationRepo;
    private final AuditService auditService;
    private final UserRepository userRepo;
    private final ApplicationEventPublisher eventPublisher;
    private final BidRepository bidRepo;
    private final PaymentRepository paymentRepo;
    private final com.yadony.api.payments.split.PaymentSplitService splitService;
    private final org.springframework.transaction.support.TransactionTemplate decisionTransaction;
    private final AdminBidCancellationService bidCancellation;
    private final com.yadony.api.tracking.declaration.HandoverDeclarationRepository declarationRepo;

    public AdminDisputesController(DisputeRepository disputeRepo,
                                   CancellationRepository cancellationRepo,
                                   AuditService auditService,
                                   UserRepository userRepo,
                                   ApplicationEventPublisher eventPublisher,
                                   BidRepository bidRepo,
                                   PaymentRepository paymentRepo,
                                   com.yadony.api.payments.split.PaymentSplitService splitService,
                                   org.springframework.transaction.PlatformTransactionManager transactionManager,
                                   AdminBidCancellationService bidCancellation,
                                   com.yadony.api.tracking.declaration.HandoverDeclarationRepository declarationRepo) {
        this.disputeRepo = disputeRepo;
        this.cancellationRepo = cancellationRepo;
        this.auditService = auditService;
        this.userRepo = userRepo;
        this.eventPublisher = eventPublisher;
        this.bidRepo = bidRepo;
        this.paymentRepo = paymentRepo;
        this.splitService = splitService;
        this.decisionTransaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        this.bidCancellation = bidCancellation;
        this.declarationRepo = declarationRepo;
    }

    // -------------------------------------------------------------------------
    // Disputes
    // -------------------------------------------------------------------------

    @PreAuthorize("hasAuthority('DISPUTE_VIEW')")
    @GetMapping("/admin/disputes")
    public ResponseEntity<Page<AdminDisputeListItemResponse>> listDisputes(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        Page<DisputeEntity> disputes = disputeRepo
                .findAdminFiltered(status, PageRequest.of(page, size, Sort.by("createdAt").descending()));

        Set<UUID> userIds = new HashSet<>();
        for (DisputeEntity d : disputes.getContent()) {
            if (d.getSenderId() != null) userIds.add(d.getSenderId());
            if (d.getTravelerId() != null) userIds.add(d.getTravelerId());
        }
        Map<UUID, UserEntity> usersById = userRepo.findAllById(userIds).stream()
                .filter(u -> u.getId() != null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));

        Map<UUID, BidMoney> money = moneyOfBids(disputes.getContent().stream().map(DisputeEntity::getBidId).toList());
        Page<AdminDisputeListItemResponse> result = disputes.map(d -> toDisputeListItem(d, usersById, money.get(d.getBidId())));
        return ResponseEntity.ok(result);
    }

    @PreAuthorize("hasAuthority('DISPUTE_VIEW')")
    @GetMapping("/admin/disputes/{id}")
    public ResponseEntity<AdminDisputeDetailResponse> getDispute(@PathVariable UUID id) {
        DisputeEntity entity = findDisputeOrThrow(id);
        Set<UUID> ids = new HashSet<>();
        if (entity.getSenderId() != null) ids.add(entity.getSenderId());
        if (entity.getTravelerId() != null) ids.add(entity.getTravelerId());
        Map<UUID, UserEntity> usersById = userRepo.findAllById(ids).stream()
                .filter(u -> u.getId() != null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        return ResponseEntity.ok(toDisputeDetail(entity, usersById));
    }

    /**
     * Résout un litige. Avec {@code senderRefundAmount} + {@code travelerPayoutAmount}
     * (FLUTTER-E2), le séquestre du colis est en plus partagé : la décision, le claim du
     * paiement et la ligne de partage sont commités ensemble, puis les étapes Stripe s'exécutent.
     * Un échec Stripe n'annule pas la décision : la réponse porte {@code split.status} et
     * {@code split.lastError}, et {@code POST /admin/disputes/{id}/split/retry} reprend.
     * Partager déplace de l'argent dans les deux sens : il faut aussi PAYMENT_RELEASE et
     * PAYMENT_REFUND.
     */
    @PreAuthorize("hasAuthority('DISPUTE_RESOLVE')")
    @PostMapping("/admin/disputes/{id}/resolve")
    public ResponseEntity<AdminDisputeDetailResponse> resolveDispute(
            @PathVariable UUID id,
            @RequestBody AdminResolveDisputeRequest request,
            Authentication authentication) {

        UUID adminId = AdminPrincipal.requireAdminId(authentication);
        if (request.hasSplit()) {
            requireMoneyAuthorities(authentication);
        }
        DisputeEntity entity = decisionTransaction.execute(status -> {
            DisputeEntity d = lockDisputeOrThrow(id);
            requireOpen(d);
            com.yadony.api.payments.split.PaymentSplitService.SplitPlan plan = request.hasSplit()
                    ? splitService.plan(d.getBidId(), request.senderRefundAmount(), request.travelerPayoutAmount())
                    : null;
            if (plan != null) {
                d.setSenderRefundAmount(plan.senderRefund());
                d.setTravelerPayoutAmount(plan.travelerPayout());
                d.setSplitCurrency(plan.currency());
            }
            markResolved(d, request.resolution(), request.note());
            if (plan != null) {
                splitService.claim(plan, d.getId(), adminId);
            }

            Map<String, Object> payload = new java.util.HashMap<>();
            payload.put("resolution", Objects.toString(request.resolution(), ""));
            payload.put("note", Objects.toString(request.note(), ""));
            if (plan != null) {
                payload.put("senderRefundAmount", plan.senderRefund().toPlainString());
                payload.put("travelerPayoutAmount", plan.travelerPayout().toPlainString());
                payload.put("currency", plan.currency());
            }
            announceResolved(id, d, adminId, "RESOLVE", payload);
            return d;
        });

        splitService.findForDispute(id).ifPresent(split -> splitService.execute(split.getId()));
        return ResponseEntity.ok(toDisputeDetail(entity, usersOf(entity)));
    }

    /**
     * Statut du colis décidé par l'admin sur un litige de déclaration (les cinq types de
     * {@link DisputeTypes#allowsParcelDecision}) : {@code HANDED_OVER} (mêmes effets qu'un scan DEPART),
     * {@code DELIVERED} (mêmes effets que le code de retrait, donc versement du voyageur) ou
     * {@code NOT_HANDED_OVER} (annulation et remboursement intégral par l'annulation admin). Tout se fait dans une
     * transaction : litige résolu (et déclaration d'absence liée close), colis verrouillé et transitionné par
     * {@code tracking} ({@link AdminParcelDecisionEvent}, synchrone), annulation éventuelle, audit
     * {@code DISPUTE_PARCEL_DECISION}, {@link DisputeResolvedEvent}. Un refus annule le tout.
     */
    @PreAuthorize("hasAuthority('DISPUTE_RESOLVE')")
    @PostMapping("/admin/disputes/{id}/parcel-decision")
    public ResponseEntity<AdminDisputeDetailResponse> decideParcel(
            @PathVariable UUID id,
            @jakarta.validation.Valid @RequestBody AdminParcelDecisionRequest request,
            Authentication authentication) {

        UUID adminId = AdminPrincipal.requireAdminId(authentication);
        requireParcelDecisionAuthorities(authentication, request.decision());
        DisputeEntity entity = decisionTransaction.execute(status -> {
            DisputeEntity d = lockDisputeOrThrow(id);
            requireOpen(d);
            if (!isParcelDecidable(d)) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "parcel-decision-not-allowed",
                        "problem.admin.parcel-decision-not-allowed");
            }
            String resolution = PARCEL_RESOLUTIONS.get(request.decision());
            // Résolu avant la transition : la déclaration d'absence liée (SENDER_NO_SHOW_UNCONTESTED) close ici ne
            // bloque plus la remise, et l'annulation admin refuse un colis dont un litige est encore ouvert.
            markResolved(d, resolution, request.note());
            eventPublisher.publishEvent(new AdminParcelDecisionEvent(id, d.getBidId(), request.decision(), adminId));
            if (AdminParcelDecisionEvent.NOT_HANDED_OVER.equals(request.decision())) {
                bidCancellation.cancel(d.getBidId(), adminId, new AdminBidCancelRequest(AdminBidCancelReason.OTHER,
                        notHandedOverNote(id, request.note())));
            }
            announceResolved(id, d, adminId, "DISPUTE_PARCEL_DECISION", Map.of(
                    "decision", request.decision(),
                    "resolution", resolution,
                    "bidId", d.getBidId().toString(),
                    "type", d.getType(),
                    "note", Objects.toString(request.note(), "")));
            return d;
        });
        return ResponseEntity.ok(toDisputeDetail(entity, usersOf(entity)));
    }

    /** Type de résolution enregistré pour chaque décision sur le colis. */
    private static final Map<String, String> PARCEL_RESOLUTIONS = Map.of(
            AdminParcelDecisionEvent.HANDED_OVER, DisputeTypes.RESOLUTION_PARCEL_HANDED_OVER,
            AdminParcelDecisionEvent.DELIVERED, DisputeTypes.RESOLUTION_PARCEL_DELIVERED,
            AdminParcelDecisionEvent.NOT_HANDED_OVER, DisputeTypes.RESOLUTION_PARCEL_NOT_HANDED_OVER);

    /**
     * Note de l'annulation d'un colis jamais remis. Motif {@code OTHER} : aucun motif existant ne dit « jamais remis »
     * sans désigner un fautif ({@code TRAVELER_UNAVAILABLE} serait montré aux parties) ; sa note obligatoire porte le
     * litige et la note de l'admin.
     */
    private static String notHandedOverNote(UUID disputeId, String adminNote) {
        String note = "Colis jamais remis, décision sur le litige " + disputeId;
        return adminNote == null || adminNote.isBlank() ? note : note + " : " + adminNote.trim();
    }

    /** Litige marqué résolu et enregistré, déclaration d'absence liée close (résolution et partage partagés). */
    private void markResolved(DisputeEntity d, String resolution, String note) {
        d.setStatus("RESOLVED");
        d.setResolutionType(resolution);
        d.setResolutionNote(note);
        d.setResolvedAt(OffsetDateTime.now(ZoneOffset.UTC));
        disputeRepo.save(d);
        resolveLinkedCancellation(d);
    }

    /** Trace d'audit de la décision puis {@link DisputeResolvedEvent} (notification des parties). */
    private void announceResolved(UUID disputeId, DisputeEntity d, UUID adminId, String auditAction,
                                  Map<String, Object> payload) {
        auditService.log("DISPUTE", d.getId(), auditAction, adminId, payload);
        eventPublisher.publishEvent(new DisputeResolvedEvent(
                disputeId, d.getBidId(), d.getSenderId(), d.getTravelerId(), d.getResolutionType(), d.getType()));
    }

    /** Montants répartissables du colis d'un litige (formulaire de partage). */
    @PreAuthorize("hasAuthority('DISPUTE_VIEW')")
    @GetMapping("/admin/disputes/{id}/split-options")
    public ResponseEntity<com.yadony.api.admin.dto.AdminDisputeSplitOptionsResponse> splitOptions(@PathVariable UUID id) {
        DisputeEntity entity = findDisputeOrThrow(id);
        var a = splitService.availability(entity.getBidId());
        return ResponseEntity.ok(new com.yadony.api.admin.dto.AdminDisputeSplitOptionsResponse(
                a.splittable() && !"RESOLVED".equals(entity.getStatus()),
                "RESOLVED".equals(entity.getStatus()) ? "dispute-already-resolved" : a.reasonCode(),
                a.currency(), a.amount(), a.commission(), a.refunded(), a.netAvailable(), a.rail(), a.paymentStatus()));
    }

    /** Reprend un partage interrompu (échec Stripe entre le remboursement et le transfert). */
    @PreAuthorize("hasAuthority('DISPUTE_RESOLVE')")
    @PostMapping("/admin/disputes/{id}/split/retry")
    public ResponseEntity<AdminDisputeDetailResponse> retrySplit(@PathVariable UUID id, Authentication authentication) {
        UUID adminId = AdminPrincipal.requireAdminId(authentication);
        requireMoneyAuthorities(authentication);
        DisputeEntity entity = findDisputeOrThrow(id);
        var split = splitService.findForDispute(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "split-not-found", "problem.admin.split-not-found"));
        if (split.getStatus() == com.yadony.api.payments.split.PaymentSplitStatus.COMPLETED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "split-already-completed", "problem.admin.split-already-completed");
        }
        auditService.log("DISPUTE", id, "SPLIT_RETRY", adminId,
                Map.of("splitId", split.getId().toString(), "status", split.getStatus().name()));
        splitService.execute(split.getId());
        return ResponseEntity.ok(toDisputeDetail(entity, usersOf(entity)));
    }

    private static void requireMoneyAuthorities(Authentication authentication) {
        Set<String> granted = grantedAuthorities(authentication);
        if (!granted.contains("PAYMENT_RELEASE") || !granted.contains("PAYMENT_REFUND")) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "split-permission-required", "problem.admin.split-permission-required");
        }
    }

    /**
     * Droits exigés en plus de {@code DISPUTE_RESOLVE}, comme sur les chemins voisins qui déplacent l'argent :
     * {@code DELIVERED} et {@code HANDED_OVER} versent au voyageur (livraison, ou dépôt pour un colis payé à la
     * remise) → {@code PAYMENT_RELEASE} ; {@code NOT_HANDED_OVER} annule et rembourse le colis → {@code ADMIN_MANAGE}
     * (annulation admin) et {@code PAYMENT_REFUND}. 403 {@code parcel-decision-permission-required} sinon, avant toute
     * écriture.
     */
    private static void requireParcelDecisionAuthorities(Authentication authentication, String decision) {
        Set<String> required = AdminParcelDecisionEvent.NOT_HANDED_OVER.equals(decision)
                ? Set.of("ADMIN_MANAGE", "PAYMENT_REFUND")
                : Set.of("PAYMENT_RELEASE");
        if (!grantedAuthorities(authentication).containsAll(required)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "parcel-decision-permission-required",
                    "problem.admin.parcel-decision-permission-required");
        }
    }

    private static Set<String> grantedAuthorities(Authentication authentication) {
        return authentication == null ? Set.of()
                : authentication.getAuthorities().stream()
                        .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                        .collect(Collectors.toSet());
    }

    private Map<UUID, UserEntity> usersOf(DisputeEntity entity) {
        Set<UUID> ids = new HashSet<>();
        if (entity.getSenderId() != null) ids.add(entity.getSenderId());
        if (entity.getTravelerId() != null) ids.add(entity.getTravelerId());
        return userRepo.findAllById(ids).stream()
                .filter(u -> u.getId() != null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
    }

    @PreAuthorize("hasAuthority('DISPUTE_RESOLVE')")
    @PostMapping("/admin/disputes/{id}/guarantee-fund")
    @Transactional
    public ResponseEntity<AdminDisputeDetailResponse> payGuaranteeFund(
            @PathVariable UUID id,
            @RequestBody AdminGuaranteeFundRequest request,
            Authentication authentication) {

        UUID adminId = AdminPrincipal.requireAdminId(authentication);
        DisputeEntity entity = lockDisputeOrThrow(id);
        requireNotResolved(entity);
        // Un versement sans bénéficiaire était enregistré tel quel : personne à payer, et le
        // montant restait invisible de l'export comptable. Le back-office envoyait un champ vide.
        if (request.beneficiaryUserId() == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "guarantee-beneficiary-required", "problem.admin.guarantee-beneficiary-required");
        }
        if (request.amountCents() <= 0) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "guarantee-amount-invalid", "problem.admin.guarantee-amount-invalid");
        }
        String currency = resolveGuaranteeCurrency(entity, request.currency());
        entity.setStatus("RESOLVED");
        entity.setResolutionType("GUARANTEE_PAID");
        entity.setResolutionNote(request.reason());
        entity.setResolvedAt(OffsetDateTime.now(ZoneOffset.UTC));
        entity.setBeneficiaryUserId(request.beneficiaryUserId());
        entity.setGuaranteeAmountCents((long) request.amountCents());
        entity.setGuaranteeCurrency(currency);
        disputeRepo.save(entity);
        resolveLinkedCancellation(entity);

        auditService.log("DISPUTE", entity.getId(), "GUARANTEE_FUND", adminId,
                Map.of("amountCents", request.amountCents(),
                       "currency", currency,
                       "beneficiaryUserId", request.beneficiaryUserId().toString(),
                       "reason", Objects.toString(request.reason(), "")));
        eventPublisher.publishEvent(new DisputeResolvedEvent(
                id, entity.getBidId(), entity.getSenderId(), entity.getTravelerId(),
                "GUARANTEE_PAID", entity.getType()));

        Set<UUID> gfIds = new HashSet<>();
        if (entity.getSenderId() != null) gfIds.add(entity.getSenderId());
        if (entity.getTravelerId() != null) gfIds.add(entity.getTravelerId());
        Map<UUID, UserEntity> gfUsers = userRepo.findAllById(gfIds).stream()
                .filter(u -> u.getId() != null)
                .collect(Collectors.toMap(UserEntity::getId, Function.identity(), (a, b) -> a));
        return ResponseEntity.ok(toDisputeDetail(entity, gfUsers));
    }

    /** À la résolution d'un litige, transitionne l'annulation liée (si encore
     *  active) vers un statut terminal RESOLVED — sans quoi la bannière app
     *  reste bloquée sur PENDING_CONFIRMATION/CONTESTED indéfiniment. Le
     *  scope (HANDOVER/DELIVERY) est déduit du type de litige. */
    private void resolveLinkedCancellation(DisputeEntity entity) {
        if (entity.getBidId() == null) return;
        boolean isHandover = DisputeTypes.linksSenderNoShowCancellation(entity.getType());
        Optional<CancellationEntity> cancellation = isHandover
                ? cancellationRepo.findByBidId(entity.getBidId())
                : cancellationRepo.findByBidIdAndScope(entity.getBidId(), CancellationScope.DELIVERY);
        cancellation.ifPresent(c -> {
            if (c.getNoShowStatus() == CancellationStatus.PENDING_CONFIRMATION
                    || c.getNoShowStatus() == CancellationStatus.CONTESTED) {
                c.setNoShowStatus(CancellationStatus.RESOLVED);
                cancellationRepo.save(c);
            }
        });
    }

    /**
     * La devise du versement est celle du bid du litige : un fonds de garantie saisi « en
     * euros » sur un colis en francs CFA versait 655 fois trop peu, ou l'inverse. Une devise
     * explicite doit lui correspondre ; sans bid, elle est obligatoire.
     */
    private String resolveGuaranteeCurrency(DisputeEntity entity, String requested) {
        String bidCurrency = entity.getBidId() != null
                ? bidRepo.findById(entity.getBidId()).map(b -> b.getCurrency()).orElse(null)
                : null;
        String normalizedRequested = requested != null && !requested.isBlank()
                ? requested.trim().toUpperCase(java.util.Locale.ROOT) : null;
        if (normalizedRequested != null && SupportedCurrency.fromCode(normalizedRequested) == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "currency-unsupported", "problem.currency-unsupported");
        }
        if (bidCurrency != null) {
            String normalizedBid = bidCurrency.toUpperCase(java.util.Locale.ROOT);
            if (normalizedRequested != null && !normalizedRequested.equals(normalizedBid)) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "guarantee-currency-mismatch", "problem.admin.guarantee-currency-mismatch", String.valueOf(normalizedBid));
            }
            return normalizedBid;
        }
        if (normalizedRequested == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "guarantee-currency-required", "problem.admin.guarantee-currency-required");
        }
        return normalizedRequested;
    }

    /**
     * Litige encore ouvert, relu sous verrou ({@link #lockDisputeOrThrow}) : une résolution et une décision sur le
     * colis concurrentes ne résolvent jamais deux fois (versement ou partage en double). 409 sinon.
     */
    private static void requireOpen(DisputeEntity entity) {
        if (!DisputeTypes.STATUS_OPEN.equals(entity.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "dispute-not-open",
                    "problem.admin.dispute-not-open");
        }
    }

    private void requireNotResolved(DisputeEntity entity) {
        if ("RESOLVED".equals(entity.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "dispute-already-resolved", "problem.admin.dispute-already-resolved");
        }
    }

    // La file des no-shows (GET /admin/cancellations) et leur arbitrage vivent dans
    // cancellation/AdminNoShowController : la logique d'annulation reste dans cancellation/.

    // -------------------------------------------------------------------------
    // Mapping helpers
    // -------------------------------------------------------------------------

    /**
     * Litige verrouillé jusqu'à la fin de la transaction de décision, pris AVANT le colis (même ordre pour toutes
     * les décisions : litige puis colis).
     */
    private DisputeEntity lockDisputeOrThrow(UUID id) {
        return disputeRepo.findByIdForUpdate(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "dispute-not-found", "problem.admin.dispute-not-found"));
    }

    private DisputeEntity findDisputeOrThrow(UUID id) {
        return disputeRepo.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "dispute-not-found", "problem.admin.dispute-not-found"));
    }

    private String userName(UUID userId, Map<UUID, UserEntity> users) {
        if (userId == null) return null;
        UserEntity u = users.get(userId);
        if (u == null) return null;
        return MatchingTextUtil.buildName(u);
    }

    /** Montant d'un colis et sa devise, tels que le poste de traitement les affiche. */
    private record BidMoney(java.math.BigDecimal amount, String currency) {}

    /**
     * Montant du colis par identifiant, en deux lectures pour toute la page : le paiement, à défaut le
     * prix négocié du colis. Un colis sans montant n'apparaît pas dans le résultat.
     */
    private Map<UUID, BidMoney> moneyOfBids(java.util.Collection<UUID> bidIds) {
        Set<UUID> ids = bidIds.stream().filter(Objects::nonNull).collect(Collectors.toCollection(HashSet::new));
        // HashMap : un litige sans colis cherche la clé null, que les Map immuables refusent.
        if (ids.isEmpty()) return new java.util.HashMap<>();
        Map<UUID, com.yadony.api.payments.PaymentEntity> payments = paymentRepo.findByBidIdIn(ids).stream()
                .collect(Collectors.toMap(com.yadony.api.payments.PaymentEntity::getBidId, Function.identity(), (a, b) -> a));
        Map<UUID, com.yadony.api.matching.BidEntity> bids = bidRepo.findAllById(ids).stream()
                .collect(Collectors.toMap(com.yadony.api.matching.BidEntity::getId, Function.identity(), (a, b) -> a));
        Map<UUID, BidMoney> out = new java.util.HashMap<>();
        for (UUID id : ids) {
            com.yadony.api.payments.PaymentEntity payment = payments.get(id);
            com.yadony.api.matching.BidEntity bid = bids.get(id);
            java.math.BigDecimal amount = payment != null ? payment.getAmount() : (bid != null ? bid.getNegotiatedGrossEur() : null);
            String currency = payment != null ? payment.getCurrency() : (bid != null ? bid.getCurrency() : null);
            if (amount != null) {
                out.put(id, new BidMoney(amount, currency != null ? currency.toUpperCase(java.util.Locale.ROOT) : null));
            }
        }
        return out;
    }

    private AdminDisputeListItemResponse toDisputeListItem(DisputeEntity d, Map<UUID, UserEntity> users, BidMoney money) {
        return new AdminDisputeListItemResponse(
                d.getId(),
                d.getBidId(),
                d.getType(),
                d.getStatus(),
                userName(d.getSenderId(), users),
                userName(d.getTravelerId(), users),
                d.isRefundFrozen(),
                d.getCreatedAt(),
                money != null ? money.amount() : null,
                money != null ? money.currency() : null);
    }

    /** Type éligible et colis lié : la règle de {@code parcel-decision-not-allowed}, partagée avec la fiche. */
    private static boolean isParcelDecidable(DisputeEntity d) {
        return DisputeTypes.allowsParcelDecision(d.getType()) && d.getBidId() != null;
    }

    private AdminDisputeDetailResponse toDisputeDetail(DisputeEntity d, Map<UUID, UserEntity> users) {
        Optional<com.yadony.api.matching.BidEntity> bid = d.getBidId() == null
                ? Optional.empty() : bidRepo.findById(d.getBidId());
        com.yadony.api.matching.BidStatus bidStatus = bid.map(com.yadony.api.matching.BidEntity::getStatus).orElse(null);
        boolean decidable = isParcelDecidable(d) && DisputeTypes.STATUS_OPEN.equals(d.getStatus());
        return new AdminDisputeDetailResponse(
                d.getId(),
                d.getBidId(),
                d.getType(),
                d.getStatus(),
                userName(d.getSenderId(), users),
                userName(d.getTravelerId(), users),
                d.isRefundFrozen(),
                d.getCreatedAt(),
                d.getResolutionType(),
                d.getResolvedAt(),
                d.getResolutionNote(),
                d.getBeneficiaryUserId(),
                d.getGuaranteeAmountCents(),
                d.getGuaranteeCurrency(),
                d.getSenderId(),
                d.getTravelerId(),
                bid.map(b -> b.getCurrency() != null ? b.getCurrency().toUpperCase(java.util.Locale.ROOT) : null).orElse(null),
                d.getSenderRefundAmount(),
                d.getTravelerPayoutAmount(),
                d.getSplitCurrency(),
                splitOf(d),
                amountOf(d),
                bidStatus != null ? bidStatus.name() : null,
                decidable,
                decidable ? AdminParcelDecisionEvent.compatibleWith(bidStatus) : List.of(),
                declarationsOf(d));
    }

    private List<com.yadony.api.admin.dto.AdminDisputeDeclarationResponse> declarationsOf(DisputeEntity d) {
        if (d.getBidId() == null) return List.of();
        return declarationRepo.findByBidIdOrderByCreatedAtDesc(d.getBidId()).stream()
                .map(x -> new com.yadony.api.admin.dto.AdminDisputeDeclarationResponse(
                        x.getId(), x.getStage().name(), x.getDeclaredBy().name(), x.getStatus().name(),
                        x.getDisputeType(), x.getCreatedAt(), x.getRespondedAt(), x.getAutoConfirmAt(),
                        x.noPartyDeclared()))
                .toList();
    }

    private com.yadony.api.admin.dto.AdminDisputeSplitResponse splitOf(DisputeEntity d) {
        if (d.getId() == null) return null;
        return splitService.findForDispute(d.getId())
                .map(s -> new com.yadony.api.admin.dto.AdminDisputeSplitResponse(
                        s.getId(), s.getSenderRefundAmount(), s.getTravelerPayoutAmount(), s.getCurrency(),
                        s.getMode().name(), s.getStatus().name(), s.getAttempts(), s.getLastError(),
                        s.getStripeRefundId(), s.getStripeTransferId(), s.getCompletedAt()))
                .orElse(null);
    }

    private java.math.BigDecimal amountOf(DisputeEntity d) {
        BidMoney money = moneyOfBids(java.util.Collections.singletonList(d.getBidId())).get(d.getBidId());
        return money != null ? money.amount() : null;
    }


}
