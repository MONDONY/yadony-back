package com.yadony.api.admin;

import com.yadony.api.admin.dto.AdminDisputeDetailResponse;
import com.yadony.api.admin.dto.AdminDisputeListItemResponse;
import com.yadony.api.admin.dto.AdminGuaranteeFundRequest;
import com.yadony.api.admin.dto.AdminResolveDisputeRequest;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentMatchers;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminDisputesControllerTest {

    @Mock DisputeRepository disputeRepo;
    @Mock CancellationRepository cancellationRepo;
    @Mock AuditService auditService;
    @Mock UserRepository userRepo;
    @Mock ApplicationEventPublisher eventPublisher;

    @Mock com.yadony.api.matching.BidRepository bidRepo;
    @Mock com.yadony.api.payments.PaymentRepository paymentRepo;
    @Mock com.yadony.api.payments.split.PaymentSplitService splitService;
    @Mock org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock com.yadony.api.cancellation.AdminBidCancellationService bidCancellation;
    @Mock com.yadony.api.tracking.declaration.HandoverDeclarationRepository declarationRepo;

    static final UUID ADMIN_ID = UUID.randomUUID();

    /** Admin authentifie : l'audit doit le designer comme acteur, jamais null. */
    static org.springframework.security.core.Authentication adminAuth() {
        return new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                new com.yadony.api.admin.account.AdminPrincipal(ADMIN_ID, "admin@yadony.test",
                        com.yadony.api.admin.account.AdminRole.ADMIN, false, "uid-admin"),
                null, List.of());
    }

    /**
     * Les décisions relisent le litige sous verrou ({@code findByIdForUpdate}) : par défaut, la lecture verrouillée
     * rend ce que chaque test a préparé pour {@code findById}.
     */
    @org.junit.jupiter.api.BeforeEach
    void lockedReadDelegatesToFindById() {
        lenient().when(disputeRepo.findByIdForUpdate(any()))
                .thenAnswer(inv -> disputeRepo.findById(inv.getArgument(0)));
    }

    @Test
    void resolveDispute_disputeResolvedByParcelDecisionMeanwhile_rereadUnderLock_409WithoutAnyEffect() {
        UUID id = UUID.randomUUID();
        // Vu ouvert avant le verrou (liste admin), résolu par une décision sur le colis commitée entre-temps.
        DisputeEntity seen = new DisputeEntity();
        seen.setStatus("OPEN");
        lenient().when(disputeRepo.findById(id)).thenReturn(Optional.of(seen));
        DisputeEntity locked = new DisputeEntity();
        locked.setStatus("RESOLVED");
        locked.setResolutionType("PARCEL_DELIVERED");
        locked.setBidId(UUID.randomUUID());
        doReturn(Optional.of(locked)).when(disputeRepo).findByIdForUpdate(id);
        when(transactionManager.getTransaction(any())).thenReturn(
                new org.springframework.transaction.support.SimpleTransactionStatus());

        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().resolveDispute(id, new AdminResolveDisputeRequest("SPLIT", "partage",
                        new java.math.BigDecimal("10.00"), new java.math.BigDecimal("5.00")),
                        adminAuthWith("PAYMENT_RELEASE", "PAYMENT_REFUND")));

        assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.getErrorCode()).isEqualTo("dispute-not-open");
        verify(disputeRepo).findByIdForUpdate(id);
        verify(disputeRepo, never()).save(any());
        verify(splitService, never()).plan(any(), any(), any());
        verify(splitService, never()).claim(any(), any(), any());
        verify(splitService, never()).execute(any());
        verifyNoInteractions(eventPublisher, auditService);
    }

    private AdminDisputesController controller() {
        return new AdminDisputesController(
                disputeRepo, cancellationRepo, auditService, userRepo, eventPublisher, bidRepo, paymentRepo,
                splitService, transactionManager, bidCancellation, declarationRepo);
    }

    private com.yadony.api.matching.BidEntity bidIn(String currency) {
        com.yadony.api.matching.BidEntity bid = new com.yadony.api.matching.BidEntity();
        bid.setCurrency(currency);
        return bid;
    }

    // ---- listDisputes ----

    @Test
    void listDisputes_noFilter_returnsPage() {
        Page<DisputeEntity> page = new PageImpl<>(List.of());
        when(disputeRepo.findAdminFiltered(isNull(), any(Pageable.class))).thenReturn(page);

        ResponseEntity<Page<AdminDisputeListItemResponse>> resp =
                controller().listDisputes(null, 0, 20);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().getTotalElements()).isEqualTo(0);
    }

    @Test
    void listDisputes_withStatusFilter_passesStatus() {
        Page<DisputeEntity> page = new PageImpl<>(List.of());
        when(disputeRepo.findAdminFiltered(eq("OPEN"), any(Pageable.class))).thenReturn(page);

        ResponseEntity<Page<AdminDisputeListItemResponse>> resp =
                controller().listDisputes("OPEN", 0, 20);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(disputeRepo).findAdminFiltered(eq("OPEN"), any(Pageable.class));
    }

    // ---- getDispute ----

    @Test
    void getDispute_found_returnsDetail() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));

        ResponseEntity<AdminDisputeDetailResponse> resp = controller().getDispute(id);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().status()).isEqualTo("OPEN");
    }

    @Test
    void getDispute_notFound_throws404() {
        UUID id = UUID.randomUUID();
        when(disputeRepo.findById(id)).thenReturn(Optional.empty());

        assertThrows(YadonyBusinessException.class, () -> controller().getDispute(id));
    }

    // ---- resolveDispute ----

    @Test
    void resolveDispute_setsFieldsAndReturns200() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        AdminResolveDisputeRequest request = new AdminResolveDisputeRequest("REFUND_SENDER", "note");
        ResponseEntity<AdminDisputeDetailResponse> resp = controller().resolveDispute(id, request, adminAuth());

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(entity.getStatus()).isEqualTo("RESOLVED");
        assertThat(entity.getResolutionType()).isEqualTo("REFUND_SENDER");
        assertThat(entity.getResolutionNote()).isEqualTo("note");
        assertThat(entity.getResolvedAt()).isNotNull();
        verify(disputeRepo).save(entity);
        verify(auditService).log(eq("DISPUTE"), eq(entity.getId()), eq("RESOLVE"), eq(ADMIN_ID), any());
        verify(eventPublisher).publishEvent(ArgumentMatchers.<Object>argThat(event ->
                event instanceof DisputeResolvedEvent resolved
                        && resolved.disputeId().equals(id)
                        && "REFUND_SENDER".equals(resolved.resolution())));
    }

    @Test
    void resolveDispute_notFound_throws404() {
        UUID id = UUID.randomUUID();
        when(disputeRepo.findById(id)).thenReturn(Optional.empty());

        assertThrows(YadonyBusinessException.class,
                () -> controller().resolveDispute(id, new AdminResolveDisputeRequest("res", "note"), adminAuth()));
    }

    @Test
    void resolveDispute_alreadyResolved_throws409WithoutPublishingAgain() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("RESOLVED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));

        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().resolveDispute(
                        id, new AdminResolveDisputeRequest("REFUND_SENDER", "retry"), adminAuth()));

        assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(disputeRepo, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void resolveDispute_senderNoShowContested_transitionsLinkedHandoverCancellationToResolved() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("SENDER_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        CancellationEntity cancellation = new CancellationEntity();
        cancellation.setNoShowStatus(CancellationStatus.CONTESTED);
        when(cancellationRepo.findByBidId(bidId)).thenReturn(Optional.of(cancellation));

        controller().resolveDispute(id, new AdminResolveDisputeRequest("REFUND_SENDER", "note"), adminAuth());

        assertThat(cancellation.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
        verify(cancellationRepo).save(cancellation);
        verify(cancellationRepo, never()).findByBidIdAndScope(any(), any());
    }

    @Test
    void resolveDispute_senderNoShowUncontested_transitionsLinkedHandoverCancellationToResolved() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("SENDER_NO_SHOW_UNCONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        CancellationEntity cancellation = new CancellationEntity();
        cancellation.setNoShowStatus(CancellationStatus.CONTESTED);
        when(cancellationRepo.findByBidId(bidId)).thenReturn(Optional.of(cancellation));

        controller().resolveDispute(id, new AdminResolveDisputeRequest("REFUND_SENDER", "note"), adminAuth());

        assertThat(entity.getStatus()).isEqualTo("RESOLVED");
        assertThat(cancellation.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
        verify(cancellationRepo).save(cancellation);
        verify(cancellationRepo, never()).findByBidIdAndScope(any(), any());
    }

    @Test
    void resolveDispute_recipientNoShowContested_transitionsLinkedDeliveryCancellationToResolved() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("RECIPIENT_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        CancellationEntity cancellation = new CancellationEntity();
        cancellation.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
        when(cancellationRepo.findByBidIdAndScope(bidId, com.yadony.api.cancellation.CancellationScope.DELIVERY))
                .thenReturn(Optional.of(cancellation));

        controller().resolveDispute(id, new AdminResolveDisputeRequest("REFUND_SENDER", "note"), adminAuth());

        assertThat(cancellation.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
        verify(cancellationRepo).save(cancellation);
        verify(cancellationRepo, never()).findByBidId(any());
    }

    @Test
    void resolveDispute_noLinkedCancellation_doesNotThrowOrSave() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("SENDER_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);
        when(cancellationRepo.findByBidId(bidId)).thenReturn(Optional.empty());

        controller().resolveDispute(id, new AdminResolveDisputeRequest("REFUND_SENDER", "note"), adminAuth());

        verify(cancellationRepo, never()).save(any());
    }

    @Test
    void resolveDispute_cancellationAlreadyConfirmed_leftUntouched() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("SENDER_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        CancellationEntity cancellation = new CancellationEntity();
        cancellation.setNoShowStatus(CancellationStatus.CONFIRMED);
        when(cancellationRepo.findByBidId(bidId)).thenReturn(Optional.of(cancellation));

        controller().resolveDispute(id, new AdminResolveDisputeRequest("REFUND_SENDER", "note"), adminAuth());

        assertThat(cancellation.getNoShowStatus()).isEqualTo(CancellationStatus.CONFIRMED);
        verify(cancellationRepo, never()).save(any());
    }

    // ---- payGuaranteeFund ----

    @Test
    void payGuaranteeFund_setsFieldsAndReturns200() {
        UUID id = UUID.randomUUID();
        UUID beneficiary = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);

        // Litige sans bid : la devise doit être explicite, elle ne se devine pas en euros.
        AdminGuaranteeFundRequest request = new AdminGuaranteeFundRequest(5000, beneficiary, "paiement fonds de garantie", "EUR");
        ResponseEntity<AdminDisputeDetailResponse> resp = controller().payGuaranteeFund(id, request, adminAuth());

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(entity.getStatus()).isEqualTo("RESOLVED");
        assertThat(entity.getResolutionType()).isEqualTo("GUARANTEE_PAID");
        assertThat(entity.getBeneficiaryUserId()).isEqualTo(beneficiary);
        assertThat(entity.getResolvedAt()).isNotNull();
        assertThat(entity.getGuaranteeAmountCents()).isEqualTo(5000L);
        assertThat(entity.getGuaranteeCurrency()).isEqualTo("EUR");
        assertThat(resp.getBody().guaranteeAmountCents()).isEqualTo(5000L);
        assertThat(resp.getBody().guaranteeCurrency()).isEqualTo("EUR");
        verify(disputeRepo).save(entity);
        verify(auditService).log(eq("DISPUTE"), eq(entity.getId()), eq("GUARANTEE_FUND"), eq(ADMIN_ID), any());
        verify(eventPublisher).publishEvent(ArgumentMatchers.<Object>argThat(event ->
                event instanceof DisputeResolvedEvent resolved
                        && resolved.disputeId().equals(id)
                        && "GUARANTEE_PAID".equals(resolved.resolution())));
    }

    @Test
    void payGuaranteeFund_transitionsLinkedCancellationToResolved() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        UUID beneficiary = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("TRAVELER_DELIVERY_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);
        when(bidRepo.findById(bidId)).thenReturn(Optional.of(bidIn("EUR")));

        CancellationEntity cancellation = new CancellationEntity();
        cancellation.setNoShowStatus(CancellationStatus.CONTESTED);
        when(cancellationRepo.findByBidIdAndScope(bidId, com.yadony.api.cancellation.CancellationScope.DELIVERY))
                .thenReturn(Optional.of(cancellation));

        controller().payGuaranteeFund(id,
                new AdminGuaranteeFundRequest(5000, beneficiary, "paiement fonds de garantie"), adminAuth());

        assertThat(cancellation.getNoShowStatus()).isEqualTo(CancellationStatus.RESOLVED);
        verify(cancellationRepo).save(cancellation);
    }

    // Audit du 2026-09-10 : le montant était saisi « en euros » quel que soit le colis, et un
    // versement sans bénéficiaire passait. La devise est celle du bid du litige.
    @Test
    void payGuaranteeFund_takesTheBidCurrency_andRefusesAnotherOne() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(disputeRepo.save(entity)).thenReturn(entity);
        when(bidRepo.findById(bidId)).thenReturn(Optional.of(bidIn("xof")));

        controller().payGuaranteeFund(id, new AdminGuaranteeFundRequest(500000, UUID.randomUUID(), "colis perdu"), adminAuth());
        assertThat(entity.getGuaranteeCurrency()).isEqualTo("XOF");
        assertThat(entity.getGuaranteeAmountCents()).isEqualTo(500000L);

        DisputeEntity other = new DisputeEntity();
        other.setStatus("OPEN");
        other.setBidId(bidId);
        UUID otherId = UUID.randomUUID();
        when(disputeRepo.findById(otherId)).thenReturn(Optional.of(other));

        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().payGuaranteeFund(otherId,
                        new AdminGuaranteeFundRequest(5000, UUID.randomUUID(), "colis perdu", "EUR"), adminAuth()));
        assertThat(error.getErrorCode()).isEqualTo("guarantee-currency-mismatch");
        assertThat(other.getStatus()).isEqualTo("OPEN");
    }

    @Test
    void getDispute_exposesPartiesAndBidCurrency_forTheGuaranteeFund() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setSenderId(senderId);
        entity.setTravelerId(travelerId);
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(bidRepo.findById(bidId)).thenReturn(Optional.of(bidIn("xof")));
        when(userRepo.findAllById(any())).thenReturn(java.util.List.of());

        AdminDisputeDetailResponse body = controller().getDispute(id).getBody();

        assertThat(body.senderId()).isEqualTo(senderId);
        assertThat(body.travelerId()).isEqualTo(travelerId);
        assertThat(body.bidCurrency()).isEqualTo("XOF");
    }

    @Test
    void payGuaranteeFund_withoutBeneficiaryOrCurrency_isRefused() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));

        YadonyBusinessException noBeneficiary = assertThrows(YadonyBusinessException.class,
                () -> controller().payGuaranteeFund(id, new AdminGuaranteeFundRequest(5000, null, "x", "EUR"), adminAuth()));
        assertThat(noBeneficiary.getErrorCode()).isEqualTo("guarantee-beneficiary-required");

        YadonyBusinessException noCurrency = assertThrows(YadonyBusinessException.class,
                () -> controller().payGuaranteeFund(id, new AdminGuaranteeFundRequest(5000, UUID.randomUUID(), "x"), adminAuth()));
        assertThat(noCurrency.getErrorCode()).isEqualTo("guarantee-currency-required");

        assertThat(entity.getStatus()).isEqualTo("OPEN");
        verify(disputeRepo, never()).save(any());
    }

    @Test
    void payGuaranteeFund_notFound_throws404() {
        UUID id = UUID.randomUUID();
        when(disputeRepo.findById(id)).thenReturn(Optional.empty());

        assertThrows(YadonyBusinessException.class,
                () -> controller().payGuaranteeFund(id,
                        new AdminGuaranteeFundRequest(5000, UUID.randomUUID(), "reason"), adminAuth()));
    }

    @Test
    void payGuaranteeFund_alreadyResolved_throws409WithoutPublishingAgain() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("RESOLVED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));

        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().payGuaranteeFund(id,
                        new AdminGuaranteeFundRequest(5000, UUID.randomUUID(), "retry"), adminAuth()));

        assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(disputeRepo, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    // listCancellations : déplacé vers cancellation/AdminNoShowQueryServiceTest et AdminNoShowControllerIT.

    // ── Partage chiffré (FLUTTER-E2) ──

    static org.springframework.security.core.Authentication adminAuthWith(String... authorities) {
        return new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                new com.yadony.api.admin.account.AdminPrincipal(ADMIN_ID, "admin@yadony.test",
                        com.yadony.api.admin.account.AdminRole.ADMIN, false, "uid-admin"),
                null, java.util.Arrays.stream(authorities)
                        .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new).toList());
    }

    private DisputeEntity openDispute(UUID id, UUID bidId) {
        DisputeEntity entity = new DisputeEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(entity, "id", id);
        entity.setStatus("OPEN");
        entity.setBidId(bidId);
        entity.setType("RECIPIENT_NO_SHOW_CONTESTED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        return entity;
    }

    @Test
    void resolveDispute_avecPartage_decideReclameEtExecute() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = openDispute(id, bidId);
        var plan = new com.yadony.api.payments.split.PaymentSplitService.SplitPlan(UUID.randomUUID(), bidId,
                UUID.randomUUID(), new java.math.BigDecimal("30.00"), new java.math.BigDecimal("70.00"), "EUR",
                com.yadony.api.payments.split.PaymentSplitMode.REFUND_TRANSFER, new java.math.BigDecimal("100.00"));
        when(splitService.plan(bidId, new java.math.BigDecimal("30.00"), new java.math.BigDecimal("70.00"))).thenReturn(plan);
        com.yadony.api.payments.split.PaymentSplitEntity split = new com.yadony.api.payments.split.PaymentSplitEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(split, "id", UUID.randomUUID());
        split.setMode(com.yadony.api.payments.split.PaymentSplitMode.REFUND_TRANSFER);
        split.setStatus(com.yadony.api.payments.split.PaymentSplitStatus.COMPLETED);
        split.setSenderRefundAmount(new java.math.BigDecimal("30.00"));
        split.setTravelerPayoutAmount(new java.math.BigDecimal("70.00"));
        when(splitService.findForDispute(id)).thenReturn(Optional.of(split));

        var resp = controller().resolveDispute(id, new AdminResolveDisputeRequest("SPLIT", "partage",
                new java.math.BigDecimal("30.00"), new java.math.BigDecimal("70.00")),
                adminAuthWith("DISPUTE_RESOLVE", "PAYMENT_RELEASE", "PAYMENT_REFUND"));

        assertThat(entity.getStatus()).isEqualTo("RESOLVED");
        assertThat(entity.getSenderRefundAmount()).isEqualByComparingTo("30.00");
        assertThat(entity.getTravelerPayoutAmount()).isEqualByComparingTo("70.00");
        assertThat(entity.getSplitCurrency()).isEqualTo("EUR");
        verify(splitService).claim(plan, id, ADMIN_ID);
        verify(splitService).execute(split.getId());
        assertThat(resp.getBody().split().status()).isEqualTo("COMPLETED");
        assertThat(resp.getBody().travelerPayoutAmount()).isEqualByComparingTo("70.00");
    }

    @Test
    void resolveDispute_partageSansDroitsArgent_403SansRienToucher() {
        UUID id = UUID.randomUUID();
        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().resolveDispute(id, new AdminResolveDisputeRequest("SPLIT", null,
                        java.math.BigDecimal.ONE, java.math.BigDecimal.ONE), adminAuthWith("DISPUTE_RESOLVE")));
        assertThat(error.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(splitService);
        verify(disputeRepo, never()).save(any());
    }

    @Test
    void resolveDispute_partageInvalide_rienNestEnregistre() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        openDispute(id, bidId);
        when(splitService.plan(any(), any(), any())).thenThrow(new YadonyBusinessException(
                HttpStatus.UNPROCESSABLE_ENTITY, "split-mobile-money-unsupported", "x", "x"));

        YadonyBusinessException error = assertThrows(YadonyBusinessException.class,
                () -> controller().resolveDispute(id, new AdminResolveDisputeRequest("SPLIT", null,
                        java.math.BigDecimal.ONE, java.math.BigDecimal.ONE),
                        adminAuthWith("PAYMENT_RELEASE", "PAYMENT_REFUND")));

        assertThat(error.getErrorCode()).isEqualTo("split-mobile-money-unsupported");
        verify(disputeRepo, never()).save(any());
        verify(splitService, never()).claim(any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void resolveDispute_sansPartage_neDeplaceAucunArgent() {
        UUID id = UUID.randomUUID();
        openDispute(id, UUID.randomUUID());
        when(splitService.findForDispute(id)).thenReturn(Optional.empty());

        controller().resolveDispute(id, new AdminResolveDisputeRequest("DISMISSED", "n"), adminAuth());

        verify(splitService, never()).plan(any(), any(), any());
        verify(splitService, never()).execute(any());
    }

    @Test
    void retrySplit_repriseDUnPartageInterrompu() {
        UUID id = UUID.randomUUID();
        openDispute(id, UUID.randomUUID());
        com.yadony.api.payments.split.PaymentSplitEntity split = new com.yadony.api.payments.split.PaymentSplitEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(split, "id", UUID.randomUUID());
        split.setMode(com.yadony.api.payments.split.PaymentSplitMode.REFUND_TRANSFER);
        split.setStatus(com.yadony.api.payments.split.PaymentSplitStatus.SENDER_REFUNDED);
        split.setSenderRefundAmount(java.math.BigDecimal.ONE);
        split.setTravelerPayoutAmount(java.math.BigDecimal.ONE);
        when(splitService.findForDispute(id)).thenReturn(Optional.of(split));

        controller().retrySplit(id, adminAuthWith("PAYMENT_RELEASE", "PAYMENT_REFUND"));

        verify(splitService).execute(split.getId());
        verify(auditService).log(eq("DISPUTE"), eq(id), eq("SPLIT_RETRY"), eq(ADMIN_ID), any());
    }

    @Test
    void retrySplit_dejaTermineOuAbsent_refuse() {
        UUID id = UUID.randomUUID();
        openDispute(id, UUID.randomUUID());
        when(splitService.findForDispute(id)).thenReturn(Optional.empty());
        assertThat(assertThrows(YadonyBusinessException.class,
                () -> controller().retrySplit(id, adminAuthWith("PAYMENT_RELEASE", "PAYMENT_REFUND")))
                .getStatus()).isEqualTo(HttpStatus.NOT_FOUND);

        com.yadony.api.payments.split.PaymentSplitEntity split = new com.yadony.api.payments.split.PaymentSplitEntity();
        split.setStatus(com.yadony.api.payments.split.PaymentSplitStatus.COMPLETED);
        when(splitService.findForDispute(id)).thenReturn(Optional.of(split));
        assertThat(assertThrows(YadonyBusinessException.class,
                () -> controller().retrySplit(id, adminAuthWith("PAYMENT_RELEASE", "PAYMENT_REFUND")))
                .getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(splitService, never()).execute(any());
    }

    @Test
    void splitOptions_litigeResoluNonPartageable() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = openDispute(id, bidId);
        when(splitService.availability(bidId)).thenReturn(new com.yadony.api.payments.split.PaymentSplitService.SplitAvailability(
                true, null, "EUR", new java.math.BigDecimal("105"), new java.math.BigDecimal("5"),
                java.math.BigDecimal.ZERO, new java.math.BigDecimal("100"), "STRIPE", "ESCROW"));

        assertThat(controller().splitOptions(id).getBody().splittable()).isTrue();
        assertThat(controller().splitOptions(id).getBody().netAvailable()).isEqualByComparingTo("100");

        entity.setStatus("RESOLVED");
        var resolved = controller().splitOptions(id).getBody();
        assertThat(resolved.splittable()).isFalse();
        assertThat(resolved.reasonCode()).isEqualTo("dispute-already-resolved");
    }

    // ---- montant du colis ----

    private DisputeEntity disputeOn(UUID bidId) {
        DisputeEntity d = new DisputeEntity();
        d.setStatus("OPEN");
        d.setBidId(bidId);
        return d;
    }

    @Test
    void listDisputes_exposesThePaymentAmount_orTheNegotiatedPriceWhenThereIsNoPayment() {
        UUID paidBid = UUID.randomUUID();
        UUID unpaidBid = UUID.randomUUID();
        UUID noAmountBid = UUID.randomUUID();
        com.yadony.api.payments.PaymentEntity payment = new com.yadony.api.payments.PaymentEntity();
        payment.setBidId(paidBid);
        payment.setAmount(new java.math.BigDecimal("38.00"));
        payment.setCurrency("eur");
        com.yadony.api.matching.BidEntity unpaid = bidIn("xof");
        org.springframework.test.util.ReflectionTestUtils.setField(unpaid, "id", unpaidBid);
        unpaid.setNegotiatedGrossEur(new java.math.BigDecimal("25000"));
        com.yadony.api.matching.BidEntity noAmount = bidIn("EUR");
        org.springframework.test.util.ReflectionTestUtils.setField(noAmount, "id", noAmountBid);
        when(disputeRepo.findAdminFiltered(isNull(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(
                disputeOn(paidBid), disputeOn(unpaidBid), disputeOn(noAmountBid), disputeOn(null))));
        when(paymentRepo.findByBidIdIn(any())).thenReturn(List.of(payment));
        when(bidRepo.findAllById(any())).thenReturn(List.of(unpaid, noAmount));

        List<AdminDisputeListItemResponse> items = controller().listDisputes(null, 0, 20).getBody().getContent();

        assertThat(items.get(0).amount()).isEqualByComparingTo("38.00");
        assertThat(items.get(0).currency()).isEqualTo("EUR");
        assertThat(items.get(1).amount()).isEqualByComparingTo("25000");
        assertThat(items.get(1).currency()).isEqualTo("XOF");
        assertThat(items.get(2).amount()).isNull();
        assertThat(items.get(3).amount()).isNull();
    }

    @Test
    void listDisputes_withoutAnyBid_asksNoMoney() {
        when(disputeRepo.findAdminFiltered(isNull(), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(disputeOn(null))));

        controller().listDisputes(null, 0, 20);

        verifyNoInteractions(paymentRepo);
    }

    @Test
    void getDispute_exposesTheAmountOfTheParcel() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = disputeOn(bidId);
        com.yadony.api.payments.PaymentEntity payment = new com.yadony.api.payments.PaymentEntity();
        payment.setBidId(bidId);
        payment.setAmount(new java.math.BigDecimal("38.00"));
        payment.setCurrency("EUR");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(paymentRepo.findByBidIdIn(any())).thenReturn(List.of(payment));
        when(bidRepo.findAllById(any())).thenReturn(List.of());

        assertThat(controller().getDispute(id).getBody().amount()).isEqualByComparingTo("38.00");
    }

    // ---- getDispute : décision sur le colis (bidStatus, parcelDecisionAllowed, allowedParcelDecisions, declarations) ----

    private AdminDisputeDetailResponse detailOf(String type, String status, com.yadony.api.matching.BidStatus bidStatus) {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = disputeOn(bidId);
        entity.setType(type);
        entity.setStatus(status);
        com.yadony.api.matching.BidEntity bid = bidIn("eur");
        bid.setStatus(bidStatus);
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        when(bidRepo.findById(bidId)).thenReturn(Optional.of(bid));
        return controller().getDispute(id).getBody();
    }

    @Test
    void getDispute_withoutBid_noParcelDecision_noDeclarations() {
        UUID id = UUID.randomUUID();
        DisputeEntity entity = new DisputeEntity();
        entity.setStatus("OPEN");
        entity.setType("HANDOVER_UNCONFIRMED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));

        AdminDisputeDetailResponse body = controller().getDispute(id).getBody();

        assertThat(body.bidStatus()).isNull();
        assertThat(body.parcelDecisionAllowed()).isFalse();
        assertThat(body.allowedParcelDecisions()).isEmpty();
        assertThat(body.declarations()).isEmpty();
        verifyNoInteractions(declarationRepo);
    }

    @Test
    void getDispute_ineligibleType_parcelDecisionNotAllowed() {
        AdminDisputeDetailResponse body = detailOf("DAMAGE", "OPEN", com.yadony.api.matching.BidStatus.ACCEPTED);

        assertThat(body.bidStatus()).isEqualTo("ACCEPTED");
        assertThat(body.parcelDecisionAllowed()).isFalse();
        assertThat(body.allowedParcelDecisions()).isEmpty();
    }

    @Test
    void getDispute_resolvedDispute_parcelDecisionNotAllowed() {
        AdminDisputeDetailResponse body = detailOf("HANDOVER_UNCONFIRMED", "RESOLVED",
                com.yadony.api.matching.BidStatus.ACCEPTED);

        assertThat(body.parcelDecisionAllowed()).isFalse();
        assertThat(body.allowedParcelDecisions()).isEmpty();
    }

    @Test
    void getDispute_acceptedBid_allowsHandedOverAndNotHandedOver() {
        AdminDisputeDetailResponse body = detailOf("HANDOVER_UNCONFIRMED", "OPEN",
                com.yadony.api.matching.BidStatus.ACCEPTED);

        assertThat(body.parcelDecisionAllowed()).isTrue();
        assertThat(body.allowedParcelDecisions()).containsExactly("HANDED_OVER", "NOT_HANDED_OVER");
    }

    @Test
    void getDispute_pickedUpBid_allowsOnlyDelivered() {
        AdminDisputeDetailResponse body = detailOf("DELIVERY_UNCONFIRMED", "OPEN",
                com.yadony.api.matching.BidStatus.HANDED_OVER);

        assertThat(body.bidStatus()).isEqualTo("HANDED_OVER");
        assertThat(body.parcelDecisionAllowed()).isTrue();
        assertThat(body.allowedParcelDecisions()).containsExactly("DELIVERED");
    }

    @Test
    void getDispute_cancelledBid_allowedButNoCompatibleDecision() {
        AdminDisputeDetailResponse body = detailOf("HANDOVER_DENIED", "OPEN",
                com.yadony.api.matching.BidStatus.CANCELLED);

        assertThat(body.parcelDecisionAllowed()).isTrue();
        assertThat(body.allowedParcelDecisions()).isEmpty();
    }

    @Test
    void getDispute_exposesTheDeclarations_withoutPhotoKeys() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = disputeOn(bidId);
        entity.setType("HANDOVER_UNCONFIRMED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        com.yadony.api.tracking.declaration.HandoverDeclarationEntity decl =
                new com.yadony.api.tracking.declaration.HandoverDeclarationEntity();
        decl.setStage(com.yadony.api.tracking.declaration.DeclarationStage.HANDOVER);
        decl.setDeclaredBy(com.yadony.api.tracking.declaration.DeclarationParty.SENDER);
        decl.setDeclarerId(UUID.randomUUID());
        decl.setStatus(com.yadony.api.tracking.declaration.DeclarationStatus.CONTESTED);
        decl.setDisputeType("HANDOVER_UNCONFIRMED");
        decl.setDeclarationPhotoKey("secret/key.jpg");
        decl.setAutoConfirmAt(java.time.LocalDateTime.of(2026, 12, 3, 10, 0));
        when(declarationRepo.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of(decl));

        AdminDisputeDetailResponse body = controller().getDispute(id).getBody();

        assertThat(body.declarations()).hasSize(1);
        var d = body.declarations().get(0);
        assertThat(d.stage()).isEqualTo("HANDOVER");
        assertThat(d.declaredBy()).isEqualTo("SENDER");
        assertThat(d.automatic()).isFalse();
        assertThat(d.status()).isEqualTo("CONTESTED");
        assertThat(d.disputeType()).isEqualTo("HANDOVER_UNCONFIRMED");
        assertThat(d.autoConfirmAt()).isEqualTo(java.time.LocalDateTime.of(2026, 12, 3, 10, 0));
        assertThat(d.respondedAt()).isNull();
        assertThat(d.toString()).doesNotContain("secret");
    }

    /**
     * Recette du 01/12 (D-6) : une remise escaladée par la tâche planifiée (aucune partie n'a déclaré) s'affichait
     * « Déclarée par : Expéditeur ». {@code automatic} le dit ; {@code declaredBy} garde son contrat (admin #157).
     */
    @Test
    void getDispute_declarationNobodyMade_isAutomatic_declaredByUnchanged() {
        UUID id = UUID.randomUUID();
        UUID bidId = UUID.randomUUID();
        DisputeEntity entity = disputeOn(bidId);
        entity.setType("HANDOVER_UNCONFIRMED");
        when(disputeRepo.findById(id)).thenReturn(Optional.of(entity));
        com.yadony.api.tracking.declaration.HandoverDeclarationEntity escalated =
                new com.yadony.api.tracking.declaration.HandoverDeclarationEntity();
        escalated.setStage(com.yadony.api.tracking.declaration.DeclarationStage.HANDOVER);
        escalated.setDeclaredBy(com.yadony.api.tracking.declaration.DeclarationParty.SENDER);
        escalated.setStatus(com.yadony.api.tracking.declaration.DeclarationStatus.CONTESTED);
        escalated.setDisputeType("HANDOVER_UNCONFIRMED");
        when(declarationRepo.findByBidIdOrderByCreatedAtDesc(bidId)).thenReturn(List.of(escalated));

        AdminDisputeDetailResponse body = controller().getDispute(id).getBody();

        assertThat(body.declarations()).singleElement().satisfies(d -> {
            assertThat(d.automatic()).isTrue();
            assertThat(d.declaredBy()).isEqualTo("SENDER");
        });
    }
}
