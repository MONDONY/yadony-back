package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.commission.CommissionCalculator;
import com.yadony.api.common.commission.CommissionGrid;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.commission.CommissionPromoLabel;
import com.yadony.api.common.commission.CommissionReductions;
import com.yadony.api.common.commission.CommissionResult;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.customs.CustomsValuePolicy;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.config.ContentCategoryNormalizer;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.favorites.FavoriteTargetType;
import com.yadony.api.matching.MatchingService;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.RequestsConfig;
import com.yadony.api.requests.dto.*;
import com.yadony.api.requests.entity.*;
import com.yadony.api.requests.event.*;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import com.yadony.api.requests.repository.PackageRequestRepository;
import com.yadony.api.requests.specification.PackageRequestSpecifications;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import com.yadony.api.payments.currency.SupportedCurrency;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.yadony.api.city.CityEntity;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import com.yadony.api.requests.entity.NegotiationThreadEntity;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class PackageRequestService {


    private final PackageRequestRepository repository;
    private final UserRepository userRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditService auditService;
    private final RequestsConfig config;
    private final NegotiationThreadRepository threadRepository;
    private final com.yadony.api.city.CityRepository cityRepository;
    private final StorageService storageService;
    private final PackageRequestPhotoService photoService;
    private final FavoriteRepository favoriteRepository;
    private final ActiveCurrencyResolver activeCurrencyResolver;
    private final com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    private final PackageRequestSearchMapper packageRequestSearchMapper;
    private final MatchingService matchingService;
    private final YadonyConfigProperties yadonyConfig;
    private final AnnouncementRepository announcementRepository;
    private final CommissionRateResolver commissionRateResolver;
    private final PlatformSettingsService platformSettings;
    private final BlockVisibility blockVisibility;
    private final MessagesResolver messagesResolver;
    private final PackageRequestInsightService insightService;
    private final TravelerNegotiationLookup negotiationLookup;
    private final CommissionGridService commissionGridService;
    private final com.yadony.api.matching.TransportModeGuard transportModeGuard;
    /** Valeur estimée du colis : au-delà de 500 €, signature du risque de saisie douanière exigée à la publication. */
    private final CustomsValuePolicy customsValuePolicy;

    public PackageRequestService(PackageRequestRepository repository,
                                  UserRepository userRepository,
                                  ApplicationEventPublisher eventPublisher,
                                  AuditService auditService,
                                  RequestsConfig config,
                                  NegotiationThreadRepository threadRepository,
                                  com.yadony.api.city.CityRepository cityRepository,
                                  StorageService storageService,
                                  PackageRequestPhotoService photoService,
                                  FavoriteRepository favoriteRepository,
                                  ActiveCurrencyResolver activeCurrencyResolver,
                                  com.yadony.api.payments.currency.ExchangeRateService exchangeRateService,
                                  PackageRequestSearchMapper packageRequestSearchMapper,
                                  MatchingService matchingService,
                                  YadonyConfigProperties yadonyConfig,
                                  AnnouncementRepository announcementRepository,
                                  CommissionRateResolver commissionRateResolver,
                                  PlatformSettingsService platformSettings,
                                  BlockVisibility blockVisibility,
                                  MessagesResolver messagesResolver,
                                  PackageRequestInsightService insightService,
                                  TravelerNegotiationLookup negotiationLookup,
                                  CommissionGridService commissionGridService,
                                  com.yadony.api.matching.TransportModeGuard transportModeGuard,
                                  CustomsValuePolicy customsValuePolicy) {
        this.repository = repository;
        this.userRepository = userRepository;
        this.eventPublisher = eventPublisher;
        this.auditService = auditService;
        this.config = config;
        this.threadRepository = threadRepository;
        this.cityRepository = cityRepository;
        this.storageService = storageService;
        this.photoService = photoService;
        this.favoriteRepository = favoriteRepository;
        this.activeCurrencyResolver = activeCurrencyResolver;
        this.exchangeRateService = exchangeRateService;
        this.packageRequestSearchMapper = packageRequestSearchMapper;
        this.matchingService = matchingService;
        this.yadonyConfig = yadonyConfig;
        this.announcementRepository = announcementRepository;
        this.commissionRateResolver = commissionRateResolver;
        this.platformSettings = platformSettings;
        this.blockVisibility = blockVisibility;
        this.messagesResolver = messagesResolver;
        this.insightService = insightService;
        this.negotiationLookup = negotiationLookup;
        this.commissionGridService = commissionGridService;
        this.transportModeGuard = transportModeGuard;
        this.customsValuePolicy = customsValuePolicy;
    }

    /**
     * Devis transparent pour l'expéditeur pendant qu'il fixe son budget (étape 3
     * de publication) : aucun voyageur/thread n'existe encore, donc pas d'override
     * voyageur possible — seuls override expéditeur + global + promo entrent en
     * jeu. [budgetEur] est le montant que l'expéditeur est prêt à payer (gross,
     * même sens que {@code totalBudgetEur}), FIXE : la commission affichée reste
     * toujours au taux de base (transparence, jamais faussée par le promo — même
     * contrat que {@link NegotiationService#quote}). Le promo, lui, ne réduit pas
     * ce budget mais AUGMENTE ce que le voyageur toucherait pour ce même budget
     * (net = seul champ que le promo fait bouger ici) — plus attractif pour les
     * voyageurs, à dépense égale pour l'expéditeur.
     *
     * <p>Sous grille en vigueur : voir {@link #quoteWithGrid}. {@code currency} n'y sert qu'à
     * choisir le minimum de commission ; le chemin hérité l'ignore.
     */
    @Transactional(readOnly = true)
    public NegotiationQuoteResponse quote(UUID senderId, BigDecimal budgetEur, String promoCode, String currency) {
        return quote(senderId, budgetEur, promoCode, currency, null);
    }

    /**
     * Devis d'un budget pour le mode de transport voulu : en route (voiture, bus) et en bateau, le budget
     * n'a plus de plafond métier ({@link #assertBudgetWithinBounds}). {@code transportMode} est facultatif :
     * absent, vide, « ANY » ou inconnu, le plafond historique de 560 € s'applique (anciennes apps).
     */
    @Transactional(readOnly = true)
    public NegotiationQuoteResponse quote(UUID senderId, BigDecimal budgetEur, String promoCode, String currency,
                                          String transportMode) {
        String code = promoCode != null ? promoCode.strip() : null;
        Optional<CommissionGrid> grid = commissionGridService.current();
        if (grid.isPresent()) {
            return quoteWithGrid(grid.get(), senderId, budgetEur, code, currency, parseQuoteMode(transportMode));
        }

        // Résolu EN PREMIER : promo invalide → propage avant tout autre appel
        // (même contrat que NegotiationService.quote / BidService.quote).
        BigDecimal finalRate = null;
        boolean promoApplied = false;
        if (code != null && !code.isBlank()) {
            finalRate = commissionRateResolver.resolve(null, senderId, code);
            promoApplied = true;
        }

        BigDecimal baseRate = commissionRateResolver.resolve(null, senderId);
        BigDecimal netBase = budgetEur.divide(BigDecimal.ONE.add(baseRate), 2, RoundingMode.HALF_UP);
        BigDecimal commissionEur = budgetEur.subtract(netBase).setScale(2, RoundingMode.HALF_UP);

        String promoLabel = null;
        BigDecimal net = netBase;
        if (promoApplied) {
            net = budgetEur.divide(BigDecimal.ONE.add(finalRate), 2, RoundingMode.HALF_UP);
            promoLabel = CommissionPromoLabel.ofRates(messagesResolver.forRequest(), code,
                    commissionRateResolver.promoKind(code, senderId).orElse(null), baseRate, finalRate);
        }

        return new NegotiationQuoteResponse(net, baseRate, commissionEur, budgetEur, promoApplied, promoLabel,
                false, null, null, null);
    }

    /**
     * Devis d'un nouveau budget sous la grille en vigueur, celle que la demande figera à sa
     * création (spec §4.3, §5.4). Le net est celui que {@link #createAndReturnEntity} stockera :
     * budget public converti sans réduction personnelle. La commission, elle, est celle que
     * paierait cet expéditeur sur ce net (taux spécial, bon, code promo) : un code fait donc
     * payer moins que le budget, au lieu d'augmenter le net du voyageur comme le calcul hérité
     * (le calcul inverse n'accepte pas de code, il rendrait le brut non monotone).
     *
     * <p>Le code promo est validé strictement, comme le devis hérité : un code refusé remonte en
     * 422. Un code valide que le minimum rend sans effet n'est pas appliqué
     * ({@code promoIneffectiveReason = COMMISSION_MINIMUM}). {@code rate} reste le taux hors code.
     *
     * @throws YadonyBusinessException 422 {@code budget-below-commission-minimum} quand le budget
     *         ne couvre pas la commission minimum ; 422 {@code currency-unsupported} ;
     *         422 {@code request/budget-out-of-bounds} au-delà du plafond de la devise.
     */
    private NegotiationQuoteResponse quoteWithGrid(CommissionGrid grid, UUID senderId, BigDecimal budget,
                                                   String code, String currencyCode,
                                                   com.yadony.api.matching.TransportMode mode) {
        boolean withCode = code != null && !code.isBlank();
        CommissionReductions reductions = commissionRateResolver.reductions(null, senderId,
                withCode ? code : null, withCode ? senderId : null, null);
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(
                resolvePackageRequestCurrency(currencyCode, senderId));
        // Même plafond qu'à la création : un budget que la demande refuserait n'a pas de devis
        // (et un budget démesuré ferait déborder le calcul inverse en unités mineures).
        assertBudgetWithinBounds(budget, currency.code(), mode);
        BigDecimal net = CommissionCalculator.netForGross(budget, currency, grid, CommissionReductions.NONE);
        CommissionResult result = CommissionCalculator.compute(net, currency, grid, reductions);
        CommissionResult base = reductions.promo() == null
                ? result
                : CommissionCalculator.compute(net, currency, grid, reductions.withoutPromo());

        boolean promoApplied = result.promoEffective();
        String promoLabel = CommissionPromoLabel.of(messagesResolver.forRequest(), code, reductions.promoKind(), base, result);
        return new NegotiationQuoteResponse(net, base.effectiveRate(), result.commission(), result.gross(),
                promoApplied, promoLabel, result.minimumApplied(), grid.minimum(currency), grid.id(),
                withCode && !promoApplied && result.minimumApplied() ? "COMMISSION_MINIMUM" : null);
    }

    /**
     * Net cible d'un budget public (TTC) : sur la grille de la demande, plus grand net dont le
     * total sans réduction personnelle tient dans le budget ; sans grille, {@code budget / (1 +
     * taux global)} comme avant. {@code null} sans budget (brouillon).
     *
     * @throws YadonyBusinessException 422 {@code budget-below-commission-minimum} quand le budget
     *         ne couvre pas la commission minimum de la grille.
     */
    private BigDecimal netTargetFor(BigDecimal budget, String currency, CommissionGrid grid) {
        if (budget == null) {
            return null;
        }
        if (grid == null) {
            BigDecimal divisor = BigDecimal.ONE.add(commissionRateResolver.globalRate());
            return budget.divide(divisor, 2, RoundingMode.HALF_UP);
        }
        return CommissionCalculator.netForGross(budget, SupportedCurrency.fromCodeOrDefault(currency), grid,
                CommissionReductions.NONE);
    }

    // ─── create ─────────────────────────────────────────────────────────────────

    @Transactional
    public PackageRequestResponse create(UUID senderId, PackageRequestCreateRequest req) {
        return toResponse(createAndReturnEntity(senderId, req), senderId);
    }

    /**
     * Core creation logic returning the saved entity directly.
     * Used by {@link #create} and by tests that need to assert entity-level fields.
     *
     * <p>Business rules applied here:
     * <ul>
     *   <li>Transport mode: absent → {@code PLANE} (anciennes apps), {@code "ANY"} → {@code null}
     *       (« peu importe »), sinon le mode demandé, soumis aux interrupteurs route/bateau
     *       ({@link com.yadony.api.matching.TransportModeGuard}).</li>
     *   <li>{@link ParcelSize} is derived from {@code weightKg} via
     *       {@link ParcelSize#fromWeightKg}.</li>
     *   <li>The caller supplies a <em>gross</em> budget (including the commission, rate from {@code yadony.commission.rate}).
     *       We store the <em>net</em> price: {@code net = gross / (1 + rate)}.</li>
     *   <li>If {@code !negotiable}, a budget is mandatory (HTTP 422 otherwise).</li>
     * </ul>
     */
    /**
     * Le paiement mobile money est retiré des nouveaux envois (voir
     * mobile-money-bid-payment-retired dans BidService) — les demandes ne
     * peuvent donc plus le déclarer comme mode accepté, sinon le flux de
     * paiement échouerait après acceptation.
     */
    private static void rejectMobileMoneyMethods(Set<PaymentMethod> methods) {
        if (methods != null
                && (methods.contains(PaymentMethod.WAVE)
                    || methods.contains(PaymentMethod.ORANGE_MONEY))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "request/mobile-money-payment-retired");
        }
    }

    /**
     * D4 : expéditeur suspendu de publication (décision admin). Même format d'erreur
     * RFC 7807 que {@code AnnouncementService.assertPublishingNotSuspended} (code
     * {@code publishing-suspended}, catalogue d'erreurs app mobile partagé) — c'est
     * là que s'arrête la parité. Côté colis, le brouillon reste délibérément
     * autorisé pour un expéditeur suspendu : seule la publication (création directe
     * ou {@link #publish}) est bloquée, contrairement aux annonces où la garde
     * bloque aussi la création de brouillon. Ne pas « rétablir la parité » en
     * bloquant le brouillon ici — l'asymétrie est un choix assumé, pas un oubli.
     */
    private static void assertPublishingNotSuspended(UserEntity sender) {
        if (sender.isPublishingSuspended()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "publishing-suspended", "problem.publishing-suspended.request");
        }
    }

    /**
     * Devise de la demande à la création : choisie par l'expéditeur si fournie et
     * valide, sinon repli sur {@link ActiveCurrencyResolver#resolve} (portefeuille,
     * sinon pays). Un client qui n'envoie pas de devise (champ omis) garde le
     * comportement historique.
     */
    private String resolvePackageRequestCurrency(String requestedCurrency, UUID senderId) {
        if (requestedCurrency == null || requestedCurrency.isBlank()) {
            return activeCurrencyResolver.resolve(senderId);
        }
        com.yadony.api.payments.currency.SupportedCurrency validated =
                com.yadony.api.payments.currency.SupportedCurrency.fromCode(requestedCurrency);
        if (validated == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "currency-unsupported", "problem.currency-unsupported");
        }
        return validated.code().toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * Évalue la valeur estimée du colis ({@link CustomsValuePolicy#assess}) dans sa devise : celle saisie si
     * fournie (même contrôle que la devise de la demande, 422 {@code currency-unsupported}), sinon
     * {@code requestCurrency}. {@code null} sans valeur (ancienne app) : la devise saisie est alors ignorée.
     */
    private CustomsValuePolicy.Assessment assessParcelValue(PackageRequestCreateRequest req, String requestCurrency) {
        if (req.parcelValue() == null) {
            return null;
        }
        String valueCurrency = requestCurrency;
        if (req.parcelValueCurrency() != null && !req.parcelValueCurrency().isBlank()) {
            SupportedCurrency validated = SupportedCurrency.fromCode(req.parcelValueCurrency());
            if (validated == null) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "currency-unsupported",
                    "problem.currency-unsupported");
            }
            valueCurrency = validated.code().toUpperCase(java.util.Locale.ROOT);
        }
        return customsValuePolicy.assess(req.parcelValue(), valueCurrency);
    }

    /**
     * Mode de transport brut du DTO : absent/null → avion (anciennes apps qui ne l'envoient pas),
     * « ANY » → {@code null} (peu importe), sinon le mode nommé.
     */
    static com.yadony.api.matching.TransportMode resolveRequestedMode(String raw) {
        if (raw == null) {
            return com.yadony.api.matching.TransportMode.PLANE;
        }
        if ("ANY".equals(raw)) {
            return null;
        }
        return com.yadony.api.matching.TransportMode.valueOf(raw);
    }

    @Transactional
    public PackageRequestEntity createAndReturnEntity(UUID senderId, PackageRequestCreateRequest req) {
        UserEntity sender = userRepository.findById(senderId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));

        boolean isDraft = Boolean.TRUE.equals(req.saveAsDraft());

        // Un brouillon n'est pas publié : ni KYC ni quota de demandes ouvertes ne
        // s'appliquent encore. Les deux sont rejoués à la publication.
        //
        // Le contrôle KYC garde sa position d'origine (avant les validations métier)
        // et le contrôle de quota la sienne (après) : les tests de validation
        // existants (mobile money, budget ferme, corridor, date) n'attendent pas
        // d'appel à countBySenderIdAndStatusIn et échoueraient sur un mock non
        // stubbé (long non-stubbé = 0, comparé à maxOpenRequestsPerSender() = 0
        // par défaut → 409 déclenché avant la validation attendue).
        if (!isDraft && sender.getKycStatus() != KycStatus.VERIFIED) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "kyc/not-verified");
        }
        if (!isDraft) {
            assertPublishingNotSuspended(sender);
        }
        rejectMobileMoneyMethods(req.acceptedPaymentMethods());
        com.yadony.api.matching.TransportMode requestedMode = resolveRequestedMode(req.transportMode());
        transportModeGuard.assertRequestModeAllowed(requestedMode);
        // Plafond par mode (V380) : 32 kg en avion et « peu importe », tonnes en route et bateau.
        // Brouillon compris : un brouillon trop lourd pour son mode ne serait jamais publiable.
        com.yadony.api.matching.WeightLimits.assertRequestWeight(req.weightKg(), requestedMode);
        // Dimensions (bateau, lot 3) : toutes ou aucune, obligatoires en bateau à la publication (un brouillon
        // peut les compléter plus tard). Le volume se calcule ici, jamais lu du client.
        com.yadony.api.matching.ParcelFitRules.RequestDimensions dimensions =
            com.yadony.api.matching.ParcelFitRules.resolveRequestDimensions(
                req.lengthCm(), req.widthCm(), req.heightCm(),
                com.yadony.api.matching.ParcelFitRules.RequestDimensions.NONE, requestedMode, !isDraft);
        if (req.departureCity().equalsIgnoreCase(req.arrivalCity())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/invalid-corridor");
        }
        // Date facultative (V328) : sans date, rien à borner.
        if (req.desiredDate() != null && req.desiredDate().isAfter(LocalDate.now().plusDays(90))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/date-too-far");
        }
        // Un brouillon peut rester sans budget décidé — le prix ferme n'est exigé
        // qu'à la publication (cf. requireTargetPrice appelé dans publish()).
        if (!isDraft) {
            requireTargetPrice(req.totalBudgetEur());
            long openCount = repository.countBySenderIdAndStatusIn(senderId,
                List.of(PackageRequestStatus.OPEN, PackageRequestStatus.NEGOTIATING));
            if (openCount >= config.maxOpenRequestsPerSender()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "request/max-open-reached");
            }
        } else {
            assertDraftQuotaAvailable(senderId, sender);
        }

        PackageRequestEntity entity = new PackageRequestEntity();
        entity.setSenderId(senderId);
        String currency = resolvePackageRequestCurrency(req.currency(), senderId);
        // C'est la devise qui fixe le plafond du budget, d'où la borne posée ici.
        assertBudgetWithinBounds(req.totalBudgetEur(), currency, requestedMode);
        // Valeur estimée du colis (dans sa devise, sinon celle de la demande). Publiée au-delà de 500 € : 422
        // customs-risk-not-acknowledged sans la case cochée, AVANT toute écriture. Un brouillon l'enregistre sans
        // signature : elle sera exigée à sa publication (publish rejoue la règle sur la valeur enregistrée).
        CustomsValuePolicy.Assessment parcelValue = assessParcelValue(req, currency);
        if (!isDraft) {
            customsValuePolicy.requireAcknowledgement(parcelValue, req.customsRiskAcknowledged());
        }
        // Grille figée à la création, brouillon compris : les fils ouverts sur cette demande en
        // héritent, et le net stocké est calculé sur elle (le brut saisi n'est pas conservé).
        CommissionGrid grid = commissionGridService.current().orElse(null);
        BigDecimal netTarget = netTargetFor(req.totalBudgetEur(), currency, grid);
        entity.setCurrency(currency);
        applyCountries(entity, req);
        entity.setDepartureCity(req.departureCity());
        entity.setArrivalCity(req.arrivalCity());
        entity.setDesiredDate(req.desiredDate());
        entity.setDateToleranceDays(resolveDateTolerance(req.desiredDate(), req.dateToleranceDays()));
        entity.setWeightKg(req.weightKg());
        entity.setParcelSize(ParcelSize.fromWeightKg(req.weightKg()));
        entity.setTransportMode(requestedMode);
        // Taille facultative : gardée en route et « peu importe », sinon ramenée à null.
        entity.setItemSize(com.yadony.api.matching.ParcelFitRules.normalizeRequestItemSize(
            com.yadony.api.matching.ItemSize.parseOrNull(req.itemSize()), requestedMode));
        entity.setLengthCm(dimensions.lengthCm());
        entity.setWidthCm(dimensions.widthCm());
        entity.setHeightCm(dimensions.heightCm());
        entity.setVolumeM3(dimensions.volumeM3());
        // Normalisé à l'écriture (C2) — cf. ContentCategoryNormalizer javadoc.
        entity.setContentCategory(ContentCategoryNormalizer.normalizeJoined(req.contentCategory()));
        entity.setDescription(req.description());
        entity.setTargetPriceEur(netTarget);
        entity.setCommissionGridId(grid != null ? grid.id() : null);
        entity.setPhotoUrl(sanitizeLegacyPhotoUrl(req.photoUrl()));
        entity.setPickupNeighborhood(req.pickupNeighborhood());
        entity.setDeliveryNeighborhood(req.deliveryNeighborhood());
        entity.setNegotiable(req.negotiable());
        // La devise borne les rails (pas de carte en zone CFA, pas de mobile money ailleurs) :
        // une demande n'enregistre jamais un moyen qu'aucun voyageur ne pourra honorer. Sinon
        // le fil de négociation propose « Carte » sur une demande en francs CFA, et le paiement
        // échoue au dernier moment (createNegotiationEscrow).
        entity.setAcceptedPaymentMethods(com.yadony.api.payments.currency.AnnouncementPaymentRails
                .restrictToCurrency(req.acceptedPaymentMethods(), currency));
        entity.setPromoCode(normalizePromoCode(req.promoCode()));
        entity.setStatus(isDraft ? PackageRequestStatus.DRAFT : PackageRequestStatus.OPEN);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // Le disclaimer douanier est accepté à la publication. Tant que la demande
        // est un brouillon, l'expéditeur n'a rien publié — donc rien signé.
        if (!isDraft) {
            entity.setDisclaimerSignedAt(now);
        }
        // Signature douane : au-delà de 500 € avec la case cochée seulement (brouillon compris, elle vaudra à
        // la publication) ; à 500 € et moins la case est ignorée. Sans valeur, les quatre champs restent nuls.
        PackageRequestParcelValue.apply(entity, parcelValue, req.customsRiskAcknowledged(), now);

        PackageRequestEntity saved = repository.save(entity);
        photoService.replacePhotos(saved.getId(), senderId, req.photoKeys());

        if (isDraft) {
            auditService.log("PACKAGE_REQUEST", saved.getId(), "DRAFT_CREATED", senderId,
                declarationAuditPayload(saved));
        } else {
            eventPublisher.publishEvent(new PackageRequestCreatedEvent(
                saved.getId(), senderId, saved.getDepartureCity(),
                saved.getArrivalCity(), saved.getDesiredDate()
            ));
            publishDescription(saved, senderId);
            auditService.log("PACKAGE_REQUEST", saved.getId(), "CREATED", senderId,
                declarationAuditPayload(saved));
        }

        return saved;
    }

    /**
     * Plafonne les brouillons d'un expéditeur au même quota que les trajets
     * (yadony.limits.drafts) : un utilisateur a un quota de brouillons, pas un
     * quota par type d'objet. Appelé aussi à la dépublication, sans quoi
     * dépublier deviendrait un moyen de contourner le plafond.
     */
    private void assertDraftQuotaAvailable(UUID senderId, UserEntity sender) {
        YadonyConfigProperties.Limits limits = yadonyConfig.limits() != null
            ? yadonyConfig.limits()
            : new YadonyConfigProperties.Limits(null, null);
        int maxDrafts = platformSettings.hasProQuotas(sender.isProAccount())
            ? limits.maxDraftsPro() : limits.maxDrafts();
        long draftCount = repository.countBySenderIdAndStatus(senderId, PackageRequestStatus.DRAFT)
            + announcementRepository.countByTravelerIdAndStatus(senderId, AnnouncementStatus.DRAFT);
        if (draftCount >= maxDrafts) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "draft-limit-reached");
        }
    }

    // ─── update ──────────────────────────────────────────────────────────────────

    /**
     * Modifie une demande tant qu'aucun accord n'a été conclu avec un voyageur
     * (statut {@code DRAFT}, {@code OPEN} ou {@code NEGOTIATING}). Une fois {@code ACCEPTED} ou
     * terminée, ou dès qu'un fil attend son trajet ou son règlement → 409 {@code request/not-editable}.
     *
     * <p>Les termes de la demande changent : toute offre en cours ({@code OPEN})
     * est automatiquement rejetée ({@code AUTO_REJECTED}) — les voyageurs devront
     * re-proposer sur les nouveaux termes — et la demande repasse {@code OPEN}.
     * Mêmes validations métier que la création (corridor, date, budget si ferme).
     */
    @Transactional
    public PackageRequestResponse update(UUID callerUid, UUID requestId, PackageRequestCreateRequest req) {
        // Verrou de la demande, le même que l'accord de prix et le paiement : la modification et l'accord se sérialisent.
        PackageRequestEntity entity = repository.findByIdForUpdate(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (!entity.getSenderId().equals(callerUid)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/forbidden");
        }
        if (entity.getStatus() != PackageRequestStatus.DRAFT
            && entity.getStatus() != PackageRequestStatus.OPEN
            && entity.getStatus() != PackageRequestStatus.NEGOTIATING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-editable");
        }
        // Prix déjà accepté par un voyageur (trajet, paiement, dépôt ou commission en attente) : il vaut pour les termes
        // qu'il a vus. La demande reste NEGOTIATING jusqu'au paiement, son statut seul ne suffit donc pas : l'expéditeur
        // pouvait alourdir le colis au prix convenu. Il annule d'abord l'accord s'il veut changer la demande.
        if (threadRepository.findByPackageRequestId(requestId).stream().anyMatch(t ->
                t.getStatus() != NegotiationThreadStatus.OPEN && t.getStatus().isActive())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-editable");
        }
        rejectMobileMoneyMethods(req.acceptedPaymentMethods());
        // Le mode ne change que si le champ est présent : une app qui ne l'envoie pas ne doit pas
        // écraser le choix de l'expéditeur. Le garde n'est rejoué que sur un vrai changement, pour
        // qu'une demande bateau déjà enregistrée reste modifiable quand l'interrupteur est éteint.
        boolean modeProvided = req.transportMode() != null;
        com.yadony.api.matching.TransportMode newMode = modeProvided
            ? resolveRequestedMode(req.transportMode()) : entity.getTransportMode();
        if (modeProvided && newMode != entity.getTransportMode()) {
            transportModeGuard.assertRequestModeAllowed(newMode);
        }
        // Le plafond se lit sur le mode APRÈS modification : une demande route de 60 kg passée en
        // avion est refusée, une demande route modifiée sans mode garde ses tonnes.
        com.yadony.api.matching.WeightLimits.assertRequestWeight(req.weightKg(), newMode);
        // Dimensions absentes = conservées (ancienne app) ; en bateau, un brouillon peut rester sans.
        com.yadony.api.matching.ParcelFitRules.RequestDimensions dimensions =
            com.yadony.api.matching.ParcelFitRules.resolveRequestDimensions(
                req.lengthCm(), req.widthCm(), req.heightCm(),
                new com.yadony.api.matching.ParcelFitRules.RequestDimensions(entity.getLengthCm(),
                    entity.getWidthCm(), entity.getHeightCm(), entity.getVolumeM3()),
                newMode, entity.getStatus() != PackageRequestStatus.DRAFT);
        if (req.departureCity().equalsIgnoreCase(req.arrivalCity())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/invalid-corridor");
        }
        // Date facultative (V328) : sans date, rien à borner.
        if (req.desiredDate() != null && req.desiredDate().isAfter(LocalDate.now().plusDays(90))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/date-too-far");
        }
        // Même règle qu'à la création : un brouillon n'exige pas de budget décidé.
        if (entity.getStatus() != PackageRequestStatus.DRAFT) {
            requireTargetPrice(req.totalBudgetEur());
        }
        // Une demande garde sa devise d'origine : le plafond du nouveau budget se lit dessus.
        assertBudgetWithinBounds(req.totalBudgetEur(), entity.getCurrency(), newMode);
        // Valeur du colis : absente = valeur et signature enregistrées conservées (ancienne app, comme la taille
        // et les dimensions). Fournie, mêmes règles qu'à la création sur l'état obtenu : une demande publiée
        // au-delà de 500 € exige la case (422 avant toute écriture, offres en cours comprises), un brouillon non.
        boolean parcelValueProvided = req.parcelValue() != null;
        CustomsValuePolicy.Assessment parcelValue = assessParcelValue(req, entity.getCurrency());
        if (parcelValueProvided && entity.getStatus() != PackageRequestStatus.DRAFT) {
            customsValuePolicy.requireAcknowledgement(parcelValue, req.customsRiskAcknowledged());
        }

        // Grille figée à la création de la demande (jamais la grille courante) : le prix vu par
        // les voyageurs et hérité par les fils reste calculé sur elle.
        BigDecimal netTarget = netTargetFor(req.totalBudgetEur(), entity.getCurrency(),
            entity.getCommissionGridId() != null ? commissionGridService.require(entity.getCommissionGridId()) : null);

        // Les termes changent → rejeter les offres en cours ; la demande repasse OPEN.
        threadRepository.findByPackageRequestId(requestId).forEach(t -> {
            if (t.getStatus() == NegotiationThreadStatus.OPEN) {
                t.setStatus(NegotiationThreadStatus.AUTO_REJECTED);
                threadRepository.save(t);
            }
        });

        applyCountries(entity, req);
        entity.setDepartureCity(req.departureCity());
        entity.setArrivalCity(req.arrivalCity());
        entity.setDesiredDate(req.desiredDate());
        entity.setDateToleranceDays(resolveDateTolerance(req.desiredDate(), req.dateToleranceDays()));
        entity.setWeightKg(req.weightKg());
        entity.setParcelSize(ParcelSize.fromWeightKg(req.weightKg()));
        entity.setTransportMode(newMode);
        // Taille absente = conservée, « NONE » = effacée ; ramenée à null si le nouveau mode l'interdit.
        entity.setItemSize(com.yadony.api.matching.ParcelFitRules.resolveRequestItemSizeOnUpdate(
            req.itemSize(), entity.getItemSize(), newMode));
        entity.setLengthCm(dimensions.lengthCm());
        entity.setWidthCm(dimensions.widthCm());
        entity.setHeightCm(dimensions.heightCm());
        entity.setVolumeM3(dimensions.volumeM3());
        // Normalisé à l'écriture (C2) — cf. ContentCategoryNormalizer javadoc.
        entity.setContentCategory(ContentCategoryNormalizer.normalizeJoined(req.contentCategory()));
        entity.setDescription(req.description());
        entity.setTargetPriceEur(netTarget);
        entity.setPhotoUrl(sanitizeLegacyPhotoUrl(req.photoUrl()));
        entity.setPickupNeighborhood(req.pickupNeighborhood());
        entity.setDeliveryNeighborhood(req.deliveryNeighborhood());
        entity.setNegotiable(req.negotiable());
        entity.setAcceptedPaymentMethods(com.yadony.api.payments.currency.AnnouncementPaymentRails
                .restrictToCurrency(req.acceptedPaymentMethods(), entity.getCurrency()));
        entity.setPromoCode(normalizePromoCode(req.promoCode()));
        if (parcelValueProvided) {
            // Nouvelle signature au-delà de 500 € avec la case cochée ; à 500 € et moins (ou brouillon sans case)
            // la signature précédente est effacée : elle valait pour une autre déclaration.
            PackageRequestParcelValue.apply(entity, parcelValue, req.customsRiskAcknowledged(),
                LocalDateTime.now(ZoneOffset.UTC));
        }
        // Repasser en OPEN sert à sortir d'une négociation dont les termes ont
        // changé. Un brouillon n'a pas de négociation et ne doit pas être publié
        // par une simple édition.
        if (entity.getStatus() != PackageRequestStatus.DRAFT) {
            entity.setStatus(PackageRequestStatus.OPEN);
        }

        PackageRequestEntity saved = repository.save(entity);
        // photoKeys == null → on conserve les photos existantes (édition sans toucher aux photos).
        // photoKeys fourni (même vide) → remplace l'ensemble.
        if (req.photoKeys() != null) {
            photoService.replacePhotos(saved.getId(), callerUid, req.photoKeys());
        }

        auditService.log("PACKAGE_REQUEST", saved.getId(), "UPDATED", callerUid,
            declarationAuditPayload(saved));
        if (saved.getStatus() != PackageRequestStatus.DRAFT) {
            publishDescription(saved, callerUid);
        }

        return toResponse(saved, callerUid);
    }

    /**
     * Description visible des voyageurs : détection automatique d'envoi d'argent par
     * {@code signalements/}, après le commit. Jamais pour un brouillon, invisible des tiers.
     */
    private void publishDescription(PackageRequestEntity saved, UUID senderId) {
        eventPublisher.publishEvent(new com.yadony.api.requests.event.PackageRequestDescriptionSubmittedEvent(
            saved.getId(), senderId, saved.getDescription()));
    }

    /**
     * Charge d'audit d'une demande créée, modifiée ou publiée : corridor, valeur du colis ({@code "<montant>
     * <devise>"}, ou {@code "null"}) et heure de la signature douane ({@code "null"} sans signature). Une édition
     * peut effacer la signature de la demande ; la ligne d'audit, immuable, garde ce qui avait été signé.
     */
    private static Map<String, Object> declarationAuditPayload(PackageRequestEntity saved) {
        return Map.of(
            "corridor", saved.getDepartureCity() + "->" + saved.getArrivalCity(),
            "parcelValue", saved.getParcelValueAmount() != null
                ? saved.getParcelValueAmount().toPlainString() + " " + saved.getParcelValueCurrency()
                : "null",
            "customsRiskAcknowledgedAt", String.valueOf(saved.getCustomsRiskAcknowledgedAt()));
    }

    // ─── publish ─────────────────────────────────────────────────────────────────

    /**
     * Publie un brouillon (DRAFT → OPEN).
     *
     * <p>Toutes les validations de publication sont rejouées et non supposées
     * acquises à la création : les données ont pu être modifiées depuis, et une
     * date sort naturellement de la fenêtre autorisée avec le temps.
     */
    @Transactional
    public PackageRequestResponse publish(UUID callerUid, UUID requestId) {
        PackageRequestEntity entity = repository.findByIdForUpdate(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        // 404 et non 403 : un brouillon est invisible des tiers, répondre « interdit »
        // révélerait son existence.
        if (!entity.getSenderId().equals(callerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found");
        }
        if (entity.getStatus() != PackageRequestStatus.DRAFT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-draft");
        }

        UserEntity sender = userRepository.findById(callerUid)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        assertPublishingNotSuspended(sender);
        if (sender.getKycStatus() != KycStatus.VERIFIED) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "kyc/not-verified");
        }
        if (entity.getDepartureCity().equalsIgnoreCase(entity.getArrivalCity())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/invalid-corridor");
        }
        // Brouillon sans date = « Date flexible » : publiable tel quel.
        if (entity.getDesiredDate() != null && entity.getDesiredDate().isBefore(LocalDate.now())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/desired-date-in-past");
        }
        if (entity.getDesiredDate() != null && entity.getDesiredDate().isAfter(LocalDate.now().plusDays(90))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/date-too-far");
        }
        // Un brouillon bateau ou route créé interrupteur allumé ne sort pas une fois l'interrupteur éteint.
        transportModeGuard.assertRequestModeAllowed(entity.getTransportMode());
        // Règle de poids rejouée : le brouillon a pu être enregistré avant une règle plus stricte.
        com.yadony.api.matching.WeightLimits.assertRequestWeight(entity.getWeightKg(), entity.getTransportMode());
        // Un brouillon bateau peut avoir été enregistré sans dimensions : la publication les exige.
        com.yadony.api.matching.ParcelFitRules.assertBoatDimensionsPresent(
            entity.getTransportMode(), entity.getVolumeM3());
        requireTargetPrice(entity.getTargetPriceEur());
        // Valeur du colis au-delà de 500 € : la signature enregistrée (case cochée à la création du brouillon ou à
        // son édition) vaut accord, sinon 422 customs-risk-not-acknowledged. Verdict relu tel qu'enregistré,
        // jamais reconverti au taux du jour : il ne bouge pas si le taux change. Sans valeur (ancienne app), rien.
        customsValuePolicy.requireAcknowledgement(PackageRequestParcelValue.stored(entity),
            entity.getCustomsRiskAcknowledgedAt() != null);
        long openCount = repository.countBySenderIdAndStatusIn(callerUid,
            List.of(PackageRequestStatus.OPEN, PackageRequestStatus.NEGOTIATING));
        if (openCount >= config.maxOpenRequestsPerSender()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/max-open-reached");
        }

        entity.setStatus(PackageRequestStatus.OPEN);
        entity.setDisclaimerSignedAt(LocalDateTime.now(ZoneOffset.UTC));
        PackageRequestEntity saved = repository.save(entity);

        eventPublisher.publishEvent(new PackageRequestCreatedEvent(
            saved.getId(), callerUid, saved.getDepartureCity(),
            saved.getArrivalCity(), saved.getDesiredDate()
        ));
        publishDescription(saved, callerUid);
        auditService.log("PACKAGE_REQUEST", saved.getId(), "PUBLISHED", callerUid,
            declarationAuditPayload(saved));

        return toResponse(saved, callerUid);
    }

    // ─── unpublish ───────────────────────────────────────────────────────────────

    /**
     * Retire une demande de la circulation sans l'annuler (OPEN → DRAFT).
     *
     * <p>Annuler est terminal ; dépublier ne l'est pas. L'opération n'est ouverte
     * que tant qu'aucun voyageur ne s'est engagé : au-delà, des tiers ont agi sur
     * la foi de la publication et le retrait unilatéral ne leur est pas opposable.
     */
    @Transactional
    public PackageRequestResponse unpublish(UUID callerUid, UUID requestId) {
        PackageRequestEntity entity = repository.findByIdForUpdate(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        // La demande est publique ici : 403 ne révèle rien qu'on ne sache déjà.
        if (!entity.getSenderId().equals(callerUid)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/forbidden");
        }
        if (entity.getStatus() != PackageRequestStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-unpublishable");
        }
        // Test distinct du précédent : un thread peut exister alors que la demande
        // est encore OPEN (offre reçue mais pas encore ouverte en négociation).
        if (!threadRepository.findByPackageRequestId(requestId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/has-offers");
        }

        UserEntity sender = userRepository.findById(callerUid)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        assertDraftQuotaAvailable(callerUid, sender);

        entity.setStatus(PackageRequestStatus.DRAFT);
        PackageRequestEntity saved = repository.save(entity);

        auditService.log("PACKAGE_REQUEST", saved.getId(), "UNPUBLISHED", callerUid,
            Map.of("corridor", saved.getDepartureCity() + "->" + saved.getArrivalCity()));

        return toResponse(saved, callerUid);
    }

    // ─── getById ─────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PackageRequestResponse getById(UUID callerUid, UUID requestId) {
        PackageRequestEntity entity = repository.findById(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        // Masquage mutuel : si l'expéditeur et l'appelant se sont bloqués, la demande
        // n'existe pas pour lui. Le contrôle passe avant tout autre verdict d'accès pour
        // que la réponse reste un 404 silencieux, jamais un 403 qui trahirait le blocage.
        // Un appelant anonyme (invité, callerUid nul) n'a pas d'identité à confronter :
        // BlockVisibility ne masque rien pour lui.
        blockVisibility.assertVisible(callerUid, entity.getSenderId());

        boolean isOwner = entity.getSenderId().equals(callerUid);
        // Retirée par la modération : n'existe plus que pour son expéditeur. Pas même pour
        // un voyageur dont la négociation vient d'être close par le retrait, et un 404
        // plutôt qu'un 403 : le contenu retiré (objet interdit, fraude) ne se consulte plus.
        if (entity.getStatus() == PackageRequestStatus.REMOVED_BY_ADMIN && !isOwner) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found");
        }
        boolean isThreadParticipant = threadRepository
            .existsByPackageRequestIdAndTravelerId(requestId, callerUid);
        // Les demandes publiquement listées en recherche (OPEN / NEGOTIATING)
        // sont consultables par n'importe quel voyageur : il doit pouvoir voir
        // le détail pour décider de faire une offre. Le DTO ne contient aucune
        // PII (aucune info destinataire) et les threads/messages restent privés
        // (endpoint dédié). Dès que la demande est ACCEPTED/terminée, l'accès
        // est de nouveau restreint au propriétaire et aux participants d'un thread.
        boolean isPubliclyListed = entity.isPubliclyListable();

        if (!isOwner && !isThreadParticipant && !isPubliclyListed) {
            // Un brouillon n'a jamais été rendu public : répondre « interdit »
            // apprendrait à un tiers qu'une demande existe derrière cet id. Les
            // autres statuts non listés ont, eux, déjà été publics.
            HttpStatus status = entity.getStatus() == PackageRequestStatus.DRAFT
                ? HttpStatus.NOT_FOUND
                : HttpStatus.FORBIDDEN;
            String reason = entity.getStatus() == PackageRequestStatus.DRAFT
                ? "request/not-found"
                : "request/forbidden";
            throw new ResponseStatusException(status, reason);
        }
        // Voyageur (non-owner) : expose son thread ACTIF pour que l'app bascule le CTA
        // (« Proposer mon trajet » → « Voir ma négociation » / proposition de trajet).
        var viewerThread = isOwner
            ? java.util.Optional.<com.yadony.api.requests.entity.NegotiationThreadEntity>empty()
            : threadRepository.findActiveByPackageRequestIdAndTravelerId(requestId, callerUid);
        PackageRequestResponse response = toResponse(entity,
            viewerThread.map(com.yadony.api.requests.entity.NegotiationThreadEntity::getId).orElse(null),
            viewerThread.map(t -> t.getStatus().name()).orElse(null),
            resolveViewerCapabilities(callerUid),
            isOwner);
        // Pays des deux villes : l'app s'en sert pour proposer un trajet proche (CorridorProximity). Réglage
        // éteint : absents, elle ne propose alors que les trajets aux deux villes identiques.
        if (platformSettings.nearbyPackageMatchEnabled()) {
            var route = com.yadony.api.matching.CorridorProximity.Route.of(entity,
                announcementRepository::findCountryCodeByCityName);
            response = response.withCountryCodes(route.departureCountry(), route.arrivalCountry());
        }
        // Même repère de lecture que le fil : budget converti « environ » dans la
        // devise du lecteur quand elle diffère de celle de la demande.
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(callerUid);
        java.math.BigDecimal displayed = response.grossPriceEur() != null
                ? response.grossPriceEur() : response.targetPriceEur();
        if (displayed != null
                && response.currency() != null
                && !response.currency().equalsIgnoreCase(viewerCurrency)) {
            response = response.withConvertedPrice(
                exchangeRateService.convert(displayed, response.currency(), viewerCurrency),
                viewerCurrency);
        }
        return response;
    }

    // ─── findMine ─────────────────────────────────────────────────────────────────

    // Lecture seule : la réconciliation NEGOTIATING → OPEN (plus de thread actif)
    // est déjà assurée par NegotiationExpiryRunner (scheduler idempotent) et par
    // reopenRequestWhenNoActiveNegotiation() aux points de transition (reject,
    // cancelNegotiation). Un GET ne doit pas écrire — ça évitait un N+1 + save
    // conditionnel à chaque ouverture de "Mes demandes".
    public Page<PackageRequestResponse> findMine(UUID senderId, Pageable pageable) {
        return repository.findBySenderIdOrderByCreatedAtDesc(senderId, pageable)
            .map(this::toResponse);
    }

    // ─── cancel ──────────────────────────────────────────────────────────────────

    /**
     * L'expéditeur annule sa demande. Tous les fils encore actifs meurent avec
     * elle, quel que soit leur stade.
     *
     * <p>Le verrou pessimiste n'est pas décoratif : sans lui, un règlement de
     * commission concurrent (qui verrouille la demande puis vérifie qu'elle est
     * toujours disponible) pourrait débiter le voyageur et sceller l'accord
     * pendant que cette transaction annule et soft-delete la même demande. Avec
     * le verrou les deux se sérialisent : soit le règlement voit CANCELLED et
     * refuse avant tout appel Stripe, soit l'annulation voit ACCEPTED et rend
     * 409.
     *
     * <p>La demande est soft-deletée, donc introuvable ensuite ({@code
     * @SQLRestriction("deleted_at IS NULL")}). Tout ce qui reste attaché à un fil
     * doit donc être soldé ICI, pendant qu'on tient encore la demande : ne
     * traiter que les fils {@code OPEN}, comme avant, laissait un voyageur en
     * AWAITING_COMMISSION débité pour une demande évaporée, son trajet dédié
     * bloqué en « Mes trajets », et aucune notification pour l'en informer.
     */
    @Transactional
    public void cancel(UUID callerUid, UUID requestId) {
        PackageRequestEntity entity = repository.findByIdForUpdate(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (!entity.getSenderId().equals(callerUid)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/forbidden");
        }
        if (entity.getStatus() == PackageRequestStatus.ACCEPTED ||
            entity.getStatus() == PackageRequestStatus.COMPLETED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/already-accepted");
        }

        entity.setStatus(PackageRequestStatus.CANCELLED);
        entity.softDelete();
        repository.save(entity);

        String senderName = userRepository.findById(callerUid)
            .map(UserEntity::publicDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);

        terminateActiveNegotiations(requestId, callerUid, senderName,
            NegotiationThreadStatus.AUTO_REJECTED, "request-cancelled");

        auditService.log("PACKAGE_REQUEST", requestId, "CANCELLED", callerUid,
            Map.of("status", "CANCELLED"));
    }

    /**
     * Ferme tous les fils encore actifs d'une demande qui disparaît du marché : annulation
     * par l'expéditeur ({@link #cancel}, fils {@code AUTO_REJECTED}) ou retrait par la
     * modération ({@code PackageRequestModerationService#removeByAdmin}, fils
     * {@code CANCELLED}). Un seul chemin pour les deux, pour que chaque fil mort solde ce
     * qui lui reste : trajet dédié orphelin soft-deleté, trace d'audit, et
     * {@link NegotiationCancelledEvent} qui prévient le voyageur et déclenche les effets
     * financiers (hold carte annulé, commission remboursée).
     *
     * <p>À appeler dans la transaction qui tient déjà la demande sous verrou pessimiste.
     *
     * @return le nombre de fils fermés
     */
    public int terminateActiveNegotiations(UUID requestId, UUID actorId, String actorName,
                                           NegotiationThreadStatus finalStatus, String reason) {
        List<NegotiationThreadEntity> active = threadRepository.findByPackageRequestId(requestId).stream()
            .filter(t -> t.getStatus().isActive())
            .toList();
        for (NegotiationThreadEntity t : active) {
            NegotiationThreadStatus previous = t.getStatus();
            t.setStatus(finalStatus);
            t.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
            threadRepository.save(t);
            softDeleteOrphanedDedicatedTrip(t, actorId);
            // Chaque fil tué laisse sa propre trace, comme sur tous les
            // autres chemins de mort d'un fil : c'est précisément ici qu'on
            // en aura besoin, la demande étant soft-deletée donc introuvable.
            auditService.log("NEGOTIATION_THREAD", t.getId(), finalStatus.name(), actorId,
                Map.of("reason", reason, "previousStatus", previous.name()));

            // Le statut d'avant l'annulation part dans l'événement — seul ce
            // point du code le connaît. Les effets financiers (hold Stripe à
            // annuler, commission à rembourser) en sont dérivés par le record
            // et exécutés par des écouteurs AFTER_COMMIT : un rollback ne
            // déclenche rien, donc aucune fuite d'argent sur une annulation
            // qui n'a pas eu lieu.
            eventPublisher.publishEvent(new NegotiationCancelledEvent(
                t.getId(), requestId, actorId, t.getTravelerId(), actorName, previous));
        }
        return active.size();
    }

    /**
     * Soft-delete du trajet DÉDIÉ devenu orphelin — créé exclusivement pour
     * cette demande, sa capacité disponible reste à 0 tant que le surplus n'est
     * pas ouvert après paiement : une fois orphelin, plus personne ne peut le
     * réserver et il resterait {@code ACTIVE} pour toujours dans « Mes trajets »
     * du voyageur, capacité réservée bloquée.
     *
     * <p>Compare l'identifiant porté par le fil, jamais l'entité demande : elle
     * vient d'être soft-deletée par l'appelant, donc déjà introuvable.
     *
     * <p>Miroir de {@code NegotiationService#softDeleteOrphanedDedicatedTrip},
     * {@code NegotiationExpiryRunner#softDeleteOrphanedDedicatedTrip} et
     * {@code CommissionWindowExpiryRunner#softDeleteOrphanedDedicatedTrip} —
     * quatrième copie assumée : leur extraction en collaborateur commun casserait
     * les assertions de tests de chantiers antérieurs, dette actée dans le ledger.
     * Toute correction de cette règle doit être répercutée aux quatre endroits.
     */
    private void softDeleteOrphanedDedicatedTrip(NegotiationThreadEntity thread, UUID callerUid) {
        UUID announcementId = thread.getTravelerAnnouncementId();
        if (announcementId == null) {
            return;
        }
        announcementRepository.findById(announcementId).ifPresent(ann -> {
            if (thread.getPackageRequestId().equals(ann.getLinkedPackageRequestId())) {
                ann.softDelete();
                announcementRepository.save(ann);
                auditService.log("ANNOUNCEMENT", ann.getId(),
                    "DEDICATED_TRIP_ORPHANED_ON_REQUEST_CANCEL", callerUid,
                    Map.of("threadId", thread.getId().toString()));
            }
        });
    }

    // ─── completeDetails ─────────────────────────────────────────────────────────

    @Transactional
    public PackageRequestResponse completeDetails(UUID callerUid, UUID requestId,
                                                   PackageRequestCompleteDetailsRequest req,
                                                   String clientIp) {
        PackageRequestEntity entity = repository.findById(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (!entity.getSenderId().equals(callerUid)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/forbidden");
        }
        // Les détails peuvent être renseignés dès qu'un trajet est lié (thread
        // AWAITING_PAYMENT — juste avant le paiement, conformément au flux de
        // négociation) OU après acceptation complète (flux post-paiement « Mes envois »).
        boolean readyForDetails = entity.getStatus() == PackageRequestStatus.ACCEPTED
            || threadRepository.findByPackageRequestId(requestId).stream()
                .anyMatch(t -> t.getStatus()
                    == com.yadony.api.requests.entity.NegotiationThreadStatus.AWAITING_PAYMENT);
        if (!readyForDetails) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-yet-accepted");
        }

        entity.setRecipientName(req.recipientName());
        entity.setRecipientPhone(req.recipientPhone());
        entity.setRecipientCity(req.recipientCity());
        // The disclaimer is normally signed at creation; set it defensively here
        // for legacy requests created before this behaviour existed.
        if (entity.getDisclaimerSignedAt() == null) {
            entity.setDisclaimerSignedAt(LocalDateTime.now(ZoneOffset.UTC));
            entity.setDisclaimerSignedIp(clientIp);
        }

        PackageRequestEntity saved = repository.save(entity);

        Map<String, Object> auditPayload = new java.util.HashMap<>();
        auditPayload.put("recipient", req.recipientName());
        if (req.recipientCity() != null) {
            auditPayload.put("city", req.recipientCity());
        }
        auditService.log("PACKAGE_REQUEST", requestId, "DETAILS_COMPLETED", callerUid, auditPayload);

        // Propagate to the marketplace-issued bid (if any) via the matching/
        // listener so "Mes envois" stays in sync with the package_request data.
        threadRepository.findByPackageRequestId(requestId).stream()
            .filter(t -> t.getStatus() == com.yadony.api.requests.entity.NegotiationThreadStatus.ACCEPTED
                      || t.getStatus() == com.yadony.api.requests.entity.NegotiationThreadStatus.AWAITING_PAYMENT)
            .findFirst()
            .ifPresent(thread -> eventPublisher.publishEvent(
                new com.yadony.api.requests.event.PackageRequestDetailsCompletedEvent(
                    requestId,
                    thread.getId(),
                    callerUid,
                    req.recipientName(),
                    req.recipientPhone(),
                    saved.getDisclaimerSignedAt(),
                    saved.getDisclaimerSignedIp()
                )));

        return toResponse(saved, callerUid);
    }

    // ─── search ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Page<PackageRequestSearchResponse> search(Specification<PackageRequestEntity> spec,
                                                      Pageable pageable,
                                                      UUID callerId) {
        Set<UUID> favIds = loadFavIds(callerId);
        ViewerPaymentCapabilities viewer = resolveViewerCapabilities(callerId);
        Page<PackageRequestEntity> page = repository.findAll(visibleTo(spec, callerId), pageable);
        BatchMaps batch = buildBatchMaps(page.getContent());
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(callerId);
        // Audience : seulement les demandes de l'appelant, les autres restent à null.
        Map<UUID, Long> ownViews = insightService.ownerViewCounts(callerId, page.getContent());
        Map<UUID, PackageRequestSearchResponse.MyNegotiation> mine = myNegotiations(callerId, page.getContent());
        return page.map(e -> withViewerConversion(packageRequestSearchMapper.toSearchResponse(
                e, favIds.contains(e.getId()), viewer, batch.userMap, batch.cityMap, batch.photoMap),
                viewerCurrency).withUniqueViewerCount(ownViews.get(e.getId()))
                .withMyNegotiation(mine.get(e.getId())));
    }

    /**
     * Ajoute le masquage mutuel à une recherche : les demandes d'un expéditeur en relation
     * de blocage avec l'appelant disparaissent des résultats, dans les deux sens.
     *
     * <p>Le filtre est ajouté à la {@code Specification} et non appliqué après coup sur la
     * page : filtrer en mémoire laisserait la pagination SQL compter les demandes masquées,
     * et une page de vingt résultats en rendrait dix-sept.
     *
     * <p>Appelant anonyme : rien à masquer, la spécification d'origine est renvoyée telle
     * quelle pour ne pas payer les sous-requêtes inutilement.
     */
    private Specification<PackageRequestEntity> visibleTo(Specification<PackageRequestEntity> spec, UUID callerId) {
        if (callerId == null) {
            return spec;
        }
        return Specification.where(spec).and(PackageRequestSpecifications.notBlockedBy(callerId));
    }

    /**
     * Recherche restreinte aux demandes compatibles avec les trajets actifs du
     * voyageur, triée par score de compatibilité décroissant.
     *
     * <p>La règle de match vit dans {@link MatchingService} et n'est pas exprimable
     * en SQL sans la dupliquer : on récupère donc l'ensemble des ids compatibles,
     * on applique la recherche filtrée dessus, puis on trie et pagine en mémoire.
     * L'ensemble est borné par le nombre de matchs du voyageur, du même ordre de
     * grandeur que ce que renvoie déjà {@code GET /travelers/me/matching-requests}
     * sans pagination.
     *
     * <p>Injection {@code requests → matching} assumée : lecture synchrone
     * unidirectionnelle nécessaire à la construction de la réponse, sans cycle.
     * Un Spring Event ne conviendrait pas, le résultat étant attendu par l'appelant.
     *
     * <p><b>Ordre des opérations :</b> on trie et on découpe les <em>entités</em>,
     * puis on ne mappe que la page. {@link #buildBatchMaps} déclenche une URL S3
     * présignée par photo et par avatar : le faire sur l'ensemble filtré signerait
     * des milliers d'URLs pour en renvoyer vingt. {@code totalElements} reste le
     * total filtré, pas la taille de la page.
     */
    @Transactional(readOnly = true)
    public Page<PackageRequestSearchResponse> searchMatchingMyTrips(Specification<PackageRequestEntity> spec,
                                                                     Pageable pageable,
                                                                     UUID callerId) {
        Map<UUID, MatchingService.MatchInfo> matches = matchingService.findBestMatchByRequestId(callerId);
        if (matches.isEmpty()) {
            return new org.springframework.data.domain.PageImpl<>(List.of(), pageable, 0);
        }

        Specification<PackageRequestEntity> restricted = Specification.where(visibleTo(spec, callerId))
                .and(PackageRequestSpecifications.idIn(matches.keySet()));

        List<PackageRequestEntity> sorted = repository.findAll(restricted).stream()
                .sorted(matchOrder(matches))
                .toList();

        // Arithmétique en long : `size` est un int fourni par le client, from + size
        // déborderait en négatif sur une taille de page extrême (subList → 500).
        long fromLong = Math.min(pageable.getOffset(), sorted.size());
        long toLong = Math.min(fromLong + pageable.getPageSize(), sorted.size());
        List<PackageRequestEntity> pageEntities = sorted.subList((int) fromLong, (int) toLong);

        Set<UUID> favIds = loadFavIds(callerId);
        ViewerPaymentCapabilities viewer = resolveViewerCapabilities(callerId);
        BatchMaps batch = buildBatchMaps(pageEntities);
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(callerId);
        Map<UUID, Long> ownViews = insightService.ownerViewCounts(callerId, pageEntities);
        Map<UUID, PackageRequestSearchResponse.MyNegotiation> mine = myNegotiations(callerId, pageEntities);
        List<PackageRequestSearchResponse> content = pageEntities.stream()
                .map(e -> packageRequestSearchMapper.toSearchResponse(
                        e, favIds.contains(e.getId()), viewer, batch.userMap, batch.cityMap, batch.photoMap))
                .map(r -> r.withMatch(matches.get(r.id())))
                .map(r -> withViewerConversion(r, viewerCurrency))
                .map(r -> r.withUniqueViewerCount(ownViews.get(r.id())))
                .map(r -> r.withMyNegotiation(mine.get(r.id())))
                .toList();

        return new org.springframework.data.domain.PageImpl<>(content, pageable, sorted.size());
    }

    /**
     * Ordre total strict de la recherche « mes trajets » : score décroissant, puis
     * demande la plus récente, puis identifiant.
     *
     * <p>Le départage n'est pas cosmétique : dans ce chemin {@code dateScore} vaut
     * toujours 25 et {@code budgetScore} ne prend que 3 valeurs, les ex æquo sont la
     * règle. Sans ordre total, {@code findAll} sans {@code ORDER BY} laisse Postgres
     * choisir l'ordre des ex æquo, et une demande peut apparaître sur deux pages ou
     * sur aucune.
     */
    private static java.util.Comparator<PackageRequestEntity> matchOrder(
            Map<UUID, MatchingService.MatchInfo> matches) {
        return java.util.Comparator
                .comparingInt((PackageRequestEntity e) -> matches.get(e.getId()).matchScore())
                .reversed()
                .thenComparing(PackageRequestEntity::getCreatedAt,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                .thenComparing(PackageRequestEntity::getId);
    }

    /**
     * Near-me variant: same filtering as {@link #search}, plus a geographic
     * post-filter applied in memory using the Haversine formula on the city
     * coordinates resolved via {@link com.yadony.api.city.CityRepository}.
     *
     * <p>Results within {@code radiusKm} of ({@code lat}, {@code lng}) are
     * returned, sorted by ascending distance. Requests whose departure city is
     * unknown to the city table are excluded from the geo set.
     *
     * <p>MVP trade-off: the SQL pagination still applies before the geo filter,
     * so a page may contain fewer items than {@code pageable.size}. Acceptable
     * because the dataset is small (<50k active requests). A future optimization
     * would JOIN the city table inside the JPA specification.
     */
    @Transactional(readOnly = true)
    public Page<PackageRequestSearchResponse> searchNearMe(Specification<PackageRequestEntity> spec,
                                                            Pageable pageable,
                                                            java.math.BigDecimal lat,
                                                            java.math.BigDecimal lng,
                                                            double radiusKm,
                                                            UUID callerId) {
        Set<UUID> favIds = loadFavIds(callerId);
        ViewerPaymentCapabilities viewer = resolveViewerCapabilities(callerId);
        Page<PackageRequestEntity> rawPage = repository.findAll(visibleTo(spec, callerId), pageable);
        BatchMaps batch = buildBatchMaps(rawPage.getContent());
        String viewerCurrency = activeCurrencyResolver.resolveDisplay(callerId);
        Map<UUID, Long> ownViews = insightService.ownerViewCounts(callerId, rawPage.getContent());
        Map<UUID, PackageRequestSearchResponse.MyNegotiation> mine = myNegotiations(callerId, rawPage.getContent());
        Page<PackageRequestSearchResponse> mapped = rawPage.map(e -> withViewerConversion(
                packageRequestSearchMapper.toSearchResponse(
                        e, favIds.contains(e.getId()), viewer, batch.userMap, batch.cityMap, batch.photoMap),
                viewerCurrency).withUniqueViewerCount(ownViews.get(e.getId()))
                .withMyNegotiation(mine.get(e.getId())));
        double latD = lat.doubleValue();
        double lngD = lng.doubleValue();
        List<PackageRequestSearchResponse> filtered = mapped.getContent().stream()
            .filter(r -> r.departureLat() != null && r.departureLng() != null)
            .map(r -> Map.entry(r, haversineKm(latD, lngD, r.departureLat().doubleValue(), r.departureLng().doubleValue())))
            .filter(e -> e.getValue() <= radiusKm)
            .sorted(java.util.Comparator.comparingDouble(Map.Entry::getValue))
            .map(Map.Entry::getKey)
            .toList();
        return new org.springframework.data.domain.PageImpl<>(filtered, pageable, mapped.getTotalElements());
    }

    /**
     * Joint au budget l'équivalent ESTIMÉ dans la devise active du lecteur, au taux
     * courant — même contrat que le fil des annonces (Tâche 10) : le montant échangé
     * reste dans la devise de la demande, la conversion n'est qu'un repère de lecture
     * (« environ »). Rien à joindre quand la demande n'a pas de budget ou que le
     * lecteur lit déjà dans la devise de la demande.
     */
    private PackageRequestSearchResponse withViewerConversion(PackageRequestSearchResponse r,
                                                              String viewerCurrency) {
        // Convertir le PRIX AFFICHÉ (gross sinon net) : le repère « environ » doit
        // porter sur le montant que le lecteur a sous les yeux.
        java.math.BigDecimal displayed = r.grossPriceEur() != null ? r.grossPriceEur() : r.targetPriceEur();
        if (displayed == null
                || r.currency() == null
                || r.currency().equalsIgnoreCase(viewerCurrency)) {
            return r;
        }
        return r.withConvertedPrice(
                exchangeRateService.convert(displayed, r.currency(), viewerCurrency),
                viewerCurrency);
    }

    /**
     * Négociations actives de l'appelant sur les demandes de la page (FLUTTER-NZ), en deux
     * requêtes. Visiteur anonyme : carte vide, le champ reste {@code null}.
     */
    private Map<UUID, PackageRequestSearchResponse.MyNegotiation> myNegotiations(
            UUID callerId, List<PackageRequestEntity> entities) {
        return negotiationLookup.activeFor(callerId,
                entities.stream().map(PackageRequestEntity::getId).toList());
    }

    /** Immutable value object carrying the three batch-loaded maps for search mapping. */
    private record BatchMaps(Map<UUID, UserEntity> userMap,
                              Map<String, CityEntity> cityMap,
                              Map<UUID, List<PackageRequestPhotoResponse>> photoMap) {}

    /**
     * Batch-loads users, cities, and photos for a list of package-request entities in 3 queries
     * (one per resource type) instead of N×3 queries.
     */
    private BatchMaps buildBatchMaps(List<PackageRequestEntity> entities) {
        if (entities.isEmpty()) {
            return new BatchMaps(Map.of(), Map.of(), Map.of());
        }
        List<UUID> senderIds = entities.stream().map(PackageRequestEntity::getSenderId).distinct().toList();
        Map<UUID, UserEntity> userMap = userRepository.findAllById(senderIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u, (a, b) -> a));

        Set<String> cityNames = new HashSet<>();
        for (PackageRequestEntity e : entities) {
            if (e.getDepartureCity() != null) cityNames.add(e.getDepartureCity());
            if (e.getArrivalCity() != null) cityNames.add(e.getArrivalCity());
        }
        Map<String, CityEntity> cityMap = cityRepository.findByNamesIgnoreCaseBatch(cityNames);

        List<UUID> requestIds = entities.stream().map(PackageRequestEntity::getId).toList();
        Map<UUID, List<PackageRequestPhotoResponse>> photoMap = photoService.activePhotosBatch(requestIds);

        return new BatchMaps(userMap, cityMap, photoMap);
    }

    /**
     * Batch-loads the set of package-request IDs favorited by the given traveler.
     * Returns an empty set when {@code callerId} is null (anonymous or non-traveler).
     */
    private Set<UUID> loadFavIds(UUID callerId) {
        if (callerId == null) {
            return Set.of();
        }
        return new HashSet<>(favoriteRepository.findTargetIds(callerId, FavoriteTargetType.PACKAGE_REQUEST));
    }

    /**
     * Capacités de paiement du voyageur qui consulte une demande, pour
     * {@code availablePaymentMethods}. Même contrat que {@link #loadFavIds} : renvoie une
     * valeur neutre ({@link ViewerPaymentCapabilities#NONE}) quand {@code viewerId} est null
     * (appelant anonyme) ou que l'utilisateur n'existe pas — jamais d'exception ici, ce n'est
     * qu'un affichage.
     */
    private ViewerPaymentCapabilities resolveViewerCapabilities(UUID viewerId) {
        if (viewerId == null) {
            return ViewerPaymentCapabilities.NONE;
        }
        return ViewerPaymentCapabilities.of(userRepository.findById(viewerId).orElse(null));
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        final double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return r * c;
    }

    // ─── Mappers ─────────────────────────────────────────────────────────────────

    /** Liste « mes demandes » : le lecteur est toujours l'expéditeur propriétaire. */
    PackageRequestResponse toResponse(PackageRequestEntity e) {
        return toResponse(e, null, null, ViewerPaymentCapabilities.NONE, true);
    }

    /**
     * @param viewerId l'utilisateur actuellement authentifié qui consulte cette demande
     *                 (propriétaire ou voyageur) — détermine {@code availablePaymentMethods}
     *                 via ses capacités de paiement, comme {@link #loadFavIds} le fait pour
     *                 {@code isFavorite} côté recherche.
     */
    PackageRequestResponse toResponse(PackageRequestEntity e, UUID viewerId) {
        // Tous les appelants de cette surcharge (create, update, publish, unpublish,
        // completeDetails) viennent de rejouer un contrôle de propriété : le lecteur est
        // l'expéditeur propriétaire.
        return toResponse(e, null, null, resolveViewerCapabilities(viewerId), true);
    }

    /**
     * @param isOwner le lecteur est l'expéditeur propriétaire de la demande. Seul lui reçoit
     *                {@code promoCode} : ce code est saisi à la publication pour pré-remplir
     *                sa propre édition, il n'a aucun usage d'affichage pour un tiers. Une
     *                demande OPEN ou NEGOTIATING est consultable par n'importe quel voyageur
     *                et, depuis l'ouverture aux sessions anonymes, par n'importe quel
     *                visiteur : le servir à tous distribuait un code à usages comptés
     *                ({@code max_redemptions}, {@code per_user_limit}) que son porteur
     *                n'avait aucune intention de partager.
     */
    PackageRequestResponse toResponse(PackageRequestEntity e, java.util.UUID viewerThreadId,
                                      String viewerThreadStatus, ViewerPaymentCapabilities viewer,
                                      boolean isOwner) {
        // Même brut que la recherche et la page publique : une seule règle (grille figée de la
        // demande sans réduction personnelle, sinon taux global).
        BigDecimal grossPriceEur = packageRequestSearchMapper.grossPriceEur(e);
        List<PackageRequestPhotoResponse> photos = photoService.activePhotos(e.getId());
        String photoUrl = photos.isEmpty() ? e.getPhotoUrl() : photos.get(0).url();
        // Capacités réelles du visiteur : carte si Connect actif, mobile money si compte de
        // versement actif dans la devise de la demande.
        Set<PaymentMethod> availablePaymentMethods = com.yadony.api.payments.currency.AnnouncementPaymentRails
                .offerable(e.getAcceptedPaymentMethods(), e.getCurrency(), viewer.hasConnect(),
                        viewer.canReceiveMobileMoney(e.getCurrency()));
        return new PackageRequestResponse(
            e.getId(), e.getSenderId(),
            e.getDepartureCity(), e.getArrivalCity(),
            e.getDesiredDate(), e.getDateToleranceDays() != null ? e.getDateToleranceDays().intValue() : 0,
            e.getWeightKg(), e.getParcelSize(), e.getTransportMode(),
            e.getContentCategory(),
            e.getDescription(), e.getTargetPriceEur(), photoUrl,
            e.getPickupNeighborhood(), e.getDeliveryNeighborhood(),
            // Compatibilité app : son parseur de statut lève sur une valeur inconnue et
            // ferait tomber tout « Mes demandes ». Une demande retirée par la modération
            // part donc en CANCELLED, avec moderationRemoved pour qui sait le lire.
            e.getStatus() == PackageRequestStatus.REMOVED_BY_ADMIN
                ? PackageRequestStatus.CANCELLED : e.getStatus(),
            e.getCreatedAt(),
            e.isNegotiable(),
            e.getAcceptedPaymentMethods(),
            grossPriceEur,
            photos,
            viewerThreadId,
            viewerThreadStatus,
            isOwner ? e.getPromoCode() : null,
            e.getCurrency(),
            availablePaymentMethods,
            // Converti joint par getById (withConvertedPrice), qui connaît le lecteur.
            null, null,
            e.getStatus() == PackageRequestStatus.REMOVED_BY_ADMIN,
            e.getCommissionGridId(),
            e.getItemSize() == null ? null : e.getItemSize().name(),
            e.getLengthCm(), e.getWidthCm(), e.getHeightCm(), e.getVolumeM3(),
            // Valeur du colis : servie aux comptes inscrits (le voyageur sait ce qu'il accepte de porter), null
            // et pas de pastille pour un invité (GuestSession). Pastille lue sur l'équivalent euros figé à la
            // saisie, jamais reconverti au taux du jour.
            com.yadony.api.common.GuestSession.parcelValueOrNull(e.getParcelValueAmount()),
            com.yadony.api.common.GuestSession.parcelValueOrNull(e.getParcelValueCurrency()),
            com.yadony.api.common.GuestSession.highValueParcelOrFalse(
                PackageRequestParcelValue.isHighValue(e.getParcelValueEur()))
        );
    }

    /**
     * Le champ legacy {@code photoUrl} n'accepte qu'une clé S3 interne, jamais une
     * URL absolue : sans ce garde-fou un expéditeur pouvait injecter du contenu
     * externe (pixel de tracking, image de phishing sous la marque Yadony) affiché à
     * tous les voyageurs parcourant le feed des demandes. Même protection que
     * {@code TrackingService}. Le chemin moderne validé est {@code photoKeys}.
     */
    private static String sanitizeLegacyPhotoUrl(String photoUrl) {
        if (photoUrl == null || photoUrl.isBlank()) {
            return photoUrl;
        }
        if (photoUrl.startsWith("http://") || photoUrl.startsWith("https://")
                || photoUrl.contains("..")) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "request/invalid-photo-url");
        }
        return photoUrl;
    }

    /** Pays choisis avec les villes. À appeler AVANT d'écraser les villes : un pays absent suit la ville gardée. */
    private static void applyCountries(PackageRequestEntity entity, PackageRequestCreateRequest req) {
        entity.setDepartureCountryCode(com.yadony.api.matching.TripCountryCodes.chosen(req.departureCountryCode(),
            req.departureCity(), entity.getDepartureCity(), entity.getDepartureCountryCode()));
        entity.setArrivalCountryCode(com.yadony.api.matching.TripCountryCodes.chosen(req.arrivalCountryCode(),
            req.arrivalCity(), entity.getArrivalCity(), entity.getArrivalCountryCode()));
    }

    private static void requireTargetPrice(BigDecimal targetPriceEur) {
        if (targetPriceEur == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "request/target-price-required");
        }
    }

    /**
     * Garde-fou technique d'un budget route ou bateau, dans la devise de la demande : même valeur que le
     * {@code @DecimalMax} du DTO et que les CHECK de V256 ({@code chk_pkg_req_target_price}, prix de
     * négociation). Pas un plafond métier : il évite seulement une 500 SQL (et, au devis, un calcul
     * inverse démesuré) quand le budget n'est plus borné par la devise.
     */
    static final BigDecimal TECHNICAL_MAX_BUDGET = new BigDecimal("1000000");

    /**
     * Le budget tient dans le plafond de sa devise (560 € de référence, mis à l'échelle
     * par {@link com.yadony.api.payments.currency.CurrencyBounds#maxPackageBudget}).
     *
     * <p>Route (voiture, bus) et bateau ({@link com.yadony.api.matching.WeightLimits#isHeavyMode}) : aucun
     * plafond métier, seul le garde-fou technique {@link #TECHNICAL_MAX_BUDGET} s'applique. Avion, train,
     * autre, « peu importe » ({@code mode == null}) et mode inconnu au devis gardent le plafond de la devise.
     *
     * <p>Le DTO ne porte qu'un garde-fou large : une annotation Bean Validation est une
     * constante de compilation et ne peut pas connaître la devise de la demande. Avant,
     * {@code @DecimalMax("560.0")} s'appliquait tel quel à un budget en franc CFA, où
     * 560 F CFA valent 0,85 € : aucune demande XOF ne pouvait être publiée, et l'app
     * affichait « Erreur réseau » (recette iPhone du 2026-09-10, budget de 30 000 F CFA).
     * Même approche que {@code NegotiationService.assertPriceWithinBounds}.
     */
    private static void assertBudgetWithinBounds(BigDecimal budget, String currencyCode,
                                                 com.yadony.api.matching.TransportMode mode) {
        if (budget == null) {
            return;
        }
        BigDecimal max;
        if (com.yadony.api.matching.WeightLimits.isHeavyMode(mode)) {
            max = TECHNICAL_MAX_BUDGET;
        } else {
            com.yadony.api.payments.currency.SupportedCurrency currency =
                    com.yadony.api.payments.currency.SupportedCurrency.fromCodeOrDefault(currencyCode);
            max = com.yadony.api.payments.currency.CurrencyBounds.maxPackageBudget(currency);
        }
        if (budget.compareTo(max) > 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "request/budget-out-of-bounds");
        }
    }

    /**
     * Mode lu au devis : absent, vide, « ANY » ou inconnu donnent {@code null}, donc le plafond de la devise
     * (anciennes apps). Jamais d'erreur : le devis ne valide pas le mode, la création le fait.
     */
    private static com.yadony.api.matching.TransportMode parseQuoteMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return com.yadony.api.matching.TransportMode.valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    /** Trim + uppercase ; null/blank → null. Validation stricte différée au paiement réel. */
    private static String normalizePromoCode(String promoCode) {
        if (promoCode == null) return null;
        String trimmed = promoCode.strip();
        return trimmed.isEmpty() ? null : trimmed.toUpperCase();
    }

    /** Tolérance par défaut quand une date est donnée sans tolérance (valeur historique de V57). */
    static final short DEFAULT_DATE_TOLERANCE_DAYS = 2;

    /**
     * Sans date (« Date flexible »), la tolérance n'a pas de sens : stockée null.
     * Avec une date mais sans tolérance, retombe sur {@link #DEFAULT_DATE_TOLERANCE_DAYS}.
     */
    static Short resolveDateTolerance(LocalDate desiredDate, Integer toleranceDays) {
        if (desiredDate == null) {
            return null;
        }
        return toleranceDays == null ? DEFAULT_DATE_TOLERANCE_DAYS : toleranceDays.shortValue();
    }
}
