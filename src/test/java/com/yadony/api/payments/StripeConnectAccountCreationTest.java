package com.yadony.api.payments;

import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidRepository;
import com.stripe.model.Account;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Orchestration de {@code createConnectAccount} — verrou, relecture, sauvegarde,
 * audit. La construction des paramètres Stripe elle-même est extraite dans
 * {@link StripeV2AccountProvisioner}, couverte par
 * {@link StripeV2AccountProvisionerTest}.
 */
@ExtendWith(MockitoExtension.class)
class StripeConnectAccountCreationTest {

    @Mock UserRepository userRepository;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock PaymentRepository paymentRepository;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock ConnectAccountProvisioner connectAccountProvisioner;

    PaymentService service;

    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PaymentService(
                userRepository, bidRepository, mock(com.yadony.api.matching.BidGridItemRepository.class), announcementRepository,
                paymentRepository, auditService, eventPublisher,
                PaymentServiceTestFactory.defaultConnectProperties(),
                new com.fasterxml.jackson.databind.ObjectMapper(),
                org.mockito.Mockito.mock(com.yadony.api.common.stripe.AdminAlertService.class), PaymentServiceTestFactory.stubbedResolver(), org.mockito.Mockito.mock(com.yadony.api.promo.PromoService.class), new StripeGatewayImpl(null),
                PaymentServiceTestFactory.stubbedContacts(), mock(com.yadony.api.voucher.CommissionVoucherService.class), connectAccountProvisioner
);
    }

    private UserEntity buildUser(boolean isPro, String country) {
        UserEntity u = new UserEntity();
        PaymentServiceTestFactory.setId(u, userId);
        u.setFirebaseUid("uid-test");
        u.setProAccount(isPro);
        u.setCountry(country);
        // Stripe Connect exige une identite verifiee : sans elle, createConnectAccount rend
        // un 422 kyc-required avant meme d'atteindre le provisioner teste ici.
        u.setKycStatus(KycStatus.VERIFIED);
        // createConnectAccount uses findByIdForUpdate for the pessimistic lock
        lenient().when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(u));
        return u;
    }

    @Test
    void createConnectAccount_delegatesToProvisioner_andPersistsReturnedAccountId() {
        UserEntity user = buildUser(false, "FR");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        try {
            when(connectAccountProvisioner.provision(user, null)).thenReturn("acct_new");
        } catch (Exception ignored) { /* checked StripeException, never thrown in this stub */ }

        service.createConnectAccount("uid-test", null);

        assertThat(user.getStripeAccountId()).isEqualTo("acct_new");
        assertThat(user.getStripeAccountStatus()).isEqualTo(StripeAccountStatus.PENDING_ONBOARDING);
        assertThat(user.getStripeAccountCreatedAt()).isNotNull();
        verify(userRepository).save(user);
    }

    @Test
    void createConnectAccount_auditsAccountCreation() {
        UserEntity user = buildUser(false, "FR");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        try {
            when(connectAccountProvisioner.provision(user, null)).thenReturn("acct_audit");
        } catch (Exception ignored) { }

        service.createConnectAccount("uid-test", null);

        verify(auditService).log(eq("USER"), eq(userId), eq("STRIPE_ACCOUNT_CREATED"), eq(userId), any());
    }

    @Test
    void createConnectAccount_existingAccountVerifiedInStripe_skipsProvisioning() throws Exception {
        UserEntity user = buildUser(false, "FR");
        user.setStripeAccountId("acct_existing");
        user.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        try (org.mockito.MockedStatic<com.stripe.model.Account> acctStatic =
                     mockStatic(com.stripe.model.Account.class)) {
            acctStatic.when(() -> com.stripe.model.Account.retrieve("acct_existing"))
                    .thenReturn(mock(Account.class));

            service.createConnectAccount("uid-test", null);

            verifyNoInteractions(connectAccountProvisioner);
        }
    }

    // ── Eligibilite du pays exposee a l'application ──────────────────────────

    @Test
    void getConnectAccountStatus_supportedCountry_reportsConnectAvailable() {
        UserEntity user = buildUser(false, "FR");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        assertThat(service.getConnectAccountStatus("uid-test").connectAvailableInCountry())
                .isTrue();
    }

    @Test
    void getConnectAccountStatus_countryNotCoveredByStripe_reportsConnectUnavailable() {
        // Le Senegal est desservi par yadony mais Stripe n'y ouvre pas de compte : le
        // voyageur doit rester en especes, sans se voir proposer l'activation carte.
        UserEntity user = buildUser(false, "SN");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        assertThat(service.getConnectAccountStatus("uid-test").connectAvailableInCountry())
                .isFalse();
    }

    @Test
    void getConnectAccountStatus_countryNotSet_reportsConnectUnavailable() {
        UserEntity user = buildUser(false, null);
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        assertThat(service.getConnectAccountStatus("uid-test").connectAvailableInCountry())
                .isFalse();
    }

    @Test
    void createConnectAccount_reportsConnectAvailabilityAlongsideNewAccount() throws Exception {
        UserEntity user = buildUser(false, "FR");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(connectAccountProvisioner.provision(user, null)).thenReturn("acct_new");

        assertThat(service.createConnectAccount("uid-test", null).connectAvailableInCountry())
                .isTrue();
    }

    // ── Token de compte émis par l'application (US / Canada) ─────────────────

    @Test
    void createConnectAccount_forwardsTheClientAccountTokenToTheProvisioner() throws Exception {
        UserEntity user = buildUser(false, "US");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(userRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(connectAccountProvisioner.provision(user, "accttok_abc")).thenReturn("acct_us");

        var response = service.createConnectAccount("uid-test", "accttok_abc");

        assertThat(response.stripeAccountId()).isEqualTo("acct_us");
        assertThat(response.stripeAccountStatus()).isEqualTo(StripeAccountStatus.PENDING_ONBOARDING);
    }

    @Test
    void createConnectAccount_stripeInvalidRequest_isAReadable422WithTheStripeCode() throws Exception {
        UserEntity user = buildUser(false, "US");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        // Le message de Stripe peut citer le token ou l'e-mail : il ne doit jamais ressortir.
        when(connectAccountProvisioner.provision(user, "accttok_abc"))
                .thenThrow(new com.stripe.exception.InvalidRequestException(
                        "secret detail accttok_abc test@yadony.app", null, "req_123",
                        "param_alongside_account_token", 400, null));

        assertThatThrownBy(() -> service.createConnectAccount("uid-test", "accttok_abc"))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .satisfies(e -> {
                    var ex = (com.yadony.api.common.YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("stripe-account-creation-rejected");
                    assertThat(ex.getProperties()).containsEntry("stripeCode", "param_alongside_account_token");
                    assertThat(ex.getMessage()).doesNotContain("accttok_abc", "test@yadony.app");
                });
        verify(userRepository, never()).save(any());
    }

    @Test
    void createConnectAccount_stripeInvalidRequestWithoutCode_usesUnknown() throws Exception {
        UserEntity user = buildUser(false, "US");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(connectAccountProvisioner.provision(user, "accttok_abc"))
                .thenThrow(new com.stripe.exception.InvalidRequestException(
                        "boom", null, null, null, 400, null));

        assertThatThrownBy(() -> service.createConnectAccount("uid-test", "accttok_abc"))
                .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e)
                        .getProperties()).containsEntry("stripeCode", "unknown"));
    }

    @Test
    void createConnectAccount_stripeOutage_staysAnOpaque500() throws Exception {
        UserEntity user = buildUser(false, "FR");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(connectAccountProvisioner.provision(user, null))
                .thenThrow(new com.stripe.exception.ApiConnectionException("down"));

        assertThatThrownBy(() -> service.createConnectAccount("uid-test", null))
                .satisfies(e -> {
                    var ex = (com.yadony.api.common.YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR);
                    assertThat(ex.getErrorCode()).isEqualTo("stripe-account-creation-failed");
                });
    }

    @Test
    void createConnectAccount_businessRefusalFromProvisioner_passesThroughUnchanged() throws Exception {
        UserEntity user = buildUser(false, "US");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        when(connectAccountProvisioner.provision(user, null))
                .thenThrow(com.yadony.api.common.YadonyBusinessException.localized(
                        org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                        "account-token-required", "problem.account-token-required"));

        assertThatThrownBy(() -> service.createConnectAccount("uid-test", null))
                .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e)
                        .getErrorCode()).isEqualTo("account-token-required"));
    }

    // ── Brouillon du token ───────────────────────────────────────────────────

    @Test
    void getConnectAccountTokenDraft_delegatesToTheProvisioner() {
        UserEntity user = buildUser(false, "US");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));
        var draft = new com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse(
                true, "2026-07-29.dahlia", "a@b.c", "individual", "Awa", "Diallo");
        when(connectAccountProvisioner.tokenDraft(user)).thenReturn(draft);

        assertThat(service.getConnectAccountTokenDraft("uid-test")).isSameAs(draft);
    }

    @Test
    void getConnectAccountTokenDraft_existingAccount_needsNoToken() {
        UserEntity user = buildUser(false, "US");
        user.setStripeAccountId("acct_existing");
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        assertThat(service.getConnectAccountTokenDraft("uid-test").tokenRequired()).isFalse();
        verify(connectAccountProvisioner, never()).tokenDraft(any());
    }

    @Test
    void getConnectAccountTokenDraft_withoutVerifiedIdentity_isRefused() {
        UserEntity user = buildUser(false, "US");
        user.setKycStatus(KycStatus.PENDING);
        when(userRepository.findByFirebaseUid("uid-test")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> service.getConnectAccountTokenDraft("uid-test"))
                .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e)
                        .getErrorCode()).isEqualTo("kyc-required"));
        verifyNoInteractions(connectAccountProvisioner);
    }

    @Test
    void getConnectAccountTokenDraft_unknownUser_is404() {
        when(userRepository.findByFirebaseUid("uid-x")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getConnectAccountTokenDraft("uid-x"))
                .satisfies(e -> assertThat(((com.yadony.api.common.YadonyBusinessException) e)
                        .getErrorCode()).isEqualTo("user-not-found"));
    }
}
