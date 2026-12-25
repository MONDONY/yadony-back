package com.yadony.api.payments;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.commission.CommissionCalculator;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.commission.CommissionReductions;
import com.yadony.api.common.commission.CommissionResult;
import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.common.stripe.StripeUnavailable;
import com.yadony.api.promo.PromoService;
import com.yadony.api.config.StripeConnectProperties;
import com.yadony.api.payments.exceptions.TravelerNotEligibleForPaymentException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidGridItemEntity;
import com.yadony.api.matching.BidGridItemRepository;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.events.BidCardAuthorizationExpiredEvent;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.payments.dto.ConnectAccountResponse;
import com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse;
import com.yadony.api.payments.dto.CreatePaymentRequest;
import com.yadony.api.payments.dto.EphemeralKeyResponse;
import com.yadony.api.payments.dto.OnboardingLinkResponse;
import com.yadony.api.payments.dto.PaymentMethodResponse;
import com.yadony.api.payments.dto.PaymentResponse;
import com.yadony.api.payments.currency.CurrencyAmount;
import com.yadony.api.payments.currency.CurrencyPaymentRails;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.payments.events.StripeOnboardingCompletedEvent;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.Account;
import com.stripe.model.AccountLink;
import com.stripe.model.Charge;
import com.stripe.model.Customer;
import com.stripe.model.EphemeralKey;
import com.stripe.model.Event;
import com.stripe.model.PaymentIntent;
import com.stripe.model.PaymentMethod;
import com.stripe.param.AccountLinkCreateParams;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.EphemeralKeyCreateParams;
import com.stripe.param.PaymentIntentCancelParams;
import com.stripe.param.PaymentIntentCreateParams;
import com.stripe.param.PaymentIntentUpdateParams;
import com.stripe.param.PaymentMethodListParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.yadony.api.payments.events.PaymentEscrowReadyEvent;
import com.yadony.api.common.i18n.AppLanguage;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;


