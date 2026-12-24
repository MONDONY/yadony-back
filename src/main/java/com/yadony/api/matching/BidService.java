package com.yadony.api.matching;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.BlockService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.commission.CommissionCalculator;
import com.yadony.api.common.commission.CommissionGrid;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.commission.CommissionPromoLabel;
import com.yadony.api.common.commission.CommissionReductions;
import com.yadony.api.common.commission.CommissionResult;
import com.yadony.api.common.customs.CustomsValuePolicy;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.common.tracking.TrackingNumbers;
import com.yadony.api.config.ContentCategoryNormalizer;
import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.BidGridItemRequest;
import com.yadony.api.matching.dto.BidQuoteRequest;
import com.yadony.api.matching.dto.BidQuoteResponse;
import com.yadony.api.matching.dto.BidRejectRequest;
import com.yadony.api.matching.dto.BidRequest;
import com.yadony.api.matching.dto.BidMoneyBreakdown;
import com.yadony.api.matching.dto.BidResponse;
import com.yadony.api.matching.dto.ContactPhoneResponse;
import com.yadony.api.promo.PromoService;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.matching.events.CashBidCreatedEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.BidCancelledByParticipantEvent;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationScope;
import com.yadony.api.payments.PaymentService;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.currency.CurrencyPaymentRails;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.payments.pawapay.PawapayErrors;
import com.yadony.api.payments.pawapay.PawapayProperties;
import com.yadony.api.ratings.RatingRepository;
import com.stripe.exception.StripeException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class BidService {

    private static final Logger log = LoggerFactory.getLogger(BidService.class);

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final ApplicationEventPublisher eventPublisher;
    private final PaymentService paymentService;
    private final RatingRepository ratingRepository;
    private final CancellationRepository cancellationRepository;
    private final BidGridItemRepository bidGridItemRepository;
    private final AnnouncementPriceGridItemRepository annGridItemRepository;
    private final BlockService blockService;
    /**
     * Masquage en lecture des comptes bloqués. Distinct de {@link #blockService}, qui ne
     * sert qu'à interdire la création d'un colis ({@code isBlockedEitherWay}, hors contrat
     * {@link BlockVisibility}) : ici on masque, on n'interdit pas.
     */
    private final BlockVisibility blockVisibility;
    private final CommissionRateResolver commissionRateResolver;
    private final PromoService promoService;
    private final StorageService storageService;
    private final BidPhotoService bidPhotoService;
    private final FirebaseContactService firebaseContact;

    /** Rail mobile money (pawaPay) : la même source que tous les autres lecteurs de l'interrupteur. */
    private final PawapayProperties pawapayProperties;
    private final MessagesResolver messagesResolver;

    private final TripRescheduleRepository rescheduleRepository;
    private final com.yadony.api.matching.reception.BidRecipientLinkRepository recipientLinkRepository;
    private final CommissionGridService commissionGridService;
    private final com.yadony.api.tracking.TravelerTrackingQuery travelerTrackingQuery;
    /** Règle de versement figée à l'acceptation ({@link #doAcceptBid}). */
    private final PayoutTriggerPolicy payoutTriggerPolicy;

    /** Colis pris en charge (ou livré) : le suivi approximatif du voyageur a un sens pour l'expéditeur. */
    private static final java.util.Set<BidStatus> TRAVELER_TRACKING_STATUSES =
            java.util.EnumSet.of(BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED, BidStatus.COMPLETED);

    /** Retards annoncés du trajet (V382) ; aucun tant que Spring ne l'a pas injecté. */
    private TripDelayRepository tripDelayRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTripDelayRepository(TripDelayRepository tripDelayRepository) {
        this.tripDelayRepository = tripDelayRepository;
    }

    /**
     * Versement au dépôt déjà parti ? (payments, port de cancellation/) ; repli prudent
     * {@link com.yadony.api.cancellation.DepositPayoutPort#ASSUME_PAID} tant que Spring ne l'a pas injecté.
     */
    private com.yadony.api.cancellation.DepositPayoutPort depositPayouts =
            com.yadony.api.cancellation.DepositPayoutPort.ASSUME_PAID;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDepositPayoutPort(com.yadony.api.cancellation.DepositPayoutPort depositPayouts) {
        this.depositPayouts = depositPayouts;
    }

    /** Supplément de prix à la remise (payments/supplement) ; aucun tant que Spring ne l'a pas injecté. */
    private BidSupplementSummaryPort supplementSummary = BidSupplementSummaryPort.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSupplementSummaryPort(BidSupplementSummaryPort supplementSummary) {
        this.supplementSummary = supplementSummary;
    }

    /** Colis achat en ligne (port implémenté par shopping/) : règles de création et fiche du colis. */
    private ShoppingGate shoppingGate;

    @org.springframework.beans.factory.annotation.Autowired
    void setShoppingGate(ShoppingGate shoppingGate) {
        this.shoppingGate = shoppingGate;
    }

    /** Magasins des trajets de société (company/) : fiche colis, rubrique Lieux. */
    private final TripStorePort tripStorePort;

    /** Modifications d'un colis accepté (payments/amendment) ; aucune tant que Spring ne l'a pas injecté. */
    private BidAmendmentSummaryPort amendmentSummary = BidAmendmentSummaryPort.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAmendmentSummaryPort(BidAmendmentSummaryPort amendmentSummary) {
        this.amendmentSummary = amendmentSummary;
    }

    /** Déclarations de remise et de livraison (tracking/declaration) ; aucune tant que Spring ne l'a pas injecté. */
    private BidDeclarationsPort declarationsPort = BidDeclarationsPort.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDeclarationsPort(BidDeclarationsPort declarationsPort) {
        this.declarationsPort = declarationsPort;
    }

    /** Jours de contact après livraison : même clé que la fenêtre d'appel in-app (calls/). */
    @org.springframework.beans.factory.annotation.Value("${yadony.calls.delivery-grace-days:3}")
    private int contactGraceDays = 3;

    private final BidRecipientDesignation recipientDesignation;
    private final com.yadony.api.auth.DeclaredPhoneResolver declaredPhoneResolver;
    /** Valeur estimée du colis : au-delà de 500 €, signature du risque de saisie douanière exigée. */
    private final CustomsValuePolicy customsValuePolicy;

    public BidService(BidRepository bidRepository, AnnouncementRepository announcementRepository,
                      UserRepository userRepository, AuditService auditService,
                      ApplicationEventPublisher eventPublisher, RatingRepository ratingRepository,
                      CancellationRepository cancellationRepository,
                      BidGridItemRepository bidGridItemRepository,
                      AnnouncementPriceGridItemRepository annGridItemRepository,
                      BlockService blockService,
                      BlockVisibility blockVisibility,
                      CommissionRateResolver commissionRateResolver,
                      PromoService promoService,
                      StorageService storageService,
                      BidPhotoService bidPhotoService,
                      FirebaseContactService firebaseContact,
                      PawapayProperties pawapayProperties,
                      PaymentService paymentService,
                      MessagesResolver messagesResolver,
                      TripRescheduleRepository rescheduleRepository,
                      com.yadony.api.matching.reception.BidRecipientLinkRepository recipientLinkRepository,
                      CommissionGridService commissionGridService,
                      com.yadony.api.tracking.TravelerTrackingQuery travelerTrackingQuery,
                      PayoutTriggerPolicy payoutTriggerPolicy,
                      BidRecipientDesignation recipientDesignation,
                      com.yadony.api.auth.DeclaredPhoneResolver declaredPhoneResolver,
                      TripStorePort tripStorePort,
                      CustomsValuePolicy customsValuePolicy) {
        this.recipientDesignation = recipientDesignation;
        this.declaredPhoneResolver = declaredPhoneResolver;
        this.tripStorePort = tripStorePort;
        this.customsValuePolicy = customsValuePolicy;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.eventPublisher = eventPublisher;
        this.ratingRepository = ratingRepository;
        this.cancellationRepository = cancellationRepository;
        this.bidGridItemRepository = bidGridItemRepository;
        this.annGridItemRepository = annGridItemRepository;
        this.blockService = blockService;
        this.blockVisibility = blockVisibility;
        this.commissionRateResolver = commissionRateResolver;
        this.promoService = promoService;
        this.storageService = storageService;
        this.bidPhotoService = bidPhotoService;
        this.firebaseContact = firebaseContact;
        this.pawapayProperties = pawapayProperties;
        this.paymentService = paymentService;
        this.messagesResolver = messagesResolver;
        this.rescheduleRepository = rescheduleRepository;
        this.recipientLinkRepository = recipientLinkRepository;
        this.commissionGridService = commissionGridService;
        this.travelerTrackingQuery = travelerTrackingQuery;
        this.payoutTriggerPolicy = payoutTriggerPolicy;
    }

    /**
     * Devis : calcule le total exact (net, commission, total) avec promo éventuel.
     * Le promo est validé strictement ici (exceptions propagées au contrôleur).
     */
    @Transactional(readOnly = true)
    public BidQuoteResponse quote(String firebaseUid, BidQuoteRequest request) {
        UserEntity sender = findUserByFirebaseUid(firebaseUid);
        AnnouncementEntity ann = announcementRepository.findById(request.announcementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        // Trajet vendu au m³ : même volume et mêmes refus que la réservation (dimensions obligatoires, 422
        // insufficient-volume au-delà du volume restant), prix = volume × prix au m³. Hors m³ : dimensions ignorées.
        BigDecimal volumeM3 = ParcelFitRules.resolveBidVolume(ann,
                request.lengthCm(), request.widthCm(), request.heightCm());
        ParcelFitRules.assertVolumeFits(ann, volumeM3);

        // Même détermination de mode que createBid/checkout : au moins poids OU article (OU volume au m³).
        List<BidGridItemRequest> gridItems = request.gridItems() != null ? request.gridItems() : List.of();
        boolean hasGrid = !gridItems.isEmpty();
        // Le poids d'un colis au m³ n'est pas tarifé (le trajet n'a pas de prix au kilo).
        boolean hasKg   = !ann.isPricedPerM3()
                && request.weightKg() != null && request.weightKg().compareTo(BigDecimal.ZERO) > 0;

        if (!hasGrid && !hasKg && volumeM3 == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-empty", "problem.bid-empty");
        }

        // Net grille : Σ (prix unitaire net × quantité), articles bornés à CETTE annonce.
        BigDecimal gridNet = BigDecimal.ZERO;
        for (BidGridItemRequest g : gridItems) {
            AnnouncementPriceGridItemEntity annItem = annGridItemRepository.findById(g.announcementGridItemId())
                    .filter(i -> i.getAnnouncementId().equals(ann.getId()))
                    .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-grid-item", "problem.invalid-grid-item", g.announcementGridItemId()));
            gridNet = gridNet.add(annItem.getUnitPriceNet().multiply(BigDecimal.valueOf(g.quantity())));
        }
        gridNet = gridNet.setScale(2, java.math.RoundingMode.HALF_UP);

        // Net poids : prix au kilo × poids (mode KG/MIXED).
        BigDecimal kgNet = BigDecimal.ZERO;
        if (hasKg) {
            if (ann.getPricePerKg() == null) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-bid-params", "problem.invalid-bid-params");
            }
            kgNet = ann.getPricePerKg().multiply(request.weightKg()).setScale(2, java.math.RoundingMode.HALF_UP);
        }
        // Net au volume (trajet au m³) : arrondi à l'unité mineure de la devise, comme à la réservation.
        BigDecimal volumeNet = volumeM3 != null ? BidNetTotal.bookableVolumeNet(ann, volumeM3) : BigDecimal.ZERO;

        BigDecimal netEur = gridNet.add(kgNet).add(volumeNet).setScale(2, java.math.RoundingMode.HALF_UP);

        // Résolution du taux — promo validé strictement (exceptions propagées en RFC 7807).
        // Le promo est résolu EN PREMIER : s'il est invalide, on propage avant même de
        // toucher au taux de base (pas d'appel superflu si le devis échoue de toute façon).
        // La ligne "Commission Yadony" affichée reste TOUJOURS au taux de base (non affecté
        // par le promo) — la remise apparaît séparément, sur le total. Un promo qui écraserait
        // silencieusement le taux (ancien comportement) pouvait égaler le taux courant et ne
        // faire gagner aucune remise réelle (régression WELCOME05, 5 % promo = 5 % global).
        String promoCode = request.promoCode() != null ? request.promoCode().strip() : null;
        String currencyCode = ann.getCurrency() != null ? ann.getCurrency().toUpperCase(java.util.Locale.ROOT) : "EUR";
        // Grille en vigueur : c'est elle que le bid figera à sa création (createBid), donc celle
        // que les rails appliqueront au paiement.
        Optional<CommissionGrid> grid = commissionGridService.current();
        if (grid.isPresent()) {
            return quoteWithGrid(grid.get(), ann, sender.getId(), netEur, gridNet, kgNet, volumeNet, promoCode,
                    currencyCode);
        }
        boolean promoApplied = false;
        String promoLabel = null;
        BigDecimal rate;
        BigDecimal commissionEur;
        BigDecimal totalEur;

        if (promoCode != null && !promoCode.isBlank()) {
            BigDecimal finalRate = commissionRateResolver.resolve(ann.getTravelerId(), sender.getId(), promoCode);
            promoApplied = true;

            rate = commissionRateResolver.resolve(ann.getTravelerId(), sender.getId());
            commissionEur = netEur.multiply(rate).setScale(2, java.math.RoundingMode.HALF_UP);
            BigDecimal finalCommissionEur = netEur.multiply(finalRate).setScale(2, java.math.RoundingMode.HALF_UP);
            totalEur = netEur.add(finalCommissionEur).setScale(2, java.math.RoundingMode.HALF_UP);

            promoLabel = CommissionPromoLabel.ofRates(messagesResolver.forRequest(), promoCode,
                    commissionRateResolver.promoKind(promoCode, sender.getId()).orElse(null), rate, finalRate);
        } else {
            rate = commissionRateResolver.resolve(ann.getTravelerId(), sender.getId());
            commissionEur = netEur.multiply(rate).setScale(2, java.math.RoundingMode.HALF_UP);
            totalEur = netEur.add(commissionEur).setScale(2, java.math.RoundingMode.HALF_UP);
        }

        return new BidQuoteResponse(netEur, gridNet, kgNet, rate, commissionEur, totalEur, promoApplied, promoLabel,
                currencyCode, false, null, null, null, volumeNet);
    }

    /**
     * Devis sous grille de commission (spec §4.2, §5.4), même calcul que les rails au premier
     * paiement ({@link CommissionCalculator}) : le total affiché est exactement celui qui sera
     * prélevé. Sémantique des champs hérités conservée : {@code commissionEur} et {@code rate}
     * hors code promo, {@code totalEur} code promo déduit.
     *
     * <p>Le code promo reste validé strictement, comme sur le chemin hérité : un code invalide
     * remonte en 422 au lieu du repli silencieux des rails, sinon l'expéditeur ne saurait jamais
     * que son code est refusé. Un code valide que le minimum rend sans effet n'est pas appliqué
     * ({@code promoIneffectiveReason = COMMISSION_MINIMUM}) : les rails ne le rachèteront pas.
     */
    private BidQuoteResponse quoteWithGrid(CommissionGrid grid, AnnouncementEntity ann, UUID senderId,
                                           BigDecimal netEur, BigDecimal gridNet, BigDecimal kgNet,
                                           BigDecimal volumeNet, String promoCode, String currencyCode) {
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(ann.getCurrency());
        if (netEur.setScale(currency.minorUnit(), java.math.RoundingMode.HALF_UP).signum() <= 0) {
            // Même refus que les rails : la grille ne tarife pas un net nul.
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-amount", "problem.invalid-amount");
        }
        boolean withCode = promoCode != null && !promoCode.isBlank();
        CommissionReductions reductions = commissionRateResolver.reductions(ann.getTravelerId(), senderId,
                withCode ? promoCode : null, withCode ? senderId : null, null);
        CommissionResult result = CommissionCalculator.compute(netEur, currency, grid, reductions);
        CommissionResult base = reductions.promo() == null
                ? result
                : CommissionCalculator.compute(netEur, currency, grid, reductions.withoutPromo());

        boolean promoApplied = result.promoEffective();
        String promoLabel = CommissionPromoLabel.of(messagesResolver.forRequest(), promoCode, reductions.promoKind(), base, result);
        return new BidQuoteResponse(result.net(), gridNet, kgNet, base.effectiveRate(), base.commission(),
                result.gross(), promoApplied, promoLabel, currencyCode, result.minimumApplied(),
                grid.minimum(currency), grid.id(),
                withCode && !promoApplied && result.minimumApplied() ? "COMMISSION_MINIMUM" : null, volumeNet);
    }

    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public BidResponse createBid(UUID announcementId, String firebaseUid,
                                 BidRequest request, HttpServletRequest httpRequest) {

        UserEntity sender = findUserByFirebaseUid(firebaseUid);

        // Pas de garde KYC global ici : c'est le voyageur qui décide, par son réglage
        // « profils vérifiés uniquement », s'il accepte les offres de profils non
        // vérifiés (contrôle plus bas, une fois le voyageur connu). yadony.kyc.enforce
        // continue de gouverner la publication d'annonces
        // (AnnouncementService#assertCanPublish), où personne d'autre ne consent.

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(announcementId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        String normalizedContentCategory =
                assertCanBidOn(sender, announcement, request.contentCategory());

        // Aucun plafond de poids à la demande : tout expéditeur peut demander, même au-delà des kilos restants.
        // La place ne se prend qu'à l'acceptation (TripCapacity.assertAcceptable), où le voyageur peut l'augmenter.

        // Trajet vendu au m³ : volume calculé par le serveur depuis les dimensions (422
        // boat-dimensions-required sans elles), puis comparé au volume restant (422 insufficient-volume).
        // Hors trajet au m³ : dimensions ignorées, aucun volume.
        BigDecimal volumeM3 = ParcelFitRules.resolveBidVolume(announcement,
                request.lengthCm(), request.widthCm(), request.heightCm());
        ParcelFitRules.assertVolumeFits(announcement, volumeM3);

        // Taille et poids max par colis du trajet (route, bateau) : refus 422 AVANT toute écriture.
        // Taille ou poids absent (ancienne app, grille seule) ou limite absente ne bloque rien.
        ItemSize itemSize = ItemSize.parseOrNull(request.itemSize());
        ParcelFitRules.assertFits(announcement, request.weightKg(), itemSize);

        if (Boolean.FALSE.equals(request.disclaimerSigned())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "disclaimer-not-signed", "problem.disclaimer-not-signed");
        }

        // Valeur estimée du colis, lue dans la devise du trajet (celle que le bid recopie) : au-delà de
        // 500 €, 422 customs-risk-not-acknowledged sans la case cochée, AVANT toute écriture.
        CustomsValuePolicy.Assessment parcelValue =
                customsValuePolicy.assess(request.parcelValue(), announcement.getCurrency());
        customsValuePolicy.requireAcknowledgement(parcelValue, request.customsRiskAcknowledged());

        List<BidGridItemRequest> gridItems = request.gridItems() != null ? request.gridItems() : List.of();
        boolean hasGrid = !gridItems.isEmpty();
        boolean hasKg   = request.weightKg() != null && request.weightKg().compareTo(BigDecimal.ZERO) > 0;
        if (volumeM3 != null) {
            // Prix au volume : le net est connu (et borné) dès la réservation, comme le prix au kilo.
            BidNetTotal.bookableVolumeNet(announcement, volumeM3);
        }

        if (!hasGrid && !hasKg && volumeM3 == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-empty", "problem.bid-empty");
        }

        // Colis au volume (trajet au m³) : KG, le mode « au barème unitaire » (la colonne n'a pas de valeur
        // VOLUME, chk_bids_pricing_mode) ; le prix vient du volume, jamais du poids (BidNetTotal.scheduleNet).
        BidPricingMode bidMode = hasGrid && hasKg ? BidPricingMode.MIXED
                               : hasGrid          ? BidPricingMode.GRID
                               :                    BidPricingMode.KG;

        PaymentMethod pm = resolvePaymentMethodFor(announcement, request.paymentMethod());

        // Colis achat en ligne : avion, valeur, délai et preuve du panier contrôlés (404 si le drapeau est éteint), AVANT
        // toute écriture. Le moyen de paiement suit les règles de tout colis (resolvePaymentMethodFor ci-dessus). Lot 3 :
        // la commande passe par la discussion de prix ; le formulaire classique ne l'accepte plus une fois
        // yadony.shopping.classic-path-enabled éteint (422 shopping-classic-path-closed). Lot 4 : les espèces à la
        // livraison passent par la discussion seulement, jamais par l'offre ferme (422 shopping-cash-not-allowed) : un
        // colis SHOPPING + CASH + PENDING vient donc toujours d'un accord de prix (le voyageur règle la commission).
        if (request.shopping() != null) {
            // Drapeau éteint ou compte hors du drapeau PostHog : 404 d'abord, jamais un 422 qui trahirait la fonction.
            shoppingGate.requireEnabledFor(firebaseUid);
            if (!shoppingGate.classicPathEnabled()) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "shopping-classic-path-closed", "problem.shopping-classic-path-closed");
            }
            if (pm == PaymentMethod.CASH) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "shopping-cash-not-allowed", "problem.shopping-cash-not-allowed");
            }
            shoppingGate.validateCreation(announcement, request.shopping(), request.parcelValue(), sender.getId(), pm);
            shoppingGate.requireWeightAccepted(announcement, request.weightKg());
        }

        String clientIp = resolveClientIp(httpRequest);

        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcementId);
        bid.setSenderId(sender.getId());
        bid.setWeightKg(request.weightKg());  // peut être null pour GRID mode
        bid.setItemSize(itemSize);
        bid.setVolumeM3(volumeM3);
        bid.setPricingMode(bidMode);
        bid.setDescription(request.description());
        bid.setContentCategory(normalizedContentCategory);
        recipientDesignation.requireRecipient(request.recipientName(), request.recipientPhone(),
                request.recipientUsername());
        recipientDesignation.apply(bid, sender.getId(), announcement.getTravelerId(),
                request.recipientName(), request.recipientPhone(), request.recipientUsername());
        bid.setDisclaimerSignedAt(LocalDateTime.now(ZoneOffset.UTC));
        bid.setDisclaimerSignedIp(clientIp);
        // Signature douane horodatée avec l'avertissement, dès que la case est cochée.
        BidParcelValue.apply(bid, parcelValue, request.customsRiskAcknowledged(),
                bid.getDisclaimerSignedAt());
        bid.setPaymentMethod(pm);
        if (request.shopping() != null) {
            bid.setParcelKind(ParcelKind.SHOPPING);
        }
        if (pm == PaymentMethod.MOBILE_MONEY) {
            applyMobileMoneyPayer(bid, request.phoneNumber(), request.countryCode());
        }
        bid.setStatus(BidStatus.PENDING);
        bid.setCurrency(announcement.getCurrency());
        // Grille de commission figée à la création : les rails de paiement la liront
        // au lieu de la grille courante (une grille programmée ensuite ne touche pas ce bid).
        commissionGridService.current().ifPresent(g -> bid.setCommissionGridId(g.id()));

        // Code promo stocké brut (validation + rachat au moment du paiement).
        if (request.promoCode() != null && !request.promoCode().isBlank()) {
            bid.setPromoCode(request.promoCode().strip());
        }

        BidEntity saved = bidRepository.save(bid);
        if (request.shopping() != null) {
            shoppingGate.recordCreation(saved, request.shopping());
        }
        recipientDesignation.audit(saved, sender.getId());

        auditService.log("BID", saved.getId(), "BID_CREATED", sender.getId(),
                Map.<String, Object>of(
                        "announcementId", announcementId.toString(),
                        "weightKg", saved.getWeightKg() != null ? saved.getWeightKg().toString() : "null",
                        "pricingMode", bidMode.name(),
                        "volumeM3", String.valueOf(saved.getVolumeM3()),
                        "contentCategory", String.valueOf(saved.getContentCategory()),
                        "disclaimerSignedAt", saved.getDisclaimerSignedAt().toString(),
                        "disclaimerSignedIp", clientIp,
                        "parcelValue", saved.getParcelValueAmount() != null
                                ? saved.getParcelValueAmount().toPlainString() + " " + saved.getParcelValueCurrency()
                                : "null",
                        "customsRiskAcknowledgedAt", String.valueOf(saved.getCustomsRiskAcknowledgedAt())
                ));

        if (hasGrid) {
            List<BidGridItemEntity> bidGridItems = new java.util.ArrayList<>();
            for (BidGridItemRequest gReq : gridItems) {
                AnnouncementPriceGridItemEntity annItem = annGridItemRepository
                    .findById(gReq.announcementGridItemId())
                    .filter(i -> i.getAnnouncementId().equals(announcement.getId()))
                    .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-grid-item", "problem.invalid-grid-item", gReq.announcementGridItemId()));
                BidGridItemEntity bgi = new BidGridItemEntity();
                bgi.setBidId(saved.getId());
                bgi.setAnnouncementGridItemId(gReq.announcementGridItemId());
                bgi.setLabelSnapshot(annItem.getLabel());
                bgi.setUnitPriceNetSnapshot(annItem.getUnitPriceNet());
                bgi.setQuantity(gReq.quantity());
                bidGridItems.add(bgi);
            }
            bidGridItemRepository.saveAll(bidGridItems);
        }

        bidPhotoService.attachPhotos(saved.getId(), sender.getId(), request.photoKeys());

        // Détection automatique d'envoi d'argent (signalements/, après le commit).
        eventPublisher.publishEvent(new com.yadony.api.matching.events.BidDescriptionSubmittedEvent(
                saved.getId(), sender.getId(), saved.getDescription()));

        // Le parcours carte publie le même événement après autorisation Stripe dans
        // PaymentService.promoteBidOnPaymentAuthorized(). En CASH comme en MOBILE_MONEY, la
        // création du bid termine directement le parcours de l'expéditeur : dans les deux
        // cas c'est le geste manuel du voyageur (jamais une autorisation Stripe) qui fait
        // avancer le dossier, il peut donc être notifié tout de suite. Le nom de
        // l'événement reste CashBidCreatedEvent (texte du listener déjà générique, ne
        // mentionne pas les espèces) — pas de renommage pour ne pas élargir le risque.
        if (pm == PaymentMethod.CASH || pm == PaymentMethod.MOBILE_MONEY) {
            // null (pas de repli en dur) : NotificationTexts.newBid rend le repli générique
            // dans la langue du destinataire, jamais dans celle de l'expéditeur ni du serveur.
            String senderName = sender.getFirstName() != null && !sender.getFirstName().isBlank()
                    ? sender.getFirstName() : null;
            String corridor = announcement.getDepartureCity() + " → " + announcement.getArrivalCity();
            eventPublisher.publishEvent(new CashBidCreatedEvent(
                    saved.getId(), announcement.getId(), announcement.getTravelerId(), sender.getId(),
                    senderName, saved.getWeightKg(), corridor));
        }

        return toResponse(saved, sender, sender.getId());
    }

    /**
     * Gardes d'éligibilité communes à la création d'une offre ferme
     * ({@link #createBid}) et à l'ouverture d'un fil de négociation
     * ({@code BidNegotiationService#propose}) : annonce active, capacité non fermée
     * aux tiers, expéditeur réservé, trajet du demandeur, catégorie refusée,
     * blocage mutuel, exigence de profil vérifié du voyageur, et unicité de la
     * demande sur ce trajet. Le marché étant unifié, un expéditeur peut enchérir
     * sur une annonce dans n'importe quelle devise : le bid porte toujours la
     * devise de l'annonce, jamais celle de l'expéditeur (voir {@link #createBid}).
     *
     * <p>Extraite plutôt que dupliquée : la négociation doit appliquer exactement
     * les mêmes contrôles que l'offre ferme, et deux copies finiraient par diverger
     * (un statut ajouté d'un côté et pas de l'autre rouvrirait une faille déjà fermée).
     *
     * @return la catégorie de contenu normalisée, que l'appelant doit persister
     */
    String assertCanBidOn(UserEntity sender, AnnouncementEntity announcement, String contentCategory) {
        // FULL reste ouvert aux demandes : la place ne se prend qu'à l'acceptation, le voyageur peut l'augmenter.
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE
                && announcement.getStatus() != AnnouncementStatus.FULL) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-active", "problem.announcement-not-active");
        }
        // Trajet caché par son voyageur : plus aucune NOUVELLE demande, offre ni négociation (les
        // colis et fils déjà ouverts continuent normalement).
        if (announcement.isHidden()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-hidden", "problem.announcement-hidden");
        }

        // Date limite de remise atteinte : le voyageur n'attend plus de colis. Sans cette
        // garde, la demande naissait déjà « fenêtre dépassée » et l'expéditeur n'avait
        // plus que le signalement d'absence du voyageur comme issue (FLUTTER-46/47).
        HandoverDeadlineRules.assertNotPassed(announcement);

        if (!sender.getRoles().contains(Role.SENDER)) {
            sender.getRoles().add(Role.SENDER);
            userRepository.save(sender);
        }

        // Dedicated trip (tied to a negotiation): other senders can only bid on the
        // surplus capacity once the traveler has opened it (after the negotiating
        // sender paid). The weight cap is enforced by the weight-exceeds-capacity
        // check below since availableKg == surplus once published.
        if (announcement.isClosedToThirdPartyBids()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "surplus-not-open", "problem.surplus-not-open");
        }

        // Le sender réservé (celui pour qui le trajet dédié a été créé) a déjà son
        // colis dessus : il ne peut pas bidder sur le surplus de son propre trajet,
        // même une fois le surplus publié (sinon deux colis du même sender sur un trajet).
        if (announcement.isReservedSender(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "reserved-sender-cannot-bid", "problem.reserved-sender-cannot-bid");
        }

        if (announcement.getTravelerId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "cannot-bid-own-announcement", "problem.cannot-bid-own-announcement");
        }

        // Normalisé AVANT le contrôle de refus (C2) : announcement.refusedTypes est déjà
        // normalisé (V171 + écriture normalisée dans AnnouncementService). Comparer un
        // libellé/code legacy encore non normalisé ("Hi-fi") le ferait passer à travers
        // un refus explicite ("Téléphone & électronique") — inversion silencieuse du refus.
        String normalizedContentCategory = ContentCategoryNormalizer.normalizeJoined(contentCategory);
        BidContentRules.assertNotRefused(announcement, normalizedContentCategory);

        UUID travelerId = announcement.getTravelerId();

        // Confidentialité v2 — blocage : 404 masque délibérément le blocage
        if (blockService.isBlockedEitherWay(sender.getId(), travelerId)) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found");
        }

        // Seule garde KYC de la création d'offre : le voyageur décide. Tant qu'il
        // laisse « profils vérifiés uniquement » actif (défaut de tous les comptes),
        // seuls les expéditeurs vérifiés peuvent lui écrire ; s'il le désactive, il
        // accepte sciemment les profils non vérifiés et l'app l'en avertit avant.
        // On ne charge le voyageur que si nécessaire (expéditeur non vérifié).
        assertTravelerAcceptsSender(sender, travelerId);

        abandonUnpaidCardBid(sender, announcement);

        boolean alreadyHasBid = bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                sender.getId(), announcement.getId(),
                List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED,
                        BidStatus.NEGOTIATING));
        if (alreadyHasBid) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-bid", "problem.already-bid.demande-cours-acceptee-trajet");
        }

        return normalizedContentCategory;
    }

    /**
     * Réglage « profils vérifiés uniquement » du voyageur ({@code contactKycOnly}) :
     * un expéditeur non vérifié ne peut pas lui faire d'offre. Partagé par l'offre
     * ferme, l'ouverture d'un fil de négociation ({@link #assertCanBidOn}) et la
     * contre-offre de l'expéditeur ({@code BidNegotiationService#counter}), pour que
     * le voyageur qui active l'option en cours de discussion soit aussi respecté.
     */
    void assertTravelerAcceptsSender(UserEntity sender, UUID travelerId) {
        if (sender == null || sender.getKycStatus() == KycStatus.VERIFIED) {
            return;
        }
        UserEntity traveler = userRepository.findById(travelerId).orElse(null);
        // traveler null (suppression/race) => on laisse passer : la FK garantit normalement sa présence.
        if (traveler != null && traveler.isContactKycOnly()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "contact-kyc-required", "problem.contact-kyc-required");
        }
    }

    /**
     * Recette du 2026-09-09 : une demande carte restée {@code AWAITING_PAYMENT} (feuille
     * Stripe fermée sans payer) laissait passer une seconde demande mobile money ou espèces
     * sur le même trajet : deux colis identiques pour l'expéditeur, deux paiements pour le
     * voyageur. Une demande carte impayée n'engage encore personne : on l'abandonne
     * (PaymentIntent annulé, bid supprimé, comme le nettoyeur des impayés) et la nouvelle
     * demande prend sa place. Une demande mobile money en attente de dépôt, elle, a déjà été
     * acceptée par le voyageur : elle bloque.
     */
    private void abandonUnpaidCardBid(UserEntity sender, AnnouncementEntity announcement) {
        Optional<BidEntity> awaiting = bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT);
        if (awaiting.isEmpty()) {
            return;
        }
        BidEntity unpaid = awaiting.get();
        if (unpaid.getPaymentMethod() == PaymentMethod.MOBILE_MONEY) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-bid", "problem.already-bid.demande-attente-paiement-mobile");
        }
        // Commande en ligne dont le voyageur a déjà accepté le prix (lot 3 shopping) : c'est un accord, pas une demande
        // impayée. L'effacer retirerait son « oui » au voyageur sans le prévenir. L'expéditeur paie par
        // /negotiation/checkout, ou annule le fil. Une demande carte impayée SANS accord reste remplaçable.
        if (isAgreedShoppingBid(unpaid)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-agreement-pending",
                    "problem.shopping-agreement-pending");
        }
        String paymentIntentId = unpaid.getPaymentIntentId();
        if (paymentIntentId != null) {
            try {
                paymentService.cancelPaymentIntent(paymentIntentId);
            } catch (StripeException e) {
                // Autorisé ou capturé entre-temps : ce n'est plus une demande impayée, le
                // webhook Stripe la promeut. On ne touche à rien.
                log.warn("Bid {} : PaymentIntent {} non annulable ({}), demande conservée",
                        unpaid.getId(), paymentIntentId, e.getMessage());
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-bid", "problem.already-bid.demande-carte-trajet-cours");
            }
        }
        unpaid.softDelete();
        bidRepository.save(unpaid);
        auditService.log("BID", unpaid.getId(), "BID_ABANDONED_UNPAID_CARD", sender.getId(),
                Map.<String, Object>of(
                        "announcementId", announcement.getId().toString(),
                        "paymentIntentId", paymentIntentId != null ? paymentIntentId : "null"));
        log.info("Bid {} (PI={}) abandonné : nouvelle demande du même expéditeur sur le trajet {}",
                unpaid.getId(), paymentIntentId, announcement.getId());
    }

    /**
     * Commande en ligne accordée, en attente du paiement par carte : prix d'accord posé par la négociation. Même
     * prédicat que {@code AnnouncementSpecification.noAgreedShoppingBidFrom} (liste shopping-trips), à faire évoluer
     * ensemble.
     */
    static boolean isAgreedShoppingBid(BidEntity bid) {
        return bid.getParcelKind() == ParcelKind.SHOPPING && bid.getNegotiatedGrossEur() != null;
    }

    /**
     * Numéro payeur optionnel d'un bid mobile money (repli sur le téléphone Firebase à
     * l'initiation) ; validé par pawaPay (predict-provider) au moment de payer.
     * Partagé par l'offre directe ({@link #createBid}) et la proposition de prix
     * ({@code BidNegotiationService#propose}), qui figent toutes deux le mode à la création.
     *
     * <p>Le @Pattern des DTO (7 à 20 chiffres) est plus large que Msisdn.normalize (8 à
     * 15) : une entrée qui passe la validation Bean peut donc encore lui être invalide.
     * C'est une erreur de saisie CLIENT — contrairement à MobileMoneyAccountService, où le
     * numéro vient de pawaPay lui-même — d'où un 422 métier et non un 502 (elle ne doit
     * jamais fuiter en 500 générique).
     */
    void applyMobileMoneyPayer(BidEntity bid, String payer, String countryCode) {
        if (payer != null && !payer.isBlank()) {
            try {
                bid.setMobileMoneyPhone(com.yadony.api.common.Msisdn.normalize(payer));
            } catch (IllegalArgumentException e) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-invalid-phone", "problem.mobile-money-invalid-phone");
            }
        }
        bid.setMobileMoneyCountryCode(countryCode);
    }

    /**
     * Traduit le mode de paiement demandé et vérifie que l'annonce l'accepte.
     * Partagé avec le fil de négociation : le mode choisi à l'ouverture du fil doit
     * obéir aux mêmes règles qu'une offre ferme, sinon un accord pourrait aboutir
     * sur un moyen de paiement que le voyageur a explicitement refusé.
     */
    PaymentMethod resolvePaymentMethodFor(AnnouncementEntity announcement, String rawPaymentMethod) {
        PaymentMethod pm;
        try {
            pm = rawPaymentMethod != null
                    ? PaymentMethod.valueOf(rawPaymentMethod.toUpperCase())
                    : PaymentMethod.STRIPE;
        } catch (IllegalArgumentException e) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-payment-method", "problem.invalid-payment-method", rawPaymentMethod);
        }

        if (pm == PaymentMethod.WAVE || pm == PaymentMethod.ORANGE_MONEY) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-bid-payment-retired", "problem.mobile-money-bid-payment-retired");
        }

        if (pm == PaymentMethod.MOBILE_MONEY) {
            if (!pawapayProperties.enabled()) {
                throw PawapayErrors.disabled();
            }
            // Garde de devise structurelle EN PREMIER pour ce rail : une annonce dont la
            // devise ne supporte pas le mobile money (ex. EUR) doit toujours répondre par un
            // message de devise, jamais par « ce voyageur n'accepte pas » — la vraie cause
            // est la devise, même si le voyageur n'a par ailleurs aucun compte de versement.
            if (!CurrencyPaymentRails.allowsCode(announcement.getCurrency(), pm)) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency");
            }
            // Le rail n'existe que si le voyageur a activé son compte de versement : sans
            // lui, l'argent encaissé n'aurait aucune destination à la livraison.
            UserEntity traveler = userRepository.findById(announcement.getTravelerId()).orElse(null);
            if (traveler == null || !traveler.hasActiveMobileMoney()) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-not-available", "problem.mobile-money-not-available");
            }
            // Le compte de versement a sa propre devise, figée à son activation
            // (MobileMoneyAccountService#activate). Si elle ne correspond pas à celle de
            // l'annonce, le versement à la livraison serait rejeté par pawaPay une fois
            // l'argent déjà encaissé auprès de l'expéditeur — donc bloqué ici, en amont.
            if (!traveler.canReceiveMobileMoney(announcement.getCurrency())) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-currency-mismatch", "problem.mobile-money-currency-mismatch");
            }
        }

        // Zone CFA = pas un pays Stripe Connect (country_unsupported empirique) : le
        // versement au voyageur y est impossible, donc la carte est retirée avant même
        // de regarder les préférences de paiement de l'annonce. WAVE/ORANGE_MONEY sont
        // déjà tranchés au-dessus (retirés globalement, pas une question de devise).
        if (!CurrencyPaymentRails.allowsCode(announcement.getCurrency(), pm)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency");
        }

        if (pm == PaymentMethod.CASH
                && !announcement.getAcceptedPaymentMethods().contains(pm)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "cash-not-accepted", "problem.cash-not-accepted");
        }

        if (pm == PaymentMethod.STRIPE
                && !announcement.getAcceptedPaymentMethods().contains(pm)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "card-not-accepted", "problem.card-not-accepted");
        }

        return pm;
    }

    @Transactional(readOnly = true)
    public void assertSenderOwnsBid(UUID bidId, String firebaseUid) {
        BidEntity bid = findBid(bidId);
        UserEntity user = findUserByFirebaseUid(firebaseUid);
        if (!bid.getSenderId().equals(user.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-expediteur-confirmer-paiement");
        }
    }

    @Transactional(readOnly = true)
    public BidResponse getBidById(UUID bidId, String firebaseUid) {
        return getBidById(bidId, firebaseUid, true);
    }

    /**
     * Lecture d'un colis juste après que l'appelant l'a lui-même modifié.
     *
     * <p>Le masquage est délibérément levé ici : l'action vient d'aboutir, et une
     * annulation fait sortir le colis des statuts « transaction en cours », donc la
     * relecture gardée renverrait un 404 à celui qui vient d'annuler avec succès.
     * Signaler un échec pour une opération réussie serait pire que de rendre une
     * dernière fois l'état d'un colis auquel l'appelant est partie.
     */
    @Transactional(readOnly = true)
    public BidResponse getBidAfterOwnMutation(UUID bidId, String firebaseUid) {
        return getBidById(bidId, firebaseUid, false);
    }

    private BidResponse getBidById(UUID bidId, String firebaseUid, boolean applyBlockVisibility) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        UserEntity requester = findUserByFirebaseUid(firebaseUid);

        // Accessible by the traveler who owns the announcement, or the sender
        boolean isTraveler = announcement.getTravelerId().equals(requester.getId());
        boolean isSender = bid.getSenderId().equals(requester.getId());

        if (!isTraveler && !isSender) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.acces-autorise");
        }

        // Confidentialité v2 — si la contrepartie est masquée (blocage dans un sens ou dans
        // l'autre, hors transaction en cours), le colis devient introuvable. Même erreur
        // qu'un bid inexistant, jamais un 403 : un code distinct trahirait le blocage.
        UUID counterpartyId = isSender ? announcement.getTravelerId() : bid.getSenderId();
        if (applyBlockVisibility && blockVisibility.isHidden(requester.getId(), counterpartyId)) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found");
        }

        // FLUTTER-HS — une demande que l'appelant a retirée de sa liste (DELETE /bids/{id}/me)
        // ne doit pas revenir par une notification rouverte : même 404 qu'un colis inexistant,
        // comme getMyBids qui la filtre déjà. Le retrait est propre à chaque participant :
        // l'autre partie continue de voir le colis.
        if (applyBlockVisibility && isHiddenFor(bid, isSender, isTraveler)) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found");
        }

        UserEntity sender = userRepository.findById(bid.getSenderId()).orElse(null);
        return toResponse(bid, sender, requester.getId());
    }

    /** Le participant appelant a-t-il retiré ce colis de sa propre liste ? */
    private static boolean isHiddenFor(BidEntity bid, boolean isSender, boolean isTraveler) {
        return (isSender && bid.isDeletedBySender()) || (isTraveler && bid.isDeletedByTraveler());
    }

    /**
     * Numéro de la contrepartie d'un colis, révélé à la demande.
     *
     * <p>Point unique où un numéro sort du serveur pour un colis : le numéro ne voyage
     * plus dans les réponses de liste, il n'est lu dans Firebase que lorsque quelqu'un
     * veut réellement appeler. Trois conditions, toutes vérifiées ici :
     * l'appelant est partie au colis, le statut autorise la révélation, et l'accès est
     * journalisé — on peut donc dire qui a obtenu le numéro de qui, et quand.
     */
    // Transaction en écriture, et non readOnly : la révélation journalise un accès
    // dans audit_log. AuditService.log rejoint la transaction de l'appelant, donc un
    // readOnly ferait échouer l'INSERT ("cannot execute INSERT in a read-only
    // transaction") alors que la lecture, elle, aurait réussi.
    @Transactional
    public ContactPhoneResponse getCounterpartyPhone(UUID bidId, String firebaseUid) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        UserEntity requester = findUserByFirebaseUid(firebaseUid);

        boolean isTraveler = announcement.getTravelerId().equals(requester.getId());
        boolean isSender = bid.getSenderId().equals(requester.getId());
        if (!isTraveler && !isSender) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.acces-autorise-colis");
        }
        // Retour d'un colis annulé après remise : l'expéditeur doit pouvoir joindre le voyageur
        // pour le récupérer, et inversement (FLUTTER-FM).
        if (!ContactWindow.phoneVisible(bid, LocalDateTime.now(ZoneOffset.UTC))) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "phone-not-revealable", "problem.phone-not-revealable");
        }

        // La contrepartie : l'expéditeur voit le voyageur, le voyageur voit l'expéditeur.
        UUID counterpartyId = isSender ? announcement.getTravelerId() : bid.getSenderId();
        UserEntity counterparty = userRepository.findById(counterpartyId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.not-found.user"));

        // Réglage de confidentialité de la contrepartie : elle a choisi de n'être
        // joignable que par la messagerie Yadony. Vérifié ici, et pas seulement via le
        // booléen des DTO de liste, car cet endpoint est la seule autorité — un
        // client qui appellerait l'URL directement ne doit pas obtenir le numéro.
        if (counterparty.isHidePhoneNumber()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "phone-hidden-by-user", "problem.phone-hidden-by-user");
        }

        FirebaseContactService.Contact contact = firebaseContact.getContact(counterparty.getFirebaseUid());
        String phone;
        String verification;
        if (contact.phoneNumber() != null && !contact.phoneNumber().isBlank()) {
            phone = contact.phoneNumber();
            verification = "SMS";
        } else {
            var declared = declaredPhoneResolver.resolve(counterparty, contact);
            phone = declared.number();
            verification = declared.level() == com.yadony.api.auth.DeclaredPhoneLevel.YADONY_VERIFIED
                    ? "YADONY" : "NONE";
        }

        // Payload sans PII : le numéro lui-même ne doit pas atterrir dans audit_log.
        auditService.log("BID", bidId, "CONTACT_PHONE_REVEALED", requester.getId(),
                Map.of("counterpartyId", counterpartyId.toString(),
                        "status", bid.getStatus().name()));

        return new ContactPhoneResponse(phone, verification);
    }

    @Transactional(readOnly = true)
    public List<BidResponse> getBidsForAnnouncement(UUID announcementId, String firebaseUid) {
        AnnouncementEntity announcement = findAnnouncement(announcementId);
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        if (!announcement.getTravelerId().equals(traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.autorise-voir-demandes");
        }

        // Confidentialité v2 — les colis des expéditeurs bloqués (dans un sens ou dans
        // l'autre) disparaissent de la liste, sans trace ni compteur : le voyageur ne doit
        // pas pouvoir déduire qu'une demande a été filtrée.
        java.util.Set<UUID> hiddenSenderIds = blockVisibility.hiddenUserIdsFor(traveler.getId());

        List<BidEntity> visible = bidRepository.findByAnnouncementId(announcementId)
                .stream()
                .filter(b -> !b.isDeletedByTraveler())
                .filter(b -> !hiddenSenderIds.contains(b.getSenderId()))
                .filter(b -> b.getStatus() != BidStatus.AWAITING_PAYMENT
                          && !BidStatus.NEGOTIATION_ACTIVE.contains(b.getStatus()))
                .toList();
        // Les expéditeurs sont résolus en une seule requête (même approche que
        // getTravelerBids) : un findById par colis faisait N+1 sur la liste que le
        // voyageur ouvre le plus souvent. Un expéditeur absent (compte supprimé)
        // donne un sender null, comme avant.
        Map<UUID, UserEntity> sendersById = userRepository.findAllById(
                        visible.stream().map(BidEntity::getSenderId).distinct().toList())
                .stream().collect(Collectors.toMap(UserEntity::getId, u -> u));
        BidResponsePrefetch prefetch = prefetchFor(visible);
        return visible.stream()
                .map(b -> toResponse(b, sendersById.get(b.getSenderId()), traveler.getId(), prefetch))
                .toList();
    }

    // TTL courte (8 s, cf. CacheConfig) et volontairement SANS @CacheEvict : un
    // bid change de statut des DEUX côtés (expéditeur ET voyageur), et cette
    // méthode n'est appelée qu'avec l'id de l'un des deux — évincer sur mutation
    // demanderait de retrouver puis invalider la clé de l'AUTRE partie à chaque
    // point d'entrée (accept/reject/cancel/tracking...), ce qui est plus risqué
    // (un oubli = cache jamais invalidé) qu'une expiration courte assumée. Le
    // client tolère déjà ce délai (throttle 3 s sur le retour d'onglet).
    @Transactional(readOnly = true)
    @Cacheable(value = "bids-me", key = "#firebaseUid")
    public List<BidResponse> getMyBids(String firebaseUid) {
        UserEntity user = findUserByFirebaseUid(firebaseUid);
        List<BidEntity> mine = bidRepository.findBySenderId(user.getId())
                .stream()
                .filter(b -> !b.isDeletedBySender())
                .toList();
        // Un fil de négociation, ouvert ou clos, n'est pas un envoi : il vit dans
        // /bids/negotiations/me. Les fils clos (NEGOTIATION_CLOSED) remontaient
        // dans « Mes colis » sans puce de filtre qui les contienne (FLUTTER-4Q).
        List<BidEntity> shipments = mine.stream()
                .filter(b -> !BidStatus.NEGOTIATION_STATUSES.contains(b.getStatus()))
                .toList();
        // Lectures groupées : sans elles, ~10 requêtes par colis tenaient la connexion
        // jusqu'à 125 s sur 741 colis (YADONY-BACK-STAGING-W, cf. BidResponsePrefetch).
        BidResponsePrefetch prefetch = prefetchFor(shipments);
        return shipments.stream()
                // L'appelant est l'expéditeur : il reçoit ses numéros et liens de
                // suivi, et le téléphone de ses destinataires.
                .map(b -> toResponse(b, user, user.getId(), prefetch))
                .toList();
    }

    /** Plafond de {@code size} pour {@link #getMyBidsPage} : une page reste bornée quoi que demande le client. */
    static final int MY_BIDS_MAX_PAGE_SIZE = 50;

    /**
     * Version paginée de {@link #getMyBids} : {@code GET /bids/me?page=…}.
     *
     * <p>La liste complète coûte une dizaine de requêtes par colis (trajet, voyageur,
     * notes, annulations, grille, photos…) : 741 colis pesaient 1,47 Mo et des
     * milliers de requêtes au test de charge du 08/10/2026. Ici seule la page lue
     * est convertie.
     *
     * <p>{@code statuses} vide = tous les statuts de colis ; les discussions de prix
     * restent exclues même si le client les demande (elles vivent dans
     * {@code /bids/negotiations/me}). {@code announcementId} restreint au trajet,
     * pour le contrôle « déjà une demande sur ce trajet ».
     *
     * <p>{@code includeNegotiating} ajoute, en plus du filtre, les fils de négociation
     * encore OUVERTS (NEGOTIATING, jamais NEGOTIATION_CLOSED) : l'accueil signale ainsi
     * qu'une offre de prix est déjà envoyée sur un trajet (FLUTTER-GC). Opt-in, pour que
     * les autres lectures (Suivi, hub, compteurs) restent sans aucun fil.
     */
    @Transactional(readOnly = true)
    @Cacheable(value = "bids-me",
            key = "'page:' + #firebaseUid + ':' + #statuses + ':' + #announcementId + ':' + #page + ':' + #size"
                    + " + ':' + #includeNegotiating")
    public PageResponse<BidResponse> getMyBidsPage(String firebaseUid, Set<BidStatus> statuses,
                                                   UUID announcementId, int page, int size,
                                                   boolean includeNegotiating) {
        UserEntity user = findUserByFirebaseUid(firebaseUid);
        EnumSet<BidStatus> allowed = EnumSet.complementOf(EnumSet.copyOf(BidStatus.NEGOTIATION_STATUSES));
        if (statuses != null && !statuses.isEmpty()) {
            allowed.retainAll(statuses);
        }
        if (includeNegotiating) {
            allowed.addAll(BidStatus.NEGOTIATION_ACTIVE);
        }
        PageRequest pageable = PageRequest.of(Math.max(page, 0),
                Math.min(Math.max(size, 1), MY_BIDS_MAX_PAGE_SIZE));
        if (allowed.isEmpty()) {
            // Seuls des statuts de négociation demandés : rien à montrer, sans requête.
            return PageResponse.from(Page.empty(pageable));
        }
        Page<BidEntity> bids = bidRepository.findBySenderIdFiltered(user.getId(), allowed, announcementId, pageable);
        // L'appelant est l'expéditeur : mêmes champs que la liste complète.
        BidResponsePrefetch prefetch = prefetchFor(bids.getContent());
        return PageResponse.from(bids.map(b -> toResponse(b, user, user.getId(), prefetch)));
    }

    // Même rationale que getMyBids ci-dessus (données bilatérales, TTL courte).
    // Exception : accepter, refuser ou annuler une demande vide ces deux listes
    // (« /me »). Sans cela, la liste rechargée juste après l'action revenait
    // dans son ancien état (8 s), et la demande acceptée gardait son bouton
    // « Accepter » (FLUTTER-B9). L'autre partie, elle, attend au plus 8 s.
    @Transactional(readOnly = true)
    @Cacheable(value = "traveler-bids-me")
    public Page<BidResponse> getTravelerBids(String firebaseUid, String status, UUID announcementId, String q, int page, int size) {
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);
        BidStatus bidStatus = (status != null && !status.isBlank()) ? BidStatus.valueOf(status) : null;
        String qParam = (q != null && !q.isBlank()) ? q.trim() : null;
        Page<BidEntity> bids = bidRepository.findByTravelerIdFiltered(
                traveler.getId(), bidStatus, announcementId, qParam,
                BidStatus.NEGOTIATION_STATUSES, PageRequest.of(page, size));
        // Chaque colis doit afficher son EXPÉDITEUR réel (les champs sender.* du DTO),
        // pas le voyageur connecté. On résout les expéditeurs en une seule requête.
        Map<UUID, UserEntity> sendersById = userRepository.findAllById(
                        bids.getContent().stream().map(BidEntity::getSenderId).distinct().toList())
                .stream().collect(Collectors.toMap(UserEntity::getId, u -> u));
        BidResponsePrefetch prefetch = prefetchFor(bids.getContent());
        return bids.map(b -> toResponse(b, sendersById.get(b.getSenderId()), traveler.getId(), prefetch));
    }

    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public BidResponse acceptBid(UUID bidId, String firebaseUid) {
        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        requireTravelerOwnsAnnouncement(traveler, announcement);
        return doAcceptBid(bid, announcement, traveler);
    }

    /**
     * Variante système (déclenchée par une automatisation) : le travelerId est déjà
     * garanti propriétaire par construction (résolu depuis la règle d'automatisation
     * elle-même), donc pas de firebaseUid à résoudre — juste une vérification défensive
     * d'appartenance.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public BidResponse acceptBidBySystem(UUID bidId, UUID travelerId) {
        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(bid.getAnnouncementId())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        if (!announcement.getTravelerId().equals(travelerId)) {
            throw new IllegalStateException(
                    "Automation travelerId mismatch for announcement " + announcement.getId());
        }
        UserEntity traveler = userRepository.findById(travelerId)
                .orElseThrow(() -> new IllegalStateException("Traveler not found: " + travelerId));
        return doAcceptBid(bid, announcement, traveler);
    }

    private BidResponse doAcceptBid(BidEntity bid, AnnouncementEntity announcement, UserEntity traveler) {
        // Colis achat en ligne : pas d'acceptation sans l'adresse de réception du voyageur.
        if (bid.getParcelKind() == ParcelKind.SHOPPING) {
            shoppingGate.requireReceptionConsent(bid);
        }
        if (bid.getPaymentMethod() == PaymentMethod.MOBILE_MONEY) {
            // Le parcours mobile money accepte par POST /bids/{id}/mobile-money/accept, qui
            // crée le paiement en attente dans la même transaction (comme accept-with-commission
            // pour le cash). Ce chemin exigerait PAYMENT_ESCROWED, que ce bid n'atteint jamais.
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "mobile-money-accept-endpoint", "problem.mobile-money-accept-endpoint");
        }

        requireBidStatus(bid, BidStatus.PAYMENT_ESCROWED);

        // L'autorisation carte ne vit qu'environ 7 jours : passé ce délai, la capture de
        // l'acceptation échouerait et le colis serait transporté sans argent derrière lui.
        // On refuse ici ; l'expéditeur est prévenu et peut repayer (la demande est éteinte par
        // le webhook payment_intent.canceled, ou ici par l'âge si le webhook tarde).
        if (bid.getPaymentMethod() == null || bid.getPaymentMethod().isCardEscrow()) {
            if (paymentService.isCardAuthorizationLost(bid.getId())) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT,
                        "payment-authorization-expired", "problem.payment-authorization-expired");
            }
        }

        // FLUTTER-GA : la date limite de dépôt n'était vérifiée qu'à la création de la
        // demande. Acceptée après coup, la demande devenait un colis à remettre à un
        // voyageur qui n'en attendait plus. HandoverDeadlineExpiryScheduler l'éteindra
        // (remboursement intégral) ; d'ici là, l'acceptation est refusée.
        HandoverDeadlineRules.assertNotPassed(announcement);

        if (announcement.getStatus() == AnnouncementStatus.IN_PROGRESS
                || announcement.getStatus() == AnnouncementStatus.COMPLETED
                || announcement.getStatus() == AnnouncementStatus.CANCELLED
                || announcement.getStatus() == AnnouncementStatus.REMOVED_BY_ADMIN) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-accepting", "problem.announcement-not-accepting");
        }

        // Place restante relue sous le verrou du trajet : 409 capacity-insufficient (kilos) ou
        // insufficient-volume (trajet au m³) si un autre colis l'a prise depuis la réservation.
        TripCapacity.assertAcceptable(announcement, bid);

        // Règle de versement figée à cet instant (bateau, interrupteur, transporteur vérifié).
        payoutTriggerPolicy.freeze(bid, announcement, traveler);
        bid.setStatus(BidStatus.ACCEPTED);
        if (bid.getQrToken() == null) {
            bid.setQrToken(UUID.randomUUID().toString());
        }
        if (bid.getTrackingNumber() == null) {
            bid.setTrackingNumber(TrackingNumbers.random());
        }
        if (bid.getTrackingToken() == null) {
            bid.setTrackingToken(java.util.UUID.randomUUID().toString());
        }
        TripCapacity.reserve(announcement, bid);
        announcementRepository.save(announcement);
        bid.applyHandoverFrom(announcement);
        bidRepository.save(bid);

        auditService.log("BID", bid.getId(), "BID_ACCEPTED", traveler.getId(),
                Map.<String, Object>of("announcementId", announcement.getId().toString(),
                       "weightKg", bid.getWeightKg() != null ? bid.getWeightKg().toString() : "null",
                       "payoutTrigger", bid.getPayoutTrigger().name()));

        eventPublisher.publishEvent(new BidAcceptedEvent(
                bid.getId(), bid.getSenderId(), traveler.getId(), announcement.getId(),
                bid.getPaymentMethod() != null && bid.getPaymentMethod().isMobileMoney(),
                bid.getParcelKind() == ParcelKind.SHOPPING));

        return toResponse(bid, userRepository.findById(bid.getSenderId()).orElse(null), traveler.getId());
    }

    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public BidResponse rejectBid(UUID bidId, String firebaseUid, BidRejectRequest request) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        requireTravelerOwnsAnnouncement(traveler, announcement);
        return doRejectBid(bid, announcement, traveler, request, false);
    }

    /**
     * Variante système (déclenchée par une automatisation) : le travelerId est déjà
     * garanti propriétaire par construction (résolu depuis la règle d'automatisation
     * elle-même), donc pas de firebaseUid à résoudre — juste une vérification défensive
     * d'appartenance.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public BidResponse rejectBidBySystem(UUID bidId, UUID travelerId, String reason) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        if (!announcement.getTravelerId().equals(travelerId)) {
            throw new IllegalStateException(
                    "Automation travelerId mismatch for announcement " + announcement.getId());
        }
        UserEntity traveler = userRepository.findById(travelerId)
                .orElseThrow(() -> new IllegalStateException("Traveler not found: " + travelerId));
        return doRejectBid(bid, announcement, traveler, new BidRejectRequest(reason), true);
    }

    private BidResponse doRejectBid(BidEntity bid, AnnouncementEntity announcement,
                                    UserEntity traveler, BidRejectRequest request,
                                    boolean systemInitiated) {
        // Tout mode hors escrow carte (espèces, mobile money pawaPay, legacy) naît PENDING et
        // n'atteint JAMAIS PAYMENT_ESCROWED : le refus se fait depuis PENDING. Un prédicat sur
        // l'énumération plutôt qu'une liste : la liste écrite à la main avait oublié
        // MOBILE_MONEY, rendant tout refus d'un bid mobile money impossible (409 systématique)
        // et ouvrant à tort le rematch (ci-dessous, même booléen) d'un colis jamais payé.
        boolean isOffPlatformPending =
                !bid.getPaymentMethod().isCardEscrow() && bid.getStatus() == BidStatus.PENDING;
        if (!isOffPlatformPending) {
            requireBidStatus(bid, BidStatus.PAYMENT_ESCROWED);
        }

        BidStatus statusBeforeReject = bid.getStatus();
        bid.setStatus(BidStatus.REJECTED);
        if (request != null) {
            // Un refus manuel ne garde qu'un motif de la liste fermée (FLUTTER-AF) : le texte
            // libre des anciennes versions de l'app n'était jamais montré à l'expéditeur.
            // Les refus automatiques gardent leur motif interne.
            if (systemInitiated) {
                bid.setRejectionReason(request.reason());
            } else {
                BidRejectionReason code = BidRejectionReason.parse(request.reason());
                bid.setRejectionReason(code == null ? null : code.name());
            }
        }
        bidRepository.save(bid);

        auditService.log("BID", bid.getId(), "BID_REJECTED", traveler.getId(),
                Map.of("reason", String.valueOf(bid.getRejectionReason())));

        // Rematch éligible uniquement si l'action vient d'un humain (pas d'une
        // automatisation système) et que le bid était réellement payé (pas un
        // simple refus d'une demande cash encore PENDING, jamais confirmée).
        boolean rematchEligible = !systemInitiated && !isOffPlatformPending;
        eventPublisher.publishEvent(new BidRejectedEvent(
                bid.getId(), bid.getSenderId(), bid.getRejectionReason(),
                bid.getAnnouncementId(), rematchEligible, statusBeforeReject));

        return toResponse(bid, userRepository.findById(bid.getSenderId()).orElse(null), traveler.getId());
    }

    @Transactional
    public BidResponse confirmPresence(UUID bidId, String firebaseUid) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        requireTravelerOwnsAnnouncement(traveler, announcement);

        if (bid.getStatus() != BidStatus.ACCEPTED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "bid-not-accepted", "problem.bid-not-accepted");
        }

        bid.setVoyageurConfirmed(true);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "PRESENCE_CONFIRMED", traveler.getId(), Map.of());

        return toResponse(bid, userRepository.findById(bid.getSenderId()).orElse(null), traveler.getId());
    }

    /**
     * Statuts qu'un participant (expéditeur ou voyageur) peut annuler par {@link #cancelBid} : demande en cours, à
     * payer, en négociation, payée, acceptée ou remise (la remise reste soumise au verrou du départ). En transit : 409
     * {@code cancel-locked} (verrou D3). Tout autre statut (annulé, refusé, terminé, arrivé, colis refusé, absent,
     * expiré, négociation close) est terminé : 409 {@code invalid-status}, sans écriture ni événement.
     */
    static final Set<BidStatus> PARTICIPANT_CANCELLABLE_STATUSES = EnumSet.of(BidStatus.PENDING,
            BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.AWAITING_PAYMENT,
            BidStatus.NEGOTIATING);

    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public BidResponse cancelBid(UUID bidId, String firebaseUid) {
        return cancelBid(bidId, firebaseUid, null);
    }

    /**
     * @param shownAnnouncementId trajet que l'écran montrait ({@code null} : sans contrôle). Un achat resté à quai
     *                            s'annule sans frais ; si le voyageur vient de l'ajouter à un autre voyage, l'annulation
     *                            suivrait les règles ordinaires sans que le client l'ait su : 409
     *                            {@code shopping-moved-to-next-trip}, rien n'est écrit.
     */
    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public BidResponse cancelBid(UUID bidId, String firebaseUid, UUID shownAnnouncementId) {
        // Verrou du colis : sérialisé avec la confirmation de livraison (TrackingService) et
        // l'annulation admin ; le statut testé ci-dessous est celui relu sous verrou.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = findBid(bidId);
        UserEntity caller = findUserByFirebaseUid(firebaseUid);

        AnnouncementEntity announcement =
                announcementRepository.findById(bid.getAnnouncementId()).orElse(null);

        // L'annulation d'un bid avant remise est ouverte à l'expéditeur ET au
        // voyageur (qui peut se désister d'un colis déjà accepté, paiement en
        // séquestre). Le verrou D3 reste l'autorité sur les statuts annulables ;
        // l'annulation après remise (HANDED_OVER) passe par cancel-after-handover.
        boolean isSender = bid.getSenderId().equals(caller.getId());
        boolean isTraveler = announcement != null
                && announcement.getTravelerId().equals(caller.getId());
        if (!isSender && !isTraveler) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.autorise-annuler");
        }
        if (shownAnnouncementId != null && !shownAnnouncementId.equals(bid.getAnnouncementId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-moved-to-next-trip",
                    "problem.shopping-moved-to-next-trip");
        }

        // Liste fermée des statuts annulables par un participant (D2) : un colis refusé, absent, expiré ou dont la
        // négociation est close est terminé (409), il ne bascule jamais en CANCELLED en republiant ses événements.
        // IN_TRANSIT passe : le verrou D3 (CancellationGuard) le refuse avec son propre code (cancel-locked).
        if (!PARTICIPANT_CANCELLABLE_STATUSES.contains(bid.getStatus()) && bid.getStatus() != BidStatus.IN_TRANSIT) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-status", "problem.invalid-status.impossible-annuler-termine");
        }

        // Achat en ligne reçu conforme : l'expéditeur n'annule plus (409), avant toute écriture.
        com.yadony.api.cancellation.CancellationGuard.assertSenderMayCancelShopping(bid, isSender && !isTraveler,
                shoppingGate);
        // Verrou D3 : pas d'annulation en transit ni après le départ réel (colis remis).
        com.yadony.api.cancellation.CancellationGuard.assertCancellable(bid, announcement);
        // Colis payé au dépôt dont le transporteur a déjà reçu l'argent : aucun remboursement automatique (409
        // deposit-paid-no-refund), le support ouvre un litige.
        com.yadony.api.cancellation.CancellationGuard.assertNoRefundAfterDepositPayout(bid, depositPayouts);

        BidStatus statusBeforeCancel = bid.getStatus();

        restoreCapacityIfNeeded(bid, announcement);

        bid.setStatus(BidStatus.CANCELLED);
        bidRepository.save(bid);

        String reason = isTraveler ? "CANCELLED_BY_TRAVELER" : BidRejectedEvent.REASON_CANCELLED_BY_SENDER;
        auditService.log("BID", bidId, "BID_CANCELLED", caller.getId(),
                Map.of("actor", isTraveler ? "TRAVELER" : "SENDER"));

        // Rembourse l'expéditeur (séquestre libéré via RefundProcessor) et notifie,
        // quel que soit l'acteur de l'annulation. Rematch éligible uniquement si
        // c'est le voyageur qui se désiste d'un transport déjà confirmé (bid payé
        // ou accepté) — pas un simple retrait de demande encore PENDING, et pas
        // une annulation côté expéditeur.
        boolean rematchEligible = isTraveler
                && (statusBeforeCancel == BidStatus.ACCEPTED
                    || statusBeforeCancel == BidStatus.PAYMENT_ESCROWED);
        eventPublisher.publishEvent(new BidRejectedEvent(
                bid.getId(), bid.getSenderId(), reason,
                bid.getAnnouncementId(), rematchEligible, statusBeforeCancel));
        // Fiabilité (FLUTTER-E4/E0/E6) : décidée côté cancellation/, qui a besoin du statut
        // d'avant l'annulation, connu de cette seule transaction.
        eventPublisher.publishEvent(new BidCancelledByParticipantEvent(
                bid.getId(), bid.getAnnouncementId(), caller.getId(), isTraveler,
                statusBeforeCancel, bid.getPaymentMethod()));

        UserEntity senderUser = isSender
                ? caller
                : userRepository.findById(bid.getSenderId()).orElse(null);
        return toResponse(bid, senderUser, caller.getId());
    }

    /** Si le bid était déjà accepté ou remis, ou en attente de paiement mobile money, on rend
     *  le kilo au voyageur (sauf pour KG_FREE où la capacité n'est jamais décrémentée).
     *
     *  <p><b>Invariant à préserver par tout appelant qui fait transiter un bid vers
     *  {@code AWAITING_PAYMENT} en {@code MOBILE_MONEY}</b> : cette méthode part du principe
     *  que la capacité a déjà été prélevée à ce moment-là (contrairement au rail carte, où
     *  {@code AWAITING_PAYMENT} précède l'acceptation et ne réserve jamais rien — cf. le
     *  {@code awaitingMobileMoney} ci-dessous, absent du cas carte). Cette méthode elle-même
     *  ne vérifie ni ne garantit rien de tel : si un futur chemin fait naître un bid
     *  {@code AWAITING_PAYMENT MOBILE_MONEY} sans avoir décrémenté la capacité au même
     *  instant, cette méthode restituera au voyageur une capacité qu'il n'a jamais cédée
     *  (surréservation silencieuse de la soute). C'est pourquoi l'accord d'une négociation en
     *  mobile money ({@link BidNegotiationService#accept}) ne pose jamais ce statut lui-même :
     *  il délègue à {@code MobileMoneyBidPaymentService#acceptBid} (via {@link BidNegotiationMobileMoneyPort}), qui réserve la capacité
     *  dans la même transaction.
     *
     *  <p>Volontairement muet sur IN_TRANSIT/ARRIVED : ses appelants
     *  ({@link #cancelBid} via CancellationGuard, {@link #cancelBidForDeletedSender}
     *  via CANCELLABLE_BID_STATUSES, {@link #refuseParcel} limité à ACCEPTED/HANDED_OVER)
     *  refusent déjà ces statuts en amont. */
    private void restoreCapacityIfNeeded(BidEntity bid, AnnouncementEntity announcement) {
        boolean awaitingMobileMoney = bid.getStatus() == BidStatus.AWAITING_PAYMENT
                && bid.getPaymentMethod() == PaymentMethod.MOBILE_MONEY;
        if (bid.getStatus() != BidStatus.ACCEPTED && bid.getStatus() != BidStatus.HANDED_OVER
                && !awaitingMobileMoney) {
            return;
        }
        if (announcement == null) {
            return;
        }
        // Condition combinée portée par l'entité (voir AnnouncementEntity#releaseCapacity) :
        // deux gardes séparées permettaient à un bid de grille SANS poids sur une annonce FULL
        // de la rebasculer ACTIVE sans qu'aucun kilo ne soit rendu — un trajet réellement à
        // zéro kilo disponible réapparaissait alors en recherche. Trajet au m³ : son volume (TripCapacity).
        if (TripCapacity.release(announcement, bid)) {
            announcementRepository.save(announcement);
        }
    }

    /** Statuts pour lesquels {@link #cancelBidForDeletedSender} agit encore. Exposé pour que
     *  {@link AccountDeletionListener} sélectionne EXACTEMENT les bids que ce service traitera —
     *  deux listes séparées divergeraient en silence (bids chargés puis ignorés, ou l'inverse). */
    static final List<BidStatus> CANCELLABLE_BID_STATUSES = List.of(
            BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED,
            BidStatus.AWAITING_PAYMENT, BidStatus.NEGOTIATING);

    /**
     * Annulation système d'un bid suite à la suppression du compte de son expéditeur
     * (AccountFinalizationService / AccountDeletionListener) — l'expéditeur n'a plus de
     * session live, donc pas d'ownership/firebaseUid à vérifier ici (contrairement à
     * {@link #cancelBid}). Réutilise le même cœur (restitution kg + BidRejectedEvent, donc
     * refund via {@code payments.BidRejectedEventListener} et notification du sender) sans
     * jamais toucher à l'annonce d'un tiers ni générer de rematch (pas éligible pour un
     * simple retrait de demande, cf. {@link #cancelBid}).
     * Idempotent : no-op si le bid n'existe plus ou n'est déjà plus dans un statut annulable.
     */
    @Transactional
    @CacheEvict(value = "announcements-search", allEntries = true)
    public void cancelBidForDeletedSender(UUID bidId) {
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null || !CANCELLABLE_BID_STATUSES.contains(bid.getStatus())) {
            return;
        }

        AnnouncementEntity announcement =
                announcementRepository.findById(bid.getAnnouncementId()).orElse(null);

        restoreCapacityIfNeeded(bid, announcement);

        BidStatus statusBeforeCancel = bid.getStatus();
        bid.setStatus(BidStatus.CANCELLED);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "BID_CANCELLED", bid.getSenderId(),
                Map.of("actor", "SENDER_ACCOUNT_DELETED"));

        eventPublisher.publishEvent(new BidRejectedEvent(
                bid.getId(), bid.getSenderId(), "SENDER_ACCOUNT_DELETED",
                bid.getAnnouncementId(), false, statusBeforeCancel));
    }

    /**
     * Annulation par le système d'un colis accepté, sans acteur, avec remboursement intégral : un achat en ligne
     * reporté depuis plus de {@code deferralMaxDays} jours ({@code shopping/}). Même effet que {@link #cancelBid} sur
     * un colis {@code ACCEPTED} : statut {@code CANCELLED}, audit {@code BID_CANCELLED} (acteur nul), puis
     * {@link BidRejectedEvent} (sans rematch), qui déclenche le remboursement par {@code payments.RefundProcessor}, la
     * libération d'un code promo et le reste. Différences voulues : aucune retenue ({@code SenderCancellationFeeRecorder}
     * n'écoute que {@link BidCancelledByParticipantEvent}, non publié ici) et aucun compteur de fiabilité (l'annulation
     * n'est celle de personne). La capacité n'est rendue que si le trajet est encore à venir : un trajet parti ne doit
     * pas réapparaître en recherche (même règle que l'annulation par l'équipe).
     *
     * <p>Idempotent : sans effet si le colis n'existe plus ou n'est plus {@code ACCEPTED} (déjà annulé, livré...).
     */
    @Transactional
    @CacheEvict(value = {"announcements-search", "traveler-bids-me", "bids-me"}, allEntries = true)
    public void cancelBySystem(UUID bidId, String reason) {
        // Verrou du colis : sérialisé avec la confirmation de livraison, l'annulation de l'expéditeur et celle de l'équipe.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = bidRepository.findById(bidId).orElse(null);
        if (bid == null || bid.getStatus() != BidStatus.ACCEPTED) {
            return;
        }
        AnnouncementEntity announcement =
                announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        if (announcement != null
                && !com.yadony.api.cancellation.CancellationGuard.hasDeparted(announcement)
                && (announcement.getStatus() == AnnouncementStatus.ACTIVE
                    || announcement.getStatus() == AnnouncementStatus.FULL)) {
            restoreCapacityIfNeeded(bid, announcement);
        }

        bid.setStatus(BidStatus.CANCELLED);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "BID_CANCELLED", null, Map.of("actor", "SYSTEM", "reason", reason));

        eventPublisher.publishEvent(new BidRejectedEvent(
                bid.getId(), bid.getSenderId(), reason, bid.getAnnouncementId(), false, BidStatus.ACCEPTED));
    }

    @Transactional
    public void hideBidForSender(UUID bidId, String firebaseUid) {
        BidEntity bid = findBid(bidId);
        UserEntity sender = findUserByFirebaseUid(firebaseUid);

        if (!bid.getSenderId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.autorise-masquer");
        }

        bid.setDeletedBySender(true);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "BID_HIDDEN_BY_SENDER", sender.getId(), Map.of());
    }

    @Transactional
    public void hideBidForTraveler(UUID bidId, String firebaseUid) {
        BidEntity bid = findBid(bidId);
        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);

        if (!announcement.getTravelerId().equals(traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.autorise-effectuer-action");
        }

        if (bid.getStatus() != BidStatus.REJECTED && bid.getStatus() != BidStatus.CANCELLED) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-bid-status", "problem.invalid-bid-status.seules-demandes-refusees-annulees");
        }

        bid.setDeletedByTraveler(true);
        bidRepository.save(bid);

        auditService.log("BID", bidId, "BID_DISMISSED_BY_TRAVELER", traveler.getId(), Map.of());
    }

    // Called by scheduler — no auth check, transaction managed internally
    // Story 9.4 — Refus de colis par le voyageur lors de l'inspection
    @Transactional
    public BidResponse refuseParcel(UUID bidId, String firebaseUid,
                                    String reason, String refusalPhotoUrl) {
        UserEntity traveler = findUserByFirebaseUid(firebaseUid);
        // Verrou du colis avant sa lecture (comme cancelBid) : sérialisé avec le versement au dépôt, qui verrouille le
        // colis avant son claim ; le statut et la règle testés ci-dessous sont ceux relus sous verrou.
        bidRepository.lockForUpdate(bidId);
        BidEntity bid = findBid(bidId);

        AnnouncementEntity announcement = findAnnouncement(bid.getAnnouncementId());
        requireTravelerOwnsAnnouncement(traveler, announcement);

        if (bid.getStatus() != BidStatus.ACCEPTED && bid.getStatus() != BidStatus.HANDED_OVER) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-bid-status", "problem.invalid-bid-status.refus-colis-possible-envoi");
        }
        // Le refus sert à l'inspection au moment de la remise. Le scan TRANSIT, qui
        // le fermait, est facultatif : même fenêtre que l'annulation, fermée au départ.
        if (bid.getStatus() == BidStatus.HANDED_OVER
                && com.yadony.api.cancellation.CancellationGuard.hasDeparted(announcement)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "parcel-refusal-locked", "problem.parcel-refusal-locked");
        }
        // Achat en ligne : le refus suit un problème signalé à la réception (conception, § 7 bis). Sans lui, refuser serait
        // un retrait gratuit hors de la fiabilité du voyageur, qui se retire par l'annulation (avant réception) ou par
        // l'annulation après remise (reçu conforme), toutes deux comptées. 409, avant toute écriture.
        if (bid.getParcelKind() == ParcelKind.SHOPPING && shoppingGate != null
                && !shoppingGate.hasProblemReported(bidId)) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-refusal-requires-problem",
                    "problem.shopping-refusal-requires-problem");
        }
        // Colis payé au dépôt dont le transporteur a déjà reçu l'argent : refuser le colis rembourserait l'expéditeur
        // après ce versement. 409 deposit-paid-no-refund, le support ouvre un litige.
        com.yadony.api.cancellation.CancellationGuard.assertNoRefundAfterDepositPayout(bid, depositPayouts);

        // Le colis refusé rend sa place au trajet, comme une annulation (restoreCapacityIfNeeded) :
        // ses kilos restaient prélevés, et un trajet FULL le restait. Seul endroit où la capacité
        // revient ; AnnouncementCompletionListener ne décide ensuite que de la clôture du trajet.
        // Après le départ, rien à rendre : le trajet n'est plus réservable.
        if (!com.yadony.api.cancellation.CancellationGuard.hasDeparted(announcement)) {
            restoreCapacityIfNeeded(bid, announcement);
        }

        bid.setStatus(BidStatus.PARCEL_REFUSED);
        bid.setRefusalReason(reason);
        bid.setRefusalPhotoUrl(refusalPhotoUrl);
        bidRepository.save(bid);

        UserEntity sender = userRepository.findById(bid.getSenderId()).orElse(null);
        // Colis refusé après un supplément refusé ou expiré, ou pendant qu'il attend la réponse de
        // l'expéditeur : l'écart de prix est réglé par le refus, l'expéditeur n'est pas sanctionné
        // (décisions du propriétaire du 19/10/2026). La demande ouverte est fermée par la fin du colis.
        // Colis achat en ligne : l'expéditeur n'a pas choisi ce que le marchand envoie (article manquant, différent,
        // abîmé, interdit), le refus ne compte jamais contre lui.
        if (sender != null && bid.getParcelKind() != ParcelKind.SHOPPING
                && !supplementSummary.excusesParcelRefusal(bid.getId())) {
            sender.setRefusedCount(sender.getRefusedCount() + 1);
            userRepository.save(sender);
        }

        eventPublisher.publishEvent(new com.yadony.api.matching.events.ParcelRefusedEvent(
                bid.getId(), traveler.getId(), bid.getSenderId(), reason));

        auditService.log("BID", bid.getId(), "PARCEL_REFUSED", traveler.getId(),
                Map.of("reason", reason != null ? reason : "",
                        "senderId", bid.getSenderId().toString()));

        return toResponse(bid, sender, traveler.getId());
    }

    /** Upload une photo de colis pour le sender courant ; renvoie la clé S3. */
    public String uploadBidPhoto(String firebaseUid, MultipartFile file) {
        UserEntity sender = findUserByFirebaseUid(firebaseUid);
        return bidPhotoService.uploadPhoto(sender.getId(), file);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Délègue à {@link UserEntity#publicDisplayName()} : « Prénom N. », sinon le username.
     *
     * <p>Cette méthode retournait {@code null} pour un compte sans prénom, et le client
     * affichait alors « Expéditeur » sur l'écran « À traiter » : deux demandes de deux
     * personnes différentes y portaient le même nom. Elle rendait par ailleurs le patronyme
     * entier, là où tous les autres écrans l'abrègent.
     */
    private String buildSenderName(UserEntity user) {
        if (user == null) return null;
        return user.publicDisplayName();
    }

    private UserEntity findUserByFirebaseUid(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));
    }

    private AnnouncementEntity findAnnouncement(UUID id) {
        return announcementRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
    }

    private BidEntity findBid(UUID id) {
        return bidRepository.findById(id)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));
    }

    private void requireTravelerOwnsAnnouncement(UserEntity traveler, AnnouncementEntity announcement) {
        if (!announcement.getTravelerId().equals(traveler.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.autorise-effectuer-action");
        }
    }

    private void requireBidStatus(BidEntity bid, BidStatus expected) {
        if (bid.getStatus() != expected) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invalid-bid-status", "problem.invalid-bid-status.action-possible-statut", bid.getStatus());
        }
    }

    /** Package-private : réutilisé par {@link BidNegotiationService} pour horodater
     *  la signature du disclaimer à l'ouverture d'un fil de négociation. */
    String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String[] parts = forwarded.split(",");
            // Use the last value added by the trusted proxy — the client cannot spoof it
            return parts[parts.length - 1].trim();
        }
        return request.getRemoteAddr();
    }

    BidResponse toResponse(BidEntity bid, UserEntity sender) {
        return toResponse(bid, sender, null);
    }

    /**
     * Statuts où l'expéditeur lit le téléphone du magasin de départ (revue finale, point 10) : colis encore dans la
     * course, de l'acceptation à l'arrivée. Un colis annulé, refusé, expiré ou livré n'a plus à appeler le magasin.
     */
    private static final java.util.Set<BidStatus> DEPARTURE_STORE_PHONE_STATUSES = java.util.EnumSet.of(
            BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    /** Statuts de bid pour lesquels {@code arrivalInstructions} (adresse/point de
     *  retrait du voyageur) est servi à l'expéditeur. Exclut les issues mortes
     *  REJECTED / CANCELLED / PARCEL_REFUSED / EXPIRED / NO_SHOW. Reprend
     *  {@link BidStatus#PHONE_VISIBLE_STATUSES} en y ajoutant les statuts
     *  antérieurs à l'acceptation (pas encore de numéro à révéler, mais le point
     *  de retrait n'a pas de raison d'être masqué plus tôt). */
    private static final java.util.Set<BidStatus> ARRIVAL_INSTRUCTIONS_VISIBLE_STATUSES;

    static {
        java.util.EnumSet<BidStatus> arrivalVisible = java.util.EnumSet.of(
                BidStatus.AWAITING_PAYMENT, BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED);
        arrivalVisible.addAll(BidStatus.PHONE_VISIBLE_STATUSES);
        ARRIVAL_INSTRUCTIONS_VISIBLE_STATUSES = arrivalVisible;
    }

    /** Statuts où le voyageur a physiquement le colis ou l'a déjà livré : le numéro
     *  de suivi lui est alors servi. Avant (ACCEPTED, en attente de remise), c'est
     *  l'expéditeur qui le lui communique au moment de la remise. Relu par
     *  {@code AssistantParcelDirectory} : l'assistant ne doit pas en dire plus que la fiche. */
    static final java.util.Set<BidStatus> TRACKING_NUMBER_VISIBLE_TO_TRAVELER_STATUSES;

    static {
        java.util.EnumSet<BidStatus> numberVisible = java.util.EnumSet.of(BidStatus.COMPLETED);
        numberVisible.addAll(BidStatus.EN_ROUTE);
        TRACKING_NUMBER_VISIBLE_TO_TRAVELER_STATUSES = numberVisible;
    }

    /** Valeurs programmatiques (non-libres) de {@code CancellationEntity.reason} écrites par les
     * flux HANDOVER qui n'annulent PAS le trajet entier et n'ouvrent pas droit au rematch
     * (no-show expéditeur) — cf. {@code CancellationService#reportSenderNoShow}. Sert à exclure
     * ces cancellations quand on détecte la cancellation "trajet annulé" pour
     * {@link BidResponse#tripCancellationId()} : `reason` y est du texte libre saisi par le
     * voyageur, donc on ne peut identifier positivement "trajet annulé" que par élimination des
     * seules autres valeurs jamais écrites sur une cancellation HANDOVER. L'annulation après
     * remise ouvre désormais droit au rematch : cf. {@link #REMATCH_BID_REASONS}. */
    private static final java.util.Set<String> NON_TRIP_HANDOVER_REASONS = java.util.Set.of(
            CancellationReason.SENDER_NO_SHOW.name());

    /** Reasons de {@code CancellationEntity.reason} écrites par le flux "rematch bid-only"
     * (voyageur annule le transport d'un bid payé, ou refuse une demande payée) — le trajet
     * (l'annonce) N'est PAS annulé dans ces cas, seul ce bid l'est. Contrairement à
     * {@link #NON_TRIP_HANDOVER_REASONS}, ces cancellations ouvrent quand même droit au
     * rematch : cf. {@code BidLostRematchListener}. */
    private static final java.util.Set<String> REMATCH_BID_REASONS = java.util.Set.of(
            CancellationReason.BID_CANCELLED_BY_TRAVELER.name(),
            CancellationReason.BID_REJECTED_AFTER_PAYMENT.name(),
            // L'expéditeur s'est retiré après le report du trajet : autres trajets proposés.
            CancellationReason.TRIP_RESCHEDULE_WITHDRAWN.name(),
            // Annulation après remise, par l'un ou l'autre, ou colis remis d'un trajet annulé :
            // trajets proposés pour renvoyer le colis une fois récupéré.
            CancellationReason.SENDER_CANCEL_AFTER_HANDOVER.name(),
            CancellationReason.TRAVELER_CANCEL_AFTER_HANDOVER.name());

    /** Numéro du destinataire servi au voyageur : seulement une fois le colis retiré
     *  ({@link BidStatus#RECIPIENT_PHONE_VISIBLE_TO_TRAVELER_STATUSES}), sinon null. */
    static String recipientPhoneForTraveler(String phone, BidStatus status) {
        if (phone == null) return null;
        return BidStatus.RECIPIENT_PHONE_VISIBLE_TO_TRAVELER_STATUSES.contains(status) ? phone : null;
    }

    /**
     * Le numéro de cet utilisateur est-il communicable pour ce statut ? Ne lit rien
     * dans Firebase : le client reçoit un booléen pour décider d'afficher son bouton
     * d'appel, et ne demande le numéro qu'au tap (cf. {@link #getCounterpartyPhone}).
     *
     * <p>Faux aussi lorsque l'utilisateur a masqué son numéro dans ses réglages de
     * confidentialité : le bouton d'appel disparaît alors chez la contrepartie, mais
     * la messagerie Yadony reste ouverte. Le booléen et {@link #getCounterpartyPhone}
     * appliquent la même règle — le second est l'autorité, celui-ci n'est qu'un
     * indice d'affichage.
     */
    private static boolean phoneAvailableForBid(UserEntity user, BidEntity bid) {
        // Statuts PHONE_VISIBLE_STATUSES, ou retour d'un colis annulé après remise (FLUTTER-FM).
        return user != null && !user.isHidePhoneNumber()
                && ContactWindow.phoneVisible(bid, LocalDateTime.now(ZoneOffset.UTC));
    }

    BidResponse toResponse(BidEntity bid, UserEntity sender, UUID callerId) {
        return toResponse(bid, sender, callerId, null);
    }

    /**
     * Charge en lots ce que {@link #toResponse} lit pour chaque colis d'une liste. Le
     * trajet, le voyageur et le destinataire inscrit sont chargés dans le contexte de
     * persistance (les {@code findById} de la conversion les y trouvent sans requête) ;
     * le reste est rangé dans {@link BidResponsePrefetch}. À appeler dans la transaction
     * de la lecture.
     */
    BidResponsePrefetch prefetchFor(Collection<BidEntity> bids) {
        List<UUID> bidIds = bids.stream().map(BidEntity::getId).toList();
        List<AnnouncementEntity> announcements = BidResponsePrefetch.loadInChunks(
                bids.stream().map(BidEntity::getAnnouncementId).filter(java.util.Objects::nonNull).toList(),
                announcementRepository::findAllById);
        Map<UUID, com.yadony.api.matching.reception.BidRecipientLinkEntity> links = new HashMap<>();
        BidResponsePrefetch.loadInChunks(bidIds, recipientLinkRepository::findByBidIdIn)
                .forEach(l -> links.putIfAbsent(l.getBidId(), l));
        java.util.Set<UUID> userIds = new java.util.HashSet<>();
        announcements.forEach(a -> userIds.add(a.getTravelerId()));
        links.values().forEach(l -> userIds.add(l.getRecipientUserId()));
        // Comptes désignés par identifiant (identifiant actuel servi à l'expéditeur), lien ou non.
        bids.forEach(b -> userIds.add(b.getRecipientUserId()));
        userIds.remove(null);
        BidResponsePrefetch.loadInChunks(userIds, userRepository::findAllById);

        java.util.Set<String> raterPairs = new java.util.HashSet<>();
        BidResponsePrefetch.loadInChunks(bidIds, ratingRepository::findByBidIdIn).stream()
                .filter(r -> r.getRaterId() != null)
                .forEach(r -> raterPairs.add(BidResponsePrefetch.pairKey(r.getBidId(), r.getRaterId())));
        Map<UUID, List<CancellationEntity>> cancellations =
                BidResponsePrefetch.loadInChunks(bidIds, cancellationRepository::findAllByBidIdIn).stream()
                        .collect(Collectors.groupingBy(CancellationEntity::getBidId));
        Map<UUID, List<BidGridItemEntity>> gridItems =
                BidResponsePrefetch.loadInChunks(bidIds, bidGridItemRepository::findByBidIdIn).stream()
                        .collect(Collectors.groupingBy(BidGridItemEntity::getBidId));
        BidResponsePrefetch prefetch = new BidResponsePrefetch(links, raterPairs, cancellations, gridItems,
                bidPhotoService.activePhotosByBid(bidIds), supplementSummary.prefetch(bidIds),
                amendmentSummary.prefetch(bids));
        prefetch.setLatestDelays(TripDelays.latestByAnnouncement(tripDelayRepository,
                announcements.stream().map(AnnouncementEntity::getId).toList()));
        List<UUID> departedIds = bids.stream().filter(b -> MAY_HAVE_DEPART.contains(b.getStatus()))
                .map(BidEntity::getId).toList();
        Map<UUID, LocalDateTime> departScans = new HashMap<>();
        if (!departedIds.isEmpty()) {
            BidResponsePrefetch.loadInChunks(departedIds, bidRepository::findDepartScannedAtByBidIdIn)
                    .stream().filter(s -> s.getBidId() != null && s.getScannedAt() != null)
                    .forEach(s -> departScans.put(s.getBidId(), s.getScannedAt()));
        }
        prefetch.setDepartScans(departScans);
        return prefetch;
    }

    /**
     * Statuts où un DEPART peut exister : seul ce scan fait passer un colis ACCEPTED à HANDED_OVER, et un colis
     * déposé peut ensuite être annulé, refusé ou déclaré absent. Les autres (en attente, accepté, refusé avant
     * remise...) n'en ont jamais : aucune lecture pour eux.
     */
    private static final java.util.Set<BidStatus> MAY_HAVE_DEPART = java.util.EnumSet.of(
            BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED, BidStatus.COMPLETED,
            BidStatus.CANCELLED, BidStatus.NO_SHOW, BidStatus.PARCEL_REFUSED);

    /** Heure (UTC) du dépôt du colis ({@link BidResponse#depositedAt}), null sans étape DEPART. */
    private java.time.OffsetDateTime depositedAt(BidEntity bid, BidResponsePrefetch prefetch) {
        if (bid.getId() == null || !MAY_HAVE_DEPART.contains(bid.getStatus())) {
            return null;
        }
        LocalDateTime at = prefetch != null
                ? prefetch.departScannedAt(bid.getId(), () -> bidRepository.findDepartScannedAt(bid.getId()))
                : bidRepository.findDepartScannedAt(bid.getId());
        return at != null ? at.atOffset(ZoneOffset.UTC) : null;
    }

    /** Colis auxquels le dernier retard du trajet est servi (ceux dont l'expéditeur a été prévenu). */
    private static final java.util.Set<BidStatus> TRIP_DELAY_VISIBLE_STATUSES = java.util.EnumSet.of(
            BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED, BidStatus.COMPLETED);

    /**
     * Dernier retard annoncé du trajet du colis, null sans retard. Servi seulement aux colis que le retard
     * concerne (remis, en transit, arrivés, livrés) : un colis en attente, refusé ou annulé n'a pas été
     * prévenu et n'a pas à lire le message du voyageur. Une requête par liste via le prefetch.
     */
    private com.yadony.api.matching.dto.TripDelayInfo latestTripDelay(AnnouncementEntity announcement,
                                                                      BidEntity bid,
                                                                      BidResponsePrefetch prefetch) {
        if (announcement == null || !TRIP_DELAY_VISIBLE_STATUSES.contains(bid.getStatus())) {
            return null;
        }
        return prefetch != null
                ? prefetch.latestDelay(announcement.getId(),
                        () -> TripDelays.latest(tripDelayRepository, announcement.getId()))
                : TripDelays.latest(tripDelayRepository, announcement.getId());
    }

    /**
     * @param prefetch lectures groupées d'une liste ({@link #prefetchFor}), ou null pour
     *                 un colis isolé : chaque lecture est alors faite à l'unité.
     */
    BidResponse toResponse(BidEntity bid, UserEntity sender, UUID callerId, BidResponsePrefetch prefetch) {
        String senderName = buildSenderName(sender);
        boolean senderPhoneAvailable = phoneAvailableForBid(sender, bid);
        Integer senderTotalShipments = sender != null ? sender.getTotalShipments() : null;
        boolean senderKycVerified = sender != null
                && sender.getKycStatus() == com.yadony.api.auth.KycStatus.VERIFIED;
        boolean senderIsProAccount = sender != null && sender.isProAccount();
        boolean senderGpPro = sender != null && sender.isGpPro();
        AnnouncementEntity announcement = announcementRepository.findById(bid.getAnnouncementId()).orElse(null);
        String departureCity = announcement != null ? announcement.getDepartureCity() : "Inconnu";
        // Le point de retrait n'est servi qu'aux colis encore dans la course : un bid
        // refusé, annulé, expiré ou dont le colis a été refusé n'a plus de raison
        // légitime de connaître l'adresse d'arrivée du voyageur.
        String arrivalInstructions =
                (announcement != null && ARRIVAL_INSTRUCTIONS_VISIBLE_STATUSES.contains(bid.getStatus()))
                        ? announcement.getArrivalInstructions()
                        : null;
        String arrivalCity = announcement != null ? announcement.getArrivalCity() : "Inconnu";
        java.time.LocalDate departureDate = announcement != null ? announcement.getDepartureDate() : null;
        java.time.LocalTime departureTime = announcement != null ? announcement.getDepartureTime() : null;
        java.time.LocalTime arrivalTime = announcement != null ? announcement.getArrivalTime() : null;
        java.time.LocalDate arrivalDate = announcement != null ? announcement.getArrivalDate() : null;
        java.time.OffsetDateTime departureAt = announcement != null ? announcement.getDepartureAt() : null;
        java.math.BigDecimal pricePerKg = announcement != null ? announcement.getPricePerKg() : null;
        // Bid issu d'une négociation : prix au kilo (et donc net) figés sur le prix
        // négocié, pour ne pas dériver si l'annonce dédiée ouvre son surplus (réécrit
        // son pricePerKg) ou si le trajet lié a un tarif catalogue différent.
        if (bid.getNegotiatedNetEur() != null && bid.getWeightKg() != null
                && bid.getWeightKg().signum() > 0 && (announcement == null || !announcement.isPricedPerM3())) {
            pricePerKg = bid.getNegotiatedNetEur()
                    .divide(bid.getWeightKg(), 2, java.math.RoundingMode.HALF_UP);
        }
        com.yadony.api.matching.TransportMode transportMode = announcement != null ? announcement.getTransportMode() : null;
        String confirmationCode = (callerId != null && callerId.equals(bid.getSenderId()))
                ? bid.getConfirmationCode() : null;
        // Le code de retour n'est visible que par l'expéditeur (qui le communique au voyageur).
        String returnCode = (callerId != null && callerId.equals(bid.getSenderId()))
                ? bid.getReturnCode() : null;
        // Le numéro de suivi sert au voyageur à identifier le colis à la remise
        // (« QR illisible ? Saisir le numéro ») : c'est l'expéditeur qui le lui donne.
        // Le voyageur ne le reçoit qu'une fois le colis pris en charge ; le jeton du
        // lien de suivi public reste à l'expéditeur seul.
        boolean callerIsSender = callerId != null && callerId.equals(bid.getSenderId());
        com.yadony.api.matching.reception.BidRecipientLinkEntity recipientLink = prefetch != null
                ? prefetch.recipientLink(bid.getId())
                : recipientLinkRepository.findByBidId(bid.getId()).orElse(null);
        // Destinataire qui a refusé le colis ou s'en est retiré : le voyageur ne voit plus
        // ni son nom ni son numéro (règle unique : ReceptionLinkStatus#hidesRecipientFromTraveler).
        boolean recipientDeclined = !callerIsSender && recipientLink != null
                && recipientLink.getStatus().hidesRecipientFromTraveler();
        boolean recipientPhoneHidden = !callerIsSender && recipientPhoneHiddenFromTraveler(bid, recipientLink);
        String trackingNumber = (callerIsSender
                || TRACKING_NUMBER_VISIBLE_TO_TRAVELER_STATUSES.contains(bid.getStatus()))
                ? bid.getTrackingNumber() : null;
        String trackingToken = callerIsSender ? bid.getTrackingToken() : null;

        UserEntity traveler = (announcement != null)
                ? userRepository.findById(announcement.getTravelerId()).orElse(null)
                : null;
        UUID travelerId = traveler != null ? traveler.getId() : null;
        String travelerName = buildSenderName(traveler);
        boolean travelerPhoneAvailable = phoneAvailableForBid(traveler, bid);
        boolean travelerKycVerified = traveler != null
                && traveler.getKycStatus() == com.yadony.api.auth.KycStatus.VERIFIED;
        boolean travelerIsProAccount = traveler != null && traveler.isProAccount();
        boolean travelerGpPro = traveler != null && traveler.isGpPro();
        Integer travelerTotalTrips = traveler != null ? traveler.getTotalTrips() : null;
        java.math.BigDecimal travelerAverageRating = traveler != null ? traveler.getAverageRating() : null;

        boolean senderHasRated = prefetch != null
                ? prefetch.hasRated(bid.getId(), bid.getSenderId())
                : ratingRepository.existsByBidIdAndRaterId(bid.getId(), bid.getSenderId());
        boolean travelerHasRated = travelerId != null
                && (prefetch != null
                        ? prefetch.hasRated(bid.getId(), travelerId)
                        : ratingRepository.existsByBidIdAndRaterId(bid.getId(), travelerId));

        // Une seule requête pour les 2 cancellations possibles du bid (HANDOVER +
        // DELIVERY, UNIQUE(bid_id, scope) garantit au plus 2 lignes), partitionnées
        // en mémoire — évite un second aller-retour DB par bid sur les endpoints de liste.
        java.util.List<CancellationEntity> bidCancellations = prefetch != null
                ? prefetch.cancellations(bid.getId())
                : cancellationRepository.findAllByBidId(bid.getId());
        var cancellation = bidCancellations.stream()
                .filter(c -> c.getScope() == CancellationScope.HANDOVER)
                .findFirst().orElse(null);
        String cancellationNoShowStatus = cancellation != null
                ? cancellation.getNoShowStatus().name()
                : null;
        java.time.OffsetDateTime contestationDeadline = cancellation != null
                ? cancellation.getContestationDeadline()
                : null;

        var deliveryCancellation = bidCancellations.stream()
                .filter(c -> c.getScope() == CancellationScope.DELIVERY)
                .findFirst().orElse(null);
        String deliveryNoShowStatus = deliveryCancellation != null
                ? deliveryCancellation.getNoShowStatus().name()
                : null;
        java.time.OffsetDateTime deliveryContestationDeadline = deliveryCancellation != null
                ? deliveryCancellation.getContestationDeadline()
                : null;
        Boolean deliveryNoShowReportedByTraveler = deliveryCancellation != null
                ? "RECIPIENT_NO_SHOW".equals(deliveryCancellation.getReason())
                : null;

        // La cancellation "trajet annulé" (RematchService/cancelTrip, et depuis le fix
        // account-deletion, CancellationService#cancelAnnouncementForDeletedTraveler avec reason
        // TRAVELER_ACCOUNT_DELETED) est la même ligne HANDOVER que ci-dessus (contrainte
        // UNIQUE(bid_id, scope) : au plus une par bid) — MAIS elle partage son scope/noShowStatus
        // par défaut avec d'autres flux (no-show, annulation après remise), donc `reason` seul
        // (texte libre côté cancelTrip) n'est PAS un discriminant positif fiable. On combine donc
        // announcement CANCELLED ET reason qui n'est PAS l'une des constantes programmatiques des
        // autres flux HANDOVER (SENDER_NO_SHOW, *_CANCEL_AFTER_HANDOVER — les seules valeurs
        // non-libres jamais écrites sur une cancellation HANDOVER, cf. CancellationService).
        // Historique : avant ce fix, la suppression de compte passait par un bulk UPDATE SQL
        // (AnnouncementRepository#cancelOpenAnnouncementsByUserId, supprimée) qui basculait
        // l'annonce à CANCELLED sans jamais créer de CancellationEntity — le double signal
        // ci-dessous reste donc nécessaire pour les lignes déjà annulées par cet ancien mécanisme.
        //
        // Rematch bid-only (Task 4) : en plus du cas "trajet annulé" ci-dessus, une cancellation
        // HANDOVER dont `reason` est BID_CANCELLED_BY_TRAVELER ou BID_REJECTED_AFTER_PAYMENT
        // ouvre AUSSI droit au rematch, même si l'annonce reste ACTIVE — seul ce bid a été
        // annulé/refusé par le voyageur, pas le trajet entier (cf. BidLostRematchListener).
        boolean tripWasCancelled = announcement != null && announcement.getStatus() == AnnouncementStatus.CANCELLED;
        boolean isTripCancellation = cancellation != null
                && cancellation.getReason() != null
                && !NON_TRIP_HANDOVER_REASONS.contains(cancellation.getReason());
        boolean isRematchBidCancellation = cancellation != null
                && cancellation.getReason() != null
                && REMATCH_BID_REASONS.contains(cancellation.getReason());
        boolean isRematchCancellation = (tripWasCancelled && isTripCancellation) || isRematchBidCancellation;
        UUID tripCancellationId = isRematchCancellation ? cancellation.getId() : null;
        String tripCancellationRematchStatus = isRematchCancellation
                ? cancellation.getRematchStatus()
                : null;

        // Net total (règle unique BidNetTotal) : l'accord négocié tel quel, sinon grille + kilo.
        // L'expéditeur verrait sinon dans « Mes envois » un total différent de celui du fil,
        // et différent encore de ce qui lui est réellement débité.
        java.math.BigDecimal totalNetAmountEur = BidNetTotal.compute(bid, announcement,
                bid.getNegotiatedNetEur() != null
                        ? java.util.List.of()
                        : prefetch != null
                                ? prefetch.gridItems(bid.getId())
                                : bidGridItemRepository.findByBidId(bid.getId()));

        // Montant total payé par l'EXPÉDITEUR = net + commission, dans les DEUX
        // modes de paiement. En carte, il règle le brut à Yadony. En espèces, il
        // remet ce même brut en main propre au voyageur, et Yadony prélève ensuite
        // la commission sur le solde de ce dernier : c'est donc bien l'expéditeur
        // qui la paie, indirectement, et le voyageur conserve le net.
        //
        // Ne JAMAIS retomber sur le net pour le mode CASH : cela annonçait à
        // l'expéditeur un montant inférieur à celui qu'il doit réellement remettre,
        // et à l'endroit le plus sensible du parcours.
        //
        // Le taux figé (commissionRate) n'existe qu'après création du paiement ;
        // avant (PENDING, pas de rate) on résout en direct — ainsi le brut est
        // toujours calculable côté serveur, sans que l'app n'ait besoin du net
        // pour le dériver.
        java.math.BigDecimal totalSenderAmountEur = bid.getCommissionGridId() != null
                ? gridSenderAmount(bid, announcement, totalNetAmountEur)
                : legacySenderAmount(bid, announcement, totalNetAmountEur, prefetch);
        // Tarif/kg affiché à l'expéditeur (brut), dérivé du total brut. Aucun tarif au kilo pour un trajet
        // vendu au m³ : son prix vient du volume, le poids éventuel du colis ne le divise pas.
        boolean pricedPerM3 = announcement != null && announcement.isPricedPerM3();
        java.math.BigDecimal pricePerKgSenderEur =
                (!pricedPerM3 && totalSenderAmountEur != null && bid.getWeightKg() != null
                        && bid.getWeightKg().signum() > 0)
                        ? totalSenderAmountEur.divide(bid.getWeightKg(), 2, java.math.RoundingMode.HALF_UP)
                        : null;
        // Supplément de prix : les totaux « avec supplément » n'ajoutent qu'un supplément payé.
        BidSupplementView supplementView = supplementSummary.view(bid, announcement, callerId,
                prefetch != null ? prefetch.supplements() : null);
        java.math.BigDecimal totalSenderAmountWithSupplementEur =
                supplementView.paidGross() != null && totalSenderAmountEur != null
                        ? totalSenderAmountEur.add(supplementView.paidGross())
                        : null;
        java.math.BigDecimal totalNetAmountWithSupplementEur =
                supplementView.paidNet() != null && totalNetAmountEur != null
                        ? totalNetAmountEur.add(supplementView.paidNet())
                        : null;
        // Modifications du colis : les champs ci-dessus restent ceux du colis initial (et du
        // supplément) ; la ventilation additionne les transactions, calculée avant le masquage du net.
        BidAmendmentView amendmentView = amendmentSummary.view(bid, announcement, callerId,
                prefetch != null ? prefetch.amendments() : null);
        BidMoneyBreakdown moneyBreakdown = moneyBreakdown(bid, callerIsSender, totalNetAmountEur,
                totalSenderAmountEur, supplementView, amendmentView);
        // Colis en grille pure (weightKg nul) : les kilos acquis par une modification comptent quand même.
        java.math.BigDecimal totalWeightKg = bid.getWeightKg() == null && amendmentView.securedAddedKg().signum() <= 0
                ? null
                : (bid.getWeightKg() != null ? bid.getWeightKg() : BigDecimal.ZERO).add(amendmentView.securedAddedKg());
        // SÉCURITÉ (règle métier) : l'expéditeur ne reçoit JAMAIS le net du
        // voyageur — ni le tarif/kg net, ni le total net. Seulement le brut.
        if (callerId != null && callerId.equals(bid.getSenderId())) {
            pricePerKg = null;
            totalNetAmountEur = null;
            totalNetAmountWithSupplementEur = null;
        }

        // Suivi approximatif : détail d'un colis isolé, côté expéditeur, une fois le colis pris en charge.
        // Les listes (prefetch non nul) ne le portent pas : une lecture de plus par colis.
        com.yadony.api.tracking.dto.TravelerTrackingView travelerTracking =
                (callerIsSender && prefetch == null && TRAVELER_TRACKING_STATUSES.contains(bid.getStatus()))
                        ? travelerTrackingQuery.forSender(bid, java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC))
                        : null;

        // Déclarations : fiche d'un colis isolé, à ses deux parties seulement. Les listes ne les portent pas.
        boolean callerIsTraveler = callerId != null && announcement != null
                && callerId.equals(announcement.getTravelerId());
        List<com.yadony.api.matching.dto.BidDeclarationResponse> declarations =
                (prefetch == null && (callerIsSender || callerIsTraveler))
                        ? declarationsPort.declarationsOf(bid.getId())
                        : null;

        // Colis achat en ligne : la fiche (dont l'adresse de réception, selon l'appelant et le statut) vient du port.
        // Seuls ces colis le sollicitent : un colis ordinaire ne coûte aucune lecture de plus. L'adresse n'est servie
        // à l'expéditeur, et sa première révélation écrite et auditée, qu'à la lecture d'un colis isolé (prefetch nul),
        // jamais dans une liste.
        boolean shoppingParcel = bid.getParcelKind() == ParcelKind.SHOPPING;
        com.yadony.api.matching.dto.ShoppingView shoppingView = shoppingParcel && shoppingGate != null
                ? shoppingGate.viewFor(bid, callerIsSender, callerIsTraveler, prefetch == null).orElse(null)
                : null;
        // Dernier jour pour commander : fiche d'un colis isolé, à l'expéditeur (c'est lui qui commande).
        if (shoppingView != null && prefetch == null && callerIsSender && announcement != null) {
            shoppingView = shoppingView.withOrderBefore(
                    shoppingGate.orderBefore(shoppingView, announcement.getDepartureDate()));
        }

        return new BidResponse(
                bid.getId(),
                bid.getAnnouncementId(),
                bid.getSenderId(),
                senderName,
                senderPhoneAvailable,
                senderTotalShipments,
                senderKycVerified,
                senderIsProAccount,
                // déprécié : apps antérieures à GP Pro, à retirer
                false,
                senderGpPro,
                bid.getWeightKg(),
                bid.getDescription(),
                bid.getContentCategory(),
                recipientDeclined ? null : bid.getRecipientName(),
                // Téléphone du destinataire (tiers non consentant) : l'expéditeur l'a
                // saisi, il le voit toujours. Le voyageur ne le reçoit qu'après le
                // retrait du colis (HANDED_OVER et au-delà), jamais à ACCEPTED : avant
                // la remise il n'a aucune raison de le joindre (FLUTTER-JT).
                callerIsSender
                        ? bid.getRecipientPhone()
                        : recipientPhoneHidden || recipientDeclined
                                ? null
                                : recipientPhoneForTraveler(bid.getRecipientPhone(), bid.getStatus()),
                bid.getStatus().name(),
                bid.getRejectionReason(),
                // Achat en ligne : la remise se fait chez le voyageur, jamais au lieu de remise du trajet.
                shoppingParcel ? null : bid.getHandoverLocation(),
                bid.getHandoverDeadline(),
                bid.isVoyageurConfirmed(),
                bid.getDisclaimerSignedAt(),
                bid.getCreatedAt(),
                bid.getUpdatedAt(),
                departureCity,
                arrivalCity,
                departureDate,
                departureTime,
                arrivalTime,
                arrivalDate,
                pricePerKg,
                pricePerKgSenderEur,
                transportMode,
                trackingNumber,
                trackingToken,
                confirmationCode,
                bid.isConfirmationCodePublicEnabled(),
                travelerId,
                travelerName,
                travelerPhoneAvailable,
                travelerKycVerified,
                travelerIsProAccount,
                // déprécié : apps antérieures à GP Pro, à retirer
                false,
                travelerGpPro,
                travelerTotalTrips,
                travelerAverageRating,
                senderHasRated,
                travelerHasRated,
                bid.getConfirmationCodeRefreshCount(),
                bid.getConfirmationCodeRefreshWindowStart(),
                cancellationNoShowStatus,
                contestationDeadline,
                deliveryNoShowStatus,
                deliveryContestationDeadline,
                deliveryNoShowReportedByTraveler,
                bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : "STRIPE",
                bid.getPricingMode(),
                totalNetAmountEur,
                totalSenderAmountEur,
                departureAt,
                returnCode,
                bid.getReturnDeadline(),
                bid.getReturnedAt(),
                storageService.avatarUrl(sender != null ? sender.getAvatarUrl() : null),
                storageService.avatarUrl(traveler != null ? traveler.getAvatarUrl() : null),
                prefetch != null ? prefetch.photos(bid.getId()) : bidPhotoService.activePhotos(bid.getId()),
                tripCancellationId,
                tripCancellationRematchStatus,
                bid.getCurrency(),
                arrivalInstructions,
                rescheduleInfo(bid, announcement),
                recipientAppStatus(recipientLink, callerIsSender),
                recipientPhoneHidden,
                shoppingParcel ? null : handoverAddress(announcement),
                ARRIVAL_INSTRUCTIONS_VISIBLE_STATUSES.contains(bid.getStatus())
                        ? deliveryAddress(announcement)
                        : null,
                recipientDeclined,
                replacementRequestedAt(recipientLink),
                ContactWindow.isOpen(bid, contactGraceDays, LocalDateTime.now(ZoneOffset.UTC)),
                PickupCodes.renewalNeeded(bid, LocalDateTime.now(ZoneOffset.UTC)),
                supplementView.supplement(),
                supplementView.requestAllowed(),
                totalSenderAmountWithSupplementEur,
                totalNetAmountWithSupplementEur,
                amendmentView.amendments(),
                amendmentView.amendmentAllowed(),
                totalWeightKg,
                moneyBreakdown,
                travelerTracking,
                bid.getItemSize() != null ? bid.getItemSize().name() : null,
                latestTripDelay(announcement, bid, prefetch),
                announcement != null ? announcement.getArrivalDateMax() : null,
                (bid.getPayoutTrigger() != null ? bid.getPayoutTrigger() : PayoutTrigger.DELIVERY).name(),
                bid.getVolumeM3(),
                depositedAt(bid, prefetch),
                callerIsSender && bid.getRecipientUserId() != null,
                designatedUsername(bid, recipientLink, callerIsSender),
                recipientIsSender(bid, sender, callerIsSender, prefetch),
                prefetch == null && announcement != null
                        ? tripStorePort.view(announcement.getDepartureStoreId(),
                                callerIsSender && DEPARTURE_STORE_PHONE_STATUSES.contains(bid.getStatus()))
                        : null,
                prefetch == null && announcement != null
                        && ARRIVAL_INSTRUCTIONS_VISIBLE_STATUSES.contains(bid.getStatus())
                        ? tripStorePort.view(announcement.getArrivalStoreId(), callerIsSender)
                        : null,
                declarations,
                bid.getParcelValueAmount(),
                bid.getParcelValueCurrency(),
                // Pastille lue sur l'équivalent euros figé à la création, jamais reconverti au taux du jour.
                bid.getParcelValueEur() != null
                        && bid.getParcelValueEur().compareTo(CustomsValuePolicy.THRESHOLD_EUR) > 0,
                (bid.getParcelKind() != null ? bid.getParcelKind() : ParcelKind.STANDARD).name(),
                shoppingView
        );
    }

    /**
     * L'expéditeur est son propre destinataire (voir {@link RecipientIsSender}). Servi à l'expéditeur seul : le
     * voyageur ne reçoit jamais le drapeau (toujours false), sinon il apprendrait l'égalité de deux numéros que les
     * règles de visibilité lui masquent. Le numéro de l'expéditeur vient de Firebase (cache Caffeine) et n'est lu
     * que s'il sert : colis sans compte désigné et avec un numéro de destinataire.
     */
    private boolean recipientIsSender(BidEntity bid, UserEntity sender, boolean callerIsSender,
                                      BidResponsePrefetch prefetch) {
        if (sender == null || !callerIsSender) {
            return false;
        }
        return RecipientIsSender.resolve(bid, sender, firebaseContact);
    }

    /**
     * Identifiant actuel du compte désigné par identifiant, pour l'expéditeur seulement et tant que le destinataire
     * n'a pas confirmé. Lu dans le contexte de persistance (les comptes désignés sont préchargés par
     * {@link #prefetchFor}), jamais pour le voyageur.
     */
    private String designatedUsername(BidEntity bid,
                                      com.yadony.api.matching.reception.BidRecipientLinkEntity link,
                                      boolean callerIsSender) {
        if (!callerIsSender || bid.getRecipientUserId() == null
                || (link != null && link.getStatus() == com.yadony.api.matching.reception.ReceptionLinkStatus.CONFIRMED)) {
            return null;
        }
        return userRepository.findById(bid.getRecipientUserId()).map(UserEntity::getUsername).orElse(null);
    }

    /**
     * Ventilation de l'argent ({@link BidMoneyBreakdown}) : colis initial, supplément payé, puis les modifications ;
     * null sans modification acquise ni ouverte. Montants AVANT le masquage du net : {@link BidMoneyBreakdown#of}
     * ne sert que des bruts à l'expéditeur.
     */
    private static BidMoneyBreakdown moneyBreakdown(BidEntity bid, boolean forSender, BigDecimal principalNet,
                                                    BigDecimal principalGross, BidSupplementView supplement,
                                                    BidAmendmentView amendments) {
        if (amendments.moneyEntries().isEmpty()) {
            return null;
        }
        String principalMethod = BidMoneyBreakdown.methodOf(
                bid.getPaymentMethod() != null ? bid.getPaymentMethod().name() : null);
        // Espèces : la commission du colis initial est déjà réglée par le voyageur une fois prélevée (CHARGED). Le
        // montant réellement prélevé (bon de parrainage du voyageur, plancher, code promo) fait foi ; brut − net
        // seulement pour un colis prélevé avant la colonne (V348).
        BigDecimal principalCommission = null;
        if (BidMoneyBreakdown.METHOD_CASH.equals(principalMethod)
                && bid.getCommissionStatus() == com.yadony.api.payments.cash.CommissionStatus.CHARGED) {
            principalCommission = bid.getCashCommissionChargedAmount() != null
                    ? bid.getCashCommissionChargedAmount()
                    : principalNet != null && principalGross != null ? principalGross.subtract(principalNet) : null;
        }
        List<BidMoneyBreakdown.Entry> entries = new java.util.ArrayList<>();
        entries.add(new BidMoneyBreakdown.Entry(BidMoneyBreakdown.KIND_PRINCIPAL, bid.getId(), principalMethod,
                principalNet, principalGross, principalCommission, true));
        if (supplement.paidGross() != null && supplement.supplement() != null) {
            entries.add(new BidMoneyBreakdown.Entry(BidMoneyBreakdown.KIND_SUPPLEMENT, supplement.supplement().id(),
                    BidMoneyBreakdown.methodOf(supplement.supplement().rail()), supplement.paidNet(),
                    supplement.paidGross(), supplement.paidNet() != null
                    ? supplement.paidGross().subtract(supplement.paidNet()) : null, true));
        }
        entries.addAll(amendments.moneyEntries());
        return BidMoneyBreakdown.of(forSender,
                SupportedCurrency.fromCodeOrDefault(bid.getCurrency()).minorUnit(), entries);
    }

    /** Total expéditeur d'un bid sans grille (chemin hérité, inchangé) : taux figé, sinon résolu. */
    private BigDecimal legacySenderAmount(BidEntity bid, AnnouncementEntity announcement, BigDecimal totalNet,
                                          BidResponsePrefetch prefetch) {
        java.math.BigDecimal effectiveRate = bid.getCommissionRate();
        if (effectiveRate == null && announcement != null) {
            UUID rateTravelerId = announcement.getTravelerId();
            effectiveRate = prefetch != null
                    ? prefetch.commissionRate(rateTravelerId, bid.getSenderId(),
                            () -> commissionRateResolver.resolve(rateTravelerId, bid.getSenderId()))
                    : commissionRateResolver.resolve(rateTravelerId, bid.getSenderId());
        }
        // Brut négocié : le nombre exact sur lequel les deux parties se sont mises
        // d'accord, et exactement celui que débitera l'escrow. Le redériver du net
        // par (1 + taux) pourrait dériver d'un centime après arrondi.
        if (bid.getNegotiatedGrossEur() != null) {
            return bid.getNegotiatedGrossEur().setScale(2, java.math.RoundingMode.HALF_UP);
        } else if (effectiveRate != null) {
            return com.yadony.api.payments.PriceBreakdown.fromNet(totalNet, effectiveRate).gross();
        }
        return totalNet;
    }

    /**
     * Total expéditeur d'un bid à grille figée, calculé comme les rails (carte, espèces, mobile
     * money) le calculeront : le brut négocié tel quel ; un net négocié seul avec les réductions
     * figées sur le bid à l'ouverture du fil ; sinon le net du barème avec les réductions du
     * rails, règle unique {@link CommissionRateResolver#reductionsForBid} (code déjà racheté relu
     * sans revalidation, sinon repli sans code s'il est devenu invalide).
     *
     * <p>Bid carte ayant déjà un paiement : ce que débitera une nouvelle tentative
     * ({@code PaymentService.createEscrow}) — les montants enregistrés s'ils correspondent encore
     * au net, sinon la grille figée sans un code jamais racheté (la tentative ne le reprend pas).
     *
     * <p>Coût en liste : le bon de parrainage se lit par bid (il dépend de la référence), pas par
     * couple voyageur/expéditeur ; {@link BidResponsePrefetch} ne peut donc pas le mutualiser.
     */
    private BigDecimal gridSenderAmount(BidEntity bid, AnnouncementEntity announcement, BigDecimal totalNet) {
        if (bid.getNegotiatedGrossEur() != null) {
            return bid.getNegotiatedGrossEur().setScale(2, java.math.RoundingMode.HALF_UP);
        }
        boolean negotiatedNet = bid.getNegotiatedNetEur() != null;
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(
                announcement != null ? announcement.getCurrency() : bid.getCurrency());
        if ((!negotiatedNet && announcement == null)
                || totalNet.setScale(currency.minorUnit(), java.math.RoundingMode.HALF_UP).signum() <= 0) {
            return totalNet;
        }
        String promoCode = bid.getPromoCode();
        if (!negotiatedNet && bid.getPaymentMethod() == PaymentMethod.STRIPE) {
            java.util.Optional<PaymentService.GridCardAttempt> attempt =
                    paymentService.gridCardAttempt(bid.getId(), totalNet, currency);
            if (attempt.isPresent() && attempt.get().committed() != null) {
                return attempt.get().committed().gross();
            }
            if (attempt.isPresent()) {
                promoCode = null;
            }
        }
        CommissionReductions reductions = negotiatedNet
                ? CommissionReductions.frozen(bid.getCommissionOverrideRate(), bid.getCommissionVoucherFactor())
                : commissionRateResolver.displayReductionsForBid(announcement.getTravelerId(), bid.getSenderId(),
                        promoCode, bid.getPromoCodeId(), bid.getId());
        return CommissionCalculator.compute(totalNet, currency,
                commissionGridService.require(bid.getCommissionGridId()), reductions).gross();
    }

    /**
     * Fige sur le colis le prix convenu (net et brut) avant qu'il ne change de trajet ({@code shopping/}, achat resté à
     * quai) : un colis au tarif du trajet serait sinon recalculé avec le tarif du nouveau. Sans effet sur un colis
     * négocié, dont le prix est déjà figé. L'argent est réglé : seules les lectures en dépendent.
     */
    public void freezeAgreedPrice(BidEntity bid, AnnouncementEntity trip) {
        if (bid.getNegotiatedNetEur() != null) {
            return;
        }
        BigDecimal net = BidNetTotal.compute(bid, trip, bidGridItemRepository.findByBidId(bid.getId()));
        BigDecimal gross = bid.getCommissionGridId() != null
                ? gridSenderAmount(bid, trip, net)
                : legacySenderAmount(bid, trip, net, null);
        if (bid.getCommissionGridId() != null) {
            // Un ajout ultérieur relit ces réductions sur le colis dès que son prix est figé : sans elles, il perdrait
            // le taux spécial ou le bon de parrainage dont le colis profite déjà.
            CommissionReductions reductions = commissionRateResolver.reductions(trip.getTravelerId(),
                    bid.getSenderId(), null, null, bid.getId());
            bid.setCommissionOverrideRate(reductions.overrideRate());
            bid.setCommissionVoucherFactor(reductions.voucherFactor());
        }
        bid.setNegotiatedNetEur(net);
        bid.setNegotiatedGrossEur(gross);
    }

    /** Adresse de remise du colis au voyageur, prise sur le trajet. */
    private static AddressDto handoverAddress(AnnouncementEntity announcement) {
        if (announcement == null || announcement.getPickupLat() == null
                || announcement.getPickupLng() == null) {
            return null;
        }
        return new AddressDto(announcement.getPickupAddressLabel(),
                announcement.getPickupLat().doubleValue(),
                announcement.getPickupLng().doubleValue());
    }

    /** Adresse où le destinataire récupère le colis, prise sur le trajet. */
    private static AddressDto deliveryAddress(AnnouncementEntity announcement) {
        if (announcement == null || announcement.getDeliveryLat() == null
                || announcement.getDeliveryLng() == null) {
            return null;
        }
        return new AddressDto(announcement.getDeliveryAddressLabel(),
                announcement.getDeliveryLat().doubleValue(),
                announcement.getDeliveryLng().doubleValue());
    }

    /**
     * Le destinataire, inscrit sur Yadony et ayant confirmé que le colis est pour lui,
     * a masqué son numéro dans ses réglages de confidentialité : le voyageur ne reçoit
     * pas son téléphone et le joint par la conversation destinataire de l'app (Sentry
     * FLUTTER-6J). Même règle que pour l'expéditeur et le voyageur
     * ({@link #phoneAvailableForBid}). Seul le lien CONFIRMED compte : tant que le
     * titulaire du numéro n'a pas confirmé, la messagerie destinataire n'existe pas et
     * le téléphone reste le seul moyen de le joindre.
     */
    private boolean recipientPhoneHiddenFromTraveler(BidEntity bid,
                                                     com.yadony.api.matching.reception.BidRecipientLinkEntity link) {
        if (link == null || bid.getRecipientPhone() == null
                || !BidStatus.RECIPIENT_PHONE_VISIBLE_TO_TRAVELER_STATUSES.contains(bid.getStatus())
                || link.getStatus() != com.yadony.api.matching.reception.ReceptionLinkStatus.CONFIRMED) {
            return false;
        }
        return userRepository.findById(link.getRecipientUserId())
                .map(UserEntity::isHidePhoneNumber)
                .orElse(false);
    }

    /**
     * Réponse du destinataire rattaché au colis, null s'il n'a pas de compte lié.
     * L'expéditeur voit PENDING/CONFIRMED/DECLINED ; ici, le voyageur sait seulement que
     * le destinataire suit le colis dans l'app (CONFIRMED), jamais une attente. Un refus
     * ou un retrait lui est signalé à part, par {@code BidResponse.recipientDeclined},
     * avec le nom et le numéro du destinataire masqués : la valeur reste null pour lui,
     * l'app teste {@code == 'CONFIRMED'}.
     */
    private static String recipientAppStatus(com.yadony.api.matching.reception.BidRecipientLinkEntity link,
                                             boolean callerIsSender) {
        return java.util.Optional.ofNullable(link)
                .map(com.yadony.api.matching.reception.BidRecipientLinkEntity::getStatus)
                .filter(status -> callerIsSender
                        || status == com.yadony.api.matching.reception.ReceptionLinkStatus.CONFIRMED)
                .map(Enum::name)
                .orElse(null);
    }

    /**
     * Dernière demande de remplacement du destinataire faite par le voyageur depuis le
     * refus courant, pour griser son bouton pendant 12 h. Aucune requête hors refus.
     */
    private java.time.OffsetDateTime replacementRequestedAt(
            com.yadony.api.matching.reception.BidRecipientLinkEntity link) {
        if (link == null || !link.getStatus().hidesRecipientFromTraveler()) {
            return null;
        }
        return recipientLinkRepository.lastReplacementRequestAt(link)
                .map(at -> at.atOffset(java.time.ZoneOffset.UTC))
                .orElse(null);
    }

    /**
     * Dernier report du trajet, pour qu'expéditeur et voyageur voient ce qui a changé.
     * Aucune requête tant que le trajet n'a jamais été reporté (cas courant des listes).
     */
    private com.yadony.api.matching.dto.TripRescheduleInfo rescheduleInfo(BidEntity bid, AnnouncementEntity announcement) {
        if (announcement == null || announcement.getRescheduleCount() == 0) {
            return null;
        }
        return rescheduleRepository.findFirstByAnnouncementIdOrderByCreatedAtDesc(announcement.getId())
                .map(r -> {
                    boolean pending = TripRescheduleRules.decisionOpen(bid, announcement);
                    return new com.yadony.api.matching.dto.TripRescheduleInfo(
                            r.getId(), r.getReason().name(), r.getNote(),
                            r.getPreviousDepartureDate(), r.getPreviousDepartureTime(),
                            r.getNewDepartureDate(), r.getNewDepartureTime(), r.getCreatedAt(),
                            pending, pending ? TripRescheduleRules.decisionDeadline(bid, announcement) : null);
                })
                .orElse(null);
    }
}
