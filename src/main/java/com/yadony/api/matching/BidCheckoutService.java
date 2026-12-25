package com.yadony.api.matching;

import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.customs.CustomsValuePolicy;
import com.yadony.api.config.ContentCategoryNormalizer;
import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidCheckoutResponse;
import com.yadony.api.matching.dto.BidGridItemRequest;
import com.yadony.api.payments.BidAlreadyPaidException;
import com.yadony.api.payments.currency.CurrencyPaymentRails;
import com.yadony.api.payments.PaymentService;
import com.yadony.api.payments.dto.CreatePaymentRequest;
import com.yadony.api.payments.dto.PaymentResponse;
import com.yadony.api.promo.PromoCodeTarget;
import com.yadony.api.promo.PromoService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class BidCheckoutService {

    static final int AWAITING_PAYMENT_GRACE_MINUTES = 15;

    private final BidRepository bidRepository;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final PaymentService paymentService;
    private final String stripePublishableKey;
    private final BidGridItemRepository bidGridItemRepository;
    private final AnnouncementPriceGridItemRepository annGridItemRepository;
    private final BidPhotoService bidPhotoService;
    private final CommissionGridService commissionGridService;
    private final org.springframework.context.ApplicationEventPublisher eventPublisher;
    private final BidRecipientDesignation recipientDesignation;
    /** Valeur estimée du colis : au-delà de 500 €, signature du risque de saisie douanière exigée. */
    private final CustomsValuePolicy customsValuePolicy;
    private final PromoService promoService;

    /** Colis achat en ligne (port implémenté par shopping/) : règles de création et fiche du colis. */
    private ShoppingGate shoppingGate;

    @org.springframework.beans.factory.annotation.Autowired
    void setShoppingGate(ShoppingGate shoppingGate) {
        this.shoppingGate = shoppingGate;
    }

    public BidCheckoutService(BidRepository bidRepository,
                              AnnouncementRepository announcementRepository,
                              UserRepository userRepository,
                              AuditService auditService,
                              PaymentService paymentService,
                              @Value("${stripe.publishable-key:}") String stripePublishableKey,
                              BidGridItemRepository bidGridItemRepository,
                              AnnouncementPriceGridItemRepository annGridItemRepository,
                              BidPhotoService bidPhotoService,
                              CommissionGridService commissionGridService,
                              org.springframework.context.ApplicationEventPublisher eventPublisher,
                              BidRecipientDesignation recipientDesignation,
                              CustomsValuePolicy customsValuePolicy,
                              PromoService promoService) {
        this.promoService = promoService;
        this.recipientDesignation = recipientDesignation;
        this.customsValuePolicy = customsValuePolicy;
        this.eventPublisher = eventPublisher;
        this.bidRepository = bidRepository;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.paymentService = paymentService;
        this.stripePublishableKey = stripePublishableKey;
        this.bidGridItemRepository = bidGridItemRepository;
        this.annGridItemRepository = annGridItemRepository;
        this.bidPhotoService = bidPhotoService;
        this.commissionGridService = commissionGridService;
    }

    @Transactional(noRollbackFor = BidAlreadyPaidException.class)
    @CacheEvict(value = "announcements-search", allEntries = true)
    public BidCheckoutResponse checkout(String firebaseUid,
                                       BidCheckoutRequest req,
                                       HttpServletRequest httpRequest) {

        UserEntity sender = userRepository.findByFirebaseUid(firebaseUid)
            .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        if (!sender.getRoles().contains(Role.SENDER)) {
            sender.getRoles().add(Role.SENDER);
            userRepository.save(sender);
        }

        // Ordre global des verrous colis → annonce → paiement (PROD_CHECKLIST 9.25), le même que
        // negotiationCheckout : le colis repris est verrouillé AVANT l'annonce, et avant d'être
        // chargé (identifiant lu par requête scalaire), pour qu'il soit relu à jour plus bas.
        bidRepository.findIdBySenderIdAndAnnouncementIdAndStatus(
                sender.getId(), req.announcementId(), BidStatus.AWAITING_PAYMENT)
            .ifPresent(bidRepository::lockForUpdate);

        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(req.announcementId())
            .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));

        // FULL reste ouvert aux demandes : la place ne se prend qu'à l'acceptation, le voyageur peut l'augmenter.
        if (announcement.getStatus() != AnnouncementStatus.ACTIVE
                && announcement.getStatus() != AnnouncementStatus.FULL) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-active", "problem.announcement-not-active");
        }

        // FLUTTER-GA : même garde que la création d'une demande (BidService.assertCanBidOn),
        // absente du paiement carte direct — reprise d'un paiement en attente comprise.
        HandoverDeadlineRules.assertNotPassed(announcement);

        // Recette du 2026-09-09 : une annonce XOF acceptait la carte ; le bid naissait avec la
        // devise par défaut de l'entité (EUR) et Stripe recevait 6 600 « euros » pour
        // 6 600 XOF. Le rail carte n'existe pas dans cette devise : refus avant tout effet,
        // reprise d'un bid en attente comprise.
        if (!CurrencyPaymentRails.allowsCode(announcement.getCurrency(),
                com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency.zone-accepte-paiement-carte");
        }
        // Même règle que BidService.resolvePaymentMethodFor pour les autres moyens : un trajet
        // déclaré « espèces uniquement » n'ouvre pas de séquestre carte, quel que soit le client.
        if (!announcement.getAcceptedPaymentMethods().contains(com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "card-not-accepted", "problem.card-not-accepted");
        }

        // Dedicated trip (tied to a negotiation): a fresh dedicated trip is ACTIVE with
        // availableKg == the negotiating sender's reserved weight. Without this guard a
        // third-party sender could drive a Stripe escrow against that reserved capacity.
        // Other senders may only checkout against the surplus once the traveler opens it.
        if (announcement.isClosedToThirdPartyBids()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "surplus-not-open", "problem.surplus-not-open");
        }

        // Le sender réservé a déjà son colis sur ce trajet dédié : il ne peut pas
        // ouvrir un escrow sur le surplus de son propre trajet (deux colis sinon).
        if (announcement.isReservedSender(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "reserved-sender-cannot-bid", "problem.reserved-sender-cannot-bid");
        }

        if (announcement.getTravelerId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "cannot-bid-own-announcement", "problem.cannot-bid-own-announcement");
        }

        // Normalisé AVANT le contrôle de refus (C2) — cf. BidService.createBid pour le
        // raisonnement complet (announcement.refusedTypes est déjà normalisé).
        String normalizedContentCategory = ContentCategoryNormalizer.normalizeJoined(req.contentCategory());
        BidContentRules.assertNotRefused(announcement, normalizedContentCategory);

        // Valeur estimée du colis, lue dans la devise du trajet (celle du bid) : au-delà de 500 €, 422
        // customs-risk-not-acknowledged sans la case cochée, AVANT tout colis et tout appel Stripe,
        // reprise d'un paiement en attente comprise.
        CustomsValuePolicy.Assessment parcelValue =
                customsValuePolicy.assess(req.parcelValue(), announcement.getCurrency());
        customsValuePolicy.requireAcknowledgement(parcelValue, req.customsRiskAcknowledged());

        // Colis achat en ligne : avion, valeur, délai et preuve du panier contrôlés (404 si le drapeau est éteint),
        // AVANT tout colis et tout appel Stripe, reprise d'un paiement en attente comprise. L'adresse du voyageur ne
        // sera servie à l'expéditeur qu'une fois le colis accepté.
        // Lot 3 : fermé avec le formulaire classique (yadony.shopping.classic-path-enabled), 422 avant tout appel Stripe.
        if (req.shopping() != null) {
            // Drapeau éteint ou compte hors du drapeau PostHog : 404 d'abord, jamais un 422 qui trahirait la fonction.
            shoppingGate.requireEnabledFor(firebaseUid);
            if (!shoppingGate.classicPathEnabled()) {
                throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY,
                        "shopping-classic-path-closed", "problem.shopping-classic-path-closed");
            }
            shoppingGate.validateCreation(announcement, req.shopping(), req.parcelValue(), sender.getId(),
                    com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            shoppingGate.requireWeightAccepted(announcement, req.weightKg());
        }

        String promoCode = normalizePromoCode(req.promoCode());

        // Idempotency: if an AWAITING_PAYMENT bid exists (e.g. payment sheet crashed),
        // resume it instead of creating a new one. Relu ICI, sous le verrou de l'annonce : deux
        // checkouts simultanés sans colis préalable ne créent jamais de doublon.
        Optional<BidEntity> awaitingBid = bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
            sender.getId(), announcement.getId(), BidStatus.AWAITING_PAYMENT);
        if (awaitingBid.isPresent()) {
            BidEntity existing = awaitingBid.get();
            // Une demande mobile money en attente de dépôt a déjà été acceptée par le
            // voyageur : elle ne se « reprend » pas par carte.
            if (existing.getPaymentMethod() == com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-bid", "problem.already-bid.demande-attente-paiement-mobile");
            }
            // Auto-réparation : sans elle, un bid dont l'escrow est déjà actif est
            // « repris » ici et repart dans createEscrow, qui répond 409
            // payment-already-completed — l'expéditeur ne peut alors ni payer ni
            // reposter sur ce trajet. Voir settleIfAlreadyEscrowed.
            settleIfAlreadyEscrowed(existing);
            // Commande en ligne dont le voyageur a accepté le prix : c'est un accord, il ne se reprend pas ici (valeur,
            // nature du colis et fiche shopping seraient réécrites sans le voyageur). Il se paie par
            // /bids/{id}/negotiation/checkout. Refus AVANT toute mutation. Les colis ordinaires ne changent pas.
            if (BidService.isAgreedShoppingBid(existing)) {
                throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "shopping-agreement-pending",
                        "problem.shopping-agreement-pending");
            }
            // Le colis repris porte la déclaration de CETTE demande (entité gérée : écrite au commit).
            BidParcelValue.apply(existing, parcelValue, req.customsRiskAcknowledged(),
                    LocalDateTime.now(ZoneOffset.UTC));
            // Idem pour la nature du colis : la reprise suit la demande, ordinaire ou achat en ligne, dans les deux
            // sens (la fiche de l'ancienne demande est mise à jour ou retirée, jamais doublée).
            boolean wasShopping = existing.getParcelKind() == ParcelKind.SHOPPING;
            existing.setParcelKind(req.shopping() != null ? ParcelKind.SHOPPING : ParcelKind.STANDARD);
            if (req.shopping() != null || wasShopping) {
                shoppingGate.recordCreation(existing, req.shopping());
            }

            CreatePaymentRequest resumeReq = new CreatePaymentRequest();
            resumeReq.setBidId(existing.getId());
            resumeReq.setSavePaymentMethod(req.savePaymentMethod());
            // Code ajouté, changé ou retiré après avoir quitté la feuille de paiement : le prix figé au premier
            // essai ne vaut plus, l'expéditeur a vu un autre total. Un prix négocié ne porte pas de code promo.
            boolean promoChanged = existing.getNegotiatedGrossEur() == null
                    && !Objects.equals(promoCode, existing.getPromoCode());
            if (promoChanged) {
                requireUsablePromo(promoCode, sender.getId());
            }
            PaymentResponse resumed = promoChanged
                    ? paymentService.createEscrowWithNewPromo(resumeReq, firebaseUid, promoCode)
                    : paymentService.createEscrow(resumeReq, firebaseUid);
            return new BidCheckoutResponse(
                existing.getId(),
                resumed.getClientSecret(),
                stripePublishableKey,
                existing.getAwaitingPaymentExpiresAt(),
                resumed.getCurrency(),
                resumed.getPaymentMethodTypes()
            );
        }

        // Trajet caché : aucune NOUVELLE demande (la reprise d'un paiement en attente, plus haut, reste permise).
        if (announcement.isHidden()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-hidden", "problem.announcement-hidden");
        }

        boolean alreadyHasBid = bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
            sender.getId(), announcement.getId(),
            List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.ACCEPTED,
                    BidStatus.NEGOTIATING));
        if (alreadyHasBid) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "already-bid", "problem.already-bid.demande-cours-trajet");
        }

        // Aucun plafond de poids à la demande : tout expéditeur peut demander, même au-delà des kilos restants.
        // La place ne se prend qu'à l'acceptation (TripCapacity.assertAcceptable), où le voyageur peut l'augmenter.

        // Trajet bateau vendu au m³ : volume calculé par le serveur depuis les dimensions (422
        // boat-dimensions-required sans elles), comparé au volume restant (422 insufficient-volume), et prix
        // borné (422 volume-price-too-high), AVANT le bid et l'escrow. Hors trajet au m³ : dimensions ignorées.
        BigDecimal volumeM3 = ParcelFitRules.resolveBidVolume(announcement,
                req.lengthCm(), req.widthCm(), req.heightCm());
        ParcelFitRules.assertVolumeFits(announcement, volumeM3);
        if (volumeM3 != null) {
            BidNetTotal.bookableVolumeNet(announcement, volumeM3);
        }

        // Taille et poids max par colis du trajet : refus 422 AVANT le bid et l'escrow (aucun paiement).
        ItemSize itemSize = ItemSize.parseOrNull(req.itemSize());
        ParcelFitRules.assertFits(announcement, req.weightKg(), itemSize);

        List<BidGridItemRequest> gridItems = req.gridItems() != null ? req.gridItems() : List.of();
        boolean hasGrid = !gridItems.isEmpty();
        boolean hasKg   = req.weightKg() != null && req.weightKg().compareTo(BigDecimal.ZERO) > 0;

        if (!hasGrid && !hasKg && volumeM3 == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "bid-empty", "problem.bid-empty");
        }

        // Colis au volume : KG (barème unitaire), comme BidService.createBid.
        BidPricingMode bidMode = hasGrid && hasKg ? BidPricingMode.MIXED
                               : hasGrid          ? BidPricingMode.GRID
                               :                    BidPricingMode.KG;

        // Avant tout colis et tout appel Stripe : l'expéditeur a vu le total remisé, on ne le débite pas du prix
        // plein parce que le code a expiré entre le devis et le paiement.
        requireUsablePromo(promoCode, sender.getId());

        String ip = resolveClientIp(httpRequest);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        BidEntity bid = new BidEntity();
        bid.setPromoCode(promoCode);
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(sender.getId());
        // La devise est celle de l'annonce, jamais le défaut de l'entité.
        bid.setCurrency(announcement.getCurrency());
        bid.setWeightKg(hasKg ? req.weightKg() : null);
        bid.setItemSize(itemSize);
        bid.setVolumeM3(volumeM3);
        bid.setPricingMode(bidMode);
        bid.setDescription(req.description());
        bid.setContentCategory(normalizedContentCategory);
        recipientDesignation.apply(bid, sender.getId(), announcement.getTravelerId(),
                req.recipientName(), req.recipientPhone(), req.recipientUsername());
        bid.setDisclaimerSignedAt(now);
        bid.setDisclaimerSignedIp(ip);
        BidParcelValue.apply(bid, parcelValue, req.customsRiskAcknowledged(), now);
        if (req.shopping() != null) {
            bid.setParcelKind(ParcelKind.SHOPPING);
        }
        bid.setStatus(BidStatus.AWAITING_PAYMENT);
        bid.setAwaitingPaymentExpiresAt(now.plusMinutes(AWAITING_PAYMENT_GRACE_MINUTES));
        // Grille figée à la création (un bid repris plus haut garde celle qu'il porte déjà).
        commissionGridService.current().ifPresent(g -> bid.setCommissionGridId(g.id()));

        BidEntity saved = bidRepository.save(bid);
        if (req.shopping() != null) {
            shoppingGate.recordCreation(saved, req.shopping());
        }
        recipientDesignation.audit(saved, sender.getId());

        // Traitement grid items et calcul gridNet
        BigDecimal gridNet = BigDecimal.ZERO;
        if (hasGrid) {
            List<BidGridItemEntity> bidGridItems = new ArrayList<>();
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
                gridNet = gridNet.add(annItem.getUnitPriceNet().multiply(BigDecimal.valueOf(gReq.quantity())));
            }
            bidGridItemRepository.saveAll(bidGridItems);
        }

        bidPhotoService.attachPhotos(saved.getId(), sender.getId(), req.photoKeys());
        // Détection automatique d'envoi d'argent (signalements/, après le commit).
        eventPublisher.publishEvent(new com.yadony.api.matching.events.BidDescriptionSubmittedEvent(
                saved.getId(), sender.getId(), saved.getDescription()));

        // Part au barème (poids × prix au kilo, ou volume × prix au m³) : la même règle que le recalcul
        // serveur de PaymentService.createEscrow, sinon 422 amount-mismatch.
        BigDecimal totalNet = gridNet.add(BidNetTotal.scheduleNet(saved, announcement));

        // Délégation à PaymentService — crée le PaymentIntent Stripe
        CreatePaymentRequest paymentReq = new CreatePaymentRequest();
        paymentReq.setBidId(saved.getId());
        paymentReq.setTotalNetEur(totalNet);
        paymentReq.setSavePaymentMethod(req.savePaymentMethod());
        PaymentResponse paymentResp = paymentService.createEscrow(paymentReq, firebaseUid);

        // Backfill paymentIntentId on the bid so schedulers can find it
        saved.setPaymentIntentId(paymentResp.getStripePaymentIntentId());
        bidRepository.save(saved);

        return new BidCheckoutResponse(
            saved.getId(),
            paymentResp.getClientSecret(),
            stripePublishableKey,
            saved.getAwaitingPaymentExpiresAt(),
            paymentResp.getCurrency(),
            paymentResp.getPaymentMethodTypes()
        );
    }

    /**
     * Ouvre l'escrow Stripe sur un bid <b>existant</b> dont la négociation de prix a
     * abouti ({@code BidNegotiationService.accept}).
     *
     * <p>{@link #checkout} ne convient pas : il crée toujours un bid neuf. Le bid
     * négocié existe déjà — c'est lui qui a porté toute la discussion, ses articles,
     * ses photos et le prix convenu — et le repasser par {@code checkout} produirait
     * un doublon au tarif catalogue.
     *
     * <p>Aucun montant ne transite : {@code PaymentService.createEscrow} relit
     * {@code negotiatedGrossEur} / {@code negotiatedNetEur} figés sur le bid. Cette
     * méthode ne fait qu'en vérifier l'éligibilité et reporter le {@code paymentIntentId}
     * sur le bid, sans quoi ni {@code POST /bids/{id}/confirm-payment} ni
     * {@code AwaitingPaymentCleanupScheduler} ne sauraient le retrouver.
     *
     * <p>La suite est celle d'un paiement carte ordinaire : l'expéditeur confirme dans
     * la sheet Stripe, {@code confirm-payment} (ou le webhook) promeut le bid en
     * {@code PAYMENT_ESCROWED}, puis le voyageur l'accepte.
     */
    @Transactional(noRollbackFor = BidAlreadyPaidException.class)
    @CacheEvict(value = "announcements-search", allEntries = true)
    public BidCheckoutResponse negotiationCheckout(String firebaseUid, UUID bidId) {
        UserEntity sender = userRepository.findByFirebaseUid(firebaseUid)
            .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found"));

        BidEntity bid = bidRepository.findByIdForUpdate(bidId)
            .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "bid-not-found", "problem.bid-not-found"));

        // Seul l'expéditeur paie. Le voyageur, lui, n'a rien à régler ici.
        if (!bid.getSenderId().equals(sender.getId())) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.demande-appartient");
        }

        if (bid.getNegotiatedGrossEur() == null || bid.getNegotiatedNetEur() == null) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "bid-not-negotiated", "problem.bid-not-negotiated");
        }

        // Un accord mobile money se paie par POST /bids/{id}/mobile-money/initiate, jamais par
        // la carte : le PaymentEntity pawaPay existe déjà et la capacité est réservée. La garde
        // CFA ci-dessous le couvre aujourd'hui (pawaPay n'existe qu'en XOF/XAF), mais un
        // futur rail mobile money hors zone CFA ouvrirait sinon un escrow Stripe en doublon.
        if (bid.getPaymentMethod() == com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "bid-paid-by-mobile-money", "problem.bid-paid-by-mobile-money");
        }

        // Même garde que checkout() : le rail carte n'existe pas en zone CFA. createEscrow la
        // répète en aval, mais un chemin de paiement ne doit pas dépendre d'un seul filet.
        if (!CurrencyPaymentRails.allowsCode(bid.getCurrency(),
                com.yadony.api.payments.cash.PaymentMethod.STRIPE)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method-unavailable-for-currency", "problem.payment-method-unavailable-for-currency.zone-accepte-paiement-carte");
        }

        // Auto-réparation AVANT la garde de statut : voir settleIfAlreadyEscrowed.
        settleIfAlreadyEscrowed(bid);

        // Filtre à la fois le fil encore ouvert (NEGOTIATING), le fil refusé/annulé et
        // l'accord en espèces (PENDING) — ce dernier n'a aucun paiement en ligne à ouvrir.
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "bid-not-awaiting-payment", "problem.bid-not-awaiting-payment.demande-attend-paiement-statut", bid.getStatus());
        }

        // Lot B (revue round 3, Critical B) : garde AVANT tout appel createEscrow — sœur de
        // celle de checkout() (ligne ~84), mais restreinte à OUT_OF_MARKET (pas != ACTIVE) :
        // ce bid a déjà négocié son prix et sa place sur un trajet potentiellement partagé,
        // qui peut légitimement être passé FULL entretemps (autre expéditeur payé) sans que
        // ce paiement-ci doive être bloqué. PaymentService.createEscrow ne le fait pas à sa
        // place : sa validation porte sur le statut du bid, jamais sur celui de l'annonce.
        AnnouncementEntity announcement = announcementRepository.findByIdForUpdate(bid.getAnnouncementId())
            .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "announcement-not-found", "problem.announcement-not-found"));
        if (AnnouncementStatus.OUT_OF_MARKET.contains(announcement.getStatus())) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "announcement-not-active", "problem.announcement-not-active");
        }
        // FLUTTER-GA : un accord négocié ne se paie plus après la date limite de dépôt.
        HandoverDeadlineRules.assertNotPassed(announcement);

        CreatePaymentRequest paymentReq = new CreatePaymentRequest();
        paymentReq.setBidId(bid.getId());
        PaymentResponse paymentResp = paymentService.createEscrow(paymentReq, firebaseUid);

        bid.setPaymentIntentId(paymentResp.getStripePaymentIntentId());
        bidRepository.save(bid);

        auditService.log("BID", bid.getId(), "BID_NEGOTIATION_CHECKOUT", sender.getId(),
            java.util.Map.of(
                "announcementId", String.valueOf(bid.getAnnouncementId()),
                "grossEur", bid.getNegotiatedGrossEur().toPlainString(),
                "piId", String.valueOf(paymentResp.getStripePaymentIntentId())));

        return new BidCheckoutResponse(
            bid.getId(),
            paymentResp.getClientSecret(),
            stripePublishableKey,
            bid.getAwaitingPaymentExpiresAt(),
            paymentResp.getCurrency(),
            paymentResp.getPaymentMethodTypes()
        );
    }

    /**
     * Rattrape un bid resté en {@code AWAITING_PAYMENT} alors que son escrow Stripe
     * est en réalité déjà actif, et coupe court au paiement.
     *
     * <p>Deux filets doivent normalement promouvoir le bid après l'autorisation :
     * le webhook {@code payment_intent.amount_capturable_updated} et l'appel client
     * {@code POST /bids/{id}/confirm-payment}. Quand les deux manquent (webhook non
     * délivré ET écran quitté avant l'envoi de la confirmation), le bid reste en
     * {@code AWAITING_PAYMENT} avec un {@code payments} déjà en {@code ESCROW} :
     * l'expéditeur voit « à payer », mais tout nouveau paiement se heurte au 409
     * {@code payment-already-completed} de {@code createEscrow}, et la reprise
     * d'idempotence de {@link #checkout} le renvoie dans la même impasse même après
     * annulation du fil. Aucune sortie côté utilisateur.
     *
     * <p>On rejoue donc ici le filet manquant — {@code confirmBidPayment} interroge
     * Stripe et promeut le bid s'il est réellement autorisé — puis on répond 409
     * {@code bid-already-paid} pour que le client recharge et affiche l'état à jour.
     *
     * <p>Coût nul sur un premier paiement : sans {@code paymentIntentId} sur le bid,
     * {@code confirmBidPayment} sort immédiatement sans appeler Stripe. Une panne
     * Stripe ne bloque pas un paiement légitime : l'échec est avalé et le flux normal
     * reprend la main.
     */
    private void settleIfAlreadyEscrowed(BidEntity bid) {
        if (bid.getStatus() != BidStatus.AWAITING_PAYMENT || bid.getPaymentIntentId() == null) {
            return;
        }
        boolean settled;
        try {
            // Variante qui ne marque pas rollback-only CETTE transaction sur une erreur métier.
            settled = paymentService.confirmBidPaymentWithinCaller(bid.getId());
        } catch (YadonyBusinessException e) {
            // Stripe injoignable (avant toute écriture) : on ne transforme pas un incident
            // transitoire en refus de paiement, le parcours normal continue. Un conflit de
            // verrou, lui, n'est jamais avalé : PostgreSQL a déjà avorté la transaction.
            return;
        }
        if (settled) {
            // Exception dédiée, déclarée en noRollbackFor sur checkout et
            // negotiationCheckout : la promotion du bid que confirmBidPayment vient de
            // faire dans CETTE transaction doit survivre au 409, sinon l'expéditeur lit
            // « déjà payé » et retrouve un colis toujours « à payer ».
            throw new BidAlreadyPaidException();
        }
    }

    /** Code promo comme il est rangé sur le colis : sans espaces, en majuscules ; vide = aucun code. */
    private static String normalizePromoCode(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip().toUpperCase(Locale.ROOT);
    }

    /** Refuse (422/404 {@code promo-*}) un code que l'expéditeur ne peut pas utiliser. Sans code : rien. */
    private void requireUsablePromo(String promoCode, UUID senderId) {
        if (promoCode != null) {
            promoService.validateAndGetDiscount(promoCode, senderId, PromoCodeTarget.SENDER);
        }
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String[] parts = forwarded.split(",");
            // Use the last value added by the trusted proxy — the client cannot spoof it
            return parts[parts.length - 1].trim();
        }
        return request.getRemoteAddr();
    }
}
