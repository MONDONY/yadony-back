package com.yadony.api.payments;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contrat HTTP du compte Connect US / Canada : brouillon du token
 * ({@code GET /payments/connect/account-token-draft}) et corps optionnel
 * {@code {"accountToken": ...}} du {@code POST /payments/connect/account}. Le provisioner est
 * simulé : son comportement est couvert par {@link StripeV2AccountProvisionerTest}.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConnectAccountTokenControllerIntegrationTest {

    @Autowired MockMvc mockMvc;
    /** {@code findByIdForUpdate} compile en {@code FOR NO KEY UPDATE}, refusé par H2. */
    @MockitoSpyBean UserRepository userRepository;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean ConnectAccountProvisioner connectAccountProvisioner;

    private UserEntity user;

    @BeforeEach
    void setUp() {
        doAnswer(inv -> userRepository.findById(inv.getArgument(0)))
                .when(userRepository).findByIdForUpdate(any());
        user = new UserEntity();
        user.setFirebaseUid("uid-connect-token-" + UUID.randomUUID());
        user.setFirstName("Awa");
        user.setLastName("Tester");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        Set<Role> roles = new HashSet<>();
        roles.add(Role.TRAVELER);
        roles.add(Role.SENDER);
        user.setRoles(roles);
        user.setCountry("US");
        user = userRepository.save(user);
    }

    private UsernamePasswordAuthenticationToken asUser() {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"),
                        new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    private UsernamePasswordAuthenticationToken asAdminOnly() {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    }

    // ── GET /payments/connect/account-token-draft ────────────────────────────

    @Test
    @DisplayName("Brouillon US : 200 avec tokenRequired, version d'API, e-mail, type d'entite et nom")
    void draft_returnsTheTokenContent() throws Exception {
        when(connectAccountProvisioner.tokenDraft(any())).thenReturn(
                new ConnectAccountTokenDraftResponse(
                        true, "2026-07-29.dahlia", "awa@yadony.app", "individual", "Awa", "Diallo"));

        mockMvc.perform(get("/payments/connect/account-token-draft").with(authentication(asUser())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenRequired").value(true))
                .andExpect(jsonPath("$.stripeApiVersion").value("2026-07-29.dahlia"))
                .andExpect(jsonPath("$.contactEmail").value("awa@yadony.app"))
                .andExpect(jsonPath("$.entityType").value("individual"))
                .andExpect(jsonPath("$.givenName").value("Awa"))
                .andExpect(jsonPath("$.surname").value("Diallo"));

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Brouillon : compte deja cree, aucun token a creer et le provisioner n'est pas appele")
    void draft_existingAccount_isNotRequired() throws Exception {
        user.setStripeAccountId("acct_existing_" + UUID.randomUUID().toString().substring(0, 8));
        user.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
        user = userRepository.save(user);

        mockMvc.perform(get("/payments/connect/account-token-draft").with(authentication(asUser())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenRequired").value(false))
                .andExpect(jsonPath("$.contactEmail").doesNotExist());

        verify(connectAccountProvisioner, never()).tokenDraft(any());
    }

    @Test
    @DisplayName("Brouillon : un refus metier du provisioner ressort en ProblemDetail 422")
    void draft_businessRefusalIsA422() throws Exception {
        when(connectAccountProvisioner.tokenDraft(any())).thenThrow(
                YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "contact-email-required", "problem.contact-email-required"));

        mockMvc.perform(get("/payments/connect/account-token-draft").with(authentication(asUser())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("contact-email-required"));
    }

    @Test
    @DisplayName("Brouillon : refuse sans authentification et a un compte sans role SENDER ni TRAVELER")
    void draft_isProtected() throws Exception {
        mockMvc.perform(get("/payments/connect/account-token-draft"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/payments/connect/account-token-draft").with(authentication(asAdminOnly())))
                .andExpect(status().isForbidden());

        verify(connectAccountProvisioner, never()).tokenDraft(any());
    }

    // ── POST /payments/connect/account (corps optionnel) ─────────────────────

    @Test
    @DisplayName("POST sans corps : valide (zone euro), aucun token transmis")
    void create_withoutBody_passesNoToken() throws Exception {
        when(connectAccountProvisioner.provision(any(), any())).thenReturn("acct_new_fr");

        mockMvc.perform(post("/payments/connect/account").with(authentication(asUser())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stripeAccountId").value("acct_new_fr"));

        verify(connectAccountProvisioner).provision(any(), eq((String) null));
    }

    @Test
    @DisplayName("POST avec un token : transmis tel quel au provisioner")
    void create_withToken_forwardsIt() throws Exception {
        when(connectAccountProvisioner.provision(any(), any())).thenReturn("acct_new_us");

        mockMvc.perform(post("/payments/connect/account")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountToken\":\"accttok_test_abc123\"}")
                        .with(authentication(asUser())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stripeAccountId").value("acct_new_us"));

        verify(connectAccountProvisioner).provision(any(), eq("accttok_test_abc123"));
    }

    @Test
    @DisplayName("POST avec un corps vide {} : equivaut a pas de token")
    void create_withEmptyJsonObject_passesNoToken() throws Exception {
        when(connectAccountProvisioner.provision(any(), any())).thenReturn("acct_new_fr");

        mockMvc.perform(post("/payments/connect/account")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .with(authentication(asUser())))
                .andExpect(status().isOk());

        verify(connectAccountProvisioner).provision(any(), eq((String) null));
    }

    @Test
    @DisplayName("POST : un token avec des caracteres interdits, vide ou trop long est refuse en 422 sans rien creer")
    void create_withInvalidToken_isRejected() throws Exception {
        for (String bad : new String[] {
                "bad token!", "", "tok;drop", "a".repeat(256)}) {
            mockMvc.perform(post("/payments/connect/account")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"accountToken\":\"" + bad + "\"}")
                            .with(authentication(asUser())))
                    .andExpect(status().isUnprocessableEntity());
        }

        verify(connectAccountProvisioner, never()).provision(any(), any());
    }

    @Test
    @DisplayName("POST US sans token : 422 account-token-required remonte tel quel")
    void create_merchantCountryWithoutToken_is422() throws Exception {
        when(connectAccountProvisioner.provision(any(), any())).thenThrow(
                YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "account-token-required", "problem.account-token-required"));

        mockMvc.perform(post("/payments/connect/account").with(authentication(asUser())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("account-token-required"));
    }

    @Test
    @DisplayName("POST : un refus Stripe (InvalidRequest) ressort en 422 stripe-account-creation-rejected avec stripeCode")
    void create_stripeInvalidRequest_isA422WithTheStripeCode() throws Exception {
        when(connectAccountProvisioner.provision(any(), any())).thenThrow(
                new com.stripe.exception.InvalidRequestException(
                        "detail", null, "req_1", "token_must_be_created_with_publishable_key", 400, null));

        mockMvc.perform(post("/payments/connect/account")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountToken\":\"accttok_test_abc123\"}")
                        .with(authentication(asUser())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("stripe-account-creation-rejected"))
                .andExpect(jsonPath("$.stripeCode").value("token_must_be_created_with_publishable_key"));
    }

    @Test
    @DisplayName("POST : refuse a un compte sans role SENDER ni TRAVELER")
    void create_isProtected() throws Exception {
        mockMvc.perform(post("/payments/connect/account").with(authentication(asAdminOnly())))
                .andExpect(status().isForbidden());

        verify(connectAccountProvisioner, never()).provision(any(), any());
    }
}
