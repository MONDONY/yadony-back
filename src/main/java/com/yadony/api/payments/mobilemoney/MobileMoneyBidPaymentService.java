package com.yadony.api.payments.mobilemoney;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.Msisdn;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.common.tracking.TrackingNumbers;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.payments.PaymentRail;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.payments.PaymentStatus;
import com.yadony.api.payments.PriceBreakdown;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.events.MobileMoneyDepositFailedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentConfirmedEvent;
import com.yadony.api.payments.events.MobileMoneyPaymentExpiredEvent;
import com.yadony.api.payments.mobilemoney.dto.MobileMoneyAcceptedOperatorsResponse;
import com.yadony.api.payments.mobilemoney.dto.MobileMoneyPayerProvidersResponse;
import com.yadony.api.payments.mobilemoney.dto.MobileMoneyPaymentStatusResponse;
import com.yadony.api.payments.mobilemoney.dto.MobileMoneyProvidersResponse;
import com.yadony.api.payments.pawapay.PawapayErrors;
import com.yadony.api.payments.pawapay.PawapayOperationEntity;
import com.yadony.api.payments.pawapay.PawapayOperationKind;
import com.yadony.api.payments.pawapay.PawapayOperationService;
import com.yadony.api.payments.pawapay.PawapayOperationStatus;
import com.yadony.api.payments.pawapay.PawapayProperties;
import com.yadony.api.payments.pawapay.PawapayProviderResolver;
import com.yadony.api.payments.pawapay.PawapayProviders;
import com.yadony.api.payments.pawapay.PawapaySubmissionService;
import com.yadony.api.payments.pawapay.PawapayText;
import com.yadony.api.payments.pawapay.dto.PawapayProviderConfig;
import com.yadony.api.promo.PromoRedemptionEntity;
import com.yadony.api.promo.PromoService;
import com.yadony.api.voucher.CommissionVoucherService;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rail mobile money côté bid. Acceptation dans la même transaction que la création du
 * paiement (comme {@code CashCommissionService#acceptCashBid} pour le cash) ; initiation
 * du deposit à la demande de l'expéditeur ; statut pour les deux parties.
 *
 * <p><b>Frontière transactionnelle critique</b> : {@link #acceptBid} crée le
 * {@code PaymentEntity} et se termine (donc commite) SANS jamais appeler pawaPay.
 * {@link #initiateDeposit} est un appel séparé, ultérieur (un second aller-retour HTTP,
 * déclenché par l'expéditeur) : il relit un paiement déjà durablement commité par un appel
 * {@code acceptBid} antérieur et terminé, puis seulement alors appelle
 * {@link PawapaySubmissionService#submitDeposit}. Ne jamais faire créer le paiement et
 * appeler {@code submitDeposit} par la même méthode transactionnelle :
 * {@link PawapayOperationService#create} s'exécute en {@code REQUIRES_NEW}, sur une
 * connexion distincte qui ne voit pas les écritures non encore commitées de la transaction
 * appelante — la ligne {@code payments} qu'elle référence par clé étrangère semblerait ne
 * pas exister, et l'échec serait aujourd'hui déguisé en 409 « opération déjà en cours »
 * (voir le commentaire de {@code PawapayOperationService#create} sur ce point précis).
 * Le verrou pessimiste pris par {@link PaymentRepository#findByBidIdForUpdate} au début de
 * {@code initiateDeposit} n'est pas concerné par ce risque : il pose un {@code FOR NO KEY
 * UPDATE} (voir le Javadoc de cette méthode), compatible avec le {@code KEY SHARE} que
 * prend l'INSERT de l'opération pawaPay — seul un {@code FOR UPDATE} natif bloquerait cette
 * insertion.
 */
@Service
public class MobileMoneyBidPaymentService {

    private static final Logger log = LoggerFactory.getLogger(MobileMoneyBidPaymentService.class);
    private static final String AUDIT_DEPOSIT_AFTER_CANCEL = "MM_DEPOSIT_AFTER_CANCEL_REFUNDED";

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final PaymentRepository paymentRepository;
    private final PawapayOperationService operations;
    private final PawapaySubmissionService submission;
    private final PawapayProviderResolver providers;
    private final MobileMoneyBidPricing pricing;
    private final FirebaseContactService firebaseContact;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final PromoService promoService;
    private final CommissionVoucherService voucherService;
    private final PawapayProperties props;
    private final MobileMoneyPayoutAccounts payoutAccounts;
    private final MobileMoneyOperationViews views;
    /** Règle de versement figée au passage à ACCEPTED ({@link #confirmEscrow}). */
    private final com.yadony.api.matching.PayoutTriggerPolicy payoutTriggerPolicy;

    /**
     * Transaction INDÉPENDANTE, réservée à l'entrée d'audit d'un dépôt refusé —
     * {@code @Transactional(REQUIRES_NEW)} sur une méthode privée ne servirait
     * à rien ici (auto-invocation : l'appel `this.xxx()` ne passe jamais par le proxy Spring
     * qui porte l'annotation). Même motif que {@code GuestUserCleanupScheduler}.
     */
    private final TransactionTemplate independentAuditTransaction;

    /**
     * Injection par champ, pas par constructeur : {@code AdminAlertService} n'est utile
     * qu'à {@link #confirmEscrow} (alerte admin sur un deposit encaissé après annulation),
     * ajouter un 17e paramètre constructeur aurait cassé tous les appels déjà couverts par
     * {@code MobileMoneyBidPaymentServiceTest} sans aucun bénéfice pour ces
     * tests-là. {@code required = false} : reste {@code null} si jamais non résolu, auquel
     * cas {@link #confirmEscrow} continue de fonctionner sans lever d'alerte (garde
     * explicite dans {@code refundAfterCancel}).
     */
    @Autowired(required = false)
    private AdminAlertService adminAlert;

    /**
     * Catalogue des opérateurs acceptés par le voyageur. Injecté par champ (comme
     * {@link #adminAlert}) pour ne pas alourdir le constructeur, dont dépendent les tests unitaires
     * de l'acceptation et de l'initiation, qui n'en ont pas besoin.
     */
    @Autowired
    private MobileMoneyAcceptedOperatorsService acceptedOperators;

    /**
     * Colis achat en ligne (port {@code matching.ShoppingGate}, implémenté par {@code shopping/}) : pas d'acceptation
     * Mobile Money sans l'accord de réception du voyageur. Mutateur : absent des tests qui construisent le service.
     */
    private com.yadony.api.matching.ShoppingGate shoppingGate;

    @Autowired(required = false)
    void setShoppingGate(com.yadony.api.matching.ShoppingGate shoppingGate) {
        this.shoppingGate = shoppingGate;
    }

    public MobileMoneyBidPaymentService(BidRepository bidRepository, AnnouncementRepository announcementRepository,
                                        UserRepository userRepository, PaymentRepository paymentRepository,
                                        PawapayOperationService operations, PawapaySubmissionService submission,
                                        PawapayProviderResolver providers, MobileMoneyBidPricing pricing,
                                        FirebaseContactService firebaseContact, AuditService audit,
                                        ApplicationEventPublisher events,
                                        PromoService promoService, CommissionVoucherService voucherService,
                                        PlatformTransactionManager transactionManager, PawapayProperties props,
                                        MobileMoneyPayoutAccounts payoutAccounts, MobileMoneyOperationViews views,
                                        com.yadony.api.matching.PayoutTriggerPolicy payoutTriggerPolicy) {
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.paymentRepository = paymentRepository;
        this.operations = operations;
        this.submission = submission;
        this.providers = providers;
        this.pricing = pricing;
        this.firebaseContact = firebaseContact;
        this.audit = audit;
        this.events = events;
        this.promoService = promoService;
        this.voucherService = voucherService;
        this.props = props;
        this.payoutAccounts = payoutAccounts;
        this.views = views;
        this.payoutTriggerPolicy = payoutTriggerPolicy;
        this.independentAuditTransaction = new TransactionTemplate(transactionManager);
        this.independentAuditTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ── Acceptation ─────────────────────────────────────────────────────────

    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public MobileMoneyPaymentStatusResponse acceptBid(UUID bidId, UUID travelerId) {
        // Interrupteur d'urgence, vérifié aussi à la création du bid (BidService) : un
        // exploitant qui coupe yadony.pawapay.enabled après incident/fraude constatée doit
        // empêcher TOUTE acceptation et TOUTE initiation ultérieure, pas seulement les nouveaux
        // bids. Vérifié avant tout accès repository : couper le rail ne doit jamais dépendre
        // d'un verrou pessimiste pris pour rien.
        if (!props.enabled()) {
            throw PawapayErrors.disabled();
        }
        BidEntity bid = bidRepository.findByIdForUpdate(bidId).orElseThrow(() -> notFound("bid-not-found", "problem.not-found.bid-request"));
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(bid.getAnnouncementId())
                .orElseThrow(() -> notFound("announcement-not-found", "problem.not-found.announcement"));
        if (!announcement.getTravelerId().equals(travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.trajet-vous-appartient-pas");
        }
        if (bid.getPaymentMethod() != PaymentMethod.MOBILE_MONEY) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-payment-method", "problem.invalid-payment-method.not-mobile-money");
        }
        // Filtré par rail comme les deux autres lectures de ce même paiement dans ce fichier
        // (initiateDeposit, status) — un paiement d'un autre rail sur ce bid (état incohérent,
        // jamais rencontré aujourd'hui) ne doit jamais déclencher ce retour idempotent.
        Optional<PaymentEntity> existing = paymentRepository.findByBidId(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY);
        if (bid.getStatus() == BidStatus.AWAITING_PAYMENT && existing.isPresent()) {
            return status(bid, announcement, existing, operations.findLatest(existing.get().getId(), PawapayOperationKind.DEPOSIT));
        }
        if (bid.getStatus() != BidStatus.PENDING) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-status", "problem.invalid-status.colis-est-plus-attente");
        }
        // Colis achat en ligne : pas d'acceptation sans l'adresse de réception du voyageur (422
        // shopping-reception-consent-required), avant toute réservation et tout paiement. Une discussion de prix y
        // arrive avec l'accord déjà donné (exigé pour la contre-offre et l'accord du voyageur).
        if (bid.getParcelKind() == com.yadony.api.matching.ParcelKind.SHOPPING) {
            shoppingGate.requireReceptionConsent(bid);
        }
        UserEntity traveler = userRepository.findById(travelerId).orElseThrow(() -> notFound("user-not-found", "problem.not-found.traveler"));
        if (!traveler.hasActiveMobileMoney()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-account-required", "problem.mobile-money-account-required");
        }
        // Le compte de versement du voyageur a pu être désactivé puis réactivé dans une autre
        // devise depuis la création du bid (garde de BidService.resolvePaymentMethodFor) —
        // acceptBid est le DERNIER portail avant que l'argent bouge, il doit donc revérifier la
        // devise et pas seulement l'activité du compte. Sans cette ligne : le dépôt réussirait
        // et le versement serait rejeté à la livraison, argent encaissé, voyageur impayable.
        if (!traveler.canReceiveMobileMoney(announcement.getCurrency())) {
            boolean severalAccounts = traveler.getMobileMoneyCurrencyList().size() > 1;
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-currency-mismatch",
                    severalAccounts ? "problem.mobile-money-currency-mismatch.several"
                            : "problem.mobile-money-currency-mismatch.single",
                    String.join(", ", traveler.getMobileMoneyCurrencyList()), announcement.getCurrency());
        }
        if (AnnouncementStatus.OUT_OF_MARKET.contains(announcement.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-accepting", "problem.announcement-not-accepting.no-parcels");
        }
        // FLUTTER-GA : acceptation refusée après la date limite de dépôt (fuseau du trajet).
        com.yadony.api.matching.HandoverDeadlineRules.assertNotPassed(announcement);
        // Place restante (règle unique) : 409 capacity-insufficient (kilos) ou insufficient-volume (bateau au m³).
        com.yadony.api.matching.TripCapacity.assertAcceptable(announcement, bid);

        MobileMoneyBidPricing.Quote quote = pricing.price(bid, announcement);
        PriceBreakdown price = quote.price();

        // Rachat du promo et consommation du bon de parrainage — même motif et même position
        // que le rail espèces (PaymentService.createEscrow) : APRÈS le calcul du taux (sinon
        // la remise déjà figée dans `price`/`bid.commissionRate` disparaîtrait du taux qu'on
        // vient de recalculer), AVANT la création du PaymentEntity. MobileMoneyBidPricing ne
        // fait que LIRE le bon/le promo (CommissionRateResolver#resolve, lecture pure) pour
        // calculer le taux et dire si le promo a été pris — sans ce rachat/cette consommation
        // ici, un même code promo à usage unique ou un même bon de parrainage réduirait la
        // commission d'un nombre illimité d'envois mobile money. Racheté seulement s'il baisse
        // réellement la commission : sur un bid à grille, un code que le minimum rend sans effet
        // n'est pas consommé (spec §4.2) ; le taux racheté est celui figé, borné sous 1.
        if (quote.promoEffective()) {
            PromoRedemptionEntity redemption = promoService.redeem(bid.getPromoCode(), bid.getSenderId(), bidId,
                    bid.getCommissionRate());
            bid.setPromoCodeId(redemption.getPromoCodeId());
        }
        // Best-effort, idempotent par (bid, expéditeur) : no-op silencieux si l'expéditeur ne
        // détient aucun bon actif.
        voucherService.consume(bid.getSenderId(), bidId);

        // Capacité (kilos ou volume au m³) réservée dès l'acceptation, rendue par expire() ou cancelBid.
        if (com.yadony.api.matching.TripCapacity.reserve(announcement, bid)) {
            announcementRepository.save(announcement);
        }
        // Aucune échéance de paiement : l'expéditeur paie quand il veut. Le colis ne se ferme
        // qu'à la date limite de remise du trajet (HandoverDeadlineExpiryRunner pose alors
        // l'échéance à « maintenant » et expire() annule au passage suivant), ou par une
        // annulation avant paiement de l'une des deux parties.
        bid.setStatus(BidStatus.AWAITING_PAYMENT);
        bid.setAwaitingPaymentExpiresAt(null);
        bidRepository.save(bid);

        PaymentEntity payment = new PaymentEntity();
        payment.setBidId(bidId);
        payment.setRail(PaymentRail.PAWAPAY);
        payment.setStripePaymentIntentId(null);
        payment.setAmount(price.gross());
        payment.setCommissionAmount(price.commission());
        payment.setCurrency(announcement.getCurrency());
        payment.setStatus(PaymentStatus.PENDING);
        payment.setLegacyDestinationCharge(false);
        payment = paymentRepository.save(payment);

        audit.log("BID", bidId, "MM_BID_ACCEPTED_AWAITING_PAYMENT", travelerId,
                Map.of("announcementId", announcement.getId().toString()));
        audit.log("PAYMENT", payment.getId(), "MM_PAYMENT_CREATED", travelerId,
                Map.of("bidId", bidId.toString(), "amount", price.gross().toPlainString(),
                        "commission", price.commission().toPlainString(), "currency", announcement.getCurrency()));
        events.publishEvent(new BidAcceptedEvent(bidId, bid.getSenderId(), travelerId, announcement.getId(), true,
                bid.getParcelKind() == ParcelKind.SHOPPING));
        return status(bid, announcement, Optional.of(payment), Optional.empty());
    }

    // ── Initiation du deposit ───────────────────────────────────────────────

    /** Ancien contrat (client sans choix d'opérateur) : équivaut à {@code initiateDeposit(bidId, senderId, phoneOverride, null)}. */
    @Transactional
    public MobileMoneyPaymentStatusResponse initiateDeposit(UUID bidId, UUID senderId, String phoneOverride) {
        return initiateDeposit(bidId, senderId, phoneOverride, null);
    }

    @Transactional
    public MobileMoneyPaymentStatusResponse initiateDeposit(UUID bidId, UUID senderId, String phoneOverride, String provider) {
        PaymentEntity payment = paymentRepository.findByBidIdForUpdate(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY)
                .orElseThrow(() -> notFound("mobile-money-payment-not-found", "problem.mobile-money-payment-not-found.parcel"));
        BidEntity bid = bidRepository.findById(bidId).orElseThrow(() -> notFound("bid-not-found", "problem.not-found.bid-request"));
        assertPayableBySender(bid, payment, senderId);
        // Un deposit vivant ou abouti existe : on le renvoie, on n'en crée pas un second.
        Optional<PawapayOperationEntity> live = operations.findLive(payment.getId(), PawapayOperationKind.DEPOSIT);
        if (live.isPresent()) {
            return status(bid, null, Optional.of(payment), live);
        }

        // L'interrupteur d'urgence est vérifié ICI, APRÈS la branche idempotente ci-dessus,
        // jamais avant. Il doit empêcher tout NOUVEAU mouvement d'argent (tout ce qui suit :
        // résolution du numéro, appels pawaPay, soumission), pas empêcher de relire une
        // opération déjà en vol — relire n'engage aucun débit. Placé avant, un expéditeur dont
        // le dépôt est déjà en cours et qui relance (ou dont l'app repolle le statut) recevrait
        // un 422 au lieu de son opération, alors que couper le rail pendant un incident ne
        // devrait affecter que les dépôts pas encore soumis.
        if (!props.enabled()) {
            throw PawapayErrors.disabled();
        }
        // FLUTTER-GA : aucun NOUVEAU dépôt après la date limite de dépôt du trajet — placée
        // après la branche idempotente, comme l'interrupteur : un dépôt déjà en vol se relit.
        // HandoverDeadlineExpiryScheduler avance l'échéance de paiement, et l'expiration
        // mobile money existante annule le colis et rend la capacité.
        announcementRepository.findById(bid.getAnnouncementId())
                .ifPresent(com.yadony.api.matching.HandoverDeadlineRules::assertNotPassed);

        String msisdn = resolvePayerMsisdn(bid, phoneOverride, payment.getCurrency());
        // Une panne pawaPay remonte en 502 normalisé du rail : en 500 générique, le verrou
        // PESSIMISTIC_WRITE pris sur `payments` par findByBidIdForUpdate resterait posé pendant
        // tout le timeout HTTP, bloquant toute initiation concurrente. Un numéro reconnu mais
        // inexploitable devient le 422 du payeur, avec ses libellés.
        PawapayProviderResolver.Resolved resolved;
        try {
            resolved = providers.resolve(msisdn, PawapayOperationKind.DEPOSIT, payment.getCurrency(), provider,
                    "l'initiation du deposit pour le bid " + bidId);
        } catch (PawapayProviderResolver.UnsupportedNumberException e) {
            throw MobileMoneyPayerRefusals.of(e, payment.getCurrency());
        }
        // Couplage (décision produit) : l'expéditeur ne paie que sur un opérateur (code exact, pays
        // compris) où le voyageur a un compte de versement dans la devise du colis : il sera versé
        // sur ce même réseau. Vérifié ici pour l'ancien client (prédit) comme pour le nouveau
        // (choisi) : le catalogue payeur ne filtre que l'affichage.
        UserEntity traveler = travelerOf(bid);
        payoutAccounts.payerRefusal(traveler.getId(), resolved.provider(), resolved.providerLabel(),
                resolved.countryAlpha2(), payment.getCurrency()).ifPresent(detail -> {
            throw payerUnsupported(detail);
        });
        PawapayProviderConfig.Limits deposit = resolved.config().deposit();
        if (deposit.minAmount() != null && payment.getAmount().compareTo(deposit.minAmount()) < 0
                || deposit.maxAmount() != null && payment.getAmount().compareTo(deposit.maxAmount()) > 0) {
            throw MobileMoneyPayerRefusals.amountOutOfRange(resolved.providerLabel());
        }
        if (!resolved.msisdn().equals(bid.getMobileMoneyPhone())) {
            bid.setMobileMoneyPhone(resolved.msisdn());
            bid.setMobileMoneyCountryCode(resolved.countryAlpha2());
            bidRepository.save(bid);
        }
        String successfulUrl = null;
        String failedUrl = null;
        if (resolved.config().isRedirectDeposit()) {
            String base = props.returnBaseUrl() + "/api/v1/pawapay/return/" + bidId;
            successfulUrl = base + "?outcome=success";
            failedUrl = base + "?outcome=failed";
        }
        PawapayOperationEntity op = submission.submitDeposit(payment.getId(), resolved.msisdn(), resolved.provider(),
                resolved.countryAlpha2(), payment.getAmount(), payment.getCurrency(), "bid-" + bidId, successfulUrl, failedUrl);
        // Transaction INDÉPENDANTE — AuditService.log() n'est pas annoté, il rejoindrait sinon
        // la transaction d'initiateDeposit. Sur un SUBMIT_REJECTED, le throw juste en dessous
        // annule cette transaction ; la ligne pawapay_operations créée par submitDeposit
        // (REQUIRES_NEW, déjà commitée avant ce point) y survit, mais cette entrée d'audit
        // disparaîtrait avec elle — précisément pour les tentatives de débit refusées, celles
        // où la trace compte le plus.
        independentAuditTransaction.executeWithoutResult(status -> audit.log("PAYMENT", payment.getId(),
                "MM_DEPOSIT_INITIATED", senderId,
                Map.of("operationId", op.getId().toString(), "provider", op.getProvider(),
                        "msisdnMasked", op.getMsisdnMasked(), "status", op.getStatus().name())));
        if (op.getStatus() == PawapayOperationStatus.SUBMIT_REJECTED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-deposit-rejected",
                    "problem.mobile-money-deposit-rejected.resolved", views.rejectedDetail(op));
        }
        return status(bid, null, Optional.of(payment), Optional.of(op));
    }

    private String resolvePayerMsisdn(BidEntity bid, String phoneOverride, String currency) {
        if (phoneOverride != null && !phoneOverride.isBlank()) {
            try {
                return Msisdn.normalize(phoneOverride);
            } catch (IllegalArgumentException e) {
                throw MobileMoneyPayerRefusals.invalidPhone();
            }
        }
        Optional<UserEntity> sender = userRepository.findById(bid.getSenderId());
        // Le compte mobile money vérifié de l'expéditeur passe avant le numéro pré-rempli à la
        // demande : ce dernier est souvent le téléphone du compte, étranger, et pawaPay le refuse
        // (Sentry FLUTTER-DE). Un numéro saisi sur l'écran de paiement reste prioritaire.
        Optional<String> accountMsisdn = payoutAccounts.payerMsisdnIn(bid.getSenderId(), currency);
        if (accountMsisdn.isPresent()) {
            return accountMsisdn.get();
        }
        if (bid.getMobileMoneyPhone() != null) {
            return bid.getMobileMoneyPhone();
        }
        String firebasePhone = sender
                .map(u -> firebaseContact.getContact(u.getFirebaseUid()).phoneNumber()).orElse(null);
        if (firebasePhone == null || firebasePhone.isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-phone-required", "problem.mobile-money-phone-required");
        }
        // Ce numéro vient de Firebase, pas d'une saisie de CETTE requête, mais reste une valeur
        // externe non garantie dans les bornes de Msisdn.normalize (8-15 chiffres). Un numéro
        // Firebase inexploitable reste un problème que l'expéditeur peut résoudre lui-même
        // (indiquer un autre numéro) : 422, comme les autres branches de cette méthode, pas 502.
        try {
            return Msisdn.normalize(firebasePhone);
        } catch (IllegalArgumentException e) {
            throw MobileMoneyPayerRefusals.savedPhoneUnusable();
        }
    }

    /**
     * Gardes communes à l'initiation et au catalogue payeur : propriété, paiement en attente,
     * fenêtre ouverte. Une échéance nulle est une fenêtre ouverte (cas normal depuis qu'aucun
     * délai n'est posé à l'acceptation) ; elle n'est renseignée que par la fermeture à la date
     * limite de remise du trajet, ou sur un colis accepté avant ce changement.
     */
    private static void assertPayableBySender(BidEntity bid, PaymentEntity payment, UUID senderId) {
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.vous-etes-pas-expediteur");
        }
        if (payment.getStatus() != PaymentStatus.PENDING) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "mobile-money-payment-not-pending", "problem.mobile-money-payment-not-pending", String.valueOf(payment.getStatus()));
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT
                || (bid.getAwaitingPaymentExpiresAt() != null && bid.getAwaitingPaymentExpiresAt().isBefore(now))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-payment-expired", "problem.mobile-money-payment-expired");
        }
    }

    /** Voyageur d'un bid : le propriétaire de son annonce (comme dans {@link #acceptBid}). */
    private UserEntity travelerOf(BidEntity bid) {
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> notFound("announcement-not-found", "problem.not-found.announcement"));
        return userRepository.findById(announcement.getTravelerId())
                .orElseThrow(() -> notFound("user-not-found", "problem.not-found.traveler"));
    }

    /** Libellé du 422 payeur pour un numéro reconnu mais inexploitable. */
    // ── Opérateurs acceptés par le voyageur ─────────────────────────────────

    /**
     * Opérateurs avec lesquels l'expéditeur peut payer ce colis, sans numéro payeur. Aucune garde sur
     * le statut du paiement : sert aussi au supplément d'un colis déjà payé. Devise du paiement
     * pawaPay s'il existe, sinon celle de l'annonce. Liste vide = aucun réseau commun (200).
     */
    @Transactional(readOnly = true)
    public MobileMoneyAcceptedOperatorsResponse acceptedOperators(UUID bidId, UUID senderId) {
        BidEntity bid = bidRepository.findById(bidId).orElseThrow(() -> notFound("bid-not-found", "problem.not-found.bid-request"));
        if (!bid.getSenderId().equals(senderId)) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.vous-etes-pas-expediteur");
        }
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> notFound("announcement-not-found", "problem.not-found.announcement"));
        String currency = paymentRepository.findByBidId(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY)
                .map(PaymentEntity::getCurrency)
                .orElse(announcement.getCurrency());
        UserEntity traveler = userRepository.findById(announcement.getTravelerId())
                .orElseThrow(() -> notFound("user-not-found", "problem.not-found.traveler"));
        return acceptedOperators.forTraveler(traveler, currency);
    }

    // ── Catalogue du payeur ─────────────────────────────────────────────────

    /**
     * Réseaux avec lesquels l'expéditeur peut payer : catalogue DEPOSIT de son numéro (fourni, sinon
     * son compte mobile money actif dans la devise, sinon celui du bid, sinon Firebase), dans la devise du colis, restreint aux opérateurs (code exact) où
     * le voyageur a un compte de versement dans cette devise. Lecture seule : le numéro examiné n'est pas écrit sur le bid, seule l'initiation
     * le fait. Liste vide = aucun réseau commun (200, l'app l'explique).
     */
    @Transactional(readOnly = true)
    public MobileMoneyPayerProvidersResponse providersForPayer(UUID bidId, UUID senderId, String phoneOverride) {
        PaymentEntity payment = paymentRepository.findByBidId(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY)
                .orElseThrow(() -> notFound("mobile-money-payment-not-found", "problem.mobile-money-payment-not-found.parcel"));
        BidEntity bid = bidRepository.findById(bidId).orElseThrow(() -> notFound("bid-not-found", "problem.not-found.bid-request"));
        assertPayableBySender(bid, payment, senderId);
        if (!props.enabled()) {
            throw PawapayErrors.disabled();
        }
        UserEntity traveler = travelerOf(bid);
        String msisdn = resolvePayerMsisdn(bid, phoneOverride, payment.getCurrency());
        PawapayProviderResolver.Catalogue catalogue;
        try {
            catalogue = providers.catalogue(msisdn, PawapayOperationKind.DEPOSIT, payment.getCurrency(),
                    "le catalogue payeur du bid " + bidId);
        } catch (PawapayProviderResolver.UnsupportedNumberException e) {
            throw MobileMoneyPayerRefusals.of(e, payment.getCurrency());
        }
        Set<String> accepted = payoutAccounts.acceptedCodes(traveler.getId(), payment.getCurrency());
        List<MobileMoneyProvidersResponse.ProviderOption> options = catalogue.options().stream()
                .filter(o -> accepted.contains(o.provider().toUpperCase(Locale.ROOT)))
                .map(o -> new MobileMoneyProvidersResponse.ProviderOption(o.provider(), PawapayProviders.label(o.provider()),
                        o.provider().equalsIgnoreCase(catalogue.detected())))
                .toList();
        String detected = options.stream().filter(MobileMoneyProvidersResponse.ProviderOption::detected)
                .map(MobileMoneyProvidersResponse.ProviderOption::code).findFirst().orElse(null);
        return new MobileMoneyPayerProvidersResponse(catalogue.countryAlpha2(), catalogue.currency(), Msisdn.mask(catalogue.msisdn()),
                detected, options, payoutAccounts.acceptedLabels(traveler.getId(), payment.getCurrency()),
                traveler.getFirstName());
    }

    // ── Séquestre ───────────────────────────────────────────────────────────

    /**
     * Deposit COMPLETED : PENDING → ESCROW une seule fois, via l'UPDATE gardé
     * {@link PaymentRepository#markEscrowIfPending} — jamais une lecture d'entité suivie
     * d'une écriture. Un dépôt confirmé peut être notifié deux fois (le callback pawaPay
     * et le poller de réconciliation peuvent tous deux atteindre l'état final) : cette
     * méthode doit donc être idempotente par construction, pas par confiance dans
     * l'appelant. {@code moved == 1} : j'ai gagné la course, je finalise (numéro de suivi,
     * QR, événement, notification). {@code moved == 0} : quelqu'un est déjà passé, je sors
     * silencieusement, sans rien refaire.
     *
     * <p>Deux cas de course supplémentaires, au-delà du simple rejeu, sont couverts :
     * <ul>
     *   <li>le paiement est déjà CANCELLED (la deadline de dépôt est passée pendant que
     *       l'expéditeur saisissait son code PIN, {@code markEscrowIfPending} échoue
     *       donc) : pawaPay a quand même encaissé le deposit, il est immédiatement
     *       remboursé ;</li>
     *   <li>le bid est sorti d'AWAITING_PAYMENT entre-temps (annulation concurrente)
     *       alors que le paiement, lui, vient tout juste de passer en ESCROW : le claim
     *       est aussitôt retourné en REFUNDED via
     *       {@link PaymentRepository#markRefundedIfEscrow}.</li>
     * </ul>
     * Dans les deux cas, l'argent est rendu sur-le-champ, jamais gardé sans colis en face.
     */
    @Transactional
    public void confirmEscrow(UUID operationId, UUID paymentId) {
        // Colis verrouillé AVANT le paiement — ordre unique colis → paiement (PROD_CHECKLIST
        // 9.25), le même que l'annulation avant paiement, l'expiration et le rail carte : aucun
        // interblocage possible, donc jamais de confirmation de dépôt perdue. Identifiant lu par
        // requête scalaire : l'entité paiement n'est chargée qu'APRÈS le claim ci-dessous.
        paymentRepository.findBidIdById(paymentId).ifPresent(bidRepository::lockForUpdate);
        int moved = paymentRepository.markEscrowIfPending(paymentId, Instant.now());
        // Aucun setter sur `payment` après ce claim bulk, dans aucune branche : l'entité peut
        // être un snapshot périmé (déjà chargée par l'appelant, ex. repairDepositCompletedNotApplied)
        // et un setter la rendrait sale — le flush réécrirait alors TOUTES ses colonnes avec ces
        // valeurs périmées (captured_at, status…). On ne lit ici que des champs stables.
        PaymentEntity payment = paymentRepository.findById(paymentId).orElseThrow(
                () -> new IllegalStateException("Paiement introuvable : " + paymentId));
        if (moved == 0) {
            if (payment.getStatus() == PaymentStatus.CANCELLED) {
                refundAfterCancel(payment, operationId);
            } else {
                log.info("Deposit {} déjà appliqué sur le paiement {} ({})", operationId, paymentId, payment.getStatus());
            }
            return;
        }

        BidEntity bid = bidRepository.findByIdForUpdate(payment.getBidId())
                .orElseThrow(() -> new IllegalStateException("Bid introuvable : " + payment.getBidId()));
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT) {
            // Annulé entre-temps : le claim ESCROW qu'on vient de gagner est immédiatement
            // retourné en REFUNDED — jamais gardé sans colis en face.
            if (paymentRepository.markRefundedIfEscrow(paymentId) == 1) {
                refundAfterCancel(payment, operationId);
            }
            return;
        }
        // Simple lecture, jamais findByIdForUpdate — rien n'est écrit sur l'annonce ici (la
        // capacité a été réservée à l'acceptation, dans acceptBid). Un verrou pessimiste pris
        // pour ne lire qu'un identifiant sérialiserait inutilement toutes les confirmations de
        // dépôt entre elles et contre chaque acceptation sur la même annonce, tenu jusqu'au
        // commit — et un dépassement de délai sur ce verrou ferait directement échouer
        // confirmEscrow après le point irréversible.
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> new IllegalStateException("Annonce introuvable : " + bid.getAnnouncementId()));
        // Le colis passe à ACCEPTED ici, pas à l'acceptation du voyageur (AWAITING_PAYMENT) : la règle de
        // versement se fige à cet instant, transporteur relu en base. Ne lève jamais (argent déjà encaissé).
        payoutTriggerPolicy.freeze(bid, announcement);
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setAwaitingPaymentExpiresAt(null);
        if (bid.getQrToken() == null) bid.setQrToken(UUID.randomUUID().toString());
        if (bid.getTrackingToken() == null) bid.setTrackingToken(UUID.randomUUID().toString());
        if (bid.getTrackingNumber() == null) bid.setTrackingNumber(TrackingNumbers.random());
        bid.applyHandoverFrom(announcement);
        bidRepository.save(bid);

        audit.log("PAYMENT", paymentId, "MM_ESCROW", bid.getSenderId(),
                Map.of("bidId", bid.getId().toString(), "operationId", operationId.toString(),
                        "amount", payment.getAmount().toPlainString(), "currency", payment.getCurrency(),
                        "payoutTrigger", bid.getPayoutTrigger().name()));
        events.publishEvent(new MobileMoneyPaymentConfirmedEvent(
                bid.getId(), bid.getSenderId(), announcement.getTravelerId(), payment.getAmount(), payment.getCurrency(),
                bid.getParcelKind() == ParcelKind.SHOPPING));
        log.info("Séquestre mobile money : paiement {} ESCROW, bid {} ACCEPTED", paymentId, bid.getId());
    }

    /**
     * {@link MobileMoneyPaymentDeadlineScheduler} détecte l'issue {@code DEPOSIT_COMPLETED_NOT_APPLIED}
     * d'{@link #expire} — un deposit COMPLETED côté pawaPay pendant que le paiement reste
     * PENDING côté yadony, la confirmation ayant été perdue (redémarrage, exception dans
     * l'écouteur) : sans réparation, le bid resterait figé pour toujours, la capacité réservée,
     * l'expéditeur débité. Cette méthode répare : elle retrouve le dernier deposit COMPLETED du
     * paiement PAWAPAY du bid et rejoue {@link #confirmEscrow}, idempotente par construction
     * ({@link PaymentRepository#markEscrowIfPending} ne laisse jamais passer qu'un seul gagnant)
     * — sans risque même si la confirmation est entre-temps arrivée par un autre chemin
     * (callback enfin traité, poller de réconciliation).
     *
     * <p>Ne lève PAS d'alerte elle-même : c'est à l'appelant ({@code MobileMoneyPaymentDeadlineScheduler})
     * de garder son alerte existante en filet si CETTE méthode échoue à son tour (deposit ou
     * paiement disparus entre-temps — état structurellement incohérent qui mérite toujours
     * l'œil d'un humain).
     *
     * @throws IllegalStateException si le paiement PAWAPAY ou le deposit COMPLETED attendu par
     *         le diagnostic du scheduler a disparu entre les deux lectures.
     */
    @Transactional
    public void repairDepositCompletedNotApplied(UUID bidId) {
        PaymentEntity payment = paymentRepository.findByBidId(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY)
                .orElseThrow(() -> new IllegalStateException("Paiement PAWAPAY introuvable pour le bid " + bidId));
        PawapayOperationEntity deposit = operations.findLatest(payment.getId(), PawapayOperationKind.DEPOSIT)
                .filter(o -> o.getStatus() == PawapayOperationStatus.COMPLETED)
                .orElseThrow(() -> new IllegalStateException(
                        "Deposit pawaPay COMPLETED introuvable pour le paiement " + payment.getId()));
        confirmEscrow(deposit.getId(), payment.getId());
    }

    /**
     * Un deposit a été encaissé par pawaPay pour un paiement qui, côté yadony, n'est déjà
     * plus réclamable (deadline de paiement dépassée, ou bid annulé entre-temps) :
     * l'argent ne peut rester en séquestre sans colis en face, il est donc reversé
     * immédiatement via un REFUND pawaPay du même montant.
     */
    private void refundAfterCancel(PaymentEntity payment, UUID depositOperationId) {
        PawapayOperationEntity deposit = operations.get(depositOperationId);
        // Montant soumis = celui du DEPOSIT, jamais payment.getAmount() — même raison que
        // RefundProcessor : égaux aujourd'hui mais sans garantie contractuelle.
        PawapayOperationEntity refund = submission.submitRefund(payment.getId(), deposit, deposit.getAmount());
        // Un refus pawaPay lève, comme RefundProcessor#refundEscrowedMobileMoney dans le même
        // cas (rollback du claim) : une seule issue pour le même mouvement d'argent, quel que
        // soit le point d'entrée — alerte puis throw.
        if (refund.getStatus() == PawapayOperationStatus.SUBMIT_REJECTED) {
            if (adminAlert != null) {
                adminAlert.raise("PAWAPAY_DEPOSIT_AFTER_CANCEL_REJECTED",
                        "pawaPay a refusé le remboursement du deposit après annulation (payment "
                                + payment.getId() + ") : " + refund.getFailureCode(),
                        Map.of("paymentId", payment.getId().toString(), "depositOperationId", depositOperationId.toString(),
                                "operationId", refund.getId().toString(), "failureCode", String.valueOf(refund.getFailureCode())));
            }
            throw new IllegalStateException("pawaPay refund rejected after cancel: " + refund.getFailureCode());
        }
        // À ce point, submitRefund a DÉJÀ commité sa ligne d'opération (REQUIRES_NEW) et l'appel
        // HTTP à pawaPay est déjà parti — irréversible. Audit dans sa propre transaction (même
        // motif que MM_DEPOSIT_INITIATED et MobileMoneyPayoutInitiator#release) : la trace du
        // remboursement survit même si la transaction ambiante échouait ensuite.
        independentAuditTransaction.executeWithoutResult(status -> audit.log("PAYMENT", payment.getId(),
                AUDIT_DEPOSIT_AFTER_CANCEL, null,
                Map.of("depositOperationId", depositOperationId.toString(), "refundOperationId", refund.getId().toString(),
                        "refundStatus", refund.getStatus().name())));
        if (adminAlert != null) {
            adminAlert.raise("PAWAPAY_DEPOSIT_AFTER_CANCEL",
                    "Deposit encaissé après annulation du bid, remboursement " + refund.getStatus() + " (payment " + payment.getId() + ")",
                    Map.of("paymentId", payment.getId().toString(), "refundOperationId", refund.getId().toString()));
        }
    }

    /**
     * Deposit FAILED ou SUBMIT_REJECTED détecté par le poller (PIN refusé, solde
     * insuffisant, opérateur indisponible…) : le paiement reste PENDING, l'expéditeur est
     * notifié et peut relancer {@link #initiateDeposit} depuis l'app.
     *
     * <p>{@code failureCode} vient de pawaPay (callback non authentifié en staging, ou
     * poller) : borné à 64 caractères avant toute écriture, comme toute valeur externe
     * non authentifiée de ce rail (même convention que
     * {@code PawapayCallbackController#truncate}).
     */
    @Transactional
    public void notifyDepositFailed(UUID operationId, UUID paymentId, String failureCode) {
        // Cas structurellement impossibles (comme les IllegalStateException de confirmEscrow),
        // mais jamais silencieux sur le chemin de l'argent : au moins une ligne de journal.
        PaymentEntity payment = paymentRepository.findById(paymentId).orElse(null);
        if (payment == null) {
            log.warn("Deposit {} FAILED : paiement {} introuvable, notification abandonnée", operationId, paymentId);
            return;
        }
        BidEntity bid = bidRepository.findById(payment.getBidId()).orElse(null);
        if (bid == null) {
            log.warn("Deposit {} FAILED : bid {} introuvable (paiement {}), notification abandonnée",
                    operationId, payment.getBidId(), paymentId);
            return;
        }
        String safeFailureCode = PawapayText.clamp(failureCode);
        audit.log("PAYMENT", paymentId, "MM_DEPOSIT_FAILED", bid.getSenderId(),
                Map.of("operationId", operationId.toString(), "failureCode", safeFailureCode == null ? "" : safeFailureCode));
        events.publishEvent(new MobileMoneyDepositFailedEvent(bid.getId(), bid.getSenderId(), safeFailureCode));
    }

    // ── Expiration ──────────────────────────────────────────────────────────

    /**
     * Issue d'un appel à {@link #expire}, à l'usage exclusif du scheduler appelant.
     *
     * <p>{@code expire()} ne lève pas d'alerte administrateur et n'évince pas elle-même le cache
     * de recherche : elle tient deux verrous (paiement, bid), et {@code AdminAlertService#raise}
     * poste sur Telegram par HTTP — retarder {@link #confirmEscrow} (la transaction même qu'on
     * attend pour résoudre l'anomalie qui a déclenché l'alerte) par ces verrous serait le pire
     * endroit possible pour un appel réseau synchrone. Les deux actions sont décidées par
     * {@code MobileMoneyPaymentDeadlineScheduler}, APRÈS le retour de cette méthode (donc après
     * le commit de son {@code REQUIRES_NEW}, hors verrou), à partir de la seule valeur de retour :
     * <ul>
     *   <li>{@link #CANCELLED} → le scheduler évince le cache {@code announcements-search} ;</li>
     *   <li>{@link #PAYMENT_MISSING} / {@link #DEPOSIT_COMPLETED_NOT_APPLIED} → le scheduler
     *       lève une alerte administrateur, dédupliquée par bid ({@code AdminAlertEscalator})
     *       — sans cette dédup, un bid
     *       resté en échec fermé (donc resélectionné à chaque tick) spammerait Sentry et
     *       Telegram indéfiniment ;</li>
     *   <li>{@link #IGNORED} → rien.</li>
     * </ul>
     */
    public enum ExpireOutcome {
        /** Bid annulé, capacité rendue, notifications publiées. */
        CANCELLED,
        /** Rien à faire : bid déjà sorti d'AWAITING_PAYMENT, deadline pas encore atteinte, dépôt
         *  encore ouvert, ou course perdue contre {@code confirmEscrow}. */
        IGNORED,
        /** Paiement introuvable pour un bid AWAITING_PAYMENT/MOBILE_MONEY — anomalie. */
        PAYMENT_MISSING,
        /** Dépôt pawaPay COMPLETED mais paiement encore PENDING — en vol, pas mort — anomalie. */
        DEPOSIT_COMPLETED_NOT_APPLIED
    }

    /**
     * Échéance de paiement mobile money dépassée : bid
     * {@code AWAITING_PAYMENT} annulé, capacité rendue à l'annonce, paiement {@code PENDING}
     * annulé, deux notifications (expéditeur, voyageur). Aucune échéance n'est posée à
     * l'acceptation : elle ne l'est qu'à la date limite de remise du trajet
     * ({@code HandoverDeadlineExpiryRunner}), un colis sans échéance est ignoré ici. Rend
     * l'{@link ExpireOutcome} de l'opération — voir sa Javadoc pour ce que le scheduler appelant en fait (cache, alerte).
     *
     * <p><b>Idempotent</b> par la primitive atomique {@link PaymentRepository#markCancelledIfPending},
     * jamais par la sélection du scheduler appelant (qui peut repasser sur la même ligne tant
     * qu'elle n'a pas bougé) : un bid qui a déjà quitté {@code AWAITING_PAYMENT} (confirmEscrow,
     * cancelBid…) fait sortir tôt, sans rien lire de plus. Re-vérifie aussi
     * {@code paymentMethod == MOBILE_MONEY} (partagé avec le rail carte, où ce statut précède
     * l'acceptation et ne réserve jamais de capacité) et {@code awaitingPaymentExpiresAt}
     * lui-même — le champ qui définit l'opération : ne jamais faire confiance au seul filtre du
     * scheduler appelant pour ces trois conditions.
     *
     * <p><b>Ordre des verrous</b> : le bid est verrouillé
     * ({@link com.yadony.api.matching.BidRepository#findByIdForUpdate}) AVANT le paiement
     * ({@link PaymentRepository#findByBidIdForUpdate}) — ordre unique colis → paiement
     * (PROD_CHECKLIST 9.25), exactement comme {@link #confirmEscrow}, l'annulation avant paiement,
     * la livraison et le rail carte. Deux ordres opposés croiseraient les transactions à la
     * seconde où la deadline tombe pendant qu'un dépôt vient d'aboutir : PostgreSQL détecterait
     * l'interblocage et tuerait l'une des deux — perdu côté {@code confirmEscrow}, ce serait
     * définitif (son événement n'est publié qu'une fois et le poller de réconciliation ne relit
     * jamais une opération déjà finale). {@link #initiateDeposit} ne verrouille que le paiement.
     *
     * <p><b>Course avec {@link #confirmEscrow}</b> : les deux méthodes s'affrontent sur le même
     * {@code UPDATE … WHERE status = PENDING} du paiement — un seul gagne. Si
     * {@code markCancelledIfPending} rend 0 (confirmEscrow est passé en premier, ou rejeu de
     * cette méthode elle-même), on ne fait RIEN D'AUTRE : ni bid, ni annonce, ni audit, ni
     * événement. Agir quand même annulerait un colis déjà payé et regonflerait à tort la
     * capacité du trajet — c'est l'invariant central de cette méthode.
     *
     * <p><b>Dépôt {@code COMPLETED} mais paiement encore {@code PENDING}</b> : ce n'est PAS un
     * dépôt mort, c'est un dépôt EN VOL — {@link #confirmEscrow}
     * n'est simplement pas encore passé (listener asynchrone en file, redémarrage, ou victime de
     * l'interblocage ci-dessus). L'annuler solderait en silence un colis déjà payé : bid annulé,
     * capacité regonflée, et « paiement non reçu » notifié à un expéditeur pourtant débité — sans
     * qu'aucun chemin ne puisse plus jamais soumettre de remboursement (le poller ne relit pas
     * les opérations finales). On ne touche à rien, on journalise en ERROR et on rend
     * {@link ExpireOutcome#DEPOSIT_COMPLETED_NOT_APPLIED} : l'invariant est rompu, un humain doit
     * le savoir — c'est au scheduler d'alerter, dédupliqué, hors des verrous tenus ici.
     *
     * <p>Un dépôt encore ouvert (jamais final — {@link PawapayOperationStatus#isFinal()}, donc ni
     * {@code COMPLETED} ni mort) n'est pas davantage annulé : l'expéditeur peut être en train de
     * saisir son code PIN au moment même où la deadline tombe. On attend ; le poller de
     * réconciliation mènera ce dépôt à son état final. N'écrit jamais sur
     * {@code pawapay_operations}.
     *
     * <p><b>Paiement introuvable</b> : un bid {@code AWAITING_PAYMENT} en
     * mobile money a normalement toujours un paiement PAWAPAY associé (créé dans la même
     * transaction qu'{@link #acceptBid}) — état structurellement impossible en théorie, mais sur
     * le chemin de l'argent on échoue fermé : on n'annule rien, on journalise, et on rend
     * {@link ExpireOutcome#PAYMENT_MISSING} plutôt que de risquer d'annuler un bid dont on ne
     * sait rien du paiement réel.
     *
     * <p>Restitution de capacité : inverse exact de la réservation faite par {@link #acceptBid}
     * — même verrou pessimiste {@link AnnouncementRepository#findByIdForUpdate}, même règle
     * ({@code TripCapacity#release} : {@code AnnouncementEntity#releaseCapacity} au kilo, condition
     * COMBINÉE portée une seule fois ; volume pour un bateau au m³) : un bid sans poids ne rend jamais une annonce complète, et si elle l'est, c'est un
     * autre bid qui l'a remplie — la rebasculer {@code ACTIVE} sans avoir rendu le moindre kilo
     * ferait réapparaître en recherche un trajet réellement encore à zéro kilo disponible.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ExpireOutcome expire(UUID bidId) {
        // Bid verrouillé AVANT le paiement — voir Javadoc (ordre des verrous).
        BidEntity bid = bidRepository.findByIdForUpdate(bidId).orElse(null);
        Optional<PaymentEntity> payment = paymentRepository.findByBidIdForUpdate(bidId)
                .filter(p -> p.getRail() == PaymentRail.PAWAPAY);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (bid == null || bid.getStatus() != BidStatus.AWAITING_PAYMENT
                || bid.getPaymentMethod() != PaymentMethod.MOBILE_MONEY
                || bid.getAwaitingPaymentExpiresAt() == null || bid.getAwaitingPaymentExpiresAt().isAfter(now)) {
            return ExpireOutcome.IGNORED;
        }
        if (payment.isEmpty()) {
            // Échoue fermé, jamais d'annulation à l'aveugle sur le chemin de l'argent — voir
            // Javadoc. Ne lève pas l'alerte ici (verrous tenus), la rend au scheduler.
            log.error("Bid {} AWAITING_PAYMENT/MOBILE_MONEY sans paiement PAWAPAY associé, expiration abandonnée", bidId);
            return ExpireOutcome.PAYMENT_MISSING;
        }
        PaymentEntity p = payment.get();
        Optional<PawapayOperationEntity> deposit = operations.findLatest(p.getId(), PawapayOperationKind.DEPOSIT);
        boolean depositOpen = deposit.map(o -> !o.getStatus().isFinal()).orElse(false);
        if (depositOpen) {
            log.info("Bid {} : délai de paiement dépassé mais un deposit est encore ouvert, on attend", bidId);
            return ExpireOutcome.IGNORED;
        }
        boolean depositCompletedNotApplied = deposit.map(o -> o.getStatus() == PawapayOperationStatus.COMPLETED).orElse(false);
        if (depositCompletedNotApplied) {
            // En vol, pas mort — voir Javadoc. Ne lève pas l'alerte ici (verrous tenus), la
            // rend au scheduler.
            log.error("Bid {} : deposit COMPLETED mais paiement {} encore PENDING, expiration abandonnée "
                    + "(confirmEscrow n'est pas encore passé)", bidId, p.getId());
            return ExpireOutcome.DEPOSIT_COMPLETED_NOT_APPLIED;
        }
        if (paymentRepository.markCancelledIfPending(p.getId()) == 0) {
            // confirmEscrow a gagné la course (ou rejeu de cette même méthode) : le paiement
            // n'est plus PENDING. Rien à faire : ni bid, ni annonce, ni audit, ni événement.
            log.info("Bid {} : paiement {} déjà sorti de PENDING, expiration abandonnée", bidId, p.getId());
            return ExpireOutcome.IGNORED;
        }

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(bid.getAnnouncementId()).orElse(null);
        if (com.yadony.api.matching.TripCapacity.release(announcement, bid)) {
            announcementRepository.save(announcement);
        }
        bid.setStatus(BidStatus.CANCELLED);
        bid.setAwaitingPaymentExpiresAt(null);
        bidRepository.save(bid);

        audit.log("BID", bidId, "MM_PAYMENT_EXPIRED", null, Map.of("paymentId", p.getId().toString()));
        events.publishEvent(new MobileMoneyPaymentExpiredEvent(
                bidId, bid.getSenderId(), announcement != null ? announcement.getTravelerId() : null));
        log.info("Bid {} annulé : paiement mobile money non reçu dans le délai", bidId);
        // Pas d'éviction du cache ici — le scheduler le fait après le commit de cette
        // transaction REQUIRES_NEW, sur CANCELLED uniquement.
        return ExpireOutcome.CANCELLED;
    }

    // ── Statut ──────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public MobileMoneyPaymentStatusResponse status(UUID bidId, UUID callerId) {
        BidEntity bid = bidRepository.findById(bidId).orElseThrow(() -> notFound("bid-not-found", "problem.not-found.bid-request"));
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId())
                .orElseThrow(() -> notFound("announcement-not-found", "problem.not-found.announcement"));
        boolean isSender = bid.getSenderId().equals(callerId);
        boolean isTraveler = announcement.getTravelerId().equals(callerId);
        if (!isSender && !isTraveler) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.vous-avez-pas-acces");
        }
        Optional<PaymentEntity> payment = paymentRepository.findByBidId(bidId).filter(p -> p.getRail() == PaymentRail.PAWAPAY);
        Optional<PawapayOperationEntity> deposit = payment.flatMap(p -> operations.findLatest(p.getId(), PawapayOperationKind.DEPOSIT));
        return status(bid, announcement, payment, deposit);
    }

    private MobileMoneyPaymentStatusResponse status(BidEntity bid, AnnouncementEntity announcement,
                                                    Optional<PaymentEntity> payment,
                                                    Optional<PawapayOperationEntity> deposit) {
        MobileMoneyPaymentStatusResponse.OperationView view = deposit.map(views::view).orElse(null);
        return new MobileMoneyPaymentStatusResponse(bid.getId(), bid.getStatus().name(),
                payment.map(p -> p.getStatus().name()).orElse(null), bid.getAwaitingPaymentExpiresAt(),
                payment.map(PaymentEntity::getAmount).orElse(null),
                payment.map(PaymentEntity::getCurrency).orElse(announcement != null ? announcement.getCurrency() : null), view,
                bid.isPayoutTriggerFrozen() ? bid.getPayoutTrigger().name() : null);
    }

    private static YadonyBusinessException notFound(String code, String messageKey) {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, code, messageKey);
    }

    private static YadonyBusinessException payerUnsupported(String detail) {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-payer-unsupported",
                "problem.mobile-money-payer-unsupported.resolved", detail);
    }

}
