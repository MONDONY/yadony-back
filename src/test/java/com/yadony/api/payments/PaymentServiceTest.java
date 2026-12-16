package com.yadony.api.payments;

import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.payments.exceptions.TravelerNotEligibleForPaymentException;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.config.StripeConnectProperties;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.payments.dto.ConnectAccountResponse;
import com.yadony.api.payments.dto.OnboardingLinkResponse;
import com.yadony.api.payments.dto.PaymentResponse;
import com.yadony.api.payments.events.PaymentEscrowReadyEvent;
import com.stripe.exception.StripeException;
import com.stripe.model.Account;
import com.stripe.model.AccountLink;
import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.PaymentIntent;
import com.stripe.param.AccountCreateParams;
import com.stripe.param.AccountLinkCreateParams;
import com.stripe.param.PaymentIntentCancelParams;
import com.stripe.param.PaymentIntentCreateParams;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    @Mock UserRepository userRepository;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock PaymentRepository paymentRepository;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;

    PaymentService service;
    com.yadony.api.common.CommissionRateResolver commissionRateResolver;
    com.yadony.api.promo.PromoService promoService;
    ConnectAccountProvisioner connectAccountProvisioner;

    private final UUID senderId   = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId      = UUID.randomUUID();
    private final UUID annId      = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        // Écritures conditionnelles de séquestre et de promotion (annulation avant paiement) :
        // ici le paiement est encore PENDING et le bid AWAITING_PAYMENT.
        org.mockito.Mockito.lenient().when(paymentRepository.markCardEscrowIfPending(
                org.mockito.ArgumentMatchers.any())).thenReturn(1);
        org.mockito.Mockito.lenient().when(bidRepository.promoteToEscrowedIfAwaitingPayment(
                org.mockito.ArgumentMatchers.any())).thenReturn(1);
        // Verrou du colis (ordre colis → paiement) : le colis existe.
        org.mockito.Mockito.lenient().when(bidRepository.lockForUpdate(
                org.mockito.ArgumentMatchers.any())).thenReturn(1);
        commissionRateResolver = PaymentServiceTestFactory.stubbedResolver();
        promoService = org.mockito.Mockito.mock(com.yadony.api.promo.PromoService.class);
        connectAccountProvisioner = mock(ConnectAccountProvisioner.class);
        service = new PaymentService(
                userRepository, bidRepository, mock(com.yadony.api.matching.BidGridItemRepository.class), announcementRepository,
                paymentRepository, auditService, eventPublisher,
                PaymentServiceTestFactory.defaultConnectProperties(),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(com.yadony.api.common.stripe.AdminAlertService.class),
                commissionRateResolver, promoService, new StripeGatewayImpl(null),
                PaymentServiceTestFactory.stubbedContacts(), mock(com.yadony.api.voucher.CommissionVoucherService.class), connectAccountProvisioner
);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static void assertYadonyError(ThrowableAssert.ThrowingCallable callable, String expectedErrorCode) {
        Throwable thrown = catchThrowable(callable);
        assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
        assertThat(((YadonyBusinessException) thrown).getErrorCode()).isEqualTo(expectedErrorCode);
    }

    private UserEntity buildUser(UUID id, String firebaseUid) {
        UserEntity u = new UserEntity();
        setId(u, id);
        u.setFirebaseUid(firebaseUid);
        // Identite verifiee par defaut : c'est le cas nominal, et les entrees Connect la
        // reclament (voir requireVerifiedIdentity). Les tests de la barriere elle-meme la
        // remettent explicitement a NOT_STARTED.
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private BidEntity buildBid(BidStatus status) {
        BidEntity b = new BidEntity();
        setId(b, bidId);
        b.setAnnouncementId(annId);
        b.setSenderId(senderId);
        b.setWeightKg(BigDecimal.valueOf(5.0));
        b.setStatus(status);
        return b;
    }

    private AnnouncementEntity buildAnnouncement() {
        AnnouncementEntity ann = new AnnouncementEntity();
        setId(ann, annId);
        ann.setTravelerId(travelerId);
        ann.setPricePerKg(BigDecimal.valueOf(5.0));
        return ann;
    }

    private PaymentEntity buildPayment(PaymentStatus status, String piId) {
        PaymentEntity p = new PaymentEntity();
        setId(p, UUID.randomUUID());
        p.setBidId(bidId);
        p.setStripePaymentIntentId(piId);
        p.setStatus(status);
        p.setAmount(new BigDecimal("25.00"));
        p.setCommissionAmount(new BigDecimal("3.00"));
        return p;
    }

    private void setId(Object entity, UUID id) {
        try {
            Class<?> clazz = entity.getClass();
            Field f = null;
            while (clazz != null) {
                try { f = clazz.getDeclaredField("id"); break; }
                catch (NoSuchFieldException e) { clazz = clazz.getSuperclass(); }
            }
            if (f == null) throw new NoSuchFieldException("id not found in class hierarchy");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (Exception e) {
            throw new RuntimeException("Could not set id via reflection", e);
        }
    }

    // ── createEscrow ──────────────────────────────────────────────────────────

    @Test
    void createEscrow_bidNotFound_throwsNotFound() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "bid-not-found");
    }

    @Test
    void createEscrow_bidNotBelongingToSender_throwsForbidden() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));

        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        bid.setSenderId(UUID.randomUUID()); // different sender
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "forbidden");
    }

    @Test
    void createEscrow_rejectedBid_throwsUnprocessable() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.REJECTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "bid-not-payable");
    }

    @Test
    void createEscrow_alreadyInEscrow_throwsConflict() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        PaymentEntity existing = buildPayment(PaymentStatus.ESCROW, "pi_existing");
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(existing));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "payment-already-completed");
    }

    @Test
    @DisplayName("bid matérialisé depuis un fil : payé sur le fil, jamais un second escrow (brut du fil à grille)")
    void createEscrow_bidMaterializedFromThread_throwsConflictWithoutAnyPayment() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        bid.setLinkedNegotiationThreadId(UUID.randomUUID());
        bid.setCommissionGridId(UUID.randomUUID());
        bid.setNegotiatedNetEur(new BigDecimal("100.00"));
        bid.setNegotiatedGrossEur(new BigDecimal("103.50"));
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "payment-already-completed");
        verify(paymentRepository, never()).findByBidId(any());
        verify(paymentRepository, never()).save(any());
    }

    // Lot B (revue round 3 — inventaire) : POST /payments (PaymentController.createEscrow)
    // appelle ce chemin DIRECTEMENT, sans passer par BidCheckoutService — c'était le seul
    // des trois appelants sans aucune garde de statut d'annonce. Garde centralisée ici,
    // sur OUT_OF_MARKET (REMOVED_BY_ADMIN, CANCELLED, COMPLETED) plutôt que != ACTIVE, pour
    // rester compatible avec negotiationCheckout sur un trajet partagé passé FULL.
    @Test
    void createEscrow_announcementRemovedByAdmin_throwsConflict() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.PENDING);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        ann.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "announcement-not-active");
    }

    // FLUTTER-GA : POST /payments ne doit pas engager une demande après la date limite de dépôt.
    @Test
    void createEscrow_handoverDeadlinePassed_throwsConflict() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        ann.setTimezone("Europe/Paris");
        ann.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(3));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "handover-deadline-passed");
    }

    // FULL ne doit PAS être bloqué ici — preuve apportée côté BidCheckoutServiceTest
    // (negotiationCheckout_announcementFull_isNotBlocked), où PaymentService est mocké :
    // laisser ce test-ci dépasser la garde appellerait le vrai StripeGatewayImpl (aucune
    // clé API en test), un aller-réseau non déterministe à éviter dans ce fichier.

    @Test
    void createEscrow_travelerNotOnboarded_throwsTravelerNotEligible() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        Throwable thrown = catchThrowable(() -> service.createEscrow(request, "uid-sender"));
        assertThat(thrown).isInstanceOf(TravelerNotEligibleForPaymentException.class);
    }

    @Test
    void createEscrow_clientAmountMismatch_throwsUnprocessable() {
        // SECURITE : le montant net est recalculé serveur (5 kg × 5 €/kg = 25,00 €,
        // pas de grid). Un totalNetEur client divergent (0,01 €) doit être rejeté
        // (amount-mismatch) — sinon l'expéditeur ferait sous-payer le voyageur.
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        traveler.setStripeAccountId("acct_ok");
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);
        when(request.getTotalNetEur()).thenReturn(new BigDecimal("0.01"));

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"), "amount-mismatch");
    }

    // ── createConnectAccount ──────────────────────────────────────────────────

    @Test
    void createConnectAccount_userNotFound_throwsNotFound() {
        when(userRepository.findByFirebaseUid("uid-x")).thenReturn(Optional.empty());
        assertYadonyError(() -> service.createConnectAccount("uid-x", null), "user-not-found");
    }

    @Test
    void createConnectAccount_alreadyHasAccount_returnsExisting() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_existing");
        user.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));
        when(userRepository.findByIdForUpdate(senderId)).thenReturn(Optional.of(user));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class)) {
            Account mockAcct = mock(Account.class);
            acctStatic.when(() -> Account.retrieve("acct_existing")).thenReturn(mockAcct);

            ConnectAccountResponse resp = service.createConnectAccount("uid-sender", null);
            assertThat(resp.stripeAccountId()).isEqualTo("acct_existing");
        }
    }

    @Test
    void createConnectAccount_createsNewAccount_setsStatusPending() throws Exception {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setCountry("FR");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));
        when(userRepository.findByIdForUpdate(senderId)).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // La construction des paramètres Stripe est extraite dans
        // ConnectAccountProvisioner — testée isolément par StripeV2AccountProvisionerTest.
        when(connectAccountProvisioner.provision(user, null)).thenReturn("acct_new");

        ConnectAccountResponse resp = service.createConnectAccount("uid-sender", null);
        assertThat(resp.stripeAccountId()).isEqualTo("acct_new");
        assertThat(resp.stripeAccountStatus()).isEqualTo(StripeAccountStatus.PENDING_ONBOARDING);
    }

    // ── Barriere identite verifiee ────────────────────────────────────────────

    @Test
    void createConnectAccount_identityNotVerified_throwsKycRequired() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setCountry("FR");
        user.setKycStatus(KycStatus.NOT_STARTED);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        assertYadonyError(() -> service.createConnectAccount("uid-sender", null), "kyc-required");
        // Rien ne doit avoir ete tente cote Stripe : la barriere precede le provisioning.
        verifyNoInteractions(connectAccountProvisioner);
        verify(userRepository, never()).save(any());
    }

    @Test
    void createConnectAccount_identityRejected_throwsKycRequired() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setCountry("FR");
        user.setKycStatus(KycStatus.REJECTED);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        assertYadonyError(() -> service.createConnectAccount("uid-sender", null), "kyc-required");
    }

    @Test
    void createConnectAccount_identityPending_throwsKycRequired() {
        // PENDING n'est pas VERIFIED : une verification en cours n'ouvre aucun droit.
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setCountry("FR");
        user.setKycStatus(KycStatus.PENDING);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        assertYadonyError(() -> service.createConnectAccount("uid-sender", null), "kyc-required");
    }

    @Test
    void createOnboardingLink_identityNotVerified_throwsKycRequired() {
        // Second point d'entree : un compte cree avant la regle, ou dont la verification a
        // ete rejetee depuis, ne doit pas pouvoir reprendre son onboarding Stripe.
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_123");
        user.setKycStatus(KycStatus.NOT_STARTED);
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        assertYadonyError(() -> service.createOnboardingLink("uid-sender"), "kyc-required");
    }

    // ── createOnboardingLink ──────────────────────────────────────────────────

    @Test
    void createOnboardingLink_noStripeAccount_throwsConflict() {
        UserEntity user = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));
        assertYadonyError(() -> service.createOnboardingLink("uid-sender"), "stripe-account-required");
    }

    @Test
    void createOnboardingLink_success_returnsUrl() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_123");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        try (MockedStatic<AccountLink> linkStatic = mockStatic(AccountLink.class)) {
            AccountLink link = mock(AccountLink.class);
            when(link.getUrl()).thenReturn("https://connect.stripe.com/onboarding");
            linkStatic.when(() -> AccountLink.create(any(AccountLinkCreateParams.class))).thenReturn(link);

            OnboardingLinkResponse resp = service.createOnboardingLink("uid-sender");
            assertThat(resp.url()).isEqualTo("https://connect.stripe.com/onboarding");
        }
    }

    @Test
    void createOnboardingLink_stripeAccountMissing_resetsAndThrowsConflict() throws Exception {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_deleted");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(user));

        try (MockedStatic<AccountLink> linkStatic = mockStatic(AccountLink.class)) {
            com.stripe.exception.InvalidRequestException missing =
                    new com.stripe.exception.InvalidRequestException("No such account",
                            "acct_deleted", null, "resource_missing", 404, null);
            linkStatic.when(() -> AccountLink.create(any(AccountLinkCreateParams.class)))
                    .thenThrow(missing);
            assertYadonyError(() -> service.createOnboardingLink("uid-sender"), "stripe-account-invalid");
            assertThat(user.getStripeAccountId()).isNull();
            assertThat(user.getStripeAccountStatus()).isEqualTo(StripeAccountStatus.NOT_CREATED);
            verify(userRepository).save(user);
        }
    }

    // ── Webhook handlers (package-private, called directly) ──────────────────

    @Test
    void handleAccountUpdated_chargesEnabled_setsOnboarded() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_123");
        user.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);

        Account mockAccount = mock(Account.class);
        when(mockAccount.getChargesEnabled()).thenReturn(true);
        when(mockAccount.getPayoutsEnabled()).thenReturn(true);
        when(mockAccount.getId()).thenReturn("acct_123");

        Event mockEvent = buildEventWith("account.updated", mockAccount);
        when(userRepository.findByStripeAccountId("acct_123")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.handleAccountUpdated(mockEvent);

        assertThat(user.getStripeAccountStatus()).isEqualTo(StripeAccountStatus.ONBOARDING_COMPLETE);
        assertThat(user.getStripeOnboardingCompletedAt()).isNotNull();
        verify(auditService).log(eq("USER"), any(), eq("STRIPE_ONBOARDING_COMPLETE"), any(), any());
        verify(eventPublisher).publishEvent(any(com.yadony.api.payments.events.StripeOnboardingCompletedEvent.class));
    }

    @Test
    void handleAccountUpdated_chargesEnabled_alreadyOnboarded_idempotent() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_123");
        user.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

        Account mockAccount = mock(Account.class);
        when(mockAccount.getChargesEnabled()).thenReturn(true);
        when(mockAccount.getPayoutsEnabled()).thenReturn(true);
        when(mockAccount.getId()).thenReturn("acct_123");

        Event mockEvent = buildEventWith("account.updated", mockAccount);
        when(userRepository.findByStripeAccountId("acct_123")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.handleAccountUpdated(mockEvent);

        verify(eventPublisher, never()).publishEvent(any(com.yadony.api.payments.events.StripeOnboardingCompletedEvent.class));
        verify(auditService, never()).log(any(), any(), eq("STRIPE_ONBOARDING_COMPLETE"), any(), any());
    }

    @Test
    void handleAccountUpdated_chargesDisabled_noDisabledReason_doesNothing() {
        UserEntity user = buildUser(senderId, "uid-sender");
        user.setStripeAccountId("acct_pending");
        user.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);

        Account mockAccount = mock(Account.class);
        when(mockAccount.getChargesEnabled()).thenReturn(false);
        when(mockAccount.getPayoutsEnabled()).thenReturn(false);
        when(mockAccount.getId()).thenReturn("acct_pending");
        when(mockAccount.getRequirements()).thenReturn(null);

        Event mockEvent = buildEventWith("account.updated", mockAccount);
        when(userRepository.findByStripeAccountId("acct_pending")).thenReturn(Optional.of(user));

        service.handleAccountUpdated(mockEvent);

        verify(userRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void handlePaymentEscrowActive_pendingPayment_movesToEscrow() {
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_escrow");

        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_escrow");
        when(mockPi.getAmountCapturable()).thenReturn(2500L);

        Event mockEvent = buildEventWith("payment_intent.amount_capturable_updated", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_escrow")).thenReturn(Optional.of(payment));

        service.handlePaymentEscrowActive(mockEvent);

        verify(paymentRepository).markCardEscrowIfPending(payment.getId());
        verify(eventPublisher).publishEvent(any(PaymentEscrowReadyEvent.class));
        verify(auditService).log(eq("PAYMENT"), any(), eq("PAYMENT_ESCROW_ACTIVE"), any(), any());
    }

    /** Annulation avant paiement : l'autorisation tardive est libérée, jamais de séquestre ni de promotion. */
    @Test
    void handlePaymentEscrowActive_cancelledPayment_releasesAuthorization_neverPromotes() {
        LateAuthorizationReleaser releaser = mock(LateAuthorizationReleaser.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lateAuthorizationReleaser", releaser);
        PaymentEntity payment = buildPayment(PaymentStatus.CANCELLED, "pi_late");
        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_late");
        Event mockEvent = buildEventWith("payment_intent.amount_capturable_updated", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_late")).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.CANCELLED));

        service.handlePaymentEscrowActive(mockEvent);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        verify(releaser).release(payment.getId(), "pi_late", payment.getBidId(), PaymentStatus.CANCELLED);
        verify(paymentRepository, never()).markCardEscrowIfPending(any());
        verify(bidRepository, never()).findByPaymentIntentId(any());
        verifyNoInteractions(eventPublisher);
    }

    /** Course : le paiement lu PENDING a été annulé avant l'écriture ; rien n'est ressuscité. */
    @Test
    void handlePaymentEscrowActive_claimLostToConcurrentCancel_neverEscrow() {
        LateAuthorizationReleaser releaser = mock(LateAuthorizationReleaser.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lateAuthorizationReleaser", releaser);
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_race");
        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_race");
        when(mockPi.getLatestCharge()).thenReturn("ch_race");
        Event mockEvent = buildEventWith("payment_intent.amount_capturable_updated", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_race")).thenReturn(Optional.of(payment));
        when(paymentRepository.markCardEscrowIfPending(payment.getId())).thenReturn(0);
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.CANCELLED));

        service.handlePaymentEscrowActive(mockEvent);

        verify(paymentRepository, never()).save(any());
        verify(paymentRepository).setStripeChargeIdIfMissing(payment.getId(), "ch_race");
        verify(releaser).release(payment.getId(), "pi_race", payment.getBidId(), PaymentStatus.CANCELLED);
        verify(bidRepository, never()).findByPaymentIntentId(any());
        verifyNoInteractions(eventPublisher);
    }

    /** Webhook rejoué sur un paiement déjà remboursé : pas d'exception (200), pas de promotion. */
    @Test
    void handlePaymentEscrowActive_refundedPayment_replayed_noThrow_noPromotion() {
        LateAuthorizationReleaser releaser = mock(LateAuthorizationReleaser.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lateAuthorizationReleaser", releaser);
        PaymentEntity payment = buildPayment(PaymentStatus.REFUNDED, "pi_ref");
        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_ref");
        Event mockEvent = buildEventWith("payment_intent.amount_capturable_updated", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_ref")).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.REFUNDED));

        org.assertj.core.api.Assertions.assertThatCode(() -> service.handlePaymentEscrowActive(mockEvent))
                .doesNotThrowAnyException();

        verify(releaser).release(payment.getId(), "pi_ref", payment.getBidId(), PaymentStatus.REFUNDED);
        verify(bidRepository, never()).findByPaymentIntentId(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void confirmBidPayment_promotionLostToCancellation_returnsFalse() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_lost");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_lost")).thenReturn(Optional.of(bid));
        when(bidRepository.promoteToEscrowedIfAwaitingPayment(bid.getId())).thenReturn(0);
        when(bidRepository.findStatusById(bidId)).thenReturn(Optional.of(BidStatus.CANCELLED));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_lost")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isFalse();
        }
    }

    @Test
    void confirmBidPayment_promotedConcurrentlyByWebhook_returnsTrue() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_wh");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_wh")).thenReturn(Optional.of(bid));
        when(bidRepository.promoteToEscrowedIfAwaitingPayment(bid.getId())).thenReturn(0);
        when(bidRepository.findStatusById(bidId)).thenReturn(Optional.of(BidStatus.PAYMENT_ESCROWED));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_wh")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isTrue();
        }
        // Le webhook a déjà publié : la confirmation ne republie rien (une seule push « Transport payé »).
        verify(eventPublisher, never()).publishEvent(any(com.yadony.api.matching.events.BidCreatedEvent.class));
    }

    // ── Ordre des verrous colis → paiement (YADONY-BACK-STAGING-18, PROD_CHECKLIST 9.25) ──

    @Test
    void confirmBidPayment_locksTheBidBeforeAnyPaymentWrite() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_order");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_order")).thenReturn(Optional.of(bid));
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_order");
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.ESCROW));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(buildAnnouncement()));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            when(pi.getId()).thenReturn("pi_order");
            piStatic.when(() -> PaymentIntent.retrieve("pi_order")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isTrue();
        }
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository, paymentRepository);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(paymentRepository).findByBidId(bidId);
        order.verify(paymentRepository).markCardEscrowIfPending(payment.getId());
        order.verify(bidRepository).promoteToEscrowedIfAwaitingPayment(bidId);
    }

    @Test
    void confirmBidPayment_bidPromotedDuringTheStripeCall_returnsTrueWithoutWriting() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_race");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        jakarta.persistence.EntityManager em = mock(jakarta.persistence.EntityManager.class);
        when(em.contains(bid)).thenReturn(true);
        // Relu sous verrou : le webhook a promu le colis pendant l'appel Stripe.
        org.mockito.Mockito.doAnswer(inv -> {
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);
            return null;
        }).when(em).refresh(bid);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "entityManager", em);

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_race")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isTrue();
        }
        verify(bidRepository).lockForUpdate(bidId);
        verify(paymentRepository, never()).markCardEscrowIfPending(any());
        verify(bidRepository, never()).promoteToEscrowedIfAwaitingPayment(any());
    }

    @Test
    void confirmBidPayment_bidCancelledOrRepricedDuringTheStripeCall_returnsFalseWithoutWriting() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_old");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        jakarta.persistence.EntityManager em = mock(jakarta.persistence.EntityManager.class);
        when(em.contains(bid)).thenReturn(true);
        // Nouveau checkout entre-temps : autre PaymentIntent sur le colis.
        org.mockito.Mockito.doAnswer(inv -> {
            bid.setPaymentIntentId("pi_new");
            return null;
        }).when(em).refresh(bid);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "entityManager", em);

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_old")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isFalse();
        }
        verify(paymentRepository, never()).findByBidId(any());
        verify(paymentRepository, never()).markCardEscrowIfPending(any());
    }

    @Test
    void confirmBidPayment_bidSoftDeletedDuringTheStripeCall_returnsFalseWithoutWriting() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_gone");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        // Abandon AWAITING_PAYMENT expiré pendant l'appel Stripe : le filtre deleted_at ne
        // verrouille plus aucune ligne.
        when(bidRepository.lockForUpdate(bidId)).thenReturn(0);
        jakarta.persistence.EntityManager em = mock(jakarta.persistence.EntityManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "entityManager", em);

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_gone")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isFalse();
        }
        verify(em, never()).refresh(any());
        verify(paymentRepository, never()).markCardEscrowIfPending(any());
        verify(bidRepository, never()).promoteToEscrowedIfAwaitingPayment(any());
    }

    @Test
    void confirmBidPayment_rowVanishedAtRefresh_returnsFalseInsteadOf500() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_vanished");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        jakarta.persistence.EntityManager em = mock(jakarta.persistence.EntityManager.class);
        when(em.contains(bid)).thenReturn(true);
        org.mockito.Mockito.doThrow(new jakarta.persistence.EntityNotFoundException("gone")).when(em).refresh(bid);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "entityManager", em);

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_vanished")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isFalse();
        }
        verify(paymentRepository, never()).markCardEscrowIfPending(any());
    }

    @Test
    void confirmBidPaymentWithinCaller_delegatesToConfirmBidPayment() {
        BidEntity bid = buildBid(BidStatus.PAYMENT_ESCROWED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        assertThat(service.confirmBidPaymentWithinCaller(bidId)).isTrue();
    }

    @Test
    void lockBidOfPayment_locksThePaymentsBid_orNothing() {
        UUID withBid = UUID.randomUUID();
        UUID withoutBid = UUID.randomUUID();
        when(paymentRepository.findBidIdById(withBid)).thenReturn(Optional.of(bidId));
        when(paymentRepository.findBidIdById(withoutBid)).thenReturn(Optional.empty());

        service.lockBidOfPayment(withBid);
        service.lockBidOfPayment(withoutBid);

        verify(bidRepository, times(1)).lockForUpdate(any());
        verify(bidRepository).lockForUpdate(bidId);
    }

    @Test
    void applyPaymentEscrowActive_realignsTheSessionEntity_neverSavesIt() {
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_realign");
        when(paymentRepository.findBidIdByStripePaymentIntentId("pi_realign")).thenReturn(Optional.of(bidId));
        when(paymentRepository.findByStripePaymentIntentId("pi_realign")).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.ESCROW));
        jakarta.persistence.EntityManager em = mock(jakarta.persistence.EntityManager.class);
        when(em.contains(payment)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "entityManager", em);
        PaymentIntent pi = mock(PaymentIntent.class);
        when(pi.getId()).thenReturn("pi_realign");
        when(pi.getLatestCharge()).thenReturn("ch_realign");
        when(pi.getMetadata()).thenReturn(java.util.Map.of());

        service.applyPaymentEscrowActive(pi);

        verify(paymentRepository).setStripeChargeIdIfMissing(payment.getId(), "ch_realign");
        verify(em).refresh(payment);
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void applyPaymentEscrowActive_locksTheBidOfThePayment_beforeWritingIt() {
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_wh_order");
        when(paymentRepository.findBidIdByStripePaymentIntentId("pi_wh_order")).thenReturn(Optional.of(bidId));
        when(paymentRepository.findByStripePaymentIntentId("pi_wh_order")).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.ESCROW));
        PaymentIntent pi = mock(PaymentIntent.class);
        when(pi.getId()).thenReturn("pi_wh_order");
        when(pi.getMetadata()).thenReturn(java.util.Map.of());

        service.applyPaymentEscrowActive(pi);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(bidRepository, paymentRepository);
        order.verify(bidRepository).lockForUpdate(bidId);
        order.verify(paymentRepository).findByStripePaymentIntentId("pi_wh_order");
        order.verify(paymentRepository).markCardEscrowIfPending(payment.getId());
        verify(bidRepository, never()).findIdByPaymentIntentId(any());
    }

    @Test
    void applyPaymentEscrowActive_paymentWithoutBid_locksTheBidCarryingThePaymentIntent() {
        UUID otherBid = UUID.randomUUID();
        when(paymentRepository.findBidIdByStripePaymentIntentId("pi_nobid")).thenReturn(Optional.empty());
        when(bidRepository.findIdByPaymentIntentId("pi_nobid")).thenReturn(Optional.of(otherBid));
        when(paymentRepository.findByStripePaymentIntentId("pi_nobid")).thenReturn(Optional.empty());
        PaymentIntent pi = mock(PaymentIntent.class);
        when(pi.getId()).thenReturn("pi_nobid");
        when(pi.getMetadata()).thenReturn(java.util.Map.of());

        service.applyPaymentEscrowActive(pi);

        verify(bidRepository).lockForUpdate(otherBid);
    }

    @Test
    void applyPaymentEscrowActive_noBidAtAll_takesNoBidLock() {
        when(paymentRepository.findBidIdByStripePaymentIntentId("pi_none")).thenReturn(Optional.empty());
        when(bidRepository.findIdByPaymentIntentId("pi_none")).thenReturn(Optional.empty());
        when(paymentRepository.findByStripePaymentIntentId("pi_none")).thenReturn(Optional.empty());
        PaymentIntent pi = mock(PaymentIntent.class);
        when(pi.getId()).thenReturn("pi_none");
        when(pi.getMetadata()).thenReturn(java.util.Map.of());

        service.applyPaymentEscrowActive(pi);

        verify(bidRepository, never()).lockForUpdate(any());
    }

    @Test
    void confirmBidPayment_paymentCancelledMeanwhile_releasesAndReturnsFalse() {
        LateAuthorizationReleaser releaser = mock(LateAuthorizationReleaser.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lateAuthorizationReleaser", releaser);
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_c");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        PaymentEntity payment = buildPayment(PaymentStatus.CANCELLED, "pi_c");
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(payment));
        when(paymentRepository.findStatusById(payment.getId())).thenReturn(Optional.of(PaymentStatus.CANCELLED));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_c")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isFalse();
        }
        assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
        verify(releaser).release(payment.getId(), "pi_c", payment.getBidId(), PaymentStatus.CANCELLED);
        verify(bidRepository, never()).promoteToEscrowedIfAwaitingPayment(any());
    }

    @Test
    void handlePaymentEscrowActive_nonPendingPayment_doesNothing() {
        PaymentEntity payment = buildPayment(PaymentStatus.ESCROW, "pi_already_escrow");

        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_already_escrow");

        Event mockEvent = buildEventWith("payment_intent.amount_capturable_updated", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_already_escrow")).thenReturn(Optional.of(payment));

        service.handlePaymentEscrowActive(mockEvent);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.ESCROW); // unchanged
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void handlePaymentFailed_pendingPayment_marksAsFailed() {
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_failed");

        PaymentIntent mockPi = mock(PaymentIntent.class);
        when(mockPi.getId()).thenReturn("pi_failed");

        Event mockEvent = buildEventWith("payment_intent.payment_failed", mockPi);
        when(paymentRepository.findByStripePaymentIntentId("pi_failed")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.handlePaymentFailed(mockEvent);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        verify(auditService).log(eq("PAYMENT"), any(), eq("PAYMENT_FAILED"), any(), any());
    }

    @Test
    void handleChargeRefunded_marksAsRefunded() {
        PaymentEntity payment = buildPayment(PaymentStatus.ESCROW, "pi_refund");

        Charge mockCharge = mock(Charge.class);
        when(mockCharge.getPaymentIntent()).thenReturn("pi_refund");

        Event mockEvent = buildEventWith("charge.refunded", mockCharge);
        when(paymentRepository.findByStripePaymentIntentId("pi_refund")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.handleChargeRefunded(mockEvent);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        verify(auditService).log(eq("PAYMENT"), any(), eq("PAYMENT_REFUNDED"), any(), any());
    }

    @Test
    void handleChargeRefunded_alreadyRefunded_idempotent() {
        // Rejeu d'un charge.refunded sur un paiement déjà REFUNDED : le montant remboursé
        // (absolu, cumulé) est ré-enregistré à l'identique — aucun changement de statut,
        // aucun nouvel audit PAYMENT_REFUNDED (idempotence de la nouvelle machine à états).
        PaymentEntity payment = buildPayment(PaymentStatus.REFUNDED, "pi_already_refunded");
        payment.setRefundedAmount(new BigDecimal("30.00"));

        Charge mockCharge = mock(Charge.class);
        when(mockCharge.getPaymentIntent()).thenReturn("pi_already_refunded");
        when(mockCharge.getAmount()).thenReturn(3000L);
        when(mockCharge.getAmountRefunded()).thenReturn(3000L);

        Event mockEvent = buildEventWith("charge.refunded", mockCharge);
        when(paymentRepository.findByStripePaymentIntentId("pi_already_refunded")).thenReturn(Optional.of(payment));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.handleChargeRefunded(mockEvent);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED); // inchangé
        assertThat(payment.getRefundedAmount()).isEqualByComparingTo("30.00");
        verify(auditService, never()).log(eq("PAYMENT"), any(), eq("PAYMENT_REFUNDED"), any(), any());
    }

    @Test
    void handleChargeRefunded_noPaymentIntentId_ignores() {
        Charge mockCharge = mock(Charge.class);
        when(mockCharge.getPaymentIntent()).thenReturn(null);

        Event mockEvent = buildEventWith("charge.refunded", mockCharge);

        service.handleChargeRefunded(mockEvent);

        verifyNoInteractions(paymentRepository);
    }

    // ── getPaymentStatusForBid ────────────────────────────────────────────────

    @Test
    void getPaymentStatusForBid_noPayment_returnsEmpty() {
        UserEntity caller = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(caller));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        AnnouncementEntity ann = buildAnnouncement();
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        assertThat(service.getPaymentStatusForBid(bidId, "uid-sender")).isEmpty();
    }

    @Test
    void getPaymentStatusForBid_withPayment_returnsResponse() {
        UserEntity caller = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(caller));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        AnnouncementEntity ann = buildAnnouncement();
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        PaymentEntity payment = buildPayment(PaymentStatus.ESCROW, null);
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(payment));

        Optional<PaymentResponse> resp = service.getPaymentStatusForBid(bidId, "uid-sender");

        assertThat(resp).isPresent();
        assertThat(resp.get().getStatus()).isEqualTo("ESCROW");
        assertThat(resp.get().getAmount()).isEqualByComparingTo(new BigDecimal("25.00"));
    }

    @Test
    void getPaymentStatusForBid_negotiationFlow_fallsBackToThreadPayment() {
        // Régression : un envoi issu d'une négociation (trajet dédié/lié payé Stripe)
        // a son paiement escrow rattaché au thread, avec bid_id NULL. La recherche par
        // bidId échoue → on doit retomber sur le paiement du thread, sinon l'écran
        // affiche à tort « Payer mon envoi » alors que c'est déjà payé.
        UUID threadId = UUID.randomUUID();
        UserEntity caller = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(caller));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        bid.setLinkedNegotiationThreadId(threadId);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        AnnouncementEntity ann = buildAnnouncement();
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        PaymentEntity payment = buildPayment(PaymentStatus.ESCROW, "pi_123");
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(payment));

        Optional<PaymentResponse> resp = service.getPaymentStatusForBid(bidId, "uid-sender");

        assertThat(resp).isPresent();
        assertThat(resp.get().getStatus()).isEqualTo("ESCROW");
    }

    // ── confirmBidPayment ─────────────────────────────────────────────────────

    @Test
    void confirmBidPayment_promotes_when_PI_requires_capture() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_test");
        AnnouncementEntity ann = buildAnnouncement();
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Dakar");
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setFirstName("Marie");

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_test")).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_test")).thenReturn(pi);

            boolean result = service.confirmBidPayment(bidId);

            assertThat(result).isTrue();
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PAYMENT_ESCROWED);
            verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.BidCreatedEvent.class));
        }
    }

    /**
     * Tâche B2 : plus de repli "Un expéditeur" en dur ici — buildUser() ne pose aucun
     * prénom, l'événement doit porter null (le rendu du repli générique, dans la langue
     * du destinataire, est délégué à NotificationTexts.newBid via NotificationDispatcher).
     */
    @Test
    void confirmBidPayment_promotesWithoutSenderFirstName_eventCarriesNullSenderName() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_test");
        AnnouncementEntity ann = buildAnnouncement();
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Dakar");
        UserEntity sender = buildUser(senderId, "uid-sender");

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_test")).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_test")).thenReturn(pi);

            service.confirmBidPayment(bidId);

            var eventCaptor = org.mockito.ArgumentCaptor.forClass(com.yadony.api.matching.events.BidCreatedEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getValue().getSenderFirstName()).isNull();
            // Demande à prix ferme : « Nouvelle demande d'envoi », pas « Transport payé ».
            assertThat(eventCaptor.getValue().isNegotiated()).isFalse();
        }
    }

    /**
     * Recette staging du 15/12 : prix convenu dans le fil du trajet (colis ordinaire ou achat en ligne), payé par
     * carte puis confirmé par l'app. L'événement de la promotion le dit, pour que le voyageur reçoive « Paiement
     * reçu ». C'est le seul signal de ce chemin : confirm-payment ne publie pas PaymentEscrowReadyEvent.
     */
    @Test
    void confirmBidPayment_negotiatedPrice_eventMarkedNegotiated_andNoEscrowReadyEvent() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_nego");
        bid.setNegotiatedGrossEur(new BigDecimal("45.00"));
        bid.setNegotiatedNetEur(new BigDecimal("40.00"));
        AnnouncementEntity ann = buildAnnouncement();
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Dakar");

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_nego")).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(userRepository.findById(senderId)).thenReturn(Optional.of(buildUser(senderId, "uid-sender")));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_capture");
            piStatic.when(() -> PaymentIntent.retrieve("pi_nego")).thenReturn(pi);

            assertThat(service.confirmBidPayment(bidId)).isTrue();
        }

        var eventCaptor = org.mockito.ArgumentCaptor.forClass(com.yadony.api.matching.events.BidCreatedEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().isNegotiated()).isTrue();
        assertThat(eventCaptor.getValue().getTravelerId()).isEqualTo(travelerId);
        assertThat(eventCaptor.getValue().getBidId()).isEqualTo(bidId);
        verify(eventPublisher, never()).publishEvent(any(PaymentEscrowReadyEvent.class));
    }

    @Test
    void confirmBidPayment_idempotent_when_already_PAYMENT_ESCROWED() {
        BidEntity bid = buildBid(BidStatus.PAYMENT_ESCROWED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        boolean result = service.confirmBidPayment(bidId);

        assertThat(result).isTrue();
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void confirmBidPayment_returns_false_when_bid_in_other_status() {
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        boolean result = service.confirmBidPayment(bidId);

        assertThat(result).isFalse();
    }

    @Test
    void confirmBidPayment_returns_false_when_PI_status_unknown() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_test");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getStatus()).thenReturn("requires_payment_method");
            piStatic.when(() -> PaymentIntent.retrieve("pi_test")).thenReturn(pi);

            boolean result = service.confirmBidPayment(bidId);

            assertThat(result).isFalse();
            assertThat(bid.getStatus()).isEqualTo(BidStatus.AWAITING_PAYMENT);
        }
    }

    @Test
    void confirmBidPayment_throws_when_bid_not_found() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        assertYadonyError(() -> service.confirmBidPayment(bidId), "bid-not-found");
    }

    @Test
    void confirmBidPayment_returns_false_when_no_payment_intent_id() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        // paymentIntentId left null
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        boolean result = service.confirmBidPayment(bidId);

        assertThat(result).isFalse();
    }

    @Test
    void confirmBidPayment_throws_502_when_stripe_fails() throws StripeException {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_test");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            StripeException ex = mock(StripeException.class);
            when(ex.getMessage()).thenReturn("network down");
            piStatic.when(() -> PaymentIntent.retrieve("pi_test")).thenThrow(ex);

            assertYadonyError(() -> service.confirmBidPayment(bidId), "stripe-error");
        }
    }

    @Test
    void handlePaymentEscrowActive_deserializerEmpty_fallbackToApiSetsEscrow() {
        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_fallback");

        Event event = mock(Event.class);
        lenient().when(event.getId()).thenReturn("evt_test_fallback");
        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);
        when(deserializer.getObject()).thenReturn(Optional.empty());
        when(deserializer.getRawJson()).thenReturn("{\"id\":\"pi_fallback\"}");

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_fallback");
            when(mockPi.getAmountCapturable()).thenReturn(8400L);
            when(mockPi.getLatestCharge()).thenReturn(null);
            when(mockPi.getMetadata()).thenReturn(new java.util.HashMap<>());
            piStatic.when(() -> PaymentIntent.retrieve("pi_fallback")).thenReturn(mockPi);

            when(paymentRepository.findByStripePaymentIntentId("pi_fallback")).thenReturn(Optional.of(payment));
            when(bidRepository.findByPaymentIntentId("pi_fallback")).thenReturn(Optional.empty());

            service.handlePaymentEscrowActive(event);
        }

        verify(paymentRepository).markCardEscrowIfPending(payment.getId());
        verify(eventPublisher).publishEvent(any(PaymentEscrowReadyEvent.class));
        verify(auditService).log(eq("PAYMENT"), any(), eq("PAYMENT_ESCROW_ACTIVE"), any(), any());
    }

    @Test
    void confirmBidPayment_requiresCapture_alsoSetsPaymentToEscrow() {
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setPaymentIntentId("pi_test2");
        AnnouncementEntity ann = buildAnnouncement();
        ann.setDepartureCity("Paris");
        ann.setArrivalCity("Dakar");
        UserEntity sender = buildUser(senderId, "uid-sender");

        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(bidRepository.findByPaymentIntentId("pi_test2")).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));

        PaymentEntity payment = buildPayment(PaymentStatus.PENDING, "pi_test2");
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.of(payment));

        try (MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent pi = mock(PaymentIntent.class);
            when(pi.getId()).thenReturn("pi_test2");
            when(pi.getStatus()).thenReturn("requires_capture");
            when(pi.getLatestCharge()).thenReturn("ch_test2");
            piStatic.when(() -> PaymentIntent.retrieve("pi_test2")).thenReturn(pi);

            boolean result = service.confirmBidPayment(bidId);

            assertThat(result).isTrue();
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PAYMENT_ESCROWED);
            verify(paymentRepository).markCardEscrowIfPending(payment.getId());
            verify(paymentRepository).setStripeChargeIdIfMissing(payment.getId(), "ch_test2");
            verify(paymentRepository, never()).save(payment);
            verify(auditService).log(eq("PAYMENT"), any(), eq("PAYMENT_ESCROW_ACTIVE"), any(), any());
        }
    }

    // ── createNegotiationEscrow (Model B) ─────────────────────────────────────

    @org.junit.jupiter.params.ParameterizedTest(name = "paypalEnabled={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void createNegotiationEscrow_usesServerCadOneToOne_withoutFxQuote(boolean paypalEnabled) throws Exception {
        // YADONY-FLUTTER-PROD-10/11 : PayPal seulement quand le drapeau est actif.
        service.setPaypalEnabled(paypalEnabled);
        UUID threadId = UUID.randomUUID();

        // sender and traveler
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing"); // évite Customer.create (statique non mocké)
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        // net = 35 €, rate = 0.12 → gross = 39.20 €, commission = 4.20 €
        BigDecimal netAmount = new BigDecimal("35.00");

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {

            // PaymentIntent.create — capture the params
            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_negotiation_123");
            when(mockPi.getClientSecret()).thenReturn("pi_negotiation_123_secret");

            java.util.concurrent.atomic.AtomicReference<PaymentIntentCreateParams> capturedParams =
                    new java.util.concurrent.atomic.AtomicReference<>();
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class)))
                    .thenAnswer(inv -> {
                        capturedParams.set(inv.getArgument(0));
                        return mockPi;
                    });

            PaymentResponse resp = service.createNegotiationEscrow(
                    threadId, senderId, travelerId, netAmount, null, "CAD");

            // Modèle "separate charges and transfers" : on encaisse le gross sur la
            // plateforme, SANS application_fee_amount ni transfer_data (Stripe rejette
            // application_fee_amount sans transfer_data). La commission est versée
            // implicitement via le Transfer(net) à la livraison (DeliveryEventListener).
            PaymentIntentCreateParams params = capturedParams.get();
            assertThat(params).isNotNull();
            assertThat(params.getAmount()).isEqualTo(3920L);               // 39.20 CAD, sans conversion
            assertThat(params.getCurrency()).isEqualTo("cad");
            assertThat(params.getExtraParams()).isNullOrEmpty();
            assertThat(params.getMetadata()).doesNotContainKeys("fx_quote_id", "fx_exchange_rate");
            assertThat(params.getApplicationFeeAmount()).isNull();         // PAS de fee ici
            assertThat(params.getTransferData()).isNull();                 // pas de destination charge
            assertThat(params.getOnBehalfOf()).isNull();                   // retiré (incompatible PayPal)
            if (paypalEnabled) {
                assertThat(params.getPaymentMethodTypes()).containsExactly("card", "paypal");
                // Page PayPal dans la langue de l'expéditeur, FR par défaut (FLUTTER-NT)
                assertThat(((PaymentIntentCreateParams.PaymentMethodOptions.Paypal)
                        params.getPaymentMethodOptions().getPaypal()).getPreferredLocale())
                        .isEqualTo(PaymentIntentCreateParams.PaymentMethodOptions.Paypal.PreferredLocale.FR_FR);
            } else {
                assertThat(params.getPaymentMethodTypes()).containsExactly("card");
                assertThat(params.getPaymentMethodOptions()).isNull();
            }

            // L'entité paiement enregistre toujours gross + commission : la commission
            // sert au calcul du Transfer(net = gross - commission) à la livraison.
            assertThat(resp.getAmount()).isEqualByComparingTo(new BigDecimal("39.20"));
            assertThat(resp.getCommissionAmount()).isEqualByComparingTo(new BigDecimal("4.20"));
            assertThat(resp.getCurrency()).isEqualTo("cad");

            var paymentCaptor = org.mockito.ArgumentCaptor.forClass(PaymentEntity.class);
            verify(paymentRepository).save(paymentCaptor.capture());
            PaymentEntity saved = paymentCaptor.getValue();
            assertThat(saved.getAmount()).isEqualByComparingTo("39.20");
            assertThat(saved.getCommissionAmount()).isEqualByComparingTo("4.20");
            assertThat(saved.getCurrency()).isEqualTo("CAD");
            assertThat(saved.getStripeFxQuoteId()).isNull();
            assertThat(saved.getFxExchangeRate()).isNull();
            assertThat(saved.getFxQuoteExpiresAt()).isNull();
        }
    }

    @Test
    void createNegotiationEscrow_proceedsRegardlessOfSendersCurrentCurrencyPreference() {
        // Lot 2 (gel devise au premier mouvement) : plus de comparaison entre la devise
        // du fil (serverCurrency, figée à l'ouverture) et la préférence *courante* de
        // l'expéditeur. La négociation avance jusqu'à la recherche du voyageur au lieu
        // d'échouer sur un ancien "currency-mismatch".
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));

        Throwable thrown = catchThrowable(() -> service.createNegotiationEscrow(
                threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR"));

        assertThat(thrown).isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        assertThat(((com.yadony.api.common.YadonyBusinessException) thrown).getErrorCode())
                .isEqualTo("traveler-not-found");
        verify(userRepository).findById(travelerId);
    }

    @Test
    void createNegotiationEscrow_attachesExistingSenderCustomer() throws Exception {
        // Cartes enregistrées dans la PaymentSheet native : Stripe exige que le customer
        // propriétaire du payment_method soit attaché au PaymentIntent. Sans lui, payer
        // une négociation avec une carte enregistrée est rejeté par Stripe.
        UUID threadId = UUID.randomUUID();

        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {

            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_negotiation_123");
            when(mockPi.getClientSecret()).thenReturn("pi_negotiation_123_secret");

            java.util.concurrent.atomic.AtomicReference<PaymentIntentCreateParams> capturedParams =
                    new java.util.concurrent.atomic.AtomicReference<>();
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class)))
                    .thenAnswer(inv -> {
                        capturedParams.set(inv.getArgument(0));
                        return mockPi;
                    });

            service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR");

            assertThat(capturedParams.get().getCustomer()).isEqualTo("cus_existing");
            // Customer déjà existant → jamais recréé
            verify(userRepository, never()).save(sender);
        }
    }

    @Test
    void createNegotiationEscrow_noSenderCustomer_createsAndPersistsCustomer() throws Exception {
        UUID threadId = UUID.randomUUID();

        UserEntity sender = buildUser(senderId, "uid-sender");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class);
             MockedStatic<com.stripe.model.Customer> custStatic =
                     mockStatic(com.stripe.model.Customer.class)) {

            com.stripe.model.Customer mockCustomer = mock(com.stripe.model.Customer.class);
            when(mockCustomer.getId()).thenReturn("cus_created");
            custStatic.when(() -> com.stripe.model.Customer.create(
                            any(com.stripe.param.CustomerCreateParams.class)))
                    .thenReturn(mockCustomer);

            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_negotiation_123");
            when(mockPi.getClientSecret()).thenReturn("pi_negotiation_123_secret");

            java.util.concurrent.atomic.AtomicReference<PaymentIntentCreateParams> capturedParams =
                    new java.util.concurrent.atomic.AtomicReference<>();
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class)))
                    .thenAnswer(inv -> {
                        capturedParams.set(inv.getArgument(0));
                        return mockPi;
                    });

            service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR");

            assertThat(capturedParams.get().getCustomer()).isEqualTo("cus_created");
            assertThat(sender.getStripeCustomerId()).isEqualTo("cus_created");
            verify(userRepository).save(sender);
        }
    }

    @Test
    void createNegotiationEscrow_travelerNotOnboarded_throwsTravelerNotEligible() {
        UUID threadId = UUID.randomUUID();

        UserEntity sender = buildUser(senderId, "uid-sender");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);

        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());

        Throwable thrown = catchThrowable(() ->
                service.createNegotiationEscrow(
                        threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR"));
        assertThat(thrown).isInstanceOf(TravelerNotEligibleForPaymentException.class);
    }

    @Test
    void createNegotiationEscrow_alreadyInEscrow_throwsConflict() {
        UUID threadId = UUID.randomUUID();

        UserEntity sender = buildUser(senderId, "uid-sender");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");

        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        PaymentEntity existing = new PaymentEntity();
        setId(existing, UUID.randomUUID());
        existing.setNegotiationThreadId(threadId);
        existing.setStripePaymentIntentId("pi_old");
        existing.setAmount(new BigDecimal("39.20"));
        existing.setCommissionAmount(new BigDecimal("4.20"));
        existing.setStatus(PaymentStatus.ESCROW);
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(existing));

        assertYadonyError(() ->
                service.createNegotiationEscrow(
                        threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR"),
                "payment-already-completed");
    }

    @Test
    void createNegotiationEscrow_existingCanceledPayment_recyclesRowNot409() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing"); // évite Customer.create (statique non mocké)
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        PaymentEntity stale = new PaymentEntity();
        setId(stale, UUID.randomUUID());
        stale.setNegotiationThreadId(threadId);
        stale.setStripePaymentIntentId("pi_old_canceled");
        stale.setStatus(PaymentStatus.CANCELLED);
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(stale));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_fresh");
            when(mockPi.getClientSecret()).thenReturn("pi_fresh_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class))).thenReturn(mockPi);

            service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR");

            // Same row recycled (no duplicate insert under the UNIQUE constraint),
            // now pointing at the fresh PaymentIntent and back to PENDING.
            assertThat(stale.getStripePaymentIntentId()).isEqualTo("pi_fresh");
            assertThat(stale.getStatus()).isEqualTo(PaymentStatus.PENDING);
            verify(paymentRepository).save(stale);
        }
    }

    @Test
    void createNegotiationEscrow_existingPendingCanceledPi_recyclesRow() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing"); // évite Customer.create (statique non mocké)
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        PaymentEntity stale = new PaymentEntity();
        setId(stale, UUID.randomUUID());
        stale.setNegotiationThreadId(threadId);
        stale.setStripePaymentIntentId("pi_old");
        stale.setStatus(PaymentStatus.PENDING);
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(stale));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            // The existing PENDING PaymentIntent is canceled (stale) → recycle the row.
            PaymentIntent canceledPi = mock(PaymentIntent.class);
            when(canceledPi.getStatus()).thenReturn("canceled");
            piStatic.when(() -> PaymentIntent.retrieve("pi_old")).thenReturn(canceledPi);

            PaymentIntent freshPi = mock(PaymentIntent.class);
            when(freshPi.getId()).thenReturn("pi_fresh2");
            when(freshPi.getClientSecret()).thenReturn("pi_fresh2_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class))).thenReturn(freshPi);

            service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR");

            assertThat(stale.getStripePaymentIntentId()).isEqualTo("pi_fresh2");
            assertThat(stale.getStatus()).isEqualTo(PaymentStatus.PENDING);
            verify(paymentRepository).save(stale);
        }
    }

    @Test
    void createNegotiationEscrow_pendingLegacyStripeFxAmountAndCurrency_cancelsAndRecycles() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        PaymentEntity legacy = new PaymentEntity();
        setId(legacy, UUID.randomUUID());
        legacy.setNegotiationThreadId(threadId);
        legacy.setStripePaymentIntentId("pi_legacy_fx");
        legacy.setAmount(new BigDecimal("39.20"));
        legacy.setCommissionAmount(new BigDecimal("4.20"));
        legacy.setCurrency("CAD");
        legacy.setStripeFxQuoteId("fxq_legacy");
        legacy.setFxExchangeRate(new BigDecimal("0.6800000000"));
        legacy.setFxQuoteExpiresAt(java.time.Instant.parse("2026-08-09T10:00:00Z"));
        legacy.setStatus(PaymentStatus.PENDING);
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(legacy));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent legacyPi = mock(PaymentIntent.class);
            when(legacyPi.getStatus()).thenReturn("requires_payment_method", "canceled");
            when(legacyPi.getAmount()).thenReturn(2666L);
            when(legacyPi.getCurrency()).thenReturn("eur");
            when(legacyPi.cancel(any(PaymentIntentCancelParams.class))).thenReturn(legacyPi);
            piStatic.when(() -> PaymentIntent.retrieve("pi_legacy_fx")).thenReturn(legacyPi);

            PaymentIntent freshPi = mock(PaymentIntent.class);
            when(freshPi.getId()).thenReturn("pi_fresh_cad");
            when(freshPi.getClientSecret()).thenReturn("pi_fresh_cad_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class)))
                    .thenReturn(freshPi);

            PaymentResponse response = service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "CAD");

            assertThat(response.getStripePaymentIntentId()).isEqualTo("pi_fresh_cad");
            verify(legacyPi).cancel(any(PaymentIntentCancelParams.class));
            verify(paymentRepository).save(legacy);
            assertThat(legacy.getStripePaymentIntentId()).isEqualTo("pi_fresh_cad");
            assertThat(legacy.getStripeFxQuoteId()).isNull();
            assertThat(legacy.getFxExchangeRate()).isNull();
            assertThat(legacy.getFxQuoteExpiresAt()).isNull();
        }
    }

    @Test
    void createNegotiationEscrow_existingPendingRequiresActionPi_cancelsAndRecycles() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing"); // évite Customer.create (statique non mocké)
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));

        PaymentEntity stale = new PaymentEntity();
        setId(stale, UUID.randomUUID());
        stale.setNegotiationThreadId(threadId);
        stale.setStripePaymentIntentId("pi_stuck");
        stale.setStatus(PaymentStatus.PENDING);
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.of(stale));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            // The existing PENDING PaymentIntent is stuck in requires_action (abandoned
            // 3DS/PayPal redirect) → it must be canceled on Stripe and the row recycled,
            // never treated as an already-completed payment (409).
            PaymentIntent stuckPi = mock(PaymentIntent.class);
            when(stuckPi.getStatus()).thenReturn("requires_action", "canceled");
            when(stuckPi.cancel(any(PaymentIntentCancelParams.class))).thenReturn(stuckPi);
            piStatic.when(() -> PaymentIntent.retrieve("pi_stuck")).thenReturn(stuckPi);

            PaymentIntent freshPi = mock(PaymentIntent.class);
            when(freshPi.getId()).thenReturn("pi_fresh3");
            when(freshPi.getClientSecret()).thenReturn("pi_fresh3_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class))).thenReturn(freshPi);

            service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), null, "EUR");

            verify(stuckPi).cancel(any(PaymentIntentCancelParams.class));
            assertThat(stale.getStripePaymentIntentId()).isEqualTo("pi_fresh3");
            assertThat(stale.getStatus()).isEqualTo(PaymentStatus.PENDING);
            verify(paymentRepository).save(stale);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"XOF", "XAF"})
    void createNegotiationEscrow_cfaCurrency_rejectsBeforeAuditOrStripe(String serverCurrency) {
        // XOF/XAF ne paient jamais Stripe (zone CFA = pas un pays Connect, versement
        // impossible — docs/specs/2026-08-19-multidevise-etat-des-lieux.md section 2.5).
        // Remplace l'ancien test "auditsNormalizedGrossCommissionAndCurrency" : le
        // calcul 0-décimale via Stripe n'a plus de scénario valide depuis le lot 1
        // (2026-08-19). Le calcul lui-même reste couvert au niveau unitaire par
        // CurrencyAmountTest/CurrencyBoundsTest.
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));

        Throwable thrown = catchThrowable(() -> service.createNegotiationEscrow(
                threadId, senderId, travelerId, new BigDecimal("26.25"), null, serverCurrency));

        assertThat(thrown).isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        assertThat(((com.yadony.api.common.YadonyBusinessException) thrown).getErrorCode())
                .isEqualTo("payment-method-unavailable-for-currency");
        verifyNoInteractions(auditService, paymentRepository);
    }

    @Test
    void createNegotiationEscrow_validPromo_reducesGrossAndReportsAppliedRate() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        // Base 0.12 (stubbedResolver) ; promo WELCOME6 retranche 6 points → 0.06.
        when(commissionRateResolver.resolve(eq(travelerId), eq(senderId), eq("WELCOME6")))
                .thenReturn(new BigDecimal("0.06"));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_promo_1");
            when(mockPi.getClientSecret()).thenReturn("pi_promo_1_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class))).thenReturn(mockPi);

            // net = 35 € ; rate promo 0.06 → gross = 37.10, commission = 2.10 (vs 39.20/4.20 sans promo).
            PaymentResponse resp = service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), "WELCOME6", "EUR");

            assertThat(resp.getAmount()).isEqualByComparingTo(new BigDecimal("37.10"));
            assertThat(resp.getCommissionAmount()).isEqualByComparingTo(new BigDecimal("2.10"));
            assertThat(resp.getCommissionRate()).isEqualByComparingTo(new BigDecimal("0.06"));
            assertThat(resp.isPromoApplied()).isTrue();
        }
    }

    @Test
    void createNegotiationEscrow_invalidPromo_fallsBackSilentlyToBaseRate() throws Exception {
        UUID threadId = UUID.randomUUID();
        UserEntity sender = buildUser(senderId, "uid-sender");
        sender.setStripeCustomerId("cus_existing");
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountId("acct_traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findById(senderId)).thenReturn(Optional.of(sender));
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        when(paymentRepository.findByNegotiationThreadId(threadId)).thenReturn(Optional.empty());
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(commissionRateResolver.resolve(eq(travelerId), eq(senderId), eq("EXPIRED")))
                .thenThrow(new com.yadony.api.common.YadonyBusinessException(
                        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                        "promo-expired", "Promo Expired", "Ce code promo a expiré"));

        try (MockedStatic<Account> acctStatic = mockStatic(Account.class);
             MockedStatic<PaymentIntent> piStatic = mockStatic(PaymentIntent.class)) {
            PaymentIntent mockPi = mock(PaymentIntent.class);
            when(mockPi.getId()).thenReturn("pi_promo_2");
            when(mockPi.getClientSecret()).thenReturn("pi_promo_2_secret");
            piStatic.when(() -> PaymentIntent.create(any(PaymentIntentCreateParams.class))).thenReturn(mockPi);

            // Promo expiré → jamais bloquant : repli sur le taux de base (0.12), le
            // paiement continue au lieu de faire échouer l'expéditeur au checkout.
            PaymentResponse resp = service.createNegotiationEscrow(
                    threadId, senderId, travelerId, new BigDecimal("35.00"), "EXPIRED", "EUR");

            assertThat(resp.getAmount()).isEqualByComparingTo(new BigDecimal("39.20"));
            assertThat(resp.getCommissionRate()).isEqualByComparingTo(new BigDecimal("0.12"));
            assertThat(resp.isPromoApplied()).isFalse();
        }
    }

    // ── Helper to build a mocked Stripe Event with deserialized object ─────────

    private Event buildEventWith(String type, Object stripeObj) {
        Event event = mock(Event.class);
        lenient().when(event.getType()).thenReturn(type);
        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);
        when(deserializer.getObject()).thenReturn(Optional.of((com.stripe.model.StripeObject) stripeObj));
        return event;
    }

    // Recette du 2026-09-09 : un bid né EUR (défaut de l'entité) sur une annonce XOF passait
    // la garde CFA, lue sur le bid, et Stripe recevait 6 600 « euros » pour 6 600 XOF.
    @Test
    void createEscrow_eurBidOnCfaAnnouncement_isRefusedOnTheAnnouncementCurrency() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.AWAITING_PAYMENT);
        bid.setCurrency("EUR");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        ann.setStatus(AnnouncementStatus.ACTIVE);
        ann.setCurrency("XOF");
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        assertYadonyError(() -> service.createEscrow(request, "uid-sender"),
                "payment-method-unavailable-for-currency");
        verifyNoInteractions(auditService);
    }

    @Test
    void createEscrow_bidCurrencyDiffersFromAnnouncement_isRealignedBeforeAnyAmount() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        bid.setCurrency("EUR");
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        ann.setCurrency("USD");
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        // Le voyageur n'est pas onboardé : le flux s'arrête après le réalignement, sans Stripe.
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        Throwable thrown = catchThrowable(() -> service.createEscrow(request, "uid-sender"));

        assertThat(thrown).isInstanceOf(TravelerNotEligibleForPaymentException.class);
        assertThat(bid.getCurrency()).isEqualTo("USD");
    }

    @Test
    void createEscrow_negotiatedBid_keepsItsOwnCurrencyEvenIfAnnouncementDiffers() {
        UserEntity sender = buildUser(senderId, "uid-sender");
        when(userRepository.findByFirebaseUid("uid-sender")).thenReturn(Optional.of(sender));
        BidEntity bid = buildBid(BidStatus.ACCEPTED);
        bid.setCurrency("EUR");
        bid.setNegotiatedGrossEur(new BigDecimal("38.50"));
        bid.setNegotiatedNetEur(new BigDecimal("35.00"));
        bid.setCommissionRate(new BigDecimal("0.10"));
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        when(paymentRepository.findByBidId(bidId)).thenReturn(Optional.empty());
        AnnouncementEntity ann = buildAnnouncement();
        ann.setCurrency("USD");
        when(announcementRepository.findById(annId)).thenReturn(Optional.of(ann));
        UserEntity traveler = buildUser(travelerId, "uid-traveler");
        traveler.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
        when(userRepository.findById(travelerId)).thenReturn(Optional.of(traveler));
        var request = mock(com.yadony.api.payments.dto.CreatePaymentRequest.class);
        when(request.getBidId()).thenReturn(bidId);

        Throwable thrown = catchThrowable(() -> service.createEscrow(request, "uid-sender"));

        assertThat(thrown).isInstanceOf(TravelerNotEligibleForPaymentException.class);
        assertThat(bid.getCurrency()).isEqualTo("EUR");
    }
}
