package com.yadony.api.payments;

import com.stripe.param.v2.core.AccountCreateParams;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.config.StripeConnectProperties;
import com.yadony.api.kyc.KycVerifiedIdentityService;
import com.yadony.api.kyc.VerifiedIdentitySnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Couvre la construction des paramètres Accounts v2. {@link PaymentService} n'orchestre
 * plus que le verrou, la relecture et la sauvegarde autour de cet appel.
 */
@ExtendWith(MockitoExtension.class)
class StripeV2AccountProvisionerTest {

    @Mock StripeGateway stripeGateway;
    @Mock FirebaseContactService firebaseContact;
    @Mock KycVerifiedIdentityService verifiedIdentity;

    private ConnectAccountProvisioner provisioner;

    @BeforeEach
    void setUp() {
        StripeConnectProperties props = PaymentServiceTestFactory.defaultConnectProperties();
        provisioner = new StripeV2AccountProvisioner(
                stripeGateway, props, firebaseContact, verifiedIdentity);
        org.mockito.Mockito.lenient().when(firebaseContact.getFreshContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33600000000", "test@yadony.app"));
        // Par defaut, pas de snapshot : chaque test du prefill pose le sien.
        org.mockito.Mockito.lenient().when(verifiedIdentity.forUser(any()))
                .thenReturn(java.util.Optional.empty());
    }

    private UserEntity buildUser(boolean isPro, String country) {
        UserEntity u = new UserEntity();
        PaymentServiceTestFactory.setId(u, UUID.randomUUID());
        u.setFirebaseUid("uid-test");
        u.setProAccount(isPro);
        u.setCountry(country);
        return u;
    }

    /** Capture les paramètres envoyés à Stripe pour une création réussie. */
    private AccountCreateParams captureParams(UserEntity user) throws Exception {
        com.stripe.model.v2.core.Account created =
                org.mockito.Mockito.mock(com.stripe.model.v2.core.Account.class);
        org.mockito.Mockito.lenient().when(created.getId()).thenReturn("acct_created");
        ArgumentCaptor<AccountCreateParams> captor =
                ArgumentCaptor.forClass(AccountCreateParams.class);
        when(stripeGateway.createAccountV2(captor.capture())).thenReturn(created);

        provisioner.provision(user, null);

        return captor.getValue();
    }

    // ── Gardes avant appel réseau ────────────────────────────────────────────

    @Test
    @DisplayName("Sans pays renseigne, aucun compte Connect n'est cree")
    void refusesToProvisionWithoutCountry() throws Exception {
        UserEntity user = buildUser(false, null);

        assertThatThrownBy(() -> provisioner.provision(user, null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getErrorCode()).isEqualTo("country-required");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Pays vide (chaine vide), aucun compte Connect n'est cree")
    void refusesToProvisionWithBlankCountry() throws Exception {
        UserEntity user = buildUser(false, "");

        assertThatThrownBy(() -> provisioner.provision(user, null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("country-required"));

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Pays desservi par yadony mais non couvert par Stripe : refus explicite, sans appel reseau")
    void refusesCountryNotCoveredByStripe() throws Exception {
        UserEntity user = buildUser(false, "SN");

        assertThatThrownBy(() -> provisioner.provision(user, null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getErrorCode()).isEqualTo("country-not-supported-by-stripe");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Pays non couvert par Stripe : le refus est journalise en WARN (Sentry Logs, sans issue), 422 inchange")
    void logsCountryNotCoveredByStripeAsWarn() {
        UserEntity user = buildUser(false, "CI");
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(StripeV2AccountProvisioner.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> provisioner.provision(user, null))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getErrorCode()).isEqualTo("country-not-supported-by-stripe");
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getTitle()).isEqualTo("Country Not Supported");
                    });

            assertThat(appender.list).hasSize(1);
            ch.qos.logback.classic.spi.ILoggingEvent event = appender.list.get(0);
            assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(event.getFormattedMessage())
                    .contains("code=country-not-supported-by-stripe")
                    .contains("pays=CI")
                    .contains("userId=" + user.getId())
                    .doesNotContain("+33600000000")
                    .doesNotContain("test@yadony.app");
        } finally {
            logger.detachAppender(appender);
        }
        verify(firebaseContact, never()).getFreshContact(any());
    }

    @Test
    @DisplayName("Sans email de contact (compte Firebase telephone), aucun compte Connect n'est cree")
    void refusesToProvisionWithoutContactEmail() throws Exception {
        when(firebaseContact.getFreshContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33600000000", null));
        UserEntity user = buildUser(false, "FR");

        assertThatThrownBy(() -> provisioner.provision(user, null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getErrorCode()).isEqualTo("contact-email-required");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Email de contact vide (chaine vide), aucun compte Connect n'est cree")
    void refusesToProvisionWithBlankContactEmail() throws Exception {
        when(firebaseContact.getFreshContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+33600000000", "   "));
        UserEntity user = buildUser(false, "FR");

        assertThatThrownBy(() -> provisioner.provision(user, null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("contact-email-required"));

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("La garde precede le branchement merchant : aucun compte US sans email de contact")
    void refusesMerchantCountryWithoutContactEmail() throws Exception {
        when(firebaseContact.getFreshContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+15550000000", null));
        UserEntity user = buildUser(false, "US");

        assertThatThrownBy(() -> provisioner.provision(user, "accttok_test_123"))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("contact-email-required"));

        verify(stripeGateway, never()).createAccountV2(any());
    }

    // ── Identite ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Compte particulier : entity_type individual")
    void nonPro_setsEntityTypeIndividual() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getIdentity().getEntityType())
                .isEqualTo(AccountCreateParams.Identity.EntityType.INDIVIDUAL);
    }

    @Test
    @DisplayName("Compte professionnel : entity_type company")
    void pro_setsEntityTypeCompany() throws Exception {
        AccountCreateParams params = captureParams(buildUser(true, "FR"));

        assertThat(params.getIdentity().getEntityType())
                .isEqualTo(AccountCreateParams.Identity.EntityType.COMPANY);
    }

    @Test
    @DisplayName("Le pays de l'utilisateur est transmis, jamais une valeur par defaut")
    void passesUserCountry() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "BE"));

        assertThat(params.getIdentity().getCountry()).isEqualTo("BE");
    }

    // ── Configuration ────────────────────────────────────────────────────────

    @Test
    @DisplayName("La capacite stripe_transfers est demandee")
    void requestsStripeTransfers() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getConfiguration().getRecipient()
                .getCapabilities().getStripeBalance().getStripeTransfers().getRequested())
                .isTrue();
    }

    @Test
    @DisplayName("Aucune configuration merchant : elle declencherait account_token_required en France")
    void neverRequestsMerchantConfiguration() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getConfiguration().getMerchant()).isNull();
        assertThat(params.getConfiguration().getCustomer()).isNull();
    }

    @Test
    @DisplayName("Le tableau de bord reproduit l'experience Express")
    void usesExpressDashboard() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getDashboard()).isEqualTo(AccountCreateParams.Dashboard.EXPRESS);
    }

    @Test
    @DisplayName("Pertes et frais sont a la charge de l'application, pas de Stripe")
    void assignsResponsibilitiesToApplication() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getDefaults().getResponsibilities().getLossesCollector())
                .isEqualTo(AccountCreateParams.Defaults.Responsibilities.LossesCollector.APPLICATION);
        assertThat(params.getDefaults().getResponsibilities().getFeesCollector())
                .isEqualTo(AccountCreateParams.Defaults.Responsibilities.FeesCollector.APPLICATION);
    }

    @Test
    @DisplayName("Le profil commercial porte l'URL et la description de la plateforme")
    void carriesBusinessProfile() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getDefaults().getProfile().getBusinessUrl())
                .isEqualTo("https://yadony.app");
        assertThat(params.getDefaults().getProfile().getProductDescription())
                .isEqualTo("Transport de colis entre particuliers via la plateforme Yadony");
    }

    // ── Tracabilite et retour ────────────────────────────────────────────────

    @Test
    @DisplayName("Le compte porte l'identifiant yadony de l'utilisateur en metadonnee")
    void tagsAccountWithUserId() throws Exception {
        UserEntity user = buildUser(false, "FR");

        AccountCreateParams params = captureParams(user);

        assertThat(params.getMetadata()).containsEntry("user_id", user.getId().toString());
    }

    @Test
    @DisplayName("L'adresse de contact vient de Firebase")
    void usesFirebaseContactEmail() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getContactEmail()).isEqualTo("test@yadony.app");
    }

    @Test
    @DisplayName("L'identifiant du compte cree est rendu a l'appelant")
    void returnsCreatedAccountId() throws Exception {
        com.stripe.model.v2.core.Account created =
                org.mockito.Mockito.mock(com.stripe.model.v2.core.Account.class);
        when(created.getId()).thenReturn("acct_returned");
        when(stripeGateway.createAccountV2(any())).thenReturn(created);

        String accountId = provisioner.provision(buildUser(false, "FR"), null);

        assertThat(accountId).isEqualTo("acct_returned");
    }

    // ── Prefill depuis Stripe Identity ───────────────────────────────────────
    //
    // Le nom, et rien d'autre. Date de naissance et adresse de residence sont demandees
    // par le formulaire Connect lui-meme : il les revalide de toute facon, et les envoyer
    // d'avance n'evitait aucune saisie tout en ouvrant une classe d'echecs (une adresse
    // au pays inattendu faisait rejeter la creation entiere).

    private static final VerifiedIdentitySnapshot SNAPSHOT =
            new VerifiedIdentitySnapshot("Awa", "Diallo");

    @Test
    @DisplayName("Particulier verifie : le nom vient de Stripe Identity")
    void prefillsNameFromVerifiedIdentity() throws Exception {
        when(verifiedIdentity.forUser(any())).thenReturn(java.util.Optional.of(SNAPSHOT));

        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        AccountCreateParams.Identity.Individual individual = params.getIdentity().getIndividual();
        assertThat(individual).isNotNull();
        assertThat(individual.getGivenName()).isEqualTo("Awa");
        assertThat(individual.getSurname()).isEqualTo("Diallo");
    }

    @Test
    @DisplayName("Ni date de naissance ni adresse ne partent, meme connues en base : "
            + "c'est Stripe qui les demande")
    void neverSendsDateOfBirthNorAddress() throws Exception {
        when(verifiedIdentity.forUser(any())).thenReturn(java.util.Optional.of(SNAPSHOT));
        UserEntity user = buildUser(false, "FR");
        // Colonnes encore alimentees pour les comptes crees avant ce changement : elles
        // ne doivent plus rien declencher.
        user.setBirthDate(java.time.LocalDate.of(1990, 4, 12));
        user.setResidenceStreet("3 avenue des Lilas");
        user.setResidenceLine2("Bat. B");
        user.setResidencePostalCode("69003");
        user.setCity("Lyon");

        AccountCreateParams.Identity.Individual individual =
                captureParams(user).getIdentity().getIndividual();

        assertThat(individual.getDateOfBirth()).isNull();
        assertThat(individual.getAddress()).isNull();
    }

    @Test
    @DisplayName("Sans snapshot ni declaratif, le compte se cree sans prefill — jamais bloque")
    void provisionsWithoutPrefillWhenNothingKnown() throws Exception {
        AccountCreateParams params = captureParams(buildUser(false, "FR"));

        assertThat(params.getIdentity().getIndividual()).isNull();
    }

    @Test
    @DisplayName("Un utilisateur sans nom nulle part ne produit aucun individual : "
            + "Stripe refuse un individual vide")
    void noIndividualWhenNameMissingEverywhere() throws Exception {
        when(verifiedIdentity.forUser(any()))
                .thenReturn(java.util.Optional.of(new VerifiedIdentitySnapshot(null, null)));
        UserEntity user = buildUser(false, "FR");
        user.setBirthDate(java.time.LocalDate.of(1990, 4, 12));

        assertThat(captureParams(user).getIdentity().getIndividual()).isNull();
    }

    @Test
    @DisplayName("Sans snapshot, le nom declare a l'inscription sert de repli")
    void fallsBackToDeclaredIdentityWhenSnapshotMissing() throws Exception {
        UserEntity user = buildUser(false, "FR");
        user.setFirstName("Awa");
        user.setLastName("Diallo");

        AccountCreateParams.Identity.Individual individual =
                captureParams(user).getIdentity().getIndividual();

        assertThat(individual).isNotNull();
        assertThat(individual.getGivenName()).isEqualTo("Awa");
        assertThat(individual.getSurname()).isEqualTo("Diallo");
    }

    @Test
    @DisplayName("L'identite verifiee prime sur le declaratif — jamais l'inverse")
    void verifiedIdentityWinsOverDeclared() throws Exception {
        when(verifiedIdentity.forUser(any())).thenReturn(java.util.Optional.of(SNAPSHOT));
        UserEntity user = buildUser(false, "FR");
        // Nom declare different de celui de la piece : Stripe recoupera le verifie.
        user.setFirstName("Awé");
        user.setLastName("Autre");

        AccountCreateParams.Identity.Individual individual =
                captureParams(user).getIdentity().getIndividual();

        assertThat(individual.getGivenName()).isEqualTo("Awa");
        assertThat(individual.getSurname()).isEqualTo("Diallo");
    }

    @Test
    @DisplayName("Repli champ par champ : un nom declare comble un nom absent des outputs")
    void fallsBackFieldByField() throws Exception {
        VerifiedIdentitySnapshot surnameOnly = new VerifiedIdentitySnapshot(null, "Diallo");
        when(verifiedIdentity.forUser(any())).thenReturn(java.util.Optional.of(surnameOnly));
        UserEntity user = buildUser(false, "FR");
        user.setFirstName("Awa");

        AccountCreateParams.Identity.Individual individual =
                captureParams(user).getIdentity().getIndividual();

        assertThat(individual.getGivenName()).isEqualTo("Awa");
        assertThat(individual.getSurname()).isEqualTo("Diallo");
    }

    @Test
    @DisplayName("Compte pro : aucun prefill individuel sur une entite company")
    void noIndividualPrefillForProAccounts() throws Exception {
        UserEntity pro = buildUser(true, "FR");
        pro.setFirstName("Awa");

        AccountCreateParams params = captureParams(pro);

        assertThat(params.getIdentity().getIndividual()).isNull();
        org.mockito.Mockito.verify(verifiedIdentity, never()).forUser(any());
    }

    // ── Chemin US / Canada : merchant + recipient via un account token émis par l'app ──

    private static final String ACCOUNT_TOKEN = "accttok_test_123";

    /** Capture les params de création pour un pays merchant-required, token fourni par l'app. */
    private AccountCreateParams captureMerchantCreation(UserEntity user) throws Exception {
        com.stripe.model.v2.core.Account created =
                org.mockito.Mockito.mock(com.stripe.model.v2.core.Account.class);
        when(created.getId()).thenReturn("acct_created_na");
        ArgumentCaptor<AccountCreateParams> accountCaptor =
                ArgumentCaptor.forClass(AccountCreateParams.class);
        when(stripeGateway.createAccountV2(accountCaptor.capture())).thenReturn(created);

        provisioner.provision(user, ACCOUNT_TOKEN);
        return accountCaptor.getValue();
    }

    @Test
    @DisplayName("US : merchant + recipient via le token de l'app, identite hors du compte")
    void usAccountUsesTheClientAccountTokenWithMerchantAndRecipient() throws Exception {
        AccountCreateParams account = captureMerchantCreation(buildUser(false, "US"));

        // Le compte ne porte que le pays cote identite, le reste vient du token —
        // contact_email ou entity_type a cote du token seraient refuses par Stripe
        // (param_alongside_account_token).
        assertThat(account.getAccountToken()).isEqualTo(ACCOUNT_TOKEN);
        assertThat(account.getContactEmail()).isNull();
        assertThat(account.getIdentity().getCountry()).isEqualTo("US");
        assertThat(account.getIdentity().getEntityType()).isNull();
        assertThat(account.getIdentity().getIndividual()).isNull();
        assertThat(account.getDashboard()).isEqualTo(AccountCreateParams.Dashboard.EXPRESS);
        assertThat(account.getMetadata()).containsKey("user_id");

        // Les deux configurations sont demandees des la creation : la greffe de
        // card_payments apres coup desactivait tout le compte (incident 2026-09-02).
        assertThat(account.getConfiguration().getMerchant()
                .getCapabilities().getCardPayments().getRequested()).isTrue();
        assertThat(account.getConfiguration().getRecipient()
                .getCapabilities().getStripeBalance().getStripeTransfers().getRequested())
                .isTrue();
    }

    @Test
    @DisplayName("Canada : meme chemin token que les Etats-Unis")
    void canadaAlsoUsesTheClientAccountToken() throws Exception {
        AccountCreateParams account = captureMerchantCreation(buildUser(false, "CA"));

        assertThat(account.getAccountToken()).isEqualTo(ACCOUNT_TOKEN);
        assertThat(account.getIdentity().getCountry()).isEqualTo("CA");
        assertThat(account.getConfiguration().getMerchant()).isNotNull();
    }

    @Test
    @DisplayName("Pays en minuscules : le chemin merchant est tout de meme pris")
    void lowercaseCountryStillTakesMerchantPath() throws Exception {
        AccountCreateParams account = captureMerchantCreation(buildUser(false, "us"));

        assertThat(account.getAccountToken()).isEqualTo(ACCOUNT_TOKEN);
    }

    @Test
    @DisplayName("US sans token : 422 account-token-required, rien n'est cree chez Stripe")
    void merchantCountryWithoutTokenIsRefused() throws Exception {
        assertThatThrownBy(() -> provisioner.provision(buildUser(false, "US"), null))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getErrorCode()).isEqualTo("account-token-required");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Canada avec un token vide : meme refus")
    void merchantCountryWithBlankTokenIsRefused() throws Exception {
        assertThatThrownBy(() -> provisioner.provision(buildUser(false, "CA"), "  "))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("account-token-required"));

        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("France : un token fourni est ignore, le chemin recipient-only ne l'utilise jamais")
    void frenchAccountIgnoresAnyAccountToken() throws Exception {
        com.stripe.model.v2.core.Account created =
                org.mockito.Mockito.mock(com.stripe.model.v2.core.Account.class);
        org.mockito.Mockito.lenient().when(created.getId()).thenReturn("acct_created");
        ArgumentCaptor<AccountCreateParams> captor =
                ArgumentCaptor.forClass(AccountCreateParams.class);
        when(stripeGateway.createAccountV2(captor.capture())).thenReturn(created);

        provisioner.provision(buildUser(false, "FR"), ACCOUNT_TOKEN);

        assertThat(captor.getValue().getAccountToken()).isNull();
        assertThat(captor.getValue().getConfiguration().getMerchant()).isNull();
    }

    // ── Brouillon du token (GET account-token-draft) ───────────────────────────────

    @Test
    @DisplayName("Brouillon US particulier : e-mail, individual, nom declare et version d'API du SDK")
    void draftForUsIndividual() throws Exception {
        UserEntity user = buildUser(false, "US");
        user.setFirstName("Awa");
        user.setLastName("Diallo");

        com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse draft =
                provisioner.tokenDraft(user);

        assertThat(draft.tokenRequired()).isTrue();
        assertThat(draft.contactEmail()).isEqualTo("test@yadony.app");
        assertThat(draft.entityType()).isEqualTo("individual");
        assertThat(draft.givenName()).isEqualTo("Awa");
        assertThat(draft.surname()).isEqualTo("Diallo");
        assertThat(draft.stripeApiVersion()).isEqualTo(com.stripe.Stripe.API_VERSION);
        verify(stripeGateway, never()).createAccountV2(any());
    }

    @Test
    @DisplayName("Brouillon : le nom verifie prime sur le nom declare")
    void draftPrefersVerifiedName() {
        UserEntity user = buildUser(false, "CA");
        user.setFirstName("Declare");
        user.setLastName("Tape");
        when(verifiedIdentity.forUser(any())).thenReturn(java.util.Optional.of(
                new VerifiedIdentitySnapshot("Awa", "Diallo")));

        com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse draft =
                provisioner.tokenDraft(user);

        assertThat(draft.givenName()).isEqualTo("Awa");
        assertThat(draft.surname()).isEqualTo("Diallo");
    }

    @Test
    @DisplayName("Brouillon sans aucun nom : individual sans nom, pas de prefill")
    void draftWithoutAnyNameHasNoNames() {
        com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse draft =
                provisioner.tokenDraft(buildUser(false, "US"));

        assertThat(draft.tokenRequired()).isTrue();
        assertThat(draft.givenName()).isNull();
        assertThat(draft.surname()).isNull();
    }

    @Test
    @DisplayName("Brouillon Canada pro : company, jamais de nom ni de lecture d'identite verifiee")
    void draftForCanadaProIsCompanyWithoutNames() {
        UserEntity pro = buildUser(true, "CA");
        pro.setFirstName("Awa");

        com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse draft =
                provisioner.tokenDraft(pro);

        assertThat(draft.tokenRequired()).isTrue();
        assertThat(draft.entityType()).isEqualTo("company");
        assertThat(draft.givenName()).isNull();
        assertThat(draft.surname()).isNull();
        verify(verifiedIdentity, never()).forUser(any());
    }

    @Test
    @DisplayName("Brouillon France : aucun token a creer, aucun champ")
    void draftForFranceIsNotRequired() {
        com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse draft =
                provisioner.tokenDraft(buildUser(false, "FR"));

        assertThat(draft.tokenRequired()).isFalse();
        assertThat(draft.stripeApiVersion()).isNull();
        assertThat(draft.contactEmail()).isNull();
        assertThat(draft.entityType()).isNull();
        assertThat(draft.givenName()).isNull();
        assertThat(draft.surname()).isNull();
    }

    @Test
    @DisplayName("Brouillon : memes gardes que la creation (pays absent, non couvert, e-mail absent)")
    void draftAppliesTheSameGuards() {
        assertThatThrownBy(() -> provisioner.tokenDraft(buildUser(false, null)))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("country-required"));

        assertThatThrownBy(() -> provisioner.tokenDraft(buildUser(false, "CI")))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                        .isEqualTo("country-not-supported-by-stripe"));

        when(firebaseContact.getFreshContact(any()))
                .thenReturn(new FirebaseContactService.Contact("+15550000000", null));
        assertThatThrownBy(() -> provisioner.tokenDraft(buildUser(false, "US")))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getErrorCode()).isEqualTo("contact-email-required");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });
    }
}