@Service
@Transactional
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** Durée de vie d'une autorisation carte non capturée chez Stripe. */
    static final java.time.Duration CARD_AUTHORIZATION_TTL = java.time.Duration.ofDays(7);
    /** Motif posé par Stripe quand il libère seul une autorisation expirée. */
    static final String CANCELLATION_REASON_AUTOMATIC = "automatic";

    /**
     * Comptes Connect vus complets chez Stripe depuis moins d'une heure. L'app appelle
     * {@link #refreshConnectAccount} à chaque retour au premier plan (≈ 400 ms d'appel Stripe,
     * 14 % du temps serveur sur staging) : un compte déjà complet n'est revérifié qu'une fois
     * par heure. Un retrait d'agrément reçu par webhook ({@code account.updated}) change le
     * statut local, ce qui fait repasser par Stripe au prochain appel.
     */
    private final Cache<UUID, Boolean> recentlyVerifiedComplete = Caffeine.newBuilder()
            .expireAfterWrite(java.time.Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

    private final UserRepository userRepository;
    private final BidRepository bidRepository;
    private final BidGridItemRepository bidGridItemRepository;
    private final AnnouncementRepository announcementRepository;
    private final PaymentRepository paymentRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final StripeConnectProperties stripeConnectProperties;
    private final ObjectMapper objectMapper;
    private final AdminAlertService adminAlert;
    private final CommissionRateResolver commissionRateResolver;
    private final PromoService promoService;
    private final StripeGateway stripeGateway;
    private final FirebaseContactService firebaseContact;
    private final com.yadony.api.voucher.CommissionVoucherService voucherService;
    private final ConnectAccountProvisioner connectAccountProvisioner;

    /**
     * Libère une autorisation carte arrivée sur un paiement déjà mort (annulé avant paiement…) ;
     * optionnel, même motif que le champ suivant.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LateAuthorizationReleaser lateAuthorizationReleaser;

    /** Rail mobile money d'un fil ; optionnel pour ne pas toucher aux constructeurs des tests existants. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.yadony.api.payments.mobilemoney.MobileMoneyNegotiationPaymentService mobileMoneyNegotiationPaymentService;

    /**
     * Relit le colis après son verrou ({@link #lockBidFirst}) ; injecté par champ pour ne pas
     * toucher aux constructeurs des tests unitaires (absent hors contexte Spring).
     */
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    /**
     * Grilles de commission figées sur les bids et les fils ; injectée par champ, comme
     * ci-dessus, pour ne pas toucher aux constructeurs des tests unitaires.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private CommissionGridService commissionGridService;

    /**
     * PayPal dans la PaymentSheet, seulement quand le compte Stripe plateforme a la capacité
     * {@code paypal_payments} active (YADONY-FLUTTER-PROD-10/11 : en prod elle ne l'est pas, Stripe
     * répondait {@code payment_intent_invalid_parameter} et l'app montrait un bouton PayPal mort).
     * Réglage plateforme {@code payments_paypal_enabled} (back-office, sans redéploiement ; amorcé
     * depuis {@code PAYMENTS_PAYPAL_ENABLED}). Injecté par champ, comme ci-dessus, pour ne pas
     * toucher aux constructeurs des tests unitaires ; absent (tests hors Spring) : faux.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.yadony.api.config.PlatformSettingsService platformSettings;

    /** Tests unitaires (hors contexte Spring) : force le drapeau PayPal. */
    private Boolean paypalEnabledOverride;

    void setPaypalEnabled(boolean paypalEnabled) {
        this.paypalEnabledOverride = paypalEnabled;
    }

    /** Vrai : « paypal » est ajouté aux PaymentIntent de la feuille (séquestre, négociation, supplément). */
    public boolean paypalEnabled() {
        if (paypalEnabledOverride != null) return paypalEnabledOverride;
        return platformSettings != null && platformSettings.paypalEnabled();
    }

    public PaymentService(UserRepository userRepository,
                          BidRepository bidRepository,
                          BidGridItemRepository bidGridItemRepository,
                          AnnouncementRepository announcementRepository,
                          PaymentRepository paymentRepository,
                          AuditService auditService,
                          ApplicationEventPublisher eventPublisher,
                          StripeConnectProperties stripeConnectProperties,
                          ObjectMapper objectMapper,
                          AdminAlertService adminAlert,
                          CommissionRateResolver commissionRateResolver,
                          PromoService promoService,
                          StripeGateway stripeGateway,
                          FirebaseContactService firebaseContact,
                          com.yadony.api.voucher.CommissionVoucherService voucherService,
                          ConnectAccountProvisioner connectAccountProvisioner) {
        this.userRepository = userRepository;
        this.bidRepository = bidRepository;
        this.bidGridItemRepository = bidGridItemRepository;
        this.announcementRepository = announcementRepository;
        this.paymentRepository = paymentRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.stripeConnectProperties = stripeConnectProperties;
        this.objectMapper = objectMapper;
        this.adminAlert = adminAlert;
        this.commissionRateResolver = commissionRateResolver;
        this.promoService = promoService;
        this.stripeGateway = stripeGateway;
        this.firebaseContact = firebaseContact;
        this.voucherService = voucherService;
        this.connectAccountProvisioner = connectAccountProvisioner;
    }

    // ── Story 6.2 : Onboarding Stripe Connect ────────────────────────────────

    public ConnectAccountResponse getConnectAccountStatus(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        return new ConnectAccountResponse(user.getStripeAccountId(), user.getStripeAccountStatus(),
                connectAvailableFor(user));
    }

    /**
     * Stripe ne couvre pas tous les pays desservis par yadony (zone XOF, zone XAF).
     * L'exposer permet a l'application de masquer l'activation du paiement par carte plutot
     * que de laisser le voyageur la tenter et echouer.
     */
    private boolean connectAvailableFor(UserEntity user) {
        return StripeConnectCountries.isSupported(user.getCountry());
    }

    /**
     * Stripe Connect n'ouvre de compte qu'a une identite verifiee.
     *
     * <p>Sans cette barriere, un voyageur pouvait activer les paiements en sautant purement et
     * simplement la verification d'identite : l'onboarding Connect collecte bien des informations
     * personnelles, mais rien ne les rattache a l'identite que yadony a verifiee, et le badge
     * verifie du profil restait absent alors que l'argent circulait deja.
     *
     * <p>Barriere serveur volontairement redondante avec les gardes de l'application : les points
     * d'entree cote client (parcours d'inscription, profil, CTA) peuvent evoluer ou etre
     * contournes, cette methode-ci ne le peut pas.
     */
    private void requireVerifiedIdentity(UserEntity user) {
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "kyc-required", "problem.kyc-required");
        }
    }

    /**
     * Contenu de l'account token que l'application doit créer (clé publiable) avant d'appeler
     * {@link #createConnectAccount}. Ne crée rien chez Stripe. Aucun token à créer quand le pays
     * n'exige pas la configuration marchande, ou quand le compte existe déjà.
     */
    public ConnectAccountTokenDraftResponse getConnectAccountTokenDraft(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        requireVerifiedIdentity(user);
        if (user.getStripeAccountId() != null) {
            return ConnectAccountTokenDraftResponse.notRequired();
        }
        return connectAccountProvisioner.tokenDraft(user);
    }

    /**
     * @param accountToken account token émis par l'application avec la clé publiable ; requis
     *                     pour US / Canada, ignoré ailleurs (voir {@link StripeV2AccountProvisioner}).
     */
    public ConnectAccountResponse createConnectAccount(String firebaseUid, String accountToken) {
        UserEntity user = findUser(firebaseUid);
        requireVerifiedIdentity(user);

        // Lock the user row to prevent concurrent Stripe account creation (race condition guard)
        user = userRepository.findByIdForUpdate(user.getId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        // Re-check after acquiring lock — another thread may have created the account already.
        // Also verify the existing account still exists in Stripe (it can be manually deleted in
        // sandbox or expire). If it's missing, reset and recreate.
        if (user.getStripeAccountId() != null) {
            try {
                stripeGateway.retrieveAccount(user.getStripeAccountId());
                return new ConnectAccountResponse(user.getStripeAccountId(),
                        user.getStripeAccountStatus(), connectAvailableFor(user));
            } catch (StripeException e) {
                if (!isStripeAccountMissing(e)) {
                    log.error("Failed to verify Stripe account {} for user {}",
                            user.getStripeAccountId(), user.getId(), e);
                    throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-account-verification-failed", "problem.stripe-account-verification-failed");
                }
                log.warn("Stripe account {} no longer exists for user {} — resetting and recreating",
                        user.getStripeAccountId(), user.getId());
                resetStripeAccountState(user);
                // fall through to creation below
            }
        }

        try {
            // La construction des paramètres et l'appel Stripe sont isolés derrière
            // ConnectAccountProvisioner : cette méthode ne connaît que l'identifiant rendu.
            String accountId = connectAccountProvisioner.provision(user, accountToken);
            user.setStripeAccountId(accountId);
            user.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
            user.setStripeAccountCreatedAt(java.time.Instant.now());
            try {
                userRepository.save(user);
            } catch (Exception saveEx) {
                log.error("Failed to save user after Stripe account creation. orphan_account_id={}, user_id={}",
                        accountId, user.getId(), saveEx);
                throw saveEx;
            }

            auditService.log("USER", user.getId(), "STRIPE_ACCOUNT_CREATED", user.getId(),
                    Map.of("stripeAccountId", accountId));

            log.info("Stripe Connect account created for user {} : {}", user.getId(), accountId);
            return new ConnectAccountResponse(accountId, StripeAccountStatus.PENDING_ONBOARDING,
                    connectAvailableFor(user));

        } catch (YadonyBusinessException e) {
            // Erreur métier déjà qualifiée (ex. 422 country-required levé par
            // ConnectAccountProvisioner.provision) : la laisser remonter telle quelle
            // vers le GlobalExceptionHandler plutôt que de la réemballer en 500 générique.
            throw e;
        } catch (InvalidRequestException e) {
            // Refus de Stripe sur la requête elle-même (token invalide ou expiré, paramètre
            // refusé, capacité indisponible dans le pays…) : ce n'est pas une panne, et le 500
            // opaque d'avant rendait chaque cas indiscernable (Sentry YADONY-BACK-PROD-11).
            // Ni le message de Stripe (il peut citer le token ou l'e-mail) ni la pile : le code
            // et l'identifiant de requête suffisent à retrouver l'appel dans les logs Stripe.
            String stripeCode = e.getCode() != null ? e.getCode() : "unknown";
            log.warn("Compte Connect refusé par Stripe : code={} requestId={} userId={}",
                    stripeCode, e.getRequestId(), user.getId());
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "stripe-account-creation-rejected",
                    "problem.stripe-account-creation-rejected", Map.of("stripeCode", stripeCode));
        } catch (Exception e) {
            log.error("Failed to create Stripe account for user {}", user.getId(), e);
            throw YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "stripe-account-creation-failed", "problem.stripe-account-creation-failed");
        }
    }

    public OnboardingLinkResponse createOnboardingLink(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        // Ferme aussi ce second point d'entree : un compte cree avant la regle, ou pendant une
        // verification ensuite rejetee, ne doit pas pouvoir reprendre son onboarding Stripe.
        requireVerifiedIdentity(user);

        if (user.getStripeAccountId() == null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "stripe-account-required", "problem.stripe-account-required");
        }

        try {
            AccountLinkCreateParams params = AccountLinkCreateParams.builder()
                    .setAccount(user.getStripeAccountId())
                    .setReturnUrl(stripeConnectProperties.returnUrl())
                    .setRefreshUrl(stripeConnectProperties.refreshUrl())
                    .setType(AccountLinkCreateParams.Type.ACCOUNT_ONBOARDING)
                    .build();

            AccountLink link = stripeGateway.createAccountLink(params);
            return new OnboardingLinkResponse(link.getUrl());

        } catch (StripeException e) {
            if (isStripeAccountMissing(e)) {
                log.warn("Stripe account {} no longer exists for user {} — resetting state so user can recreate",
                        user.getStripeAccountId(), user.getId());
                resetStripeAccountState(user);
                userRepository.save(user);
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "stripe-account-invalid", "problem.stripe-account-invalid");
            }
            log.error("Failed to create onboarding link for user {}", user.getId(), e);
            throw YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "stripe-link-creation-failed", "problem.stripe-link-creation-failed");
        } catch (Exception e) {
            log.error("Failed to create onboarding link for user {}", user.getId(), e);
            throw YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "stripe-link-creation-failed", "problem.stripe-link-creation-failed");
        }
    }

    /**
     * Returns true if the Stripe exception is a "resource_missing" error, typically thrown
     * when an account, payment intent, or other resource ID stored in our DB no longer exists
     * in Stripe (account deleted in sandbox, key rotation, expired test data, etc.).
     */
    private static boolean isStripeAccountMissing(StripeException e) {
        return "resource_missing".equals(e.getCode());
    }

    /**
     * Resets the user's Stripe Connect state in memory. Caller is responsible for persisting
     * the change via {@code userRepository.save(user)} when this is not part of the same
     * transactional flow (e.g. fall-through to immediate recreation does not require save).
     */
    private void resetStripeAccountState(UserEntity user) {
        user.setStripeAccountId(null);
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        user.setStripeAccountCreatedAt(null);
        user.setStripeOnboardingCompletedAt(null);
    }

    /**
     * Détache le compte Connect encore en attente d'onboarding d'un utilisateur qui change
     * de pays de résidence ({@code ResidenceCountryChangedEvent}, voir
     * {@link ResidenceCountryChangedListener}). Tourne dans la transaction du changement de
     * pays : le détachement et le nouveau pays sont validés ou annulés ensemble.
     *
     * <p>La ligne utilisateur est verrouillée comme pour la création de compte, puis le compte
     * est relu : s'il n'est plus celui annoncé en attente (onboarding terminé ou compte
     * remplacé entre-temps), le pays redevient verrouillé et le changement est refusé (422
     * {@code country-locked}, rollback). Un compte déjà détaché ne demande rien.
     */
    void detachPendingConnectAccountForCountryChange(UUID userId, String pendingAccountId,
                                                     String previousCountry, String newCountry) {
        UserEntity user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
        String currentAccountId = user.getStripeAccountId();
        if (currentAccountId == null || currentAccountId.isBlank()) {
            return;
        }
        boolean stillPending = currentAccountId.equals(pendingAccountId)
                && user.getStripeAccountStatus() == StripeAccountStatus.PENDING_ONBOARDING
                && user.getStripeOnboardingCompletedAt() == null;
        if (!stillPending) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "country-locked", "problem.country-locked");
        }
        resetStripeAccountState(user);
        userRepository.save(user);

        Map<String, Object> payload = new java.util.HashMap<>();
        payload.put("stripeAccountId", currentAccountId);
        payload.put("reason", "RESIDENCE_COUNTRY_CHANGED");
        payload.put("previousCountry", previousCountry);
        payload.put("newCountry", newCountry);
        auditService.log("USER", userId, "STRIPE_ACCOUNT_DETACHED", userId, payload);
        log.info("Pending Stripe account {} detached from user {} after residence country change {} -> {}",
                currentAccountId, userId, previousCountry, newCountry);
    }

    /**
     * Pulls the latest state of the user's Stripe Connect account from Stripe and syncs the
     * local {@code stripe_onboarded} flag. Useful when the {@code account.updated} webhook
     * was missed (e.g. local dev without Stripe CLI, or transient network issue in prod).
     *
     * <p>Authoritative source = Stripe ({@code account.charges_enabled}). We mirror it.
     */
    public ConnectAccountResponse refreshConnectAccount(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);

        if (user.getStripeAccountId() == null || user.getStripeAccountId().isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "stripe-account-required", "problem.stripe-account-required.aucun-compte-stripe-rafraichir");
        }

        if (user.getStripeAccountStatus() == StripeAccountStatus.ONBOARDING_COMPLETE
                && recentlyVerifiedComplete.getIfPresent(user.getId()) != null) {
            return new ConnectAccountResponse(user.getStripeAccountId(), user.getStripeAccountStatus(),
                    connectAvailableFor(user));
        }

        try {
            Account account = stripeGateway.retrieveAccount(user.getStripeAccountId());
            boolean chargesEnabled = Boolean.TRUE.equals(account.getChargesEnabled());
            StripeAccountStatus newStatus = deriveStripeAccountStatus(account);
            if (newStatus == StripeAccountStatus.ONBOARDING_COMPLETE) {
                recentlyVerifiedComplete.put(user.getId(), Boolean.TRUE);
            } else {
                recentlyVerifiedComplete.invalidate(user.getId());
            }

            if (newStatus != user.getStripeAccountStatus()) {
                user.setStripeAccountStatus(newStatus);
                if (newStatus == StripeAccountStatus.ONBOARDING_COMPLETE
                        && user.getStripeOnboardingCompletedAt() == null) {
                    user.setStripeOnboardingCompletedAt(java.time.Instant.now());
                }
                userRepository.save(user);
                // Même événement que le webhook account.updated : quand le retour dans l'app
                // devance le webhook, c'est ce chemin qui termine l'onboarding, et les trajets
                // déjà publiés doivent s'ouvrir à la carte aussi (Sentry FLUTTER-DH).
                if (newStatus == StripeAccountStatus.ONBOARDING_COMPLETE) {
                    eventPublisher.publishEvent(new StripeOnboardingCompletedEvent(user.getId()));
                }
                String action = chargesEnabled ? "STRIPE_ONBOARDING_COMPLETE" : "STRIPE_ONBOARDING_REVOKED";
                auditService.log("USER", user.getId(), action, user.getId(),
                        Map.of("stripeAccountId", account.getId(),
                                "source", "manual-refresh"));
                log.info("Stripe onboarding state synced for user {} : newStatus={}",
                        user.getId(), newStatus);
            }

            return new ConnectAccountResponse(account.getId(), user.getStripeAccountStatus(),
                    connectAvailableFor(user));

        } catch (StripeException e) {
            log.error("Failed to refresh Stripe account {} for user {}",
                    user.getStripeAccountId(), user.getId(), e);
            throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-refresh-failed", "problem.stripe-refresh-failed");
        }
    }

    /**
     * La devise d'un bid est celle de son annonce (gel au premier mouvement d'argent). Un bid
     * né par l'ancien checkout carte portait le défaut EUR de l'entité sur une annonce XOF :
     * Stripe recevait 6 600 « euros » pour 6 600 XOF (recette du 2026-09-09). La garde carte
     * se relit donc sur la devise de l'annonce, puis le bid est réaligné avant tout calcul.
     */
    private SupportedCurrency settleBidCurrency(BidEntity bid, AnnouncementEntity announcement,
                                               SupportedCurrency bidCurrency) {
        // Bid négocié : les montants figés (negotiated_*_eur) vivent dans la devise du bid,
        // héritée du fil ; un trajet dédié a pu naître après, dans une autre devise. Seul un
        // bid direct, dont le montant se calcule sur le prix au kilo de l'annonce, se réaligne.
        boolean negotiated = bid.getNegotiatedGrossEur() != null && bid.getNegotiatedNetEur() != null;
        if (negotiated) {
            return bidCurrency;
        }
        String announcementCurrency = announcement.getCurrency();
        if (announcementCurrency == null || announcementCurrency.equalsIgnoreCase(bid.getCurrency())) {
            return bidCurrency;
        }
        SupportedCurrency settled = SupportedCurrency.fromCodeOrDefault(announcementCurrency);
        if (!CurrencyPaymentRails.allows(settled, com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency.card-cfa");
        }
        String upper = announcementCurrency.toUpperCase(java.util.Locale.ROOT);
        log.warn("Bid {} en {} sur une annonce en {} : devise réalignée sur l'annonce",
                bid.getId(), bid.getCurrency(), upper);
        // Même convention que BidService.createBid : le code ISO en majuscules, jamais le
        // code Stripe en minuscules de SupportedCurrency.
        bid.setCurrency(upper);
        return settled;
    }

    /** Fige sur le bid le taux payé, rachète le code promo appliqué et consomme le bon de parrainage. */
    private void commitPricing(BidEntity bid, UserEntity sender, BigDecimal rate, boolean promoApplied) {
        bid.setCommissionRate(rate);
        bidRepository.save(bid);
        // Rachat du promo (idempotent) — même tx que le bid.save ci-dessus.
        if (promoApplied) {
            var redemption = promoService.redeem(bid.getPromoCode(), sender.getId(), bid.getId(), rate);
            bid.setPromoCodeId(redemption.getPromoCodeId());
            bidRepository.save(bid);
        }
        // Consommation du bon de parrainage (lot 3) — même tx, best-effort : sans
        // effet si l'expéditeur n'en détient aucun (déjà pris en compte, ou jamais eu).
        voucherService.consume(sender.getId(), bid.getId());
    }

    // ── Story 6.3 : Paiement expéditeur avec création d'escrow ───────────────

    // noRollbackFor : l'auto-réparation ci-dessous promeut le bid PUIS lève
    // bid-already-paid. La classe est @Transactional : sans cette exclusion, le
    // 409 annulerait la promotion et l'expéditeur resterait coincé « à payer ».
    @Transactional(noRollbackFor = BidAlreadyPaidException.class)
    public PaymentResponse createEscrow(CreatePaymentRequest request, String firebaseUid) {
        return doCreateEscrow(request, firebaseUid, false, null);
    }

    /**
     * Reprise d'un paiement carte pas encore autorisé avec un AUTRE code promo ({@code null} : code retiré). L'ancien
     * rachat est rendu et le prix recalculé comme au premier paiement ; le PaymentIntent est annulé puis refait si le
     * montant change. Même transaction : un échec laisse l'ancien code et l'ancien prix en place. Le code doit déjà
     * avoir été validé par l'appelant.
     */
    @Transactional(noRollbackFor = BidAlreadyPaidException.class)
    public PaymentResponse createEscrowWithNewPromo(CreatePaymentRequest request, String firebaseUid,
                                                    String promoCode) {
        return doCreateEscrow(request, firebaseUid, true, promoCode);
    }

    private PaymentResponse doCreateEscrow(CreatePaymentRequest request, String firebaseUid,
                                           boolean promoChanged, String newPromoCode) {
        UserEntity sender = findUser(firebaseUid);
        UUID bidId = request.getBidId();

        // Colis verrouillé AVANT toute écriture du paiement (recyclage, report du PaymentIntent,
        // auto-réparation) — ordre unique colis → paiement, PROD_CHECKLIST 9.25.
        lockBidFirst(bidId);
        BidEntity bid = bidRepository.findById(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));

        if (!bid.getSenderId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.cette-demande-vous-appartient");
        }

        // Le paiement est autorisé dès que le bid est PENDING ou ACCEPTED.
        // Si le voyageur refuse (REJECTED), le paiement sera annulé/remboursé automatiquement.
        if (bid.getStatus() == BidStatus.REJECTED
                || bid.getStatus() == BidStatus.CANCELLED
                || bid.getStatus() == BidStatus.COMPLETED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-not-payable", "problem.bid-not-payable", String.valueOf(bid.getStatus()));
        }
        // Bid matérialisé depuis un fil de demande d'envoi : l'expéditeur a payé sur le fil
        // (paiement keyed sur negotiation_thread_id, jamais sur ce bid), qui crée le bid déjà
        // ACCEPTED. findByBidId ne le trouverait pas : sans cette garde, un second escrow
        // débiterait le brut porté par le bid (fil à grille) ou le barème.
        if (bid.getLinkedNegotiationThreadId() != null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-already-completed", "problem.payment-already-completed");
        }

        // Devise figée au bid, pas la préférence courante de l'expéditeur : elle a pu
        // changer depuis la création du bid (lot 2 — gel au premier mouvement d'argent).
        // Comparer les deux ici renvoyait 422 à un expéditeur payant son propre colis.
        SupportedCurrency bidCurrency = SupportedCurrency.fromCode(bid.getCurrency());

        // Zone CFA = pas un pays Stripe Connect (country_unsupported empirique) : le
        // versement au voyageur y est impossible, donc aucun PaymentIntent ne doit
        // jamais être créé dans cette devise. BidService.resolvePaymentMethodFor
        // referme déjà cette porte à la création du bid, mais createEscrow est un
        // endpoint atteignable indépendamment — la garde doit être répétée ici.
        if (!CurrencyPaymentRails.allows(bidCurrency, com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency.card-cfa");
        }

        // Currency ownership is checked before idempotency and any persistent/Stripe effect.
        Optional<PaymentEntity> existing = paymentRepository.findByBidId(bidId);
        if (existing.isPresent()) {
            PaymentEntity payment = existing.get();
            if (payment.getStatus() == PaymentStatus.ESCROW
                    || payment.getStatus() == PaymentStatus.RELEASED) {
                // Auto-réparation : l'escrow est actif mais le bid n'a jamais été promu.
                // Cas réel : bid négocié payé depuis « Mes colis » (POST /payments) à une
                // époque où createEscrow ne reportait pas le PaymentIntent sur le bid —
                // le webhook (findByPaymentIntentId) et confirm-payment (piId null) ne
                // pouvaient donc pas le retrouver, et l'expéditeur restait coincé entre
                // « à payer » et « déjà payé ». Le PaymentEntity n'atteint ESCROW/RELEASED
                // qu'après vérification Stripe : il fait foi, on promeut sans re-vérifier.
                if (bid.getStatus() == BidStatus.AWAITING_PAYMENT) {
                    if (bid.getPaymentIntentId() == null) {
                        bid.setPaymentIntentId(payment.getStripePaymentIntentId());
                    }
                    promoteBid(bid, payment.getStripePaymentIntentId());
                    throw new BidAlreadyPaidException();
                }
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-already-completed", "problem.payment-already-completed");
            }
        }

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        // Lot B (revue round 3 — inventaire, trouvaille non pointée explicitement) : garde
        // centralisée ici plutôt que dupliquée chez chaque appelant. createEscrow a TROIS
        // appelants : BidCheckoutService.checkout (déjà gardé en amont, allowlist stricte
        // == ACTIVE), BidCheckoutService.negotiationCheckout (gardé round 3, OUT_OF_MARKET)
        // — et POST /payments (PaymentController.createEscrow), qui n'avait ABSOLUMENT
        // AUCUNE garde : un sender avec un bid PENDING pouvait ouvrir un escrow Stripe en
        // appelant cet endpoint directement, sur un trajet déjà retiré par la modération.
        // OUT_OF_MARKET (pas != ACTIVE) : reste compatible avec negotiationCheckout sur un
        // trajet partagé passé FULL entretemps.
        if (AnnouncementStatus.OUT_OF_MARKET.contains(announcement.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-active", "problem.announcement-not-active");
        }
        // FLUTTER-GA : passé la date limite de dépôt, aucune demande pas encore acceptée ne
        // s'engage plus. Un colis déjà ACCEPTED (ancien parcours « payer après acceptation »)
        // reste payable : il est engagé, ce n'est plus à cette garde d'en décider.
        if (bid.getStatus() != BidStatus.ACCEPTED) {
            com.yadony.api.matching.HandoverDeadlineRules.assertNotPassed(announcement);
        }

        SupportedCurrency currency = settleBidCurrency(bid, announcement, bidCurrency);

        // SECURITE : le montant net est TOUJOURS recalculé côté serveur à partir
        // des données persistées du bid (grid items snapshotés + poids × prix/kg
        // de l'annonce), jamais pris depuis le client. Le totalNetEur du corps de
        // requête n'est qu'indicatif : s'il est fourni, il doit correspondre au
        // montant serveur, sinon c'est une tentative de falsification (HTTP 422).
        // Sans ce recoupement, un expéditeur pouvait payer un bid 0,01 € et faire
        // sous-payer le voyageur / sous-encaisser la commission.
        //
        // Bid NÉGOCIÉ (fil de prix sur un trajet, cf. BidNegotiationService) : le barème
        // ci-dessous ne décrit plus rien de ce que les deux parties ont convenu. Le
        // montant reste calculé côté serveur — mais depuis l'accord figé à l'acceptation
        // (negotiated_gross_eur / negotiated_net_eur), et non depuis la grille. Le
        // recoupement du totalNetEur client garde donc tout son sens : il est simplement
        // recoupé contre l'accord. Sans cette branche, l'expéditeur serait débité du
        // tarif catalogue et le 422 amount-mismatch tomberait à chaque paiement négocié.
        boolean negotiated = bid.getNegotiatedGrossEur() != null && bid.getNegotiatedNetEur() != null;
        BigDecimal totalNet;
        if (negotiated) {
            totalNet = bid.getNegotiatedNetEur().setScale(2, RoundingMode.HALF_UP);
        } else {
            BigDecimal gridNet = BigDecimal.ZERO;
            for (BidGridItemEntity item : bidGridItemRepository.findByBidId(bidId)) {
                gridNet = gridNet.add(
                    item.getUnitPriceNetSnapshot().multiply(BigDecimal.valueOf(item.getQuantity())));
            }
            // Part au barème : poids × prix au kilo, ou volume × prix au m³ (bateau vendu au m³).
            BigDecimal scheduleNet = com.yadony.api.matching.BidNetTotal.scheduleNet(bid, announcement);
            totalNet = gridNet.add(scheduleNet).setScale(2, RoundingMode.HALF_UP);
        }
        if (totalNet.compareTo(BigDecimal.ZERO) <= 0) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-amount", "problem.invalid-amount");
        }
        if (promoChanged) {
            promoService.releaseForPromoChange(bidId);
            bid.setPromoCodeId(null);
            bid.setPromoCode(newPromoCode);
        }
        // Paiement dont le prix fait foi : aucun quand le code change, le prix se recalcule en entier.
        Optional<PaymentEntity> priced = promoChanged ? Optional.empty() : existing;

        BigDecimal rate;
        boolean promoApplied = false;
        // Montants d'un bid direct à grille figée (devis du premier paiement, ou montants
        // déjà enregistrés sur le paiement existant) ; null sur le chemin hérité.
        PriceBreakdown gridAmounts = null;
        // Bid à grille déjà payé une fois, re-tarifé car son net a changé : son taux est à réécrire.
        boolean repricedRetry = false;
        if (negotiated) {
            // Taux figé à l'ouverture du fil : le prix affiché pendant la discussion
            // doit rester exact même si un override ou une promo change entre-temps.
            rate = bid.getCommissionRate();
            if (rate == null) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-pricing-context-missing", "problem.payment-pricing-context-missing");
            }
        } else if (bid.getCommissionGridId() != null) {
            Optional<PriceBreakdown> committed = priced.flatMap(p -> committedGridAmounts(p, totalNet, currency));
            if (committed.isPresent()) {
                // Nouvelle tentative : les montants déjà arrondis du paiement existant font
                // foi. Ni grille, ni code promo (peut-être déjà racheté), ni taux spécial du
                // jour ne sont relus, et rien n'est reconsommé (existing est présent).
                gridAmounts = committed.get();
                rate = CommissionResult.storableRate(gridAmounts.commission()
                        .divide(gridAmounts.net(), CommissionResult.STORED_RATE_SCALE, RoundingMode.HALF_UP));
                promoApplied = bid.getPromoCodeId() != null;
            } else {
                // Grille figée à la création du bid, jamais la grille du jour (spec §4.4).
                // Règle unique d'un bid à grille, celle de l'affichage : un code déjà racheté
                // (promoCodeId) est relu sans revalidation. Paiement existant dont le net a changé
                // (prix au kilo modifié avant l'accord) : seul ce code racheté peut compter, un code
                // jamais racheté au premier essai n'est pas repris (il ne serait pas racheté ici).
                CommissionReductions reductions = commissionRateResolver.reductionsForBid(
                        announcement.getTravelerId(), sender.getId(),
                        priced.isPresent() ? null : bid.getPromoCode(), bid.getPromoCodeId(), bidId);
                CommissionResult quote = CommissionCalculator.compute(totalNet, currency,
                        commissionGridService.require(bid.getCommissionGridId()), reductions);
                gridAmounts = new PriceBreakdown(quote.net(), quote.commission(), quote.gross());
                // Taux enregistré sur le bid et le rachat : borné sous 1 (CHECK V118), le
                // minimum le fait dépasser 100 % sur un petit net. Informatif ici.
                rate = quote.storableRate();
                // Un code que le minimum rend sans effet n'est ni appliqué ni consommé (spec §4.2).
                // En reprise, seul un code déjà racheté peut compter.
                promoApplied = priced.isPresent()
                        ? bid.getPromoCodeId() != null && quote.promoEffective()
                        : quote.promoEffective();
                repricedRetry = priced.isPresent();
            }
        } else if (promoChanged) {
            // Rattaché au colis : un bon de parrainage déjà consommé au premier essai reste compté.
            rate = commissionRateResolver.resolve(announcement.getTravelerId(), sender.getId(),
                    bid.getPromoCode(), sender.getId(), bidId);
            promoApplied = bid.getPromoCode() != null;
        } else if (existing.isPresent()) {
            // A payment row means pricing was already committed server-side. Never
            // revalidate a consumed promo or current overrides on retries: both may
            // legitimately have changed since the first PaymentIntent was created.
            rate = bid.getCommissionRate();
            if (rate == null) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-pricing-context-missing", "problem.payment-pricing-context-missing.taux-commission-fige-paiement");
            }
        } else {
            // Truly new payment only: promo > overrides > global.
            if (bid.getPromoCode() != null) {
                try {
                    rate = commissionRateResolver.resolve(
                            announcement.getTravelerId(), sender.getId(), bid.getPromoCode());
                    promoApplied = true;
                } catch (YadonyBusinessException e) {
                    log.warn("Promo {} no longer valid for bid {} ({}): falling back to override/global rate",
                            bid.getPromoCode(), bidId, e.getErrorCode());
                    rate = commissionRateResolver.resolve(announcement.getTravelerId(), sender.getId());
                }
            } else {
                rate = commissionRateResolver.resolve(announcement.getTravelerId(), sender.getId());
            }
        }
        // Sur un accord négocié, le brut est le nombre que l'expéditeur a tapé et vu :
        // on le prend tel quel et on en déduit la commission par soustraction, exactement
        // comme BidNegotiationPricing. Le recalculer en net × (1 + taux) pourrait dériver
        // d'un centime après arrondi, et l'expéditeur serait débité d'autre chose que le
        // montant sur lequel il s'est engagé.
        BigDecimal amount;
        BigDecimal commission;
        if (gridAmounts != null) {
            amount = gridAmounts.gross();
            commission = gridAmounts.commission();
        } else {
            amount = negotiated
                    ? bid.getNegotiatedGrossEur().setScale(2, RoundingMode.HALF_UP)
                    : totalNet.multiply(BigDecimal.ONE.add(rate)).setScale(2, RoundingMode.HALF_UP);
            commission = negotiated
                    ? amount.subtract(totalNet)
                    : totalNet.multiply(rate).setScale(2, RoundingMode.HALF_UP);
        }
        CurrencyAmount localAmount = CurrencyAmount.of(amount, currency);
        CurrencyAmount localCommission = CurrencyAmount.of(commission, currency);

        if (promoChanged) {
            // Avant le recyclage : à montant égal, le PaymentIntent est rendu tel quel juste après, le rachat du
            // nouveau code doit déjà être écrit.
            commitPricing(bid, sender, rate, promoApplied);
        }

        PaymentEntity recyclable = null;
        if (existing.isPresent()) {
            PaymentEntity payment = existing.get();
            if (payment.getStatus() == PaymentStatus.PENDING) {
                try {
                    PaymentIntent pi = stripeGateway.retrievePaymentIntent(payment.getStripePaymentIntentId());
                    String piStatus = pi.getStatus();
                    if ("requires_payment_method".equals(piStatus)
                            || "requires_confirmation".equals(piStatus)) {
                        if (matchesExpectedAmountAndCurrency(payment, pi, localAmount)) {
                            attachPaymentIntentToBid(bid, pi.getId());
                            return toPaymentResponse(payment, pi);
                        }
                        log.info("Canceling incompatible legacy PaymentIntent {} for bid {}",
                                payment.getStripePaymentIntentId(), bidId);
                        cancelAndConfirmForRecycle(pi);
                    } else if (!"canceled".equals(piStatus)) {
                        // PI déjà autorisé côté Stripe mais pas encore mis à jour en DB → conflict
                        throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-already-completed", "problem.payment-already-completed");
                    }
                } catch (StripeException e) {
                    log.error("Could not retrieve or cancel existing PaymentIntent for bid {}", bidId, e);
                    // Rien n'a bougé (paiement PENDING, PI inchangé) : le nouvel essai reprend ici.
                    if (StripeUnavailable.isNetworkFailure(e)) {
                        throw StripeUnavailable.exception();
                    }
                    throw stripeRecoveryFailed();
                }
            }
            recyclable = payment;
        }

        UserEntity traveler = userRepository.findById(announcement.getTravelerId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "traveler-not-found", "problem.traveler-not-found"));

        if (traveler.getStripeAccountStatus() != StripeAccountStatus.ONBOARDING_COMPLETE
                || traveler.getStripeAccountId() == null
                || traveler.getStripeAccountId().isBlank()) {
            throw new TravelerNotEligibleForPaymentException(traveler.getId());
        }

        if (request.getTotalNetEur() != null
                && request.getTotalNetEur().setScale(2, RoundingMode.HALF_UP).compareTo(totalNet) != 0) {
            log.warn("Paiement bid {} rejeté : totalNetEur client {} ≠ montant serveur {}",
                    bidId, request.getTotalNetEur(), totalNet);
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "amount-mismatch", "problem.amount-mismatch");
        }

        if (existing.isEmpty() && !promoChanged) {
            commitPricing(bid, sender, rate, promoApplied);
        } else if (repricedRetry) {
            // Ni rachat ni bon : déjà faits au premier essai. Seul le taux informatif suit.
            bid.setCommissionRate(rate);
            bidRepository.save(bid);
        }

        try {
            long commissionCents = localCommission.minor();

            // Customer attaché : rend les cartes réutilisables (YadonyPaymentSheet).
            // Sans effet sur l'escrow (separate charges & transfers inchangé).
            String customerId = ensureStripeCustomer(sender);

            PaymentIntentCreateParams.Builder paramsBuilder = PaymentIntentCreateParams.builder()
                    .setAmount(localAmount.minor())
                    .setCurrency(currency.code())
                    .setCustomer(customerId)
                    .setCaptureMethod(PaymentIntentCreateParams.CaptureMethod.MANUAL)
                    // Approche A : carte + Apple Pay + Google Pay (= "card") + PayPal si
                    // activé (paypalEnabled, ajouté plus bas), tous dans la PaymentSheet.
                    // on_behalf_of retiré : PayPal ne le supporte pas, et il n'est pas requis
                    // en separate charges & transfers.
                    .addPaymentMethodType("card")
                    .setStatementDescriptorSuffix("YADONY")
                    // Separate charges and transfers: no transfer_data, no application_fee_amount.
                    // Funds stay on platform balance (on_behalf_of = statement/dashboard only).
                    // At delivery, DeliveryEventListener creates Transfer(amount - commission).
                    // Commission is explicit in metadata; fund hold is the implicit collection mechanism.
                    .putMetadata("bid_id", bidId.toString())
                    .putMetadata("sender_id", sender.getId().toString())
                    .putMetadata("traveler_id", traveler.getId().toString())
                    .putMetadata("commission_amount", localCommission.major().toPlainString())
                    .putMetadata("currency", currency.code())
                    .putMetadata("commission_rate", rate.toPlainString())
                    .putMetadata("commission_minor", String.valueOf(commissionCents));

            // Défaut aligné sur le toggle « Enregistrer cette carte » (ON) de la sheet.
            // Décochable ensuite via PATCH /payments/intents/{id}/save-payment-method.
            // Posé sur la carte seule : au niveau racine il s'applique aussi à PayPal,
            // que Stripe refuse sans paiements récurrents PayPal activés (FLUTTER-7S).
            // La page PayPal s'affiche dans la langue de l'expéditeur (FLUTTER-NT).
            PaymentIntentCreateParams.PaymentMethodOptions.Builder methodOptions =
                    PaymentIntentCreateParams.PaymentMethodOptions.builder();
            if (paypalEnabled()) {
                paramsBuilder.addPaymentMethodType("paypal");
                methodOptions.setPaypal(paypalOptions(sender));
            }
            if (!Boolean.FALSE.equals(request.getSavePaymentMethod())) {
                methodOptions.setCard(PaymentIntentCreateParams.PaymentMethodOptions.Card.builder()
                        .setSetupFutureUsage(PaymentIntentCreateParams.PaymentMethodOptions
                                .Card.SetupFutureUsage.OFF_SESSION)
                        .build());
            }
            paramsBuilder.setPaymentMethodOptions(methodOptions.build());

            PaymentIntent pi = stripeGateway.createPaymentIntent(paramsBuilder.build());

            PaymentEntity payment = recyclable != null ? recyclable : new PaymentEntity();
            payment.setBidId(bidId);
            payment.setStripePaymentIntentId(pi.getId());
            payment.setAmount(localAmount.major());
            payment.setCommissionAmount(localCommission.major());
            // Le setter de PaymentEntity normalise en MAJUSCULES (V236) ; les params
            // Stripe au-dessus gardent code() minuscule, exigé par leur API.
            payment.setCurrency(currency.code());
            payment.setStatus(PaymentStatus.PENDING);
            payment.setLegacyDestinationCharge(false);
            if (recyclable != null) {
                payment.clearLegacyFxData();
            }
            paymentRepository.save(payment);
            attachPaymentIntentToBid(bid, pi.getId());

            auditService.log("PAYMENT", payment.getId(), "PAYMENT_ESCROW_CREATED", sender.getId(),
                    Map.of("bidId", bidId, "amount", localAmount.major(), "commission", localCommission.major(),
                            "piId", pi.getId()));

            log.info("PaymentIntent {} created for bid {} (sender={})", pi.getId(), bidId, sender.getId());
            PaymentResponse response = toPaymentResponse(payment, pi);
            if (gridAmounts != null) {
                response.setPromoApplied(promoApplied);
            }
            return response;

        } catch (StripeException e) {
            if (isStripeAccountMissing(e)) {
                log.warn("Traveler {} stripe account {} no longer exists in Stripe — resetting state",
                        traveler.getId(), traveler.getStripeAccountId(), e);
                resetStripeAccountState(traveler);
                userRepository.save(traveler);
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "traveler-stripe-invalid", "problem.traveler-stripe-invalid");
            }
            log.error("Stripe PaymentIntent creation failed for bid {}", bidId, e);
            // Exception non vérifiée : la transaction de l'appelant (checkout) est annulée,
            // aucun paiement ni bid à moitié créé ne survit. Un PI éventuellement créé chez
            // Stripe malgré la coupure reste requires_payment_method, sans débit possible.
            if (StripeUnavailable.isNetworkFailure(e)) {
                throw StripeUnavailable.exception();
            }
            throw YadonyBusinessException.localized(HttpStatus.INTERNAL_SERVER_ERROR, "payment-creation-failed", "problem.payment-creation-failed");
        }
    }

    // ── Support YadonyPaymentSheet : customer + cartes enregistrées ─────────────

    /**
     * Langue de la page PayPal : celle choisie par le payeur dans l'app. Sans elle,
     * PayPal suit la langue du navigateur et s'ouvrait en anglais (FLUTTER-NT).
     */
    public static PaymentIntentCreateParams.PaymentMethodOptions.Paypal paypalOptions(UserEntity payer) {
        PaymentIntentCreateParams.PaymentMethodOptions.Paypal.PreferredLocale locale =
                payer.getPreferredLanguage() == AppLanguage.EN
                        ? PaymentIntentCreateParams.PaymentMethodOptions.Paypal.PreferredLocale.EN_GB
                        : PaymentIntentCreateParams.PaymentMethodOptions.Paypal.PreferredLocale.FR_FR;
        return PaymentIntentCreateParams.PaymentMethodOptions.Paypal.builder()
                .setPreferredLocale(locale)
                .build();
    }

    /**
     * Garantit un customer Stripe pour l'utilisateur (créé et persisté si absent).
     * Même pattern que CashCommissionService#ensureStripeCustomer. Public pour le supplément de
     * prix (paiement carte de l'expéditeur avec ses cartes enregistrées).
     */
    public String ensureStripeCustomer(UserEntity user) throws StripeException {
        if (user.getStripeCustomerId() != null) {
            return user.getStripeCustomerId();
        }
        Customer customer = stripeGateway.createCustomer(CustomerCreateParams.builder()
                .setEmail(firebaseContact.getContact(user.getFirebaseUid()).email())
                .putMetadata("yadony_user_id", user.getId().toString())
                .build());
        user.setStripeCustomerId(customer.getId());
        userRepository.save(user);
        log.info("Stripe customer {} created for user {}", customer.getId(), user.getId());
        return customer.getId();
    }

    /**
     * Clé éphémère Stripe pour la PaymentSheet native (flutter_stripe) : lui permet de lire/gérer
     * les cartes enregistrées du customer sans exposer la clé secrète Stripe au client. Doit être
     * créée avec la version d'API exacte demandée par le SDK — sinon la sheet native rejette la clé.
     */
    public EphemeralKeyResponse createEphemeralKey(String firebaseUid, String stripeVersion) {
        UserEntity user = findUser(firebaseUid);
        try {
            String customerId = ensureStripeCustomer(user);
            // stripe-java exige la version d'API du client mobile sur les params eux-mêmes
            // (EphemeralKeyCreateParams.setStripeVersion) — un override via RequestOptions
            // est rejeté à l'exécution par EphemeralKey.create.
            EphemeralKey key = stripeGateway.createEphemeralKey(
                    EphemeralKeyCreateParams.builder()
                            .setCustomer(customerId)
                            .setStripeVersion(stripeVersion)
                            .build());
            return new EphemeralKeyResponse(key.getSecret(), customerId);
        } catch (StripeException e) {
            log.error("Failed to create Stripe ephemeral key for user {}", user.getId(), e);
            if (StripeUnavailable.isNetworkFailure(e)) {
                throw StripeUnavailable.exception();
            }
            throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "ephemeral-key-creation-failed", "problem.ephemeral-key-creation-failed");
        }
    }

    /**
     * Cartes enregistrées du customer de l'utilisateur courant.
     * Jamais bloquant : pas de customer ou Stripe en erreur → liste vide.
     */
    @Transactional(readOnly = true)
    public List<PaymentMethodResponse> listSavedPaymentMethods(String firebaseUid) {
        UserEntity user = findUser(firebaseUid);
        if (user.getStripeCustomerId() == null) {
            return List.of();
        }
        try {
            return PaymentMethod.list(PaymentMethodListParams.builder()
                            .setCustomer(user.getStripeCustomerId())
                            .setType(PaymentMethodListParams.Type.CARD)
                            .build())
                    .getData().stream()
                    .map(pm -> new PaymentMethodResponse(
                            pm.getId(),
                            pm.getCard().getBrand(),
                            pm.getCard().getLast4(),
                            pm.getCard().getExpMonth().intValue(),
                            pm.getCard().getExpYear().intValue()))
                    .toList();
        } catch (StripeException e) {
            log.warn("Could not list payment methods for user {} (customer {})",
                    user.getId(), user.getStripeCustomerId(), e);
            return List.of();
        }
    }

    /**
     * Met à jour le flag « enregistrer la carte » (setup_future_usage) sur un
     * PaymentIntent non confirmé. Ownership vérifié via metadata sender_id.
     */
    public void updateSavePaymentMethod(String paymentIntentId, boolean save, String firebaseUid) {
        UserEntity user = findUser(firebaseUid);

        PaymentIntent pi;
        try {
            pi = PaymentIntent.retrieve(paymentIntentId);
        } catch (StripeException e) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "payment-intent-not-found", "problem.payment-intent-not-found");
        }

        String senderId = pi.getMetadata() == null ? null : pi.getMetadata().get("sender_id");
        if (senderId == null || !senderId.equals(user.getId().toString())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.paiement-vous-appartient-pas");
        }

        String status = pi.getStatus();
        if (!"requires_payment_method".equals(status) && !"requires_confirmation".equals(status)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "intent-not-editable", "problem.intent-not-editable");
        }

        try {
            PaymentIntentUpdateParams.Builder update = PaymentIntentUpdateParams.builder();
            // Sur la carte seule, comme à la création (PayPal refuse setup_future_usage).
            if (save) {
                update.setPaymentMethodOptions(PaymentIntentUpdateParams.PaymentMethodOptions.builder()
                        .setCard(PaymentIntentUpdateParams.PaymentMethodOptions.Card.builder()
                                .setSetupFutureUsage(PaymentIntentUpdateParams.PaymentMethodOptions
                                        .Card.SetupFutureUsage.OFF_SESSION)
                                .build())
                        .build());
            } else {
                // Chaîne vide = clear du champ côté API Stripe (le setter n'accepte pas null).
                update.putExtraParam("payment_method_options",
                        Map.of("card", Map.of("setup_future_usage", "")));
            }
            pi.update(update.build());
        } catch (StripeException e) {
            log.error("Failed to update setup_future_usage on {} for user {}",
                    paymentIntentId, user.getId(), e);
            throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-update-failed", "problem.stripe-update-failed");
        }
    }

    // ── Webhook handlers (package-private — appelés depuis PaymentStripeWebhookHandler) ──

    void handleAccountUpdated(Event event) {
        Account account = resolveAccountFromEvent(event);
        if (account == null) return;

        String accountId = account.getId();
        userRepository.findByStripeAccountId(accountId).ifPresent(user -> {
            StripeAccountStatus newStatus = deriveStripeAccountStatus(account);

            if (newStatus == StripeAccountStatus.PENDING_ONBOARDING
                    && user.getStripeAccountStatus() == StripeAccountStatus.PENDING_ONBOARDING) {
                return;
            }

            if (newStatus == StripeAccountStatus.ONBOARDING_COMPLETE
                    && user.getStripeAccountStatus() != StripeAccountStatus.ONBOARDING_COMPLETE) {
                user.setStripeOnboardingCompletedAt(java.time.Instant.now());
                eventPublisher.publishEvent(new StripeOnboardingCompletedEvent(user.getId()));
                auditService.log("USER", user.getId(), "STRIPE_ONBOARDING_COMPLETE",
                        user.getId(), Map.of("stripeAccountId", accountId));
                log.info("Stripe onboarding complete for user {}", user.getId());
            }

            user.setStripeAccountStatus(newStatus);
            userRepository.save(user);
        });
    }

    private Account resolveAccountFromEvent(Event event) {
        var deserialized = event.getDataObjectDeserializer().getObject();
        if (deserialized.isPresent() && deserialized.get() instanceof Account a) {
            return a;
        }
        // Fallback : version API du payload ≠ SDK → récupérer via API
        String accountId = event.getAccount();
        if (accountId == null) {
            log.warn("handleAccountUpdated: no account ID in event {}", event.getId());
            return null;
        }
        try {
            return stripeGateway.retrieveAccount(accountId);
        } catch (StripeException e) {
            log.error("handleAccountUpdated: failed to fetch account {} for event {}", accountId, event.getId(), e);
            return null;
        }
    }

    /**
     * Derives the {@link StripeAccountStatus} from a Stripe {@link Account} object.
     * Single source of truth used by both {@code handleAccountUpdated} and {@code refreshConnectAccount}.
     */
    private StripeAccountStatus deriveStripeAccountStatus(Account account) {
        boolean chargesEnabled = Boolean.TRUE.equals(account.getChargesEnabled());
        boolean payoutsEnabled = Boolean.TRUE.equals(account.getPayoutsEnabled());
        String disabledReason = account.getRequirements() != null
                ? account.getRequirements().getDisabledReason()
                : null;

        if (chargesEnabled && payoutsEnabled) {
            return StripeAccountStatus.ONBOARDING_COMPLETE;
        } else if (disabledReason != null && disabledReason.startsWith("rejected")) {
            return StripeAccountStatus.REJECTED;
        } else if (disabledReason != null && disabledReason.startsWith("requirements.")) {
            // "requirements.past_due" / "requirements.currently_due" /
            // "requirements.pending_verification" : Stripe attend des
            // informations, l'onboarding n'est simplement pas fini. C'est le
            // cas de TOUT compte Express fraîchement créé — le classer DISABLED
            // envoyait l'utilisateur sur un écran « compte désactivé » sans
            // issue, alors que la seule action utile est de reprendre
            // l'onboarding.
            return StripeAccountStatus.PENDING_ONBOARDING;
        } else if (disabledReason != null) {
            // Raisons hors "requirements" : "listed", "platform_paused",
            // "under_review", "other" — restriction subie, l'utilisateur ne
            // peut rien fournir pour la lever lui-même.
            return StripeAccountStatus.DISABLED;
        } else {
            return StripeAccountStatus.PENDING_ONBOARDING;
        }
    }

    /**
     * Fait passer en séquestre (PENDING → ESCROW) le paiement carte d'un fil de négociation,
     * dès que le {@code /checkout} synchrone a vu Stripe confirmer l'autorisation
     * ({@code requires_capture}). Filet jumeau de {@link #confirmBidPayment}, qui ne couvre
     * que les paiements rattachés à un colis ({@code bid_id}) : un paiement de négociation
     * n'a pas de colis au moment du paiement, ce filet ne le retrouvait jamais.
     *
     * <p>Sans lui, le paiement ne dépendait que du webhook
     * {@code payment_intent.amount_capturable_updated}. Staging ne l'a JAMAIS reçu (aucune
     * ligne dans {@code stripe_event_inbox} depuis le 3 août) : 6 paiements de négociation y
     * sont restés PENDING, dont 3 livrés. {@code DeliveryEventListener} ignorait alors la
     * libération, l'autorisation expirait à J+7 et le voyageur n'était pas payé (sonde
     * INV-08, 500391e5).
     *
     * <p>Idempotent : un webhook tardif, ou un second appel, ne change rien. Le fil est
     * verrouillé le temps de la lecture pour qu'un seul des deux promeuve. Un paiement déjà
     * CANCELLED, REFUNDED ou RELEASED n'est jamais ressuscité.
     *
     * @return vrai si ce paiement vient de passer en ESCROW
     */
    @Transactional
    public boolean promoteNegotiationEscrowIfPending(UUID threadId, String paymentIntentId, String chargeId) {
        PaymentEntity payment = paymentRepository.findByNegotiationThreadIdForUpdate(threadId).orElse(null);
        if (payment == null || paymentIntentId == null
                || !paymentIntentId.equals(payment.getStripePaymentIntentId())) {
            return false;
        }
        boolean changed = false;
        if (chargeId != null && payment.getStripeChargeId() == null) {
            payment.setStripeChargeId(chargeId);
            changed = true;
        }
        boolean promoted = false;
        if (payment.getStatus() == PaymentStatus.PENDING) {
            payment.setStatus(PaymentStatus.ESCROW);
            changed = true;
            promoted = true;
            auditService.log("PAYMENT", payment.getId(), "PAYMENT_ESCROW_ACTIVE", threadId,
                    Map.of("piId", paymentIntentId, "source", "negotiationCheckout"));
            log.info("Negotiation payment {} set to ESCROW via checkout (PI={})", payment.getId(), paymentIntentId);
            // Déclenche la capture (NegotiationCaptureListener, après commit). Le webhook qui
            // arrive ensuite trouve le paiement déjà ESCROW et ne publie plus rien : sans cette
            // ligne, l'autorisation n'était jamais capturée et expirait à J+7.
            eventPublisher.publishEvent(new PaymentEscrowReadyEvent(null, payment.getId()));
        }
        if (changed) {
            paymentRepository.save(payment);
        }
        return promoted;
    }

    void handlePaymentEscrowActive(Event event) {
        PaymentIntent pi;
        Optional<com.stripe.model.StripeObject> objOpt = event.getDataObjectDeserializer().getObject();
        if (objOpt.isPresent()) {
            pi = (PaymentIntent) objOpt.get();
        } else {
            // API version mismatch between Stripe CLI/server and Java SDK — fall back to live API fetch.
            try {
                String rawJson = event.getDataObjectDeserializer().getRawJson();
                JsonNode node = objectMapper.readTree(rawJson);
                String piId = node.get("id").asText();
                pi = stripeGateway.retrievePaymentIntent(piId);
                log.debug("handlePaymentEscrowActive: deserializer was empty for event {}, fetched PI {} via API",
                        event.getId(), piId);
            } catch (Exception e) {
                log.error("handlePaymentEscrowActive: cannot resolve PaymentIntent from event {}: {}",
                        event.getId(), e.getMessage(), e);
                return;
            }
        }

        applyPaymentEscrowActive(pi);
    }

    /**
     * Traitement de {@code payment_intent.amount_capturable_updated} à partir du PaymentIntent
     * déjà lu : PENDING → ESCROW + {@link PaymentEscrowReadyEvent}, charge id, promotion du bid,
     * finalisation de la négociation. Partagé avec la resynchronisation admin
     * ({@link PaymentStripeResyncService}) pour qu'elle applique EXACTEMENT le même traitement.
     */
    void applyPaymentEscrowActive(PaymentIntent pi) {
        applyPaymentEscrowActive(pi, false);
    }

    /**
     * Comme {@link #applyPaymentEscrowActive(PaymentIntent)}, l'appelant précisant s'il capture et
     * verse lui-même juste après le commit ({@link PaymentEscrowReadyEvent#isCallerSettles()}) :
     * c'est le cas de la resynchronisation d'un paiement dont le colis est déjà livré.
     */
    void applyPaymentEscrowActive(PaymentIntent pi, boolean callerSettles) {
        final PaymentIntent finalPi = pi;
        // Colis verrouillé AVANT le paiement (YADONY-BACK-STAGING-18) : même ordre que
        // confirm-payment, createEscrow, l'annulation avant paiement et la livraison.
        lockBidOfPaymentIntent(finalPi.getId());
        Optional<PaymentEntity> found = paymentRepository.findByStripePaymentIntentId(finalPi.getId());

        found.ifPresent(payment -> {

            // Persist the Stripe Charge id for later Transfer.sourceTransaction reconciliation.
            // Idempotent: only set once.
            // Écritures ciblées seulement, jamais de save de l'entité : chargée par l'appelant
            // (resynchronisation), elle peut précéder le verrou et réécrirait des colonnes
            // périmées. La session est ensuite réalignée sur la ligne écrite.
            writeChargeIdIfMissing(payment, finalPi.getLatestCharge());

            // Écriture conditionnelle : un paiement annulé entre la lecture ci-dessus et ce point
            // (annulation avant paiement concurrente) n'est jamais ressuscité en séquestre.
            if (payment.getStatus() == PaymentStatus.PENDING
                    && paymentRepository.markCardEscrowIfPending(payment.getId()) == 1) {
                auditService.log("PAYMENT", payment.getId(), "PAYMENT_ESCROW_ACTIVE",
                        payment.getBidId(),
                        Map.of("piId", finalPi.getId(), "amountCapturable", finalPi.getAmountCapturable()));
                log.info("Payment {} now in ESCROW (PI={})", payment.getId(), finalPi.getId());
                eventPublisher.publishEvent(
                        new PaymentEscrowReadyEvent(payment.getBidId(), payment.getId(), callerSettles));
            }
            realign(payment);
        });

        // Paiement mort (annulé avant paiement, remboursé) : l'autorisation est libérée, le bid
        // n'est jamais promu, la négociation jamais finalisée.
        if (found.isPresent() && releaseIfPaymentDead(found.get(), finalPi.getId())) {
            return;
        }

        // Promotion conditionnelle du bid AWAITING_PAYMENT (écriture WHERE status = AWAITING_PAYMENT).
        promoteBidOnPaymentAuthorized(finalPi.getId());

        // Marketplace package_request flow: if this PI is bound to a negotiation thread,
        // ask the NegotiationService to finalize via the application context (avoid circular DI).
        String scope = finalPi.getMetadata().get("scope");
        String negotiationThreadId = finalPi.getMetadata().get("negotiation_thread_id");
        if ("NEGOTIATION".equals(scope) && negotiationThreadId != null) {
            eventPublisher.publishEvent(new NegotiationPaymentAuthorizedEvent(
                    java.util.UUID.fromString(negotiationThreadId),
                    java.util.UUID.fromString(finalPi.getMetadata().get("sender_id")),
                    finalPi.getId()
            ));
        }
    }

    /**
     * Ordre de verrous UNIQUE colis → paiement (PROD_CHECKLIST 9.25) : tout chemin qui écrit un
     * paiement de colis pose d'abord le verrou de ligne du colis, tenu jusqu'au commit. Appelé
     * AVANT toute lecture d'entité paiement et toute écriture (un setter sur une entité chargée
     * déclenche un flush complet au premier UPDATE ciblé suivant, qui prendrait alors le verrou du
     * paiement en premier). Réentrant : sans effet si la transaction tient déjà ce verrou
     * (negotiation/checkout → confirmBidPayment).
     */
    private int lockBidFirst(UUID bidId) {
        return bidId == null ? 0 : bidRepository.lockForUpdate(bidId);
    }

    /**
     * Verrou du colis d'un paiement, pour un appelant qui va relire puis écrire ce paiement
     * ({@link PaymentStripeResyncService}) : à appeler AVANT de charger l'entité paiement.
     */
    void lockBidOfPayment(UUID paymentId) {
        lockBidFirst(paymentRepository.findBidIdById(paymentId).orElse(null));
    }

    /**
     * Verrouille le colis d'un PaymentIntent : celui du paiement (requête scalaire), à défaut celui
     * qui porte ce PaymentIntent. Aucun colis (paiement de négociation encore sans colis) : rien.
     */
    private void lockBidOfPaymentIntent(String paymentIntentId) {
        UUID bidId = paymentRepository.findBidIdByStripePaymentIntentId(paymentIntentId)
                .or(() -> bidRepository.findIdByPaymentIntentId(paymentIntentId))
                .orElse(null);
        lockBidFirst(bidId);
    }

    /**
     * Réaligne une entité de la session sur sa ligne en base (verrou pris, ou écritures ciblées
     * faites) : jamais d'entité périmée ni sale qu'un flush réécrirait en entier.
     *
     * @return faux si la ligne a disparu entre-temps (soft delete, filtre {@code deleted_at})
     */
    private boolean realign(Object entity) {
        if (entityManager == null || !entityManager.contains(entity)) {
            return true;
        }
        try {
            entityManager.refresh(entity);
            return true;
        } catch (jakarta.persistence.EntityNotFoundException gone) {
            return false;
        }
    }

    /** Charge id Stripe reporté par écriture ciblée (jamais par un setter sur l'entité). */
    private void writeChargeIdIfMissing(PaymentEntity payment, String chargeId) {
        if (chargeId != null && payment.getStripeChargeId() == null) {
            paymentRepository.setStripeChargeIdIfMissing(payment.getId(), chargeId);
        }
    }

    /**
     * Statut RELU EN BASE (pas celui de la session, peut-être périmé) : CANCELLED ou REFUNDED,
     * l'autorisation qui arrive est libérée par {@link LateAuthorizationReleaser}.
     *
     * @return vrai si le paiement est mort (l'appelant ne promeut rien)
     */
    private boolean releaseIfPaymentDead(PaymentEntity payment, String paymentIntentId) {
        PaymentStatus fresh = paymentRepository.findStatusById(payment.getId()).orElse(payment.getStatus());
        if (fresh != PaymentStatus.CANCELLED && fresh != PaymentStatus.REFUNDED) {
            return false;
        }
        log.warn("Autorisation reçue pour le paiement {} déjà {} (PI={}) : aucune promotion",
                payment.getId(), fresh, paymentIntentId);
        // Le libérateur ne lève jamais : état terminal, un webhook en 500 bouclerait chez Stripe.
        // REFUNDED : au plus l'annulation d'une autorisation encore en place, jamais de Refund.
        if (lateAuthorizationReleaser != null) {
            lateAuthorizationReleaser.release(payment.getId(), paymentIntentId, payment.getBidId(), fresh);
        }
        return true;
    }

    /**
     * Promotes a bid from AWAITING_PAYMENT → PENDING when the Stripe PaymentIntent
     * has been authorized (capture_method=manual hold posted).
     * Publishes BidCreatedEvent so the traveler is notified (« nouvelle demande », ou « paiement reçu »
     * pour un prix convenu dans le fil du trajet).
     * Idempotent: silent no-op if bid not in AWAITING_PAYMENT.
     */
    @Transactional
    public boolean promoteBidOnPaymentAuthorized(String paymentIntentId) {
        // Écrit le colis seul : aucun verrou de paiement n'est pris ici, l'ordre colis → paiement
        // est tenu par les appelants qui écrivent aussi le paiement (lockBidFirst en tête).
        return bidRepository.findByPaymentIntentId(paymentIntentId)
                .map(bid -> promoteBid(bid, paymentIntentId))
                .orElse(false);
    }

    /**
     * Reporte le PaymentIntent sur le bid s'il n'en porte pas déjà un.
     *
     * <p>Indispensable, et pas seulement cosmétique : le webhook
     * {@code amount_capturable_updated} retrouve le bid par {@code findByPaymentIntentId},
     * {@link #confirmBidPayment} et {@code AwaitingPaymentCleanupScheduler} lisent
     * {@code bid.paymentIntentId}. Historiquement seuls {@code BidCheckoutService.checkout}
     * et {@code negotiationCheckout} le posaient ; un bid payé via {@code POST /payments}
     * (bouton « Payer mon envoi » de Mes colis sur un accord négocié) restait donc
     * invisible pour ces trois filets et ne quittait jamais {@code AWAITING_PAYMENT}.
     */
    private void attachPaymentIntentToBid(BidEntity bid, String paymentIntentId) {
        if (paymentIntentId == null || paymentIntentId.equals(bid.getPaymentIntentId())) {
            return;
        }
        bid.setPaymentIntentId(paymentIntentId);
        bidRepository.save(bid);
    }

    /**
     * Promotion effective {@code AWAITING_PAYMENT → PAYMENT_ESCROWED} d'un bid déjà
     * chargé. Idempotente : silencieuse si le bid n'est pas en {@code AWAITING_PAYMENT}.
     */
    /** @return vrai si CETTE écriture a promu le bid */
    private boolean promoteBid(BidEntity bid, String paymentIntentId) {
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT) return false;
        // Écriture conditionnelle : jamais de promotion d'un bid annulé avant paiement entre la
        // lecture et ce point (l'UPDATE attend le verrou de l'annulation puis relit la ligne).
        if (bidRepository.promoteToEscrowedIfAwaitingPayment(bid.getId()) == 0) {
            log.info("Bid {} plus en AWAITING_PAYMENT (PI={}) : pas de promotion", bid.getId(), paymentIntentId);
            return false;
        }

        // Session alignée sur la ligne écrite, sauvegardée seulement APRÈS la promotion gagnée :
        // elle ne réécrit que des valeurs à jour (et le PaymentIntent reporté par createEscrow).
        bid.setStatus(BidStatus.PAYMENT_ESCROWED);
        bid.setAwaitingPaymentExpiresAt(null);
        bidRepository.save(bid);

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> new IllegalStateException("announcement not found for bid " + bid.getId()));
        UserEntity sender = userRepository.findById(bid.getSenderId()).orElse(null);
        // null (pas de repli en dur) : NotificationTexts.newBid rend le repli générique dans
        // la langue du destinataire, jamais dans celle de l'expéditeur ni du serveur.
        String senderName = (sender != null && sender.getFirstName() != null && !sender.getFirstName().isBlank())
                ? sender.getFirstName() : null;
        String corridor = announcement.getDepartureCity() + " → " + announcement.getArrivalCity();

        auditService.log("BID", bid.getId(), "BID_CREATED", bid.getSenderId(),
                Map.of("announcementId", bid.getAnnouncementId().toString(),
                        "weightKg", bid.getWeightKg() != null ? bid.getWeightKg().toString() : "0",
                        "paymentIntentId", paymentIntentId));

        // Prix convenu dans le fil du trajet (colis ordinaire ou achat en ligne) : le voyageur est prévenu que
        // l'expéditeur a payé, pas d'une « nouvelle demande » (BidNegotiationPaymentNotificationListener).
        eventPublisher.publishEvent(new BidCreatedEvent(
                bid.getId(), announcement.getId(), announcement.getTravelerId(), bid.getSenderId(),
                senderName, bid.getWeightKg(), corridor, bid.getNegotiatedGrossEur() != null));

        log.info("Bid {} promoted to PAYMENT_ESCROWED (PI={})", bid.getId(), paymentIntentId);
        return true;
    }

    /**
     * Synchronous safety net for clients that just confirmed payment via Stripe SDK.
     * Retrieves the PaymentIntent from Stripe and, if authorized
     * (requires_capture / succeeded / processing), promotes the bid to PENDING.
     *
     * This avoids depending on the Stripe webhook in environments where it
     * cannot reach the backend (local dev) and acts as a redundant safety net
     * in production. Idempotent: no-op if the bid is not in AWAITING_PAYMENT.
     *
     * @return true if the bid is now in PENDING state, false otherwise
     */
    /**
     * {@link #confirmBidPayment} rejoué DANS la transaction d'un checkout (auto-réparation) : une
     * erreur métier (Stripe injoignable, colis introuvable) survient avant toute écriture et ne
     * doit pas marquer rollback-only la transaction de l'appelant, qui poursuit son parcours.
     * Un conflit de verrou, lui, remonte et annule tout : PostgreSQL a déjà avorté la transaction.
     */
    @Transactional(noRollbackFor = YadonyBusinessException.class)
    public boolean confirmBidPaymentWithinCaller(UUID bidId) {
        return confirmBidPayment(bidId);
    }

    @Transactional
    public boolean confirmBidPayment(UUID bidId) {
        BidEntity bid = bidRepository.findById(bidId).orElseThrow(() ->
                YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found.bid-introuvable"));

        if (bid.getStatus() == BidStatus.PAYMENT_ESCROWED) {
            return true;
        }
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT) {
            return false;
        }

        String piId = bid.getPaymentIntentId();
        if (piId == null) {
            log.warn("Bid {} in AWAITING_PAYMENT has no paymentIntentId", bidId);
            return false;
        }

        try {
            PaymentIntent pi = stripeGateway.retrievePaymentIntent(piId);
            String status = pi.getStatus();
            if ("requires_capture".equals(status)
                    || "succeeded".equals(status)
                    || "processing".equals(status)) {
                // Colis verrouillé AVANT le paiement, et relu sous ce verrou : l'appel Stripe
                // ci-dessus s'est fait sans verrou, un webhook ou un checkout concurrent a pu
                // passer entre-temps (YADONY-BACK-STAGING-18 : confirm-payment prenait le
                // paiement puis le colis, negotiation/checkout le colis puis le paiement).
                if (lockBidFirst(bidId) == 0 || !realign(bid)) {
                    // Colis retiré pendant l'appel Stripe (abandon AWAITING_PAYMENT expiré, soft
                    // delete) : plus rien à promouvoir, jamais de 500.
                    log.info("Bid {} plus disponible pendant la vérification Stripe (PI {}) : pas de promotion",
                            bidId, piId);
                    return false;
                }
                if (bid.getStatus() == BidStatus.PAYMENT_ESCROWED) {
                    return true;
                }
                if (bid.getStatus() != BidStatus.AWAITING_PAYMENT || !piId.equals(bid.getPaymentIntentId())) {
                    log.info("Bid {} a changé pendant la vérification Stripe (statut {}, PI {}) : pas de promotion",
                            bidId, bid.getStatus(), bid.getPaymentIntentId());
                    return false;
                }
                // Paiement ensuite (écriture conditionnelle), promotion enfin et seulement si le
                // paiement n'est pas mort : un bid annulé avant paiement n'est jamais ressuscité.
                Optional<PaymentEntity> found = paymentRepository.findByBidId(bidId);
                found.ifPresent(payment -> {
                    // Écritures ciblées seulement (jamais de save d'entité), comme le webhook.
                    writeChargeIdIfMissing(payment, pi.getLatestCharge());
                    if (payment.getStatus() == PaymentStatus.PENDING
                            && paymentRepository.markCardEscrowIfPending(payment.getId()) == 1) {
                        auditService.log("PAYMENT", payment.getId(), "PAYMENT_ESCROW_ACTIVE",
                                payment.getBidId(),
                                Map.of("piId", pi.getId(), "source", "confirmBidPayment"));
                        log.info("Payment {} set to ESCROW via confirmBidPayment (PI={})",
                                payment.getId(), pi.getId());
                    }
                    realign(payment);
                });
                if (found.isPresent() && releaseIfPaymentDead(found.get(), piId)) {
                    return false;
                }
                // Vrai résultat : promu ici, ou déjà promu par une écriture concurrente
                // (webhook) ; faux si le bid a quitté AWAITING_PAYMENT autrement (annulé).
                if (promoteBidOnPaymentAuthorized(piId)) {
                    return true;
                }
                return bidRepository.findStatusById(bidId).orElse(null) == BidStatus.PAYMENT_ESCROWED;
            }
            log.info("Bid {} not promoted: PI {} status={}", bidId, piId, status);
            return false;
        } catch (StripeException e) {
            log.error("Failed to retrieve PI {} for bid {}: {}", piId, bidId, e.getMessage());
            if (StripeUnavailable.isNetworkFailure(e)) {
                throw StripeUnavailable.exception();
            }
            throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-error", "problem.stripe-error");
        }
    }

    void handlePaymentFailed(Event event) {
        event.getDataObjectDeserializer().getObject().ifPresent(obj -> applyPaymentFailed((PaymentIntent) obj));
    }

    /** Traitement de {@code payment_intent.payment_failed} (partagé avec la resynchronisation admin). */
    void applyPaymentFailed(PaymentIntent pi) {
        paymentRepository.findByStripePaymentIntentId(pi.getId()).ifPresent(payment -> {
            if (payment.getStatus() == PaymentStatus.PENDING) {
                payment.setStatus(PaymentStatus.FAILED);
                paymentRepository.save(payment);
                auditService.log("PAYMENT", payment.getId(), "PAYMENT_FAILED",
                        payment.getBidId(),
                        Map.of("piId", pi.getId()));
                log.warn("Payment {} FAILED (PI={})", payment.getId(), pi.getId());
            }
        });
    }

    void handleChargeRefunded(Event event) {
        event.getDataObjectDeserializer().getObject().ifPresent(obj -> {
            Charge charge = (Charge) obj;
            String piId = charge.getPaymentIntent();
            if (piId == null) {
                log.debug("charge.refunded event has no paymentIntent — ignoring");
                return;
            }
            paymentRepository.findByStripePaymentIntentId(piId).ifPresent(payment -> {
                Long amountRefundedCents = charge.getAmountRefunded();
                Long amountCents = charge.getAmount();
                if (amountRefundedCents == null || amountCents == null) {
                    log.warn("charge.refunded pour PI {} sans montant exploitable — ignoré", piId);
                    return;
                }
                // Montants Stripe en unités mineures de la devise persistée. amount_refunded est CUMULÉ et
                // ABSOLU : rejouer le même webhook réécrit la même valeur (idempotent).
                SupportedCurrency paymentCurrency = SupportedCurrency.fromCode(payment.getCurrency());
                if (paymentCurrency == null) {
                    paymentCurrency = SupportedCurrency.EUR;
                }
                BigDecimal refunded = BigDecimal.valueOf(amountRefundedCents, paymentCurrency.minorUnit());
                boolean fullRefund = amountRefundedCents >= amountCents;
                // compareTo (et non equals) : insensible à l'échelle BigDecimal — la valeur
                // relue depuis NUMERIC(10,2) peut différer d'échelle sans changer de montant.
                boolean alreadyRecorded = payment.getRefundedAmount() != null
                        && payment.getRefundedAmount().compareTo(refunded) == 0;

                if (payment.getStatus() == PaymentStatus.RELEASED) {
                    payment.setRefundedAmount(refunded);
                    paymentRepository.save(payment);
                    if (!alreadyRecorded) {
                        auditService.log("PAYMENT", payment.getId(), "REFUND_AFTER_RELEASE",
                                payment.getBidId(),
                                Map.of("piId", piId, "refundedAmount", refunded.toPlainString(),
                                        "full", String.valueOf(fullRefund)));
                        adminAlert.raise("REFUND_AFTER_RELEASE",
                                "Remboursement Stripe reçu sur un paiement déjà versé au voyageur — "
                                        + "réconciliation manuelle requise (payment " + payment.getId() + ")",
                                Map.of("paymentId", payment.getId().toString(), "piId", piId,
                                        "refundedAmount", refunded.toPlainString()));
                    }
                    return;
                }

                if (!fullRefund) {
                    // Partiel : écriture ciblée de refunded_amount, jamais un save de l'entité. Celle-ci a été
                    // lue sans verrou : quand RefundProcessor rembourse moins une retenue d'annulation, Stripe
                    // envoie ce webhook pendant que la transaction du remboursement (claim REFUNDED) est encore
                    // ouverte ; le paiement a donc été lu ESCROW, et le flush de l'entité entière (ni @Version
                    // ni @DynamicUpdate) réécrirait ce statut périmé par-dessus le REFUNDED commité.
                    paymentRepository.recordRefundedAmount(payment.getId(), refunded);
                    if (!alreadyRecorded) {
                        auditService.log("PAYMENT", payment.getId(), "PAYMENT_PARTIALLY_REFUNDED",
                                payment.getBidId(),
                                Map.of("piId", piId, "refundedAmount", refunded.toPlainString()));
                        log.info("Refund partiel {} enregistré pour payment {} (statut inchangé)",
                                refunded, payment.getId());
                    }
                    return;
                }

                payment.setRefundedAmount(refunded);
                if (payment.getStatus() != PaymentStatus.REFUNDED) {
                    payment.setStatus(PaymentStatus.REFUNDED);
                    auditService.log("PAYMENT", payment.getId(), "PAYMENT_REFUNDED",
                            payment.getBidId(), Map.of("piId", piId, "source", "stripe_webhook"));
                    log.info("Refund total confirmé par webhook pour payment {}", payment.getId());
                }
                paymentRepository.save(payment);
            });
        });
    }

    // ── Story 6.3 : Statut paiement pour un bid ──────────────────────────────

    public Optional<PaymentResponse> getPaymentStatusForBid(UUID bidId, String callerFirebaseUid) {
        UserEntity caller = findUser(callerFirebaseUid);

        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null) {
            return Optional.empty();
        }

        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);

        boolean isSender = bid.getSenderId().equals(caller.getId());
        boolean isTraveler = announcement != null && announcement.getTravelerId().equals(caller.getId());

        if (!isSender && !isTraveler) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "access-denied", "problem.access-denied");
        }

        return paymentRepository.findByBidId(bidId)
                // Negotiation-flow shipments (dedicated / linked trips paid via Stripe)
                // store the escrow payment against the negotiation thread, with a NULL
                // bid_id — the bid is materialised AFTER payment (ThreadAcceptedBidListener).
                // Fall back to the thread payment so the sender's shipment screen shows it
                // as paid (escrow badge) instead of the stale "Payer mon envoi" button.
                .or(() -> {
                    UUID threadId = bid.getLinkedNegotiationThreadId();
                    return threadId != null
                            ? paymentRepository.findByNegotiationThreadId(threadId)
                            : Optional.empty();
                })
                .map(payment -> toPaymentResponse(payment, (String) null));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private UserEntity findUser(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    private PaymentResponse toPaymentResponse(PaymentEntity payment, String clientSecret) {
        PaymentResponse response = new PaymentResponse(
                payment.getId(),
                payment.getBidId(),
                clientSecret,
                payment.getAmount(),
                payment.getCommissionAmount(),
                payment.getStatus().name(),
                payment.getStripePaymentIntentId(),
                payment.getCurrency()
        );
        // Montant réellement remboursé (null tant que rien ne l'est) : après une retenue, inférieur au total payé.
        response.setRefundedAmount(payment.getRefundedAmount());
        return response;
    }

    /** Variante avec PaymentIntent : expose aussi payment_method_types (YadonyPaymentSheet). */
    private PaymentResponse toPaymentResponse(PaymentEntity payment, PaymentIntent pi) {
        PaymentResponse response = toPaymentResponse(payment, pi.getClientSecret());
        response.setPaymentMethodTypes(pi.getPaymentMethodTypes());
        return response;
    }

    /**
     * Paiement carte déjà créé pour un bid, vu comme le verra une nouvelle tentative de
     * {@link #createEscrow} sur un bid à grille, pour que l'affichage annonce ce qu'elle débitera.
     *
     * @param committed montants enregistrés que la tentative rejouera tels quels
     *                  ({@link #committedGridAmounts}), {@code null} s'ils ne correspondent plus
     *                  au net : la tentative re-tarife alors sur la grille figée, sans code
     *                  jamais racheté.
     */
    public record GridCardAttempt(PriceBreakdown committed) {}

    /**
     * {@link GridCardAttempt} du bid, vide s'il n'a encore aucun paiement : même lecture que
     * {@code existing} dans {@link #createEscrow} (toute ligne {@code payments} du bid, quel que
     * soit son statut). Lecture pure.
     *
     * @param totalNet net du bid, comme le calcule {@link #createEscrow}
     */
    public Optional<GridCardAttempt> gridCardAttempt(UUID bidId, BigDecimal totalNet, SupportedCurrency currency) {
        return paymentRepository.findByBidId(bidId)
                .map(p -> new GridCardAttempt(committedGridAmounts(p, totalNet, currency).orElse(null)));
    }

    /**
     * Montants déjà enregistrés sur le paiement d'un objet à grille, rejoués tels quels par une
     * nouvelle tentative : brut et commission y sont déjà arrondis, et le taux enregistré est
     * borné sous 1, donc {@code net × taux} ne les redonnerait pas.
     *
     * <p>Vide si le paiement ne porte pas ces montants, est dans une autre devise, ou si son
     * brut moins sa commission n'est plus le net attendu (fil renégocié après un paiement
     * échoué) : l'appelant tarife alors à nouveau sur la grille figée.
     */
    private Optional<PriceBreakdown> committedGridAmounts(PaymentEntity payment, BigDecimal expectedNet,
                                                          SupportedCurrency currency) {
        if (payment.getAmount() == null || payment.getCommissionAmount() == null
                || !sameCurrency(payment.getCurrency(), currency)) {
            return Optional.empty();
        }
        BigDecimal net = expectedNet.setScale(currency.minorUnit(), RoundingMode.HALF_UP);
        BigDecimal gross = payment.getAmount();
        BigDecimal commission = payment.getCommissionAmount();
        if (net.signum() <= 0 || gross.subtract(commission).compareTo(net) != 0) {
            return Optional.empty();
        }
        return Optional.of(new PriceBreakdown(net, commission, gross));
    }

    private PaymentResponse toNegotiationPaymentResponse(
            PaymentEntity payment, PaymentIntent paymentIntent,
            BigDecimal commissionRate, boolean promoApplied) {
        PaymentResponse response = toPaymentResponse(payment, paymentIntent);
        response.setCommissionRate(commissionRate);
        response.setPromoApplied(promoApplied);
        return response;
    }

    private boolean matchesExpectedAmountAndCurrency(
            PaymentEntity payment, PaymentIntent paymentIntent, CurrencyAmount expected) {
        boolean entityAmountMatches = payment.getAmount() != null
                && payment.getAmount().compareTo(expected.major()) == 0;
        boolean entityCurrencyMatches = sameCurrency(payment.getCurrency(), expected.currency());
        Long intentAmount = paymentIntent.getAmount();
        boolean intentAmountMatches = intentAmount != null && intentAmount == expected.minor();
        boolean intentCurrencyMatches = sameCurrency(paymentIntent.getCurrency(), expected.currency());
        return entityAmountMatches && entityCurrencyMatches
                && intentAmountMatches && intentCurrencyMatches;
    }

    private boolean sameCurrency(String actual, SupportedCurrency expected) {
        return actual != null && actual.equalsIgnoreCase(expected.code());
    }

    private void cancelAndConfirmForRecycle(PaymentIntent paymentIntent) throws StripeException {
        PaymentIntent canceled = paymentIntent.cancel(PaymentIntentCancelParams.builder()
                .setCancellationReason(PaymentIntentCancelParams.CancellationReason.ABANDONED)
                .build());
        if (canceled == null || !"canceled".equals(canceled.getStatus())) {
            log.error("Stripe did not confirm cancellation of PaymentIntent {}", paymentIntent.getId());
            throw stripeRecoveryFailed();
        }
    }

    private YadonyBusinessException stripeRecoveryFailed() {
        return YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-error", "problem.stripe-error.impossible-verifier-annuler-paiement");
    }

    /**
     * Annule un PaymentIntent en mode pré-autorisation.
     * No-op si paymentIntentId est null/blank.
     * Throws StripeException pour permettre au scheduler de détecter la race condition (PI déjà succeeded).
     */
    public void cancelPaymentIntent(String paymentIntentId) throws StripeException {
        if (paymentIntentId == null || paymentIntentId.isBlank()) return;
        PaymentIntent pi = stripeGateway.retrievePaymentIntent(paymentIntentId);
        pi.cancel();
        log.info("PaymentIntent {} cancelled", paymentIntentId);
    }

    /**
     * Releases the in-flight Stripe escrow (if any) for a negotiation thread,
     * canceling the PaymentIntent and marking the payment CANCELLED. Used when the
     * sender switches the thread to another payment method (e.g. CASH) at checkout,
     * so the Stripe card hold is not left orphaned.
     *
     * @param reason audit_log reason recorded on the {@code NEGOTIATION_ESCROW_CANCELED}
     *               entry — distinguishes why the hold was released (e.g.
     *               {@code "payment-method-switch"} vs {@code "negotiation-cancelled"}).
     * @return {@code true} if there is no in-flight escrow to release, or it was
     *         released; {@code false} if a live escrow exists but Stripe refused to
     *         cancel it (e.g. already captured) — the caller MUST then keep the
     *         current method (do not switch).
     */
    public boolean cancelNegotiationEscrow(java.util.UUID threadId, String reason) {
        if (threadId == null) {
            return true;
        }
        PaymentEntity payment = paymentRepository.findByNegotiationThreadId(threadId).orElse(null);
        if (payment == null) {
            return true; // no escrow created for this thread
        }
        if (payment.getStatus() != PaymentStatus.PENDING
                && payment.getStatus() != PaymentStatus.ESCROW) {
            return true; // terminal — no live hold to release
        }
        if (payment.getRail() == PaymentRail.PAWAPAY) {
            // Jamais Stripe sur ce rail : un PENDING est libéré, un ESCROW remboursé.
            if (mobileMoneyNegotiationPaymentService == null) {
                log.error("Rail PAWAPAY sur le fil {} mais service mobile money absent, annulation ignorée", threadId);
                return false;
            }
            if (payment.getStatus() == PaymentStatus.PENDING) {
                var outcome = mobileMoneyNegotiationPaymentService.releasePendingDeposit(threadId);
                if (outcome == com.yadony.api.requests.NegotiationMobileMoneyPort.ReleaseOutcome.CANCELLED
                        || outcome == com.yadony.api.requests.NegotiationMobileMoneyPort.ReleaseOutcome.NOTHING_PENDING) {
                    return true;
                }
                // DEPOSIT_OPEN, DEPOSIT_COMPLETED_NOT_APPLIED, ESCROW_NOT_SEALED (le paiement lu
                // PENDING ci-dessus a pu passer ESCROW entre-temps) : argent en vol, ne pas basculer.
                log.warn("Libération du dépôt pawaPay abandonnée pour le fil {} : {}", threadId, outcome);
                return false;
            }
            return mobileMoneyNegotiationPaymentService.refundEscrowedDeposit(threadId);
        }
        try {
            PaymentIntent pi = stripeGateway.retrievePaymentIntent(payment.getStripePaymentIntentId());
            // Idempotent: a PaymentIntent already 'canceled' (e.g. a prior method
            // switch whose transaction rolled back AFTER canceling at Stripe) is a
            // benign no-op — just sync the DB and report success. Only a genuinely
            // uncancelable PI (captured/succeeded — a live hold) throws on cancel()
            // below and yields false, so we never switch away from real card money.
            if (!"canceled".equals(pi.getStatus())) {
                pi.cancel();
            }
            payment.setStatus(PaymentStatus.CANCELLED);
            paymentRepository.save(payment);
            auditService.log("PAYMENT", payment.getId(), "NEGOTIATION_ESCROW_CANCELED", null,
                    Map.of("piId", payment.getStripePaymentIntentId(),
                            "reason", reason));
            log.info("Negotiation escrow released (thread={}, pi={}) for payment-method switch",
                    threadId, payment.getStripePaymentIntentId());
            return true;
        } catch (StripeException e) {
            log.warn("Could not release negotiation escrow (thread={}, pi={}): {}",
                    threadId, payment.getStripePaymentIntentId(), e.getMessage());
            return false; // keep the escrow rather than orphan it (PI captured/succeeded)
        }
    }

    /**
     * Capture un PaymentIntent pré-autorisé (manual capture).
     * No-op si paymentIntentId est null/blank.
     */
    public void capturePaymentIntent(String paymentIntentId) throws StripeException {
        if (paymentIntentId == null || paymentIntentId.isBlank()) return;
        PaymentIntent pi = stripeGateway.retrievePaymentIntent(paymentIntentId);
        stripeGateway.capturePaymentIntent(pi);
        log.info("PaymentIntent {} captured", paymentIntentId);
    }

    // ── Task 12 — payment_intent.canceled + transfer.* + payout.* ───────────

    void handlePaymentIntentCanceled(Event event) {
        event.getDataObjectDeserializer().getObject().ifPresent(obj -> applyPaymentIntentCanceled((PaymentIntent) obj));
    }

    /** Traitement de {@code payment_intent.canceled} (partagé avec la resynchronisation admin). */
    void applyPaymentIntentCanceled(PaymentIntent pi) {
        paymentRepository.findByStripePaymentIntentId(pi.getId()).ifPresent(payment -> {
            if (payment.getStatus() == PaymentStatus.ESCROW
                    || payment.getStatus() == PaymentStatus.PENDING) {
                boolean wasHeld = payment.getStatus() == PaymentStatus.ESCROW
                        && payment.getCapturedAt() == null;
                payment.setStatus(PaymentStatus.CANCELLED);
                paymentRepository.save(payment);
                auditService.log("PAYMENT", payment.getId(), "PAYMENT_INTENT_CANCELED",
                        payment.getBidId(), Map.of("piId", pi.getId()));
                log.info("PaymentIntent {} canceled — payment {} set CANCELLED", pi.getId(), payment.getId());
                if (wasHeld && payment.getBidId() != null
                        && CANCELLATION_REASON_AUTOMATIC.equals(pi.getCancellationReason())) {
                    expireBidOnLostAuthorization(payment.getBidId(), pi.getId());
                }
            }
        });
    }

    /**
     * Stripe libère seul une autorisation carte non capturée au bout d'environ 7 jours (motif
     * {@code automatic}, jamais posé par nos propres annulations). Si le voyageur n'a pas encore
     * accepté, la demande n'a plus d'argent derrière elle : elle est éteinte (EXPIRED) et
     * l'expéditeur prévenu, au lieu de rester acceptable puis d'être transportée sans paiement.
     * Rien à rembourser : la carte n'a jamais été débitée. Une demande déjà sortie de
     * {@code PAYMENT_ESCROWED} (acceptée, refusée, annulée) n'est pas touchée.
     */
    private void expireBidOnLostAuthorization(UUID bidId, String piId) {
        BidEntity bid = bidRepository.findByIdForUpdate(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.PAYMENT_ESCROWED) {
            return;
        }
        bid.setStatus(BidStatus.EXPIRED);
        bid.setRejectionReason(BidCardAuthorizationExpiredEvent.REASON);
        bidRepository.save(bid);
        auditService.log("BID", bid.getId(), "BID_EXPIRED_CARD_AUTHORIZATION", null,
                Map.of("reason", BidCardAuthorizationExpiredEvent.REASON, "piId", piId));
        UUID travelerId = announcementRepository.findById(bid.getAnnouncementId())
                .map(AnnouncementEntity::getTravelerId).orElse(null);
        eventPublisher.publishEvent(new BidCardAuthorizationExpiredEvent(
                bid.getId(), bid.getAnnouncementId(), bid.getSenderId(), travelerId));
        log.warn("Bid {} expiré : autorisation carte {} expirée avant l'acceptation du voyageur", bidId, piId);
    }

    /**
     * Vrai si l'argent d'une demande carte n'est plus garanti : paiement annulé (autorisation
     * libérée), ou autorisation non capturée vieille de plus de 7 jours (webhook pas encore
     * reçu). Garde de l'acceptation : un voyageur ne doit jamais accepter, puis transporter, un
     * colis dont la capture échouera. Un paiement absent ou déjà capturé n'est pas « perdu ».
     */
    @Transactional(readOnly = true)
    public boolean isCardAuthorizationLost(UUID bidId) {
        return paymentRepository.findByBidId(bidId).map(payment -> {
            if (payment.getStatus() == PaymentStatus.CANCELLED) {
                return true;
            }
            return payment.getStatus() == PaymentStatus.ESCROW
                    && payment.getCapturedAt() == null
                    && payment.getCreatedAt() != null
                    && payment.getCreatedAt().isBefore(
                            java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minus(CARD_AUTHORIZATION_TTL));
        }).orElse(false);
    }

    void handleTransferReversed(Event event) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            String transferId = root.path("id").asText();
            auditService.log("TRANSFER", null, "TRANSFER_REVERSED", null,
                    Map.of("transferId", transferId));
            adminAlert.raise("STRIPE_TRANSFER_REVERSED",
                    "Transfer " + transferId + " a été reversé",
                    Map.of("transferId", transferId));
        } catch (Exception e) {
            log.warn("Could not parse transfer.reversed event: {}", e.getMessage());
        }
    }

    void handleTransferCreated(Event event) {
        logTransferAudit(event, "TRANSFER_CREATED");
    }

    void handleTransferUpdated(Event event) {
        logTransferAudit(event, "TRANSFER_UPDATED");
    }

    private void logTransferAudit(Event event, String action) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            auditService.log("TRANSFER", null, action, null,
                    Map.of("transferId", root.path("id").asText()));
        } catch (Exception e) {
            log.warn("Could not parse transfer event {}: {}", action, e.getMessage());
        }
    }

    void handlePayoutFailed(Event event) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            String payoutId = root.path("id").asText();
            String failureCode = root.path("failure_code").asText("unknown");
            auditService.log("PAYOUT", null, "PAYOUT_FAILED", null,
                    Map.of("payoutId", payoutId, "failureCode", failureCode));
            adminAlert.raise("STRIPE_PAYOUT_FAILED",
                    "Paiement banque " + payoutId + " échoué — code: " + failureCode,
                    Map.of("payoutId", payoutId));
        } catch (Exception e) {
            log.warn("Could not parse payout.failed: {}", e.getMessage());
        }
    }

    void handlePayoutPaid(Event event) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            auditService.log("PAYOUT", null, "PAYOUT_PAID", null,
                    Map.of("payoutId", root.path("id").asText()));
        } catch (Exception e) {
            log.warn("Could not parse payout.paid: {}", e.getMessage());
        }
    }

    // ── Task 13 — account.deauthorized + capability + refund.updated + fraud_warning ──

    void handleAccountDeauthorized(Event event) {
        try {
            String accountId = null;
            var deserialized = event.getDataObjectDeserializer().getObject();
            if (deserialized.isPresent() && deserialized.get() instanceof com.stripe.model.Account account) {
                accountId = account.getId();
            } else {
                JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
                accountId = root.path("id").asText(null);
            }
            if (accountId == null) {
                log.warn("account.application.deauthorized: no accountId found in event {}", event.getId());
                return;
            }
            final String aid = accountId;
            userRepository.findByStripeAccountId(aid).ifPresentOrElse(user -> {
                user.setStripeAccountStatus(StripeAccountStatus.DISABLED);
                userRepository.save(user);
                auditService.log("USER", user.getId(), "STRIPE_ACCOUNT_DEAUTHORIZED",
                        user.getId(), Map.of("stripeAccountId", aid));
                adminAlert.raise("STRIPE_ACCOUNT_DEAUTHORIZED",
                        "Compte Connect " + aid + " déconnecté",
                        Map.of("userId", user.getId().toString(), "stripeAccountId", aid));
            }, () -> log.warn("account.application.deauthorized: no user for accountId={}", aid));
        } catch (Exception e) {
            log.warn("Could not parse account.application.deauthorized: {}", e.getMessage());
        }
    }

    /**
     * {@code capability.updated} : n'alerte que sur une vraie perte, la transition
     * {@code active → inactive} lue dans {@code previous_attributes.status}.
     *
     * <p>Une capacité demandée naît {@code inactive} pendant l'onboarding (statut précédent
     * {@code unrequested}, ou statut inchangé et absent des attributs précédents). La traiter
     * comme une perte passait le compte en cours d'ouverture DISABLED et levait une alerte
     * INCIDENT : 5 fausses alertes le 18/10 sur 3 comptes (YADONY-BACK-PROD-C), et une course
     * avec {@link #handleAccountUpdated} qui recalcule PENDING / COMPLETE au même moment.
     *
     * <p>Sur une vraie perte, le statut n'est plus forcé à DISABLED : il est recalculé depuis le
     * compte relu chez Stripe, par la même règle que {@code account.updated}
     * ({@link #deriveStripeAccountStatus}). Une simple pièce à fournir donne PENDING_ONBOARDING
     * (l'utilisateur peut reprendre l'onboarding) au lieu d'un écran « compte désactivé » sans
     * issue. Si la relecture échoue, DISABLED reste le repli prudent : il bloque les versements
     * tant que Stripe n'a pas confirmé l'état du compte.
     */
    void handleCapabilityUpdated(Event event) {
        event.getDataObjectDeserializer().getObject().ifPresent(obj -> {
            try {
                com.stripe.model.Capability cap = (com.stripe.model.Capability) obj;
                String accountId = cap.getAccount();
                String status = cap.getStatus();
                String capabilityId = cap.getId(); // e.g. "transfers", "card_payments"
                if ("inactive".equals(status) && accountId != null) {
                    String previousStatus = previousCapabilityStatus(event);
                    if (!"active".equals(previousStatus)) {
                        // Capacité pas encore activée (onboarding en cours) : rien de perdu.
                        log.info("Capability {} inactive on account {} (previous status: {}) — not a loss, ignored",
                                capabilityId, accountId, previousStatus);
                        return;
                    }
                    userRepository.findByStripeAccountId(accountId).ifPresent(user ->
                            onCapabilityLost(user, cap, accountId, capabilityId, status));
                } else if ("pending".equals(status)) {
                    log.info("Capability {} pending on account {} — awaiting Stripe review", capabilityId, accountId);
                }
            } catch (Exception e) {
                log.warn("Could not parse capability.updated: {}", e.getMessage());
            }
        });
    }

    private void onCapabilityLost(UserEntity user, com.stripe.model.Capability cap,
                                  String accountId, String capabilityId, String status) {
        StripeAccountStatus newStatus = StripeAccountStatus.DISABLED;
        try {
            Account account = stripeGateway.retrieveAccount(accountId);
            if (account != null) {
                newStatus = deriveStripeAccountStatus(account);
            }
        } catch (StripeException e) {
            log.warn("capability.updated: could not fetch account {} — falling back to DISABLED: {}",
                    accountId, e.getMessage());
        }
        user.setStripeAccountStatus(newStatus);
        userRepository.save(user);

        Map<String, Object> context = new java.util.LinkedHashMap<>();
        context.put("accountId", accountId);
        context.put("capability", capabilityId);
        context.put("status", status);
        context.put("previousStatus", "active");
        context.put("stripeAccountStatus", newStatus.name());
        var requirements = cap.getRequirements();
        if (requirements != null) {
            if (requirements.getDisabledReason() != null) {
                context.put("disabledReason", requirements.getDisabledReason());
            }
            if (requirements.getCurrentlyDue() != null && !requirements.getCurrentlyDue().isEmpty()) {
                context.put("currentlyDue", String.join(", ", requirements.getCurrentlyDue()));
            }
        }
        auditService.log("USER", user.getId(), "STRIPE_CAPABILITY_LOST", user.getId(), context);
        adminAlert.raise("STRIPE_CAPABILITY_LOST",
                "Compte " + accountId + " a perdu la capacité " + capabilityId,
                context, accountId);
    }

    /** {@code previous_attributes.status} de l'évènement, ou {@code null} s'il est absent. */
    private static String previousCapabilityStatus(Event event) {
        Event.Data data = event.getData();
        if (data == null || data.getPreviousAttributes() == null) return null;
        Object previous = data.getPreviousAttributes().get("status");
        return previous != null ? previous.toString() : null;
    }

    void handleRefundUpdated(Event event) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            String refundStatus = root.path("status").asText();
            if ("failed".equals(refundStatus)) {
                String refundId = root.path("id").asText();
                String piId = root.path("payment_intent").asText(null);
                auditService.log("PAYMENT", null, "REFUND_FAILED", null,
                        Map.of("refundId", refundId, "piId", piId != null ? piId : "unknown"));
                adminAlert.raise("STRIPE_REFUND_FAILED",
                        "Remboursement " + refundId + " a échoué",
                        Map.of("refundId", refundId, "piId", piId != null ? piId : "unknown"));
            }
        } catch (Exception e) {
            log.warn("Could not parse charge.refund.updated: {}", e.getMessage());
        }
    }

    void handleEarlyFraudWarning(Event event) {
        try {
            JsonNode root = objectMapper.readTree(event.getDataObjectDeserializer().getRawJson());
            String warningId = root.path("id").asText();
            String chargeId  = root.path("charge").asText(null);
            String fraudType = root.path("fraud_type").asText(null);
            auditService.log("FRAUD", null, "EARLY_FRAUD_WARNING", null,
                    Map.of("warningId", warningId, "chargeId", chargeId != null ? chargeId : "unknown",
                            "fraudType", fraudType != null ? fraudType : "unknown"));
            adminAlert.raise("STRIPE_EARLY_FRAUD_WARNING",
                    "Alerte fraude précoce sur charge " + chargeId + " (" + fraudType + ")",
                    Map.of("warningId", warningId, "chargeId", chargeId != null ? chargeId : "unknown"));
        } catch (Exception e) {
            log.warn("Could not parse early_fraud_warning: {}", e.getMessage());
        }
    }

    // ─── Package-request marketplace : escrow on negotiation thread ──────────────

    /**
     * Creates a Stripe escrow PaymentIntent for an AWAITING_PAYMENT negotiation thread.
     * Mirrors {@link #createEscrow} but bound to a negotiation_thread_id instead of bid_id.
     *
     * The traveler must have a fully-onboarded Stripe Connect account
     * (same eligibility rules as for bids).
     *
     * Returns clientSecret that the Flutter side passes to Stripe SDK confirmPayment.
     * On webhook payment_intent.amount_capturable_updated, the thread is finalized as ACCEPTED
     * via {@code com.yadony.api.requests.service.NegotiationService.finalizeAfterPayment}.
     */
    public PaymentResponse createNegotiationEscrow(
            UUID threadId,
            UUID senderId,
            UUID travelerId,
            BigDecimal amountEur,
            String promoCode,
            String serverCurrency) {
        return createNegotiationEscrow(
                threadId, senderId, travelerId, amountEur, promoCode, null, serverCurrency);
    }

    public PaymentResponse createNegotiationEscrow(
            UUID threadId,
            UUID senderId,
            UUID travelerId,
            BigDecimal amountEur,
            String promoCode,
            BigDecimal persistedCommissionRate,
            String serverCurrency) {
        return createNegotiationEscrow(threadId, senderId, travelerId, amountEur, promoCode,
                persistedCommissionRate, serverCurrency, null);
    }

    public PaymentResponse createNegotiationEscrow(
            UUID threadId,
            UUID senderId,
            UUID travelerId,
            BigDecimal amountEur,
            String promoCode,
            BigDecimal persistedCommissionRate,
            String serverCurrency,
            UUID commissionGridId) {
        log.info("createNegotiationEscrow(threadId={}, senderId={}, travelerId={}, amount={})",
                threadId, senderId, travelerId, amountEur);

        UserEntity sender = userRepository.findById(senderId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found.sender-introuvable"));

        // Même raison que createEscrow : plus de garde contre la préférence courante,
        // la devise du fil de négociation est déjà figée (serverCurrency).
        SupportedCurrency currency = SupportedCurrency.fromCode(serverCurrency);

        // Même garde que createEscrow : zone CFA = versement Stripe impossible.
        if (!CurrencyPaymentRails.allows(currency, com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency.card-cfa");
        }

        UserEntity traveler = userRepository.findById(travelerId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "traveler-not-found", "problem.traveler-not-found"));

        // Taux effectif (override voyageur/expéditeur ; min le plus favorable) — SOURCE UNIQUE.
        // Promo optionnel : résolu strictement (invalide/expiré → repli silencieux sur le
        // taux sans promo, même contrat que le flux bid — cf. BidService.quote et
        // PaymentService.createEscrow). Le rachat (redeem) n'a PAS lieu ici : aucun bid_id
        // n'existe encore pour ce thread, il n'est matérialisé qu'après paiement confirmé
        // (ThreadAcceptedBidListener). L'appelant (NegotiationController) persiste le promo
        // sur le thread quand promoApplied=true pour que le rachat puisse s'y raccrocher.
        // Ce calcul et sa normalisation précèdent toute reprise de PaymentIntent.
        // Idempotency: reuse existing non-failed payment for this thread. Lu avant le tarif :
        // un fil à grille rejoue les montants déjà enregistrés sur ce paiement.
        Optional<PaymentEntity> existing = paymentRepository.findByNegotiationThreadId(threadId);
        BigDecimal rate;
        boolean promoApplied = false;
        String code = promoCode != null ? promoCode.strip() : null;
        // Montants d'un fil à grille figée (devis, ou montants déjà enregistrés sur le
        // paiement existant) ; null sur le chemin hérité.
        PriceBreakdown gridAmounts = null;
        if (commissionGridId != null) {
            if (amountEur == null || amountEur.signum() <= 0) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-amount", "problem.invalid-amount");
            }
            Optional<PriceBreakdown> committed = existing.flatMap(p -> committedGridAmounts(p, amountEur, currency));
            if (committed.isPresent()) {
                // Nouvelle tentative : les montants déjà arrondis du paiement existant font
                // foi ; le taux persisté sur le fil est borné sous 1, il ne les redonnerait pas.
                gridAmounts = committed.get();
                rate = gridAmounts.commission().divide(gridAmounts.net(), CommissionResult.STORED_RATE_SCALE, RoundingMode.HALF_UP);
                // Le fil ne garde un taux que si le code a eu un effet (NegotiationController).
                promoApplied = persistedCommissionRate != null && code != null && !code.isBlank();
            } else {
                // Grille figée sur le fil (héritée de la demande), jamais la grille du jour.
                CommissionResult quote = CommissionCalculator.compute(amountEur, currency,
                        commissionGridService.require(commissionGridId),
                        commissionRateResolver.reductionsWithPromoFallback(traveler.getId(), sender.getId(), code, threadId));
                gridAmounts = new PriceBreakdown(quote.net(), quote.commission(), quote.gross());
                // Taux réel exposé ; NegotiationService.recordAppliedPromo le borne à l'écriture.
                rate = quote.effectiveRate();
                // Faux quand le minimum annule le gain : le contrôleur efface alors le code du fil.
                promoApplied = quote.promoEffective();
            }
        } else if (persistedCommissionRate != null) {
            rate = persistedCommissionRate;
            promoApplied = code != null && !code.isBlank();
        } else if (code != null && !code.isBlank()) {
            try {
                rate = commissionRateResolver.resolve(traveler.getId(), sender.getId(), code);
                promoApplied = true;
            } catch (com.yadony.api.common.YadonyBusinessException e) {
                log.warn("Promo {} invalide pour la négociation {} ({}): repli sur le taux sans promo",
                        code, threadId, e.getErrorCode());
                rate = commissionRateResolver.resolve(traveler.getId(), sender.getId());
            }
        } else {
            rate = commissionRateResolver.resolve(traveler.getId(), sender.getId());
        }
        // Modèle B : amountEur = NET voyageur. L'expéditeur paie gross = net*(1+rate).
        PriceBreakdown b = gridAmounts != null ? gridAmounts : PriceBreakdown.fromNet(amountEur, rate);
        CurrencyAmount localGross = CurrencyAmount.of(b.gross(), currency);
        CurrencyAmount localCommission = CurrencyAmount.of(b.commission(), currency);

        PaymentEntity recyclable = null; // stale row to recycle (negotiation_thread_id is UNIQUE)
        if (existing.isPresent()) {
            PaymentEntity payment = existing.get();
            if (payment.getStatus() == PaymentStatus.ESCROW
                    || payment.getStatus() == PaymentStatus.RELEASED) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-already-completed", "problem.payment-already-completed.paiement-pour-cette-negociation");
            }
            if (payment.getStatus() == PaymentStatus.PENDING) {
                try {
                    PaymentIntent pi = stripeGateway.retrievePaymentIntent(payment.getStripePaymentIntentId());
                    String piStatus = pi.getStatus();
                    if ("requires_payment_method".equals(piStatus)
                            || "requires_confirmation".equals(piStatus)) {
                        if (matchesExpectedAmountAndCurrency(payment, pi, localGross)) {
                            return toNegotiationPaymentResponse(
                                    payment, pi, rate, promoApplied); // resume compatible in-flight PI
                        }
                        log.info("Canceling incompatible legacy PaymentIntent {} for thread {}",
                                payment.getStripePaymentIntentId(), threadId);
                        cancelAndConfirmForRecycle(pi);
                    } else if ("requires_action".equals(piStatus)) {
                        // Abandoned 3DS/PayPal redirect: nothing was captured, but the PI
                        // can no longer be resumed by a fresh PaymentSheet. Cancel it on
                        // Stripe and recycle the row instead of blocking the sender with
                        // a spurious "already completed" conflict.
                        log.info("Canceling abandoned requires_action PaymentIntent {} for thread {}",
                                pi.getId(), threadId);
                        cancelAndConfirmForRecycle(pi);
                    } else if (!"canceled".equals(piStatus)) {
                        // requires_capture / processing / succeeded → a live or used PI
                        throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "payment-already-completed", "problem.payment-already-completed.paiement-pour-cette-negociation");
                    }
                    // canceled (or just-canceled requires_action) → stale; recycle below
                } catch (StripeException e) {
                    log.error("Could not retrieve or cancel existing PaymentIntent for thread {}",
                            threadId, e);
                    if (StripeUnavailable.isNetworkFailure(e)) {
                        throw StripeUnavailable.exception();
                    }
                    throw stripeRecoveryFailed();
                }
            }
            // PENDING-with-confirmed-canceled-PI, FAILED, REFUNDED or CANCELLED:
            // recycle this row for a fresh PaymentIntent rather than inserting a second
            // one (which would violate the UNIQUE negotiation_thread_id constraint).
            recyclable = payment;
        }

        if (traveler.getStripeAccountStatus() != StripeAccountStatus.ONBOARDING_COMPLETE
                || traveler.getStripeAccountId() == null
                || traveler.getStripeAccountId().isBlank()) {
            throw new TravelerNotEligibleForPaymentException(traveler.getId());
        }

        try {
            // Customer attaché (même règle que createEscrow) : sans lui, Stripe rejette
            // un payment_method enregistré ("pm_... appartient au client cus_...") quand
            // la PaymentSheet native paie la négociation avec une carte enregistrée.
            String customerId = ensureStripeCustomer(sender);

            PaymentIntentCreateParams.Builder paramsBuilder = PaymentIntentCreateParams.builder()
                    .setAmount(localGross.minor())                     // gross, pas net
                    .setCurrency(currency.code())
                    .setCustomer(customerId)
                    .setCaptureMethod(PaymentIntentCreateParams.CaptureMethod.MANUAL)
                    // Approche A : carte + wallets (+ PayPal si activé, plus bas) dans la PaymentSheet.
                    // on_behalf_of retiré (PayPal ne le supporte pas).
                    .addPaymentMethodType("card")
                    // Modèle "separate charges and transfers" (cohérent avec createEscrow) :
                    // PAS d'application_fee_amount ni de transfer_data ici. Le gross reste sur
                    // le solde plateforme ; à la livraison, DeliveryEventListener crée un
                    // Transfer(net = gross - commission) vers le voyageur, la commission restant
                    // acquise à Yadony. NB : Stripe rejette application_fee_amount sans
                    // transfer_data[destination] (destination/direct charge requis).
                    .setStatementDescriptorSuffix("YADONY")
                    .putMetadata("negotiation_thread_id", threadId.toString())
                    .putMetadata("sender_id", sender.getId().toString())
                    .putMetadata("traveler_id", traveler.getId().toString())
                    .putMetadata("commission_rate", rate.toPlainString())
                    .putMetadata("currency", currency.code())
                    .putMetadata("scope", "NEGOTIATION");
            if (paypalEnabled()) {
                // Page PayPal dans la langue de l'expéditeur (FLUTTER-NT).
                paramsBuilder.addPaymentMethodType("paypal")
                        .setPaymentMethodOptions(PaymentIntentCreateParams.PaymentMethodOptions.builder()
                                .setPaypal(paypalOptions(sender))
                                .build());
            }
            PaymentIntentCreateParams params = paramsBuilder.build();

            PaymentIntent pi = stripeGateway.createPaymentIntent(params);

            // Recycle a stale row when present (UNIQUE negotiation_thread_id), else insert.
            PaymentEntity payment = (recyclable != null) ? recyclable : new PaymentEntity();
            payment.setNegotiationThreadId(threadId);
            payment.setStripePaymentIntentId(pi.getId());
            payment.setAmount(localGross.major());          // total payé par l'expéditeur (gross)
            payment.setCommissionAmount(localCommission.major());
            // Le setter de PaymentEntity normalise en MAJUSCULES (V236) ; les params
            // Stripe au-dessus gardent code() minuscule, exigé par leur API.
            payment.setCurrency(currency.code());
            payment.setStatus(PaymentStatus.PENDING);
            if (recyclable != null) {
                payment.clearLegacyFxData();
            }
            paymentRepository.save(payment);

            auditService.log("PAYMENT", payment.getId(), "NEGOTIATION_ESCROW_CREATED",
                    sender.getId(),
                    java.util.Map.of("threadId", threadId.toString(),
                            "amount", localGross.major(),
                            "commission", localCommission.major(),
                            "currency", currency.code(),
                            "stripePaymentIntentId", pi.getId()));

            log.info("PaymentIntent {} created for negotiation thread {} (sender={})",
                    pi.getId(), threadId, sender.getId());
            return toNegotiationPaymentResponse(payment, pi, rate, promoApplied);
        } catch (StripeException e) {
            log.error("Stripe PaymentIntent creation failed for negotiation thread {}", threadId, e);
            if (StripeUnavailable.isNetworkFailure(e)) {
                throw StripeUnavailable.exception();
            }
            throw YadonyBusinessException.localized(HttpStatus.BAD_GATEWAY, "stripe-error", "problem.stripe-error.echec-creation-paymentintent", String.valueOf(e.getMessage()));
        }
    }
}
