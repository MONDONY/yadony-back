package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.CommissionRateResolver;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.MessagingMute;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.commission.CommissionPromoLabel;
import com.yadony.api.common.commission.CommissionReductions;
import com.yadony.api.common.commission.CommissionResult;
import com.yadony.api.common.commission.ThreadCommissionPricing;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.payments.PriceBreakdown;
import com.yadony.api.payments.cash.CommissionSource;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.cash.dto.AcceptBidResponse;
import com.yadony.api.payments.cash.dto.AcceptanceStatusDto;
import com.yadony.api.payments.cash.dto.ConfirmAcceptanceResponse;
import com.yadony.api.payments.currency.CurrencyBounds;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.requests.CashGatePort;
import com.yadony.api.requests.NegotiationEscrowPort;
import com.yadony.api.requests.NegotiationMobileMoneyPort;
import com.yadony.api.requests.NegotiationProperties;
import com.yadony.api.requests.RequestsConfig;
import com.yadony.api.requests.dto.*;
import com.yadony.api.requests.entity.*;
import com.yadony.api.requests.event.*;
import com.yadony.api.requests.repository.*;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class NegotiationService {

    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(NegotiationService.class);

    /** Code RFC 7807 : retrait d'une offre déjà acceptée, en attente de paiement (FLUTTER-F9). */
    public static final String OFFER_ACCEPTED_AWAITING_PAYMENT = "offer-accepted-awaiting-payment";

    private final PackageRequestRepository requestRepo;
    private final NegotiationThreadRepository threadRepo;
    private final NegotiationMessageRepository messageRepo;
    private final UserRepository userRepository;
    private final com.yadony.api.matching.AnnouncementRepository announcementRepo;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditService auditService;
    private final RequestsConfig config;
    private final NegotiationProperties negotiationProperties;
    private final CashGatePort cashGatePort;
    private final NegotiationEscrowPort escrowPort;
    private final StorageService storageService;
    private final PackageRequestPhotoService photoService;
    private final CommissionRateResolver commissionRateResolver;
    private final com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    private final NegotiationMobileMoneyPort mobileMoneyPort;
    private final MessagesResolver messagesResolver;
    private final com.yadony.api.matching.TransportModeGuard transportModeGuard;

    /**
     * Commission des fils à grille figée, celle que prélève le rail espèces ; injectée par champ,
     * comme dans {@code PaymentService}, pour ne pas toucher aux constructeurs des tests unitaires.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private ThreadCommissionPricing threadCommissionPricing;

    public NegotiationService(PackageRequestRepository requestRepo,
                               NegotiationThreadRepository threadRepo,
                               NegotiationMessageRepository messageRepo,
                               UserRepository userRepository,
                               com.yadony.api.matching.AnnouncementRepository announcementRepo,
                               ApplicationEventPublisher eventPublisher,
                               AuditService auditService,
                               RequestsConfig config,
                               NegotiationProperties negotiationProperties,
                               CashGatePort cashGatePort,
                               NegotiationEscrowPort escrowPort,
                               StorageService storageService,
                               PackageRequestPhotoService photoService,
                               CommissionRateResolver commissionRateResolver,
                               com.yadony.api.payments.currency.ExchangeRateService exchangeRateService,
                               NegotiationMobileMoneyPort mobileMoneyPort,
                               MessagesResolver messagesResolver,
                               com.yadony.api.matching.TransportModeGuard transportModeGuard) {
        this.requestRepo = requestRepo;
        this.threadRepo = threadRepo;
        this.messageRepo = messageRepo;
        this.userRepository = userRepository;
        this.announcementRepo = announcementRepo;
        this.eventPublisher = eventPublisher;
        this.auditService = auditService;
        this.config = config;
        this.negotiationProperties = negotiationProperties;
        this.cashGatePort = cashGatePort;
        this.escrowPort = escrowPort;
        this.storageService = storageService;
        this.photoService = photoService;
        this.commissionRateResolver = commissionRateResolver;
        this.exchangeRateService = exchangeRateService;
        this.mobileMoneyPort = mobileMoneyPort;
        this.messagesResolver = messagesResolver;
        this.transportModeGuard = transportModeGuard;
    }

    /**
     * Self-reference resolved to the Spring proxy so {@link #checkout} can call
     * the {@code @Transactional} {@link #finalizeAfterPayment} <em>through</em>
     * the proxy: the commit-time {@link org.springframework.orm.ObjectOptimisticLockingFailureException}
     * (raised when the concurrent webhook finalize wins the {@code version} race)
     * then propagates back to {@code checkout}'s catch instead of bubbling raw to
     * the controller. Lazily injected to avoid a self-referential bean cycle at
     * startup; defaults to {@code this} so unit tests (no Spring context) work.
     */
    private NegotiationService self = this;

    @org.springframework.beans.factory.annotation.Autowired
    public void setSelf(@org.springframework.context.annotation.Lazy NegotiationService self) {
        this.self = self;
    }

    /**
     * Réglage {@code nearby_package_match_enabled} : accepter un trajet proche. Sans réglage injecté (tests
     * unitaires construits à la main), éteint.
     */
    private com.yadony.api.config.PlatformSettingsService platformSettings;

    @org.springframework.beans.factory.annotation.Autowired
    public void setPlatformSettings(com.yadony.api.config.PlatformSettingsService platformSettings) {
        this.platformSettings = platformSettings;
    }

    /** « Paris → Dakar » quand une ville du trajet lié n'est pas celle de la demande, sinon null. */
    static String otherCityTrip(com.yadony.api.matching.AnnouncementEntity trip, PackageRequestEntity request) {
        if (trip == null || com.yadony.api.matching.CorridorProximity.sameCities(trip.getDepartureCity(),
                trip.getArrivalCity(), request.getDepartureCity(), request.getArrivalCity())) {
            return null;
        }
        return com.yadony.api.common.MatchingTextUtil.corridorLabel(trip.getDepartureCity(), trip.getArrivalCity());
    }

    /** Une ville identique, l'autre dans le même pays, et la fonctionnalité allumée au back-office. */
    private boolean isNearbyTripAllowed(com.yadony.api.matching.AnnouncementEntity trip, PackageRequestEntity request) {
        return platformSettings != null && platformSettings.nearbyPackageMatchEnabled()
            && com.yadony.api.matching.CorridorProximity.isNearby(
                com.yadony.api.matching.CorridorProximity.Route.of(trip),
                com.yadony.api.matching.CorridorProximity.Route.of(request, announcementRepo::findCountryCodeByCityName));
    }

    /** Sanction de messagerie sur un texte joint ({@link MessagingMute}) ; sans texte, le compte n'est pas relu. */
    private void assertMayWrite(UUID authorId, String words) {
        if (words != null && !words.isBlank()) {
            userRepository.findById(authorId).ifPresent(author -> MessagingMute.assertMayWrite(author, words));
        }
    }

    /** Texte d'un refus tel que l'autre partie le lira : retiré si l'auteur est coupé, le refus passe toujours. */
    private String visibleWords(UUID authorId, String words) {
        return words == null || words.isBlank() ? words
            : MessagingMute.visibleWords(userRepository.findById(authorId).orElse(null), words);
    }

    /**
     * D4 : voyageur suspendu de publication (retour de colis non rendu, décision
     * admin). Ferme le contournement du trajet dédié — le seul chemin qui créait
     * une annonce sans passer par {@code AnnouncementService.assertPublishingNotSuspended}.
     * Ne s'applique qu'à la création d'un nouveau trajet ({@link #start} quand
     * {@code req.createDedicatedTrip()} est vrai, et {@link #createDedicatedTrip}) :
     * faire une offre sur un trajet déjà publié n'est pas un acte de publication.
     */
    private void assertPublishingNotSuspended(UserEntity traveler) {
        if (traveler.isPublishingSuspended()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "publishing-suspended", "problem.publishing-suspended");
        }
    }

    /**
     * Prix minimum par kilo du voyageur, appliqué à une contre-offre de l'expéditeur
     * sur un fil de demande. Le prix d'un fil est le net du voyageur ; l'équivalent au
     * kilo se rapporte au poids de la demande. Sans garde injectée (tests unitaires
     * construits à la main), aucun contrôle.
     */
    private com.yadony.api.settings.MinPricePerKgGuard minPriceGuard;

    @org.springframework.beans.factory.annotation.Autowired
    public void setMinPriceGuard(com.yadony.api.settings.MinPricePerKgGuard minPriceGuard) {
        this.minPriceGuard = minPriceGuard;
    }

    /**
     * Garde « limite mensuelle de trajets » : le trajet dédié créé ici contourne
     * {@code AnnouncementService.assertCanPublish}, il passe donc par le même garde. Sans garde injectée
     * (tests unitaires construits à la main), aucun contrôle.
     */
    private com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate;

    @org.springframework.beans.factory.annotation.Autowired
    public void setPublishingLimitGate(com.yadony.api.travelerstatus.PublishingLimitGate publishingLimitGate) {
        this.publishingLimitGate = publishingLimitGate;
    }

    /** @param departureDate départ du trajet dédié, qui prend une place dans sa semaine (plafond hebdomadaire) */
    private void assertCanPublish(UserEntity traveler, java.time.LocalDate departureDate) {
        if (publishingLimitGate != null) {
            publishingLimitGate.assertCanPublish(traveler, java.util.Collections.singletonList(departureDate));
        }
    }

    private void assertAtLeastTravelerMinimum(NegotiationThreadEntity thread, PackageRequestEntity request,
                                              BigDecimal netPrice) {
        if (minPriceGuard == null) {
            return;
        }
        BigDecimal rate = displayRate(thread);
        minPriceGuard.assertAtLeastMinimum(thread.getTravelerId(), netPrice, request.getWeightKg(),
            thread.getCurrency(), rate);
    }

    /**
     * Réglage « profils vérifiés uniquement » de l'expéditeur ({@code contactKycOnly}),
     * appliqué au voyageur qui lui fait une offre : même 403 {@code contact-kyc-required}
     * que l'expéditeur non vérifié sur le trajet d'un voyageur qui a activé l'option.
     */
    private void assertSenderAcceptsTraveler(UUID senderId, UserEntity traveler) {
        if (traveler.getKycStatus() == KycStatus.VERIFIED) {
            return;
        }
        UserEntity sender = userRepository.findById(senderId).orElse(null);
        if (sender != null && sender.isContactKycOnly()) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "contact-kyc-required", "problem.contact-kyc-required");
        }
    }

    @Transactional
    public NegotiationThreadResponse start(UUID travelerId, NegotiationStartRequest req) {
        UserEntity traveler = userRepository.findById(travelerId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        MessagingMute.assertMayWrite(traveler, req.body());

        if (traveler.getKycStatus() != KycStatus.VERIFIED) {
            // L'expéditeur qui a gardé « profils vérifiés uniquement » reçoit la même
            // réponse que le voyageur dans le sens inverse (BidService#assertCanBidOn) :
            // 403 contact-kyc-required, que l'app affiche déjà. Sinon, l'exigence
            // propre à l'offre sur une demande (voyageur vérifié) reste kyc/not-verified.
            requestRepo.findById(req.packageRequestId())
                .ifPresent(r -> assertSenderAcceptsTraveler(r.getSenderId(), traveler));
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "kyc/not-verified");
        }

        // Verrou pessimiste : sans lui, un unpublish() concurrent (qui verrouille
        // via findByIdForUpdate) peut être silencieusement annulé par ce start()
        // qui repasserait la demande à NEGOTIATING juste après.
        PackageRequestEntity request = requestRepo.findByIdForUpdate(req.packageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (request.getSenderId().equals(travelerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/cannot-bid-own-request");
        }

        if (request.getStatus() == PackageRequestStatus.EXPIRED) {
            throw new ResponseStatusException(HttpStatus.GONE, "request/expired");
        }

        if (request.getStatus() == PackageRequestStatus.DRAFT) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found");
        }

        if (request.getStatus() == PackageRequestStatus.ACCEPTED
                || request.getStatus() == PackageRequestStatus.COMPLETED
                || request.getStatus() == PackageRequestStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/already-finalized");
        }

        if (request.getStatus() != PackageRequestStatus.OPEN
                && request.getStatus() != PackageRequestStatus.NEGOTIATING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/not-open");
        }

        assertPriceWithinBounds(req.proposedPriceEur(), request.getCurrency());

        if (!request.isNegotiable()) {
            if (request.getTargetPriceEur() == null
                || req.proposedPriceEur().compareTo(request.getTargetPriceEur()) != 0) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "negotiation/firm-price-must-match");
            }
        }

        if (threadRepo.findActiveByPackageRequestIdAndTravelerId(req.packageRequestId(), travelerId).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/duplicate-thread");
        }

        long openCount = threadRepo.countByTravelerIdAndStatus(travelerId, NegotiationThreadStatus.OPEN);
        if (openCount >= config.maxOpenThreadsPerTraveler()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/max-open-reached");
        }

        long recent = threadRepo.countCreatedBy(travelerId, LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        if (recent >= config.threadsPerMinuteRateLimit()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "negotiation/rate-limit");
        }

        // Trajet obligatoire dès l'offre (cf. spec 2026-08-16) : soit un trajet
        // existant validé, soit la création d'un trajet dédié. Exactement l'un des
        // deux doit être fourni — un record ne peut pas exprimer un XOR en Bean
        // Validation pur, la vérification se fait donc ici.
        if (req.travelerAnnouncementId() != null && req.createDedicatedTrip()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "trip-not-eligible-both");
        }
        if (req.travelerAnnouncementId() == null && !req.createDedicatedTrip()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "trip-required");
        }

        com.yadony.api.matching.AnnouncementEntity linkedTripAnn;
        java.util.Set<PaymentMethod> availableMethods;
        java.time.LocalDate resolvedTravelDate;

        if (req.createDedicatedTrip()) {
            assertPublishingNotSuspended(traveler);
            assertCanPublish(traveler, req.dedicatedTrip() == null ? null : req.dedicatedTrip().departureDate());
            if (req.dedicatedTrip() == null) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "dedicated-trip-invalid");
            }
            if (!fitsRequestDateWindow(request, req.dedicatedTrip().departureDate())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "announcement/date-mismatch");
            }
            availableMethods = computeAvailableMethods(request, traveler);
            assertNonEmptyOrThrow(availableMethods, request.getAcceptedPaymentMethods());
            linkedTripAnn = announcementRepo.save(
                buildDedicatedTripAnnouncement(request, traveler, req.proposedPriceEur(), req.dedicatedTrip()));
            resolvedTravelDate = linkedTripAnn.getDepartureDate();
            auditService.log("ANNOUNCEMENT", linkedTripAnn.getId(), "DEDICATED_TRIP_CREATED_AT_OFFER", travelerId,
                Map.of("packageRequestId", request.getId().toString()));
        } else {
            linkedTripAnn = validateAndFetchExistingTrip(req.travelerAnnouncementId(), travelerId, request);
            availableMethods = computeAvailableMethods(request, traveler);
            assertNonEmptyOrThrow(availableMethods, request.getAcceptedPaymentMethods());
            resolvedTravelDate = linkedTripAnn.getDepartureDate();
        }

        NegotiationThreadEntity thread = new NegotiationThreadEntity();
        thread.setPackageRequestId(req.packageRequestId());
        thread.setTravelerId(travelerId);
        thread.setTravelerAnnouncementId(linkedTripAnn.getId());
        thread.setTravelerTravelDate(resolvedTravelDate);
        thread.setTravelerAvailableKg(offerTravelerKg(req.travelerAvailableKg(), request, linkedTripAnn));
        thread.setStatus(NegotiationThreadStatus.OPEN);
        // Le fil hérite de la grille de sa demande (même null) : jamais de la grille du jour.
        thread.setCommissionGridId(request.getCommissionGridId());
        // Le prix payé par l'expéditeur reste toujours dans la devise de
        // l'annonce (trajet), jamais celle de sa demande — cf. spec
        // 2026-08-20-devise-par-annonce §"Le prix payé par l'expéditeur
        // reste toujours dans la devise de l'annonce".
        thread.setCurrency(linkedTripAnn.getCurrency());
        thread.setCurrentPriceEur(req.proposedPriceEur());
        thread.setRoundsCount((short) 1);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        thread.setAvailablePaymentMethods(availableMethods);
        // Code promo saisi par l'expéditeur à la publication de sa demande (étape 3)
        // → appliqué automatiquement au paiement, sans re-saisie (cf. javadoc
        // NegotiationThreadEntity.promoCode).
        thread.setPromoCode(request.getPromoCode());

        NegotiationThreadEntity saved = threadRepo.save(thread);

        NegotiationMessageEntity msg = NegotiationMessageEntity.create(
            saved.getId(), travelerId, NegotiationMessageKind.PROPOSAL,
            req.proposedPriceEur(), req.body()
        );
        messageRepo.save(msg);

        if (request.getStatus() == PackageRequestStatus.OPEN) {
            request.setStatus(PackageRequestStatus.NEGOTIATING);
            requestRepo.save(request);
        }

        eventPublisher.publishEvent(new NegotiationStartedEvent(
            saved.getId(), saved.getPackageRequestId(),
            request.getSenderId(), travelerId, req.proposedPriceEur(),
            saved.getCurrency(), senderGross(saved, request.getSenderId(), req.proposedPriceEur()),
            otherCityTrip(linkedTripAnn, request)
        ));

        auditService.log("NEGOTIATION_THREAD", saved.getId(), "CREATED", travelerId,
            Map.of("price", req.proposedPriceEur().toString()));

        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        return toResponse(saved, List.of(toMessageResponse(msg)), null, traveler, request, travelerId, senderName, linkedTripAnn);
    }

    @Transactional
    /**
     * Vérifie qu'un prix proposé atteint le plus petit montant de sa devise.
     *
     * <p>Les DTO ne portent qu'un garde-fou technique large : une annotation Bean
     * Validation est une constante de compilation et ne peut pas connaître la devise
     * du fil. Le plancher réel se calcule donc ici. Il n'y a plus de plafond métier :
     * le 500 € mis à l'échelle par devise (327 978 XOF) a été retiré le 2026-09-19,
     * il refusait encore des contre-offres réalistes en franc CFA. Seul le CHECK SQL
     * de V256 (1 000 000) borne encore la colonne.
     */
    private void assertPriceWithinBounds(java.math.BigDecimal price, String currencyCode) {
        SupportedCurrency currency = SupportedCurrency.fromCodeOrDefault(currencyCode);
        java.math.BigDecimal min = CurrencyBounds.smallestUnit(currency);
        if (price.compareTo(min) < 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "negotiation/price-out-of-bounds");
        }
    }

    public NegotiationThreadResponse counter(UUID callerId, UUID threadId, NegotiationCounterRequest req) {
        assertMayWrite(callerId, req.body());
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));

        if (thread.getStatus() != NegotiationThreadStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.GONE, "thread/expired");
        }

        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (!request.isNegotiable()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "negotiation/counter-not-allowed-firm-price");
        }

        assertPriceWithinBounds(req.proposedPriceEur(), thread.getCurrency());

        UUID senderId = request.getSenderId();
        UUID travelerId = thread.getTravelerId();
        if (!callerId.equals(senderId) && !callerId.equals(travelerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }

        if (thread.getRoundsCount() >= config.maxNegotiationRounds()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/max-rounds-reached");
        }

        // Rejoués à chaque tour, dans le sens de l'offre : le voyageur doit rester
        // admissible au réglage « profils vérifiés uniquement » de l'expéditeur, et la
        // contre-offre de l'expéditeur respecter le prix minimum par kilo du voyageur.
        if (callerId.equals(travelerId)) {
            userRepository.findById(travelerId)
                .ifPresent(t -> assertSenderAcceptsTraveler(senderId, t));
        } else {
            assertAtLeastTravelerMinimum(thread, request, req.proposedPriceEur());
        }

        List<NegotiationMessageEntity> messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId);
        if (messages.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/inconsistent-thread");
        }
        NegotiationMessageEntity lastMessage = messages.get(messages.size() - 1);
        if (lastMessage.getFromUserId().equals(callerId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/not-your-turn");
        }

        NegotiationMessageEntity msg = NegotiationMessageEntity.create(
            threadId, callerId, NegotiationMessageKind.COUNTER, req.proposedPriceEur(), req.body());
        messageRepo.save(msg);

        thread.setCurrentPriceEur(req.proposedPriceEur());
        thread.setRoundsCount((short) (thread.getRoundsCount() + 1));
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        UUID toUser = callerId.equals(senderId) ? travelerId : senderId;
        eventPublisher.publishEvent(new NegotiationCounterPostedEvent(
            threadId, msg.getId(), callerId, toUser, req.proposedPriceEur(),
            thread.getRoundsCount().intValue(), thread.getCurrency(),
            toUser.equals(senderId) ? senderGross(thread, senderId, req.proposedPriceEur()) : req.proposedPriceEur()
        ));
        auditService.log("NEGOTIATION_THREAD", threadId, "COUNTER_POSTED", callerId,
            Map.of("price", req.proposedPriceEur().toString(),
                "round", String.valueOf(thread.getRoundsCount())));

        List<NegotiationMessageEntity> allMsgs = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId);
        List<NegotiationMessageResponse> responses = allMsgs.stream().map(this::toMessageResponse).toList();
        UserEntity traveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        // Le trajet lié porte le mode (et le résumé) quand la demande est « peu importe » :
        // sans lui, le fil perdrait son icône après une contre-offre.
        com.yadony.api.matching.AnnouncementEntity linkedAnn = thread.getTravelerAnnouncementId() != null
            ? announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null)
            : null;
        return toResponse(thread, responses, null, traveler, request, callerId, senderName, linkedAnn);
    }

    @Transactional
    public void reject(UUID callerId, UUID threadId, NegotiationRejectRequest req) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));

        if (thread.getStatus() != NegotiationThreadStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/already-finalized");
        }

        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        UUID senderId = request.getSenderId();
        UUID travelerId = thread.getTravelerId();
        if (!callerId.equals(senderId) && !callerId.equals(travelerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }

        NegotiationMessageEntity msg = NegotiationMessageEntity.create(
            threadId, callerId, NegotiationMessageKind.REJECT, null, visibleWords(callerId, req.reason()));
        messageRepo.save(msg);

        thread.setStatus(NegotiationThreadStatus.REJECTED);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);
        reopenRequestWhenNoActiveNegotiation(request);
        softDeleteOrphanedDedicatedTrip(thread.getTravelerAnnouncementId(), request, callerId, threadId,
            "DEDICATED_TRIP_ORPHANED_ON_REJECT");

        auditService.log("NEGOTIATION_THREAD", threadId, "REJECTED", callerId,
            Map.of("reason", req.reason() != null ? req.reason() : ""));
    }

    /**
     * Either participant (sender or traveler) ends the negotiation before payment.
     * Allowed while the thread is still OPEN, AWAITING_TRIP, AWAITING_PAYMENT or
     * AWAITING_COMMISSION — once ACCEPTED (paid) the thread can no longer be
     * cancelled this way.
     *
     * <p>AWAITING_COMMISSION is cancellable here on purpose: {@code declineCommission}
     * is the traveler's own way out, but it leaves the sender with no way to end a
     * thread whose traveler has simply gone quiet, other than waiting out the whole
     * commission window. A commission already paid on that thread is refunded — see
     * {@code refundCommission} on {@link NegotiationCancelledEvent}.
     *
     * If a Stripe escrow hold is in flight (AWAITING_PAYMENT), it is released
     * (idempotent, best-effort) and any orphaned DEDICATED trip announcement
     * created exclusively for this request is soft-deleted, mirroring
     * {@link #refuseTrip}. The other party is notified via
     * {@link NegotiationCancelledEvent}. The linked {@code PackageRequest} is
     * intentionally left untouched — it can still be negotiated with other
     * travelers.
     */
    @Transactional
    public void cancelNegotiation(UUID callerId, UUID threadId, String reason) {
        // Demande verrouillée AVANT la lecture du fil, comme settleCommission,
        // declineCommission, finalizeInternal et le balayage d'expiration. Un fil
        // AWAITING_COMMISSION est annulable ici, donc cette méthode court
        // désormais contre un règlement de commission concurrent : sans le même
        // ordre de verrouillage, les deux transactions s'attendraient en croix.
        UUID packageRequestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findByIdForUpdate(packageRequestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));

        boolean isTraveler = callerId.equals(thread.getTravelerId());
        boolean isSender = callerId.equals(request.getSenderId());
        if (!isTraveler && !isSender) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }

        // Tout fil actif est annulable par un participant ; une fois scellé
        // (ACCEPTED) ou déjà mort, il ne l'est plus. isActive() fait autorité
        // sur cet ensemble, comme dans sealAcceptedThread et cancel().
        NegotiationThreadStatus st = thread.getStatus();
        if (!st.isActive()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/not-cancellable");
        }
        // FLUTTER-F9 : une fois le prix accepté, l'expéditeur paie (AWAITING_PAYMENT) ou son
        // dépôt mobile money est en vol (AWAITING_DEPOSIT). Le voyageur ne peut plus retirer
        // son offre pendant ce délai : son retrait faisait échouer le paiement en cours sur
        // une 409 générique. L'expéditeur garde la main, et l'expiration du délai de
        // paiement (NegotiationExpiryRunner) libère toujours le voyageur.
        if (isTraveler && !isSender && isAwaitingSenderPayment(st)) {
            throw offerAcceptedAwaitingPayment(st);
        }

        // Soft-delete du trajet DÉDIÉ orphelin (créé exclusivement pour cette
        // demande via createDedicatedTrip) — miroir exact de refuseTrip. C'est
        // du travail DB transactionnel, donc il reste inline. Depuis que start()
        // attache le trajet dès la création (Task 4), un trajet dédié peut exister
        // dès OPEN, pas seulement AWAITING_PAYMENT — donc pas de garde de statut ici.
        softDeleteOrphanedDedicatedTrip(thread.getTravelerAnnouncementId(), request, callerId, threadId,
            "DEDICATED_TRIP_ORPHANED_ON_CANCEL");

        thread.setStatus(NegotiationThreadStatus.CANCELLED);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);
        reopenRequestWhenNoActiveNegotiation(request);

        UUID otherParty = isSender ? thread.getTravelerId() : request.getSenderId();
        String byName = userRepository.findById(callerId).map(this::buildDisplayName).orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        // Le statut d'AVANT la mutation part dans l'événement : les effets
        // financiers (annuler un hold Stripe en vol, rembourser une commission
        // déjà débitée) en sont DÉRIVÉS par le record lui-même et exécutés par
        // des écouteurs AFTER_COMMIT + REQUIRES_NEW — jamais en ligne ici, un
        // rollback ultérieur voiderait sinon un side-effect Stripe irréversible
        // (CLAUDE.md règle #18), et une transaction REQUIRES_NEW sur une ligne
        // que celle-ci détient se bloquerait sur elle-même sans détection
        // d'interblocage possible.
        eventPublisher.publishEvent(new NegotiationCancelledEvent(
            thread.getId(), request.getId(), callerId, otherParty, byName, st));
        auditService.log("NEGOTIATION_THREAD", threadId, "CANCELLED", callerId,
            Map.of("reason", reason == null ? "" : reason));
    }

    /** Accord conclu, paiement de l'expéditeur attendu ou en cours (FLUTTER-F9). */
    private static boolean isAwaitingSenderPayment(NegotiationThreadStatus st) {
        return st == NegotiationThreadStatus.AWAITING_PAYMENT
            || st == NegotiationThreadStatus.AWAITING_DEPOSIT;
    }

    private static YadonyBusinessException offerAcceptedAwaitingPayment(NegotiationThreadStatus st) {
        return YadonyBusinessException.localized(HttpStatus.CONFLICT, OFFER_ACCEPTED_AWAITING_PAYMENT, "problem.offer-accepted-awaiting-payment.withdraw", Map.of("negotiationStatus", st.name()));
    }

    private void reopenRequestWhenNoActiveNegotiation(PackageRequestEntity request) {
        if (request.getStatus() != PackageRequestStatus.NEGOTIATING) {
            return;
        }
        boolean hasActiveThread = threadRepo.findByPackageRequestId(request.getId()).stream()
            .anyMatch(thread -> thread.getStatus().isActive());
        if (!hasActiveThread) {
            request.setStatus(PackageRequestStatus.OPEN);
            requestRepo.save(request);
        }
    }

    /**
     * Soft-deletes the DEDICATED trip announcement (created exclusively for this
     * package_request via {@link #createDedicatedTrip}) once it is orphaned — i.e.
     * detached/abandoned before payment. A dedicated trip's {@code availableKg} is
     * always 0 until surplus is opened after payment, so once orphaned nobody can
     * ever book it; without this cleanup it stays {@code ACTIVE} forever, a dead
     * entry in the traveler's "Mes trajets" with {@code reservedKg} stuck.
     *
     * <p>No-op if {@code travelerAnnouncementId} is {@code null}, or if the
     * announcement isn't a dedicated trip for THIS request (i.e. it was linked via
     * {@link #submitTrip} instead — those are real, reusable trips and must never
     * be deleted).
     *
     * <p>Shared by {@link #cancelNegotiation} and {@link #refuseTrip}; each passes
     * its own {@code auditAction} so the audit_log entry keeps its distinct meaning.
     */
    private void softDeleteOrphanedDedicatedTrip(UUID travelerAnnouncementId, PackageRequestEntity request,
                                                  UUID callerId, UUID threadId, String auditAction) {
        if (travelerAnnouncementId == null) {
            return;
        }
        announcementRepo.findById(travelerAnnouncementId).ifPresent(ann -> {
            if (request.getId().equals(ann.getLinkedPackageRequestId())) {
                ann.softDelete();
                announcementRepo.save(ann);
                auditService.log("ANNOUNCEMENT", ann.getId(), auditAction, callerId,
                    Map.of("threadId", threadId.toString()));
            }
        });
    }

    /**
     * Bilateral accept — both the sender AND the traveler can accept the other's counter-offer.
     * <ul>
     *   <li>If the thread already has a trip linked (guaranteed since start(), Task 4) → AWAITING_PAYMENT,
     *       regardless of who accepts.</li>
     *   <li>Otherwise (legacy pre-migration thread without a trip) → AWAITING_TRIP.</li>
     * </ul>
     */
    @Transactional
    public NegotiationThreadResponse accept(UUID callerId, UUID threadId, NegotiationAcceptRequest req) {
        assertMayWrite(callerId, req == null ? null : req.body());
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        // Participant check — sender OU traveler
        if (!callerId.equals(request.getSenderId()) && !callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        if (thread.getStatus() != NegotiationThreadStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/already-finalized");
        }

        // On ne peut pas accepter son propre message
        List<NegotiationMessageEntity> allMessages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId);
        if (allMessages.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/inconsistent-thread");
        }
        NegotiationMessageEntity lastMsg = allMessages.get(allMessages.size() - 1);
        if (lastMsg.getFromUserId().equals(callerId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/not-your-turn");
        }
        // Même garde que initiate-payment, posée AVANT le passage en AWAITING_PAYMENT : un
        // accord conclu sur un trajet clos (remise passée, trajet terminé ou annulé) laissait
        // l'expéditeur devant « Payer » pendant tout le délai de paiement, chaque tap refusé
        // (fil 594d3331, staging 10/10 : 409 handover-deadline-passed puis 422
        // announcement/not-active).
        assertTravelerAnnouncementActive(thread.getTravelerAnnouncementId());

        NegotiationMessageEntity acceptMsg = NegotiationMessageEntity.create(
            threadId, callerId, NegotiationMessageKind.ACCEPT, null,
            req == null ? null : req.body());
        messageRepo.save(acceptMsg);

        // Depuis que start() exige un trajet (cf. spec 2026-08-16), tout thread créé
        // après ce déploiement a déjà travelerAnnouncementId non-null : on passe
        // directement à AWAITING_PAYMENT. Le garde-fou sur travelerAnnouncementId
        // reste nécessaire pour les threads pré-migration encore OPEN au déploiement
        // (rares — la migration V210, Task 7, ne traite que les AWAITING_TRIP, pas
        // les OPEN legacy sans trajet).
        NegotiationThreadStatus nextStatus = thread.getTravelerAnnouncementId() != null
            ? NegotiationThreadStatus.AWAITING_PAYMENT
            : NegotiationThreadStatus.AWAITING_TRIP;

        thread.setStatus(nextStatus);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        String auditAction = nextStatus == NegotiationThreadStatus.AWAITING_PAYMENT
            ? "ACCEPT_AWAITING_PAYMENT" : "ACCEPT_AWAITING_TRIP";
        auditService.log("NEGOTIATION_THREAD", threadId, auditAction, callerId,
            Map.of("price", thread.getCurrentPriceEur().toString()));

        if (nextStatus == NegotiationThreadStatus.AWAITING_PAYMENT) {
            eventPublisher.publishEvent(new NegotiationAwaitingPaymentEvent(
                thread.getId(), request.getId(),
                request.getSenderId(), thread.getTravelerId(),
                thread.getCurrentPriceEur(), thread.getTravelerAnnouncementId(),
                thread.getCurrency(), senderGross(thread, request.getSenderId(), thread.getCurrentPriceEur()),
                otherCityTrip(announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null), request)
            ));
        } else {
            eventPublisher.publishEvent(new NegotiationAwaitingTripEvent(
                thread.getId(), request.getId(),
                request.getSenderId(), thread.getTravelerId(),
                thread.getCurrentPriceEur(), thread.getCurrency()
            ));
        }

        List<NegotiationMessageResponse> responses = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        UserEntity traveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        com.yadony.api.matching.AnnouncementEntity linkedAnn = thread.getTravelerAnnouncementId() != null
            ? announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null)
            : null;
        return toResponse(thread, responses, null, traveler, request, callerId, senderName, linkedAnn);
    }

    /**
     * Traveler links an existing announcement (or just-created one) to the accepted thread.
     * The announcement must belong to caller and match the package_request corridor + date window.
     * Thread moves to AWAITING_PAYMENT. Sender is notified to checkout.
     */
    @Transactional
    public NegotiationThreadResponse submitTrip(UUID callerId, UUID threadId, NegotiationSubmitTripRequest req) {
        UUID travelerAnnouncementId = req.travelerAnnouncementId();

        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_TRIP) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-trip");
        }
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        UserEntity traveler = userRepository.findById(callerId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        java.util.Set<PaymentMethod> available = computeAvailableMethods(request, traveler);
        assertNonEmptyOrThrow(available, request.getAcceptedPaymentMethods());

        com.yadony.api.matching.AnnouncementEntity ann = validateAndFetchExistingTrip(travelerAnnouncementId, callerId, request);

        thread.setTravelerAnnouncementId(travelerAnnouncementId);
        thread.setTravelerTravelDate(ann.getDepartureDate());
        thread.setAvailablePaymentMethods(available);
        thread.setPaymentMethod(null); // l'expéditeur choisit au checkout parmi le SET
        thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        eventPublisher.publishEvent(new NegotiationAwaitingPaymentEvent(
            thread.getId(), request.getId(),
            request.getSenderId(), thread.getTravelerId(),
            thread.getCurrentPriceEur(), travelerAnnouncementId,
            thread.getCurrency(), senderGross(thread, request.getSenderId(), thread.getCurrentPriceEur()),
                otherCityTrip(ann, request)
        ));
        auditService.log("NEGOTIATION_THREAD", threadId, "TRIP_LINKED", callerId,
            Map.of("announcementId", travelerAnnouncementId.toString(),
                   "availablePaymentMethods", available.toString()));

        List<NegotiationMessageResponse> allMsgs = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        return toResponse(thread, allMsgs, null, traveler, request, callerId, senderName, ann);
    }

    /**
     * Le voyageur change le trajet lié tant que la négociation n'est pas encore
     * AWAITING_PAYMENT (paiement possible à tout moment ensuite). Restreint à
     * OPEN : AWAITING_TRIP est l'état du flux legacy (thread rouvert par
     * refuseTrip) et reste géré exclusivement par submitTrip, qui transitionne
     * vers AWAITING_PAYMENT et recalcule availablePaymentMethods — changeTrip
     * ne fait ni l'un ni l'autre, l'autoriser depuis AWAITING_TRIP laisserait
     * le thread bloqué avec un trajet lié mais aucun chemin vers le paiement.
     * Notifie l'expéditeur (et non le voyageur) via
     * {@link com.yadony.api.requests.event.NegotiationTripChangedEvent} :
     * NegotiationAwaitingTripEvent est réservé au cas "aucun trajet encore lié,
     * le voyageur doit choisir" et notifie le voyageur — sémantique inverse ici.
     */
    @Transactional
    public NegotiationThreadResponse changeTrip(UUID callerId, UUID threadId, NegotiationChangeTripRequest req) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (thread.getStatus() != NegotiationThreadStatus.OPEN) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation-trip-locked");
        }
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        UUID previousAnnouncementId = thread.getTravelerAnnouncementId();
        com.yadony.api.matching.AnnouncementEntity ann =
            validateAndFetchExistingTrip(req.travelerAnnouncementId(), callerId, request);

        thread.setTravelerAnnouncementId(ann.getId());
        thread.setTravelerTravelDate(ann.getDepartureDate());
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        // Si le trajet précédent était un trajet dédié créé pour CETTE demande,
        // il devient orphelin une fois détaché — même nettoyage que cancel/reject.
        if (previousAnnouncementId != null && !previousAnnouncementId.equals(ann.getId())) {
            softDeleteOrphanedDedicatedTrip(previousAnnouncementId, request, callerId, threadId,
                "DEDICATED_TRIP_ORPHANED_ON_TRIP_CHANGE");
        }

        auditService.log("NEGOTIATION_THREAD", threadId, "TRIP_CHANGED", callerId,
            Map.of("announcementId", ann.getId().toString()));

        eventPublisher.publishEvent(new com.yadony.api.requests.event.NegotiationTripChangedEvent(
            thread.getId(), request.getId(), request.getSenderId(), thread.getTravelerId(), ann.getId(),
            otherCityTrip(ann, request)));

        List<NegotiationMessageResponse> messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        UserEntity traveler = userRepository.findById(callerId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName).orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        return toResponse(thread, messages, null, traveler, request, callerId, senderName, ann);
    }

    /**
     * Traveler creates a brand-new "dedicated trip" announcement that is linked
     * exclusively to this package_request. Used when none of the traveler's
     * existing trips match the corridor/date.
     *
     * Locked from the package_request: corridor, weightKg (= availableKg/totalKg),
     * transportMode, agreed price (= thread.currentPriceEur, stored as pricePerKg
     * = currentPrice / weightKg since the trip is private and never priced again).
     *
     * Editable by the traveler: departureDate (must fall in the tolerance window),
     * times, addresses, description, content type lists.
     *
     * On success the thread transitions AWAITING_TRIP → AWAITING_PAYMENT and the
     * sender is notified to checkout, exactly like {@link #submitTrip}.
     */

    /**
     * Fenêtre de dates acceptée pour le trajet d'une demande. Datée : date ± tolérance.
     * Sans date (« Date flexible », V328) : toute date à partir d'aujourd'hui, le trajet
     * proposé, lié ou créé n'a qu'à ne pas être déjà passé.
     */
    static boolean fitsRequestDateWindow(PackageRequestEntity request, java.time.LocalDate tripDate) {
        if (tripDate == null) {
            return false;
        }
        if (request.getDesiredDate() == null) {
            return !tripDate.isBefore(java.time.LocalDate.now());
        }
        int tolerance = request.getDateToleranceDays() != null ? request.getDateToleranceDays() : 0;
        java.time.LocalDate from = request.getDesiredDate().minusDays(tolerance);
        java.time.LocalDate to = request.getDesiredDate().plusDays(tolerance);
        return !tripDate.isBefore(from) && !tripDate.isAfter(to);
    }

    /**
     * Valide qu'une announcement existante peut porter ce package_request :
     * appartient à l'appelant, ACTIVE, capacité suffisante, corridor et fenêtre
     * de dates compatibles. Partagée par {@link #submitTrip} (thread
     * AWAITING_TRIP) et {@link #start} (trajet fourni dès la première offre) et
     * par le futur endpoint de changement de trajet.
     */
    com.yadony.api.matching.AnnouncementEntity validateAndFetchExistingTrip(
            UUID travelerAnnouncementId, UUID callerId, PackageRequestEntity request) {
        // Verrou pessimiste pris AVANT la lecture (FLUTTER-KV) : la devise du trajet, comparée
        // plus bas à celle de la demande, ne peut pas changer pendant la liaison
        // (AnnouncementService.updateAnnouncement prend le même verrou avant de vérifier
        // qu'aucun fil n'est lié). La lecture qui suit voit le dernier état commité.
        announcementRepo.lockForUpdate(travelerAnnouncementId);
        com.yadony.api.matching.AnnouncementEntity ann = announcementRepo.findById(travelerAnnouncementId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "announcement/not-found"));
        if (!ann.getTravelerId().equals(callerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "announcement/not-yours");
        }
        if (ann.getStatus() != com.yadony.api.matching.AnnouncementStatus.ACTIVE) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "announcement/not-active");
        }
        if (ann.isHidden()) {
            // Nouveau fil de négociation sur un trajet caché : refusé (les fils existants continuent).
            throw new ResponseStatusException(HttpStatus.CONFLICT, "announcement/hidden");
        }
        if (ann.isPricedPerM3()) {
            // Trajet bateau vendu au m³ (aucun kilo) : la demande doit connaître son volume (422
            // boat-dimensions-required, même règle que l'offre ferme) et il doit tenir dans le volume restant
            // (422 insufficient-volume) ; il prendra la place à la matérialisation du colis payé. Le prix reste
            // celui du fil, jamais volume × prix au m³.
            com.yadony.api.matching.ParcelFitRules.assertBoatDimensionsPresent(
                com.yadony.api.matching.TransportMode.BOAT, request.getVolumeM3());
            com.yadony.api.matching.ParcelFitRules.assertVolumeFits(ann, request.getVolumeM3());
        } else if (ann.getCapacityUnit() != com.yadony.api.matching.CapacityUnit.KG_FREE
            && ann.getAvailableKg().compareTo(request.getWeightKg()) < 0) {
            // Kilo libre : availableKg est une valeur technique (~1) sans signification, la capacité
            // n'est pas bornée (même exemption que BidService, BidCheckoutService, BidNegotiationService et
            // le matching) : sans elle une demande matchée serait refusée « insufficient-capacity ».
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "announcement/insufficient-capacity");
        }
        // Taille et poids max par colis du trajet, y compris en kilo libre (422 parcel-too-*).
        com.yadony.api.matching.ParcelFitRules.assertFits(ann, request.getWeightKg(), request.getItemSize());
        // Deux villes identiques, ou un trajet proche (une ville identique, l'autre dans le même pays) : le
        // voyageur en a été prévenu et l'expéditeur voit la ville qui diffère avant d'accepter.
        if (!com.yadony.api.matching.CorridorProximity.sameCities(
                ann.getDepartureCity(), ann.getArrivalCity(), request.getDepartureCity(), request.getArrivalCity())
            && !isNearbyTripAllowed(ann, request)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "announcement/corridor-mismatch");
        }
        // Le prix proposé est validé et accepté dans la devise de la DEMANDE, puis copié tel quel
        // sur le fil sous la devise du TRAJET : un trajet d'une autre devise transformait
        // 50 000 XOF en un séquestre Stripe de 50 000 EUR (ou 50 EUR fermes en 50 XOF). Le
        // corridor ne borne pas la devise : un même Paris → Abidjan porte des trajets EUR et XOF.
        if (ann.getCurrency() != null && request.getCurrency() != null
            && !ann.getCurrency().equalsIgnoreCase(request.getCurrency())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "announcement/currency-mismatch");
        }
        if (!fitsRequestDateWindow(request, ann.getDepartureDate())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "announcement/date-mismatch");
        }
        return ann;
    }

    /**
     * Lot B (correction 2, round 2 ; restreinte round 3) — garde posée juste avant la
     * création de l'escrow Stripe de l'expéditeur
     * ({@code NegotiationController#initiatePayment}), donc avant tout débit :
     * {@link #validateAndFetchExistingTrip} ne s'exécute qu'à l'attachement du trajet
     * (submission), pas au paiement. Une annonce peut être retirée par la modération entre
     * les deux — et {@code AnnouncementService.removeByAdmin} ne peut pas détecter ce fil
     * de négociation en cours via {@code BidRepository} : aucun {@code BidEntity} n'existe
     * encore pour lui, il n'est matérialisé qu'après paiement par
     * {@code ThreadAcceptedBidListener}. Sans cette garde, l'expéditeur pouvait encore
     * engager son argent sur un trajet déjà déclaré frauduleux.
     *
     * <p>Restreinte à {@link com.yadony.api.matching.AnnouncementStatus#OUT_OF_MARKET}
     * (round 3) — pas un simple {@code != ACTIVE} : un trajet partagé peut légitimement
     * passer FULL entre l'attachement et le paiement. La place restante se contrôle à part
     * ({@link #assertLinkedTripVolume}).
     *
     * <p>Refuse aussi un trajet dont la remise des colis est passée (409
     * {@code handover-deadline-passed}, même code que {@code BidService#assertCanBidOn}) :
     * un trajet parti reste ACTIVE, et le voyageur pouvait encore régler sa commission
     * après la date du voyage (feedback FLUTTER-44). Sans date limite de remise
     * (annonces antérieures à V207), la date de départ passée en fait office.
     */
    public void assertTravelerAnnouncementActive(UUID travelerAnnouncementId) {
        if (travelerAnnouncementId == null) {
            return;
        }
        announcementRepo.findById(travelerAnnouncementId).ifPresent(ann -> {
            if (com.yadony.api.matching.AnnouncementStatus.OUT_OF_MARKET.contains(ann.getStatus())) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "announcement/not-active");
            }
            if (isTripHandoverOver(ann, java.time.Instant.now())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "handover-deadline-passed");
            }
        });
    }

    /**
     * Surréservation au m³ d'un fil, PREMIER TEMPS : juste avant que l'argent ne bouge (PaymentIntent carte de
     * {@code initiate-payment}, dépôt mobile money, commission espèces), le volume de la demande doit encore tenir dans
     * le volume restant du trajet lié. 409 {@code insufficient-volume} sinon : rien n'est prélevé, l'expéditeur choisit
     * un autre trajet. Transaction courte appelée par le contrôleur carte ; les chemins mobile money et espèces passent
     * par {@link #assertLinkedTripVolume} dans leur propre transaction.
     *
     * <p>Reste connu (second temps, non fait, condition d'allumage) : la place peut encore être prise PENDANT le
     * paiement ; le colis payé est alors matérialisé quand même, ne prend que le volume restant (mémorisé, jamais rendu
     * en plus à l'annulation) et l'équipe est alertée ({@code VOLUME_OVERBOOKED_<trajet>}). Le refus au scellé avec
     * remboursement par le rail reste à écrire.
     */
    @Transactional
    public void assertLinkedTripVolumeBeforePayment(UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId).orElse(null);
        if (thread == null) {
            return;
        }
        requestRepo.findById(thread.getPackageRequestId())
            .ifPresent(request -> assertLinkedTripVolume(thread, request));
    }

    /**
     * Volume (trajet au m³) ou poids (trajet au kilo) de la demande contre la place restante du trajet lié, relue en base sous le verrou de ligne du trajet (le
     * même que l'acceptation d'une réservation directe, qui le prend avant de vérifier puis de prendre la place). Au
     * kilo : 409 {@code capacity-insufficient}. Sans effet en kilo libre, pour un trajet dédié (tout son volume est réservé à la demande, rien n'est pris à
     * la matérialisation) ou sans volume connu.
     */
    void assertLinkedTripVolume(NegotiationThreadEntity thread, PackageRequestEntity request) {
        UUID tripId = thread.getTravelerAnnouncementId();
        if (tripId == null || request == null) {
            return;
        }
        com.yadony.api.matching.AnnouncementEntity trip = announcementRepo.findById(tripId).orElse(null);
        if (trip == null || trip.getLinkedPackageRequestId() != null) {
            return;
        }
        if (!trip.isPricedPerM3()) {
            if (trip.getCapacityUnit() == com.yadony.api.matching.CapacityUnit.KG_FREE) {
                return;
            }
            announcementRepo.lockForUpdate(tripId);
            com.yadony.api.matching.TripCapacity.assertWeightFitsRemaining(
                announcementRepo.findAvailableKgById(tripId).orElse(null), request.getWeightKg());
            return;
        }
        announcementRepo.lockForUpdate(tripId);
        com.yadony.api.matching.TripCapacity.assertVolumeFitsRemaining(
            announcementRepo.findAvailableVolumeM3ById(tripId).orElse(null), request.getVolumeM3());
    }

    static boolean isTripHandoverOver(com.yadony.api.matching.AnnouncementEntity ann, java.time.Instant now) {
        if (ann.getHandoverDeadline() != null) {
            return ann.isHandoverDeadlinePassed(now);
        }
        if (ann.getDepartureDate() == null) {
            return false;
        }
        java.time.ZoneId zone = com.yadony.api.matching.TripTimezones.zoneOf(ann.getTimezone());
        return ann.getDepartureDate().isBefore(now.atZone(zone).toLocalDate());
    }

    /**
     * Date limite de dépôt d'un trajet dédié : l'heure de départ (ou 23:59 sans heure),
     * saisie en heure murale de la ville de départ, ramenée en <b>UTC</b> comme toute date
     * limite (YADONY-FLUTTER-PROD-1R). Écrite en heure locale, elle était relue comme de
     * l'UTC et fermait le dépôt deux heures trop tard à Paris en été (V344 recale l'existant).
     */
    static java.time.LocalDateTime dedicatedHandoverDeadline(java.time.LocalDate departureDate,
                                                             java.time.LocalTime departureTime,
                                                             String timezone) {
        java.time.LocalTime handoverEnd =
            departureTime != null ? departureTime : java.time.LocalTime.of(23, 59);
        return java.time.LocalDateTime.of(departureDate, handoverEnd)
                .atZone(com.yadony.api.matching.TripTimezones.zoneOf(timezone))
                .withZoneSameInstant(java.time.ZoneOffset.UTC)
                .toLocalDateTime();
    }


    /**
     * Construit (sans sauvegarder) l'AnnouncementEntity d'un trajet dédié à un
     * seul package_request : corridor, poids et prix dérivés et verrouillés,
     * capacité réservée intégralement au sender jusqu'à openSurplus(). Partagée
     * par {@link #createDedicatedTrip} (thread AWAITING_TRIP existant) et
     * {@link #start} (création dédiée dès la première offre).
     */
    com.yadony.api.matching.AnnouncementEntity buildDedicatedTripAnnouncement(
            PackageRequestEntity request, UserEntity traveler, BigDecimal agreedPriceEur,
            NegotiationCreateDedicatedTripRequest req) {
        // Trajet réservé à un seul expéditeur : sa note est un message à cette personne.
        MessagingMute.assertMayWrite(traveler, req.description());
        com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
        ann.setTravelerId(traveler.getId());
        ann.setTravelerIsPro(traveler.isProAccount());
        ann.setTravelerIsGpPro(traveler.isGpPro());
        ann.setDepartureCity(request.getDepartureCity());
        ann.setArrivalCity(request.getArrivalCity());
        // Pays choisi par l'expéditeur (V452), sinon déduit du référentiel des villes,
        // sans quoi tout trajet dédié naissait sans pays (FLUTTER-EH : 32/32 en staging).
        ann.setDepartureCountryCode(com.yadony.api.matching.TripCountryCodes.resolve(
                request.getDepartureCountryCode(), request.getDepartureCity(), announcementRepo::findCountryCodeByCityName));
        ann.setArrivalCountryCode(com.yadony.api.matching.TripCountryCodes.resolve(
                request.getArrivalCountryCode(), request.getArrivalCity(), announcementRepo::findCountryCodeByCityName));
        // Heure de départ saisie en heure locale de la ville de départ : fuseau déduit de
        // la ville, et instant de départ posé (il restait nul sur tout trajet dédié).
        ann.setTimezone(com.yadony.api.matching.TripTimezones.resolve(
                request.getDepartureCity(), ann.getDepartureCountryCode(),
                com.yadony.api.matching.TripTimezones.Lookup.of(announcementRepo)));
        ann.setDepartureDate(req.departureDate());
        ann.setDepartureTime(req.departureTime());
        ann.setDepartureAt(com.yadony.api.matching.AnnouncementService.deriveDepartureAt(
                req.departureDate(), req.departureTime(), ann.getTimezone()));
        ann.setArrivalTime(req.arrivalTime());
        // Le mode du trajet dédié : celui de la demande s'il existe, sinon celui que le voyageur
        // propose, sinon l'avion (la colonne est NOT NULL, le CHECK V35 refuse un mode nul).
        com.yadony.api.matching.TransportMode mode = request.getTransportMode() != null
                ? request.getTransportMode()
                : (req.transportMode() != null ? req.transportMode() : com.yadony.api.matching.TransportMode.PLANE);
        transportModeGuard.assertTripModeAllowed(mode, null);
        transportModeGuard.assertBoatCarrierAllowed(mode, null, traveler);
        boolean boat = mode == com.yadony.api.matching.TransportMode.BOAT;
        if (boat) {
            // Un trajet dédié bateau se vend au m³ : il porte le volume de la demande, qui doit donc le
            // connaître (une demande bateau ne se publie pas sans dimensions, mais une demande « peu
            // importe » sans dimensions peut recevoir une offre bateau).
            com.yadony.api.matching.ParcelFitRules.assertBoatDimensionsPresent(mode, request.getVolumeM3());
        }
        com.yadony.api.matching.ArrivalRules.validate(req.departureDate(), req.departureTime(),
                req.arrivalDate(), req.arrivalTime(), mode);
        if (boat) {
            // Fourchette d'arrivée estimée obligatoire : arrivalDate (début) et arrivalDateMax (fin).
            com.yadony.api.matching.ArrivalRules.validateRange(
                    req.departureDate(), req.arrivalDate(), req.arrivalDateMax());
            ann.setArrivalDateMax(req.arrivalDateMax());
        }
        // Hors bateau : arrivalDateMax reste nul, aucune fourchette à contredire
        // (chk_announcements_arrival_date_max, chk_announcements_boat_columns).
        ann.setArrivalDate(req.arrivalDate());
        ann.setHandoverDeadline(dedicatedHandoverDeadline(
                req.departureDate(), req.departureTime(), ann.getTimezone()));
        ann.setPickupAddressLabel(req.pickupAddress().label());
        ann.setPickupLat(BigDecimal.valueOf(req.pickupAddress().lat()));
        ann.setPickupLng(BigDecimal.valueOf(req.pickupAddress().lng()));
        ann.setDeliveryAddressLabel(req.deliveryAddress().label());
        ann.setDeliveryLat(BigDecimal.valueOf(req.deliveryAddress().lat()));
        ann.setDeliveryLng(BigDecimal.valueOf(req.deliveryAddress().lng()));
        if (boat) {
            // Trajet dédié bateau AU M³ (chk_announcements_kg_or_m3 : prix au m³ et volume renseignés,
            // aucun kilo) : tout le volume de la demande lui est réservé, comme le trajet au kilo réserve
            // tous les kilos (disponible = volume de la demande, ouverture de surplus refusée en m³) ;
            // prix au m³ dérivé du prix convenu, à 2 décimales, jamais sous 0,01. Aucun kilo, aucune
            // réserve en kilos : le prix du fil reste le prix total du colis lié.
            BigDecimal volume = request.getVolumeM3();
            ann.setVolumeCapacityM3(volume);
            ann.setAvailableVolumeM3(volume);
            ann.setAvailableKg(null);
            ann.setTotalKg(null);
            ann.setReservedKg(BigDecimal.ZERO);
            BigDecimal derivedPricePerM3 = agreedPriceEur.divide(volume, 2, RoundingMode.HALF_UP);
            if (derivedPricePerM3.signum() <= 0) {
                derivedPricePerM3 = new BigDecimal("0.01");
            }
            // Très petit volume (1 litre) et prix convenu élevé : le prix au m³ dérivé dépasserait NUMERIC(10,2)
            // (price_per_m3) ; 422 volume-price-too-high, avant toute écriture, au lieu d'une erreur SQL.
            com.yadony.api.matching.BidNetTotal.assertWithinTechnicalBound(derivedPricePerM3);
            ann.setPricePerM3(derivedPricePerM3);
            ann.setPricePerKg(null);
            ann.setPricePerKgEur(null);
        } else {
            ann.setAvailableKg(java.math.BigDecimal.ZERO);
            ann.setTotalKg(request.getWeightKg());
            ann.setReservedKg(request.getWeightKg());
            BigDecimal derivedPricePerKg = agreedPriceEur
                .divide(request.getWeightKg(), 2, RoundingMode.HALF_UP);
            if (derivedPricePerKg.signum() <= 0) {
                derivedPricePerKg = new BigDecimal("0.01");
            }
            ann.setPricePerKg(derivedPricePerKg);
            ann.setPricePerKgEur(exchangeRateService.toEurPivot(derivedPricePerKg, request.getCurrency()));
        }
        // Devise de la DEMANDE, règle métier « la négociation porte la devise de la
        // demande de colis » : sans cette ligne le trajet dédié restait sur le défaut
        // d'entité (EUR), même pour une négo XOF — et thread.setCurrency copiait
        // ensuite cette devise erronée.
        ann.setCurrency(request.getCurrency());
        // Sans cette ligne le trajet dédié gardait le défaut d'entité {STRIPE}, publié même en
        // zone CFA ou pour un voyageur sans compte Connect : les moyens sont ceux que le voyageur
        // peut réellement fournir sur cette demande, l'espèce en repli.
        java.util.Set<PaymentMethod> offerable = com.yadony.api.payments.currency.AnnouncementPaymentRails
                .offerable(request.getAcceptedPaymentMethods(), request.getCurrency(),
                        traveler.hasActiveStripeConnect(),
                        traveler.canReceiveMobileMoney(request.getCurrency()));
        ann.setAcceptedPaymentMethods(offerable.isEmpty()
                ? java.util.EnumSet.of(PaymentMethod.CASH) : java.util.EnumSet.copyOf(offerable));
        ann.setTransportMode(mode);
        // Taille max du trajet dédié = taille de la demande (route seulement, null sans taille) ; la
        // capacité (total = réservé = poids de la demande) est bornée à 999 999,99 kg par la demande.
        ann.setMaxItemSize(com.yadony.api.matching.ParcelFitRules.normalizeMaxItemSize(
            request.getItemSize(), mode));
        ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
        ann.setDescription(req.description());
        ann.setAcceptedContentTypes(req.acceptedContentTypes() != null
                ? com.yadony.api.config.ContentCategoryNormalizer.normalizeList(req.acceptedContentTypes())
                : new ArrayList<>());
        ann.setRefusedTypes(req.refusedTypes() != null
                ? com.yadony.api.config.ContentCategoryNormalizer.normalizeList(req.refusedTypes())
                : new ArrayList<>());
        ann.setLinkedPackageRequestId(request.getId());
        ann.setReservedSenderId(request.getSenderId());
        return ann;
    }

    @Transactional
    public NegotiationThreadResponse createDedicatedTrip(UUID callerId, UUID threadId,
                                                          NegotiationCreateDedicatedTripRequest req) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_TRIP) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-trip");
        }

        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        UserEntity traveler = userRepository.findById(callerId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        assertPublishingNotSuspended(traveler);
        assertCanPublish(traveler, req.departureDate());
        java.util.Set<PaymentMethod> available = computeAvailableMethods(request, traveler);
        assertNonEmptyOrThrow(available, request.getAcceptedPaymentMethods());

        // Validate the chosen date falls within the sender's tolerance window
        // (any non-past date when the request has no date, « Date flexible »).
        if (!fitsRequestDateWindow(request, req.departureDate())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "announcement/date-mismatch");
        }

        // Build the dedicated announcement with all locked fields derived server-side.
        com.yadony.api.matching.AnnouncementEntity ann =
            buildDedicatedTripAnnouncement(request, traveler, thread.getCurrentPriceEur(), req);

        com.yadony.api.matching.AnnouncementEntity savedAnn = announcementRepo.save(ann);

        // Link the dedicated trip to the thread and transition to AWAITING_PAYMENT.
        thread.setTravelerAnnouncementId(savedAnn.getId());
        thread.setTravelerTravelDate(savedAnn.getDepartureDate());
        thread.setAvailablePaymentMethods(available);
        thread.setPaymentMethod(null); // l'expéditeur choisit au checkout parmi le SET
        thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        eventPublisher.publishEvent(new NegotiationAwaitingPaymentEvent(
            thread.getId(), request.getId(),
            request.getSenderId(), thread.getTravelerId(),
            thread.getCurrentPriceEur(), savedAnn.getId(),
            thread.getCurrency(), senderGross(thread, request.getSenderId(), thread.getCurrentPriceEur()),
                null
        ));
        auditService.log("NEGOTIATION_THREAD", threadId, "DEDICATED_TRIP_CREATED", callerId,
            Map.of("announcementId", savedAnn.getId().toString(),
                   "linkedPackageRequestId", request.getId().toString(),
                   "availablePaymentMethods", available.toString()));

        List<NegotiationMessageResponse> allMsgs = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        return toResponse(thread, allMsgs, null, traveler, request, callerId, senderName, savedAnn);
    }

    /**
     * Sender confirms payment for an AWAITING_PAYMENT thread.
     *
     * <p>For a STRIPE (or any non-CASH) thread this finalizes immediately, via
     * {@link #sealAcceptedThread}: thread → ACCEPTED, package_request → ACCEPTED,
     * all competing OPEN/AWAITING_TRIP/AWAITING_PAYMENT/AWAITING_COMMISSION threads
     * on the same request → AUTO_REJECTED, payment_intent_id stored on thread.
     *
     * <p>For a CASH thread nothing is sealed here — Yadony hasn't collected its
     * commission yet, and the traveler can still back out. The thread moves to
     * {@code AWAITING_COMMISSION} instead; the package_request stays OPEN and
     * competing threads stay alive until the traveler settles the commission
     * ({@code settleCommission}, Task 5) or the deadline expires.
     *
     * Currently this is a synchronous placeholder — the real Stripe escrow call
     * is wired separately in {@code PaymentService.createNegotiationEscrow} (Phase 3).
     * Caller passes the paymentIntentId returned by Stripe (or a placeholder for now).
     */
    @Transactional
    public NegotiationThreadResponse finalizeAfterPayment(UUID callerId, UUID threadId, String paymentIntentId) {
        // Trusted webhook finalize: the PaymentIntent was already verified by the
        // signed Stripe webhook (amount_capturable_updated) before reaching here,
        // so no escrow re-verification is performed on this path.
        return finalizeInternal(callerId, threadId, paymentIntentId, null, false);
    }

    /**
     * Variante avec mode de paiement finalisé par l'expéditeur (parmi ceux
     * acceptés par la demande). {@code chosenMethod == null} → on garde le mode
     * déjà porté par le thread (choix du voyageur à la liaison du trajet).
     *
     * <p>Point d'entrée du {@code /checkout} synchrone (NON fiable) : pour les
     * méthodes online (STRIPE…), l'escrow est vérifié auprès de Stripe via
     * {@link NegotiationEscrowPort} avant toute finalisation.
     */
    @Transactional
    public NegotiationThreadResponse finalizeAfterPayment(UUID callerId, UUID threadId,
                                                          String paymentIntentId, PaymentMethod chosenMethod) {
        return finalizeInternal(callerId, threadId, paymentIntentId, chosenMethod, true);
    }

    /**
     * Synchronous {@code POST /checkout} entry point — <strong>idempotent</strong>
     * against the concurrent Stripe webhook finalize
     * ({@link NegotiationPaymentListener}).
     *
     * <p>When the sender pays, Stripe fires {@code amount_capturable_updated}
     * (→ webhook finalize) <em>and</em> the app calls this {@code /checkout} at
     * nearly the same instant. Both finalize the SAME thread. The {@code @Version}
     * guard on {@link com.yadony.api.requests.entity.NegotiationThreadEntity} makes
     * the loser's commit fail with an
     * {@link org.springframework.orm.ObjectOptimisticLockingFailureException}; a
     * read that lands just after the webhook flipped the status instead hits the
     * {@code thread/not-awaiting-payment} 409. In both cases the payment actually
     * <em>succeeded</em> — surfacing a 409 to the sender ("La ressource a été
     * modifiée simultanément") is wrong. We resolve the race: if the thread is now
     * {@code ACCEPTED}, return it as success.
     *
     * <p>The webhook path swallows the same loss silently (logs only); this is the
     * user-facing twin. Calls {@link #finalizeAfterPayment} via {@code self} (the
     * Spring proxy) so the transaction commits inside this method and the
     * commit-time optimistic-lock exception is catchable here.
     *
     * <p>Same race for CASH, different resting state: a concurrent finalize can win
     * the {@code @Version} race or land just after the thread flipped to
     * {@code AWAITING_COMMISSION} — that transition is this method's own success
     * state (nothing is sealed yet), so it is treated as idempotent success exactly
     * like {@code ACCEPTED} is for the card path. See {@link #resolveConcurrentCheckout}.
     */
    public NegotiationThreadResponse checkout(UUID callerId, UUID threadId,
                                              String paymentIntentId, PaymentMethod chosenMethod) {
        try {
            return self.finalizeAfterPayment(callerId, threadId, paymentIntentId, chosenMethod);
        } catch (org.springframework.orm.ObjectOptimisticLockingFailureException race) {
            // Concurrent webhook finalize won the version race.
            return resolveConcurrentCheckout(callerId, threadId, race);
        } catch (ResponseStatusException ex) {
            // Webhook may have flipped the status before we even read it.
            if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                return resolveConcurrentCheckout(callerId, threadId, ex);
            }
            throw ex;
        }
    }

    /**
     * Returns the finalized thread when a concurrent webhook already accepted it, or
     * when a concurrent CASH finalize already suspended it in
     * {@code AWAITING_COMMISSION} — both idempotent successes, nothing left to do —
     * otherwise rethrows the original conflict — the thread is in a genuinely
     * unexpected state and the caller must hear about it.
     */
    private NegotiationThreadResponse resolveConcurrentCheckout(UUID callerId, UUID threadId,
                                                                RuntimeException original) {
        NegotiationThreadResponse current = self.getById(callerId, threadId);
        if (current.status() == NegotiationThreadStatus.ACCEPTED
                || current.status() == NegotiationThreadStatus.AWAITING_COMMISSION) {
            return current;
        }
        throw original;
    }

    // ── Mobile money : dépôt à l'accord ──────────────────────────────────

    public record PreparedDeposit(UUID threadId, UUID paymentId, UUID travelerId, BigDecimal gross, String currency,
                                  LocalDateTime expiresAt) {}

    /**
     * Issue du balayage d'expiration d'un fil AWAITING_DEPOSIT échu : ramené à payer, laissé tel
     * quel (dépôt en vol, pas encore échu, fil absent), ou maillon asynchrone perdu réparé
     * (scellement rejoué, ou confirmation du séquestre rejouée par le port).
     */
    public enum DepositExpiryOutcome { REVERTED, IGNORED, REPAIRED }

    /**
     * L'expéditeur lance le paiement mobile money : le fil passe en AWAITING_DEPOSIT avec une
     * échéance, le paiement PENDING est créé par le port dans CETTE transaction. Aucun appel
     * pawaPay ici : le contrôleur enchaîne, après commit, avec l'initiation du dépôt.
     * Idempotent : un fil déjà AWAITING_DEPOSIT (nouvel essai après échec réseau) est rendu tel quel.
     */
    @Transactional
    public PreparedDeposit prepareMobileMoneyDeposit(UUID callerId, UUID threadId) {
        UUID lockedRequestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findByIdForUpdate(lockedRequestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        boolean alreadyPending = thread.getStatus() == NegotiationThreadStatus.AWAITING_DEPOSIT
            && thread.getDepositExpiresAt() != null
            && thread.getDepositExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC));
        if (!alreadyPending && thread.getStatus() != NegotiationThreadStatus.AWAITING_PAYMENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-payment");
        }
        java.util.Set<PaymentMethod> available = thread.getAvailablePaymentMethods();
        if (available == null || !available.contains(PaymentMethod.MOBILE_MONEY)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method/not-in-available-set");
        }
        if (!request.getAcceptedPaymentMethods().contains(PaymentMethod.MOBILE_MONEY)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "payment-method/not-accepted");
        }
        // Dernier portail avant que l'argent bouge : le compte de versement doit être actif
        // DANS LA DEVISE DU FIL, sinon le dépôt réussirait et le versement échouerait à la livraison.
        UserEntity traveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        if (!traveler.canReceiveMobileMoney(thread.getCurrency())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "negotiation/traveler-cannot-receive-mobile-money");
        }
        if (request.getRecipientName() == null || request.getRecipientPhone() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "request/details-incomplete");
        }
        // Fil à grille (figée à sa création, spec §4.4) : commission de la grille, minimum compris,
        // par la source unique des fils ; le montant déposé est celui-ci, jamais net × taux. Sans
        // grille : taux figé ou résolu, calcul hérité inchangé.
        CommissionResult gridQuote = thread.getCommissionGridId() != null
            ? depositGridQuote(thread, request.getSenderId()) : null;
        BigDecimal rate = gridQuote != null
            ? gridQuote.storableRate() : resolveDepositCommissionRate(thread, request.getSenderId());
        // Même garde que initiatePayment (carte) et settleCommission (cash), avant tout
        // engagement d'argent : le trajet dédié du voyageur peut avoir été retiré par la
        // modération entre l'accord de prix et ce dépôt.
        assertTravelerAnnouncementActive(thread.getTravelerAnnouncementId());
        // Trajet au m³ : le volume de la demande doit encore tenir, relu sous le verrou du trajet (409
        // insufficient-volume, rien n'est prélevé). Un dépôt déjà en cours a été contrôlé à son lancement.
        if (!alreadyPending) {
            assertLinkedTripVolume(thread, request);
        }
        NegotiationMobileMoneyPort.PendingDeposit pending = mobileMoneyPort.createPendingDeposit(
            threadId, request.getSenderId(), thread.getTravelerId(), thread.getCurrentPriceEur(), rate, thread.getCurrency(),
            thread.getCommissionGridId(), gridQuote != null ? gridQuote.commission() : null);
        if (alreadyPending) {
            return new PreparedDeposit(threadId, pending.paymentId(), thread.getTravelerId(), pending.gross(), thread.getCurrency(), thread.getDepositExpiresAt());
        }
        if (gridQuote != null && !gridQuote.promoEffective()) {
            // Code invalide, ou sans effet (le minimum annule le gain) : effacé du fil, sinon
            // sealAcceptedThread l'émettrait et ThreadAcceptedBidListener le rachèterait pour rien.
            thread.setPromoCode(null);
        }
        thread.setPaymentMethod(PaymentMethod.MOBILE_MONEY);
        thread.setCommissionRate(rate);
        thread.setStatus(NegotiationThreadStatus.AWAITING_DEPOSIT);
        thread.setDepositExpiresAt(pending.expiresAt());
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);
        auditService.log("NEGOTIATION_THREAD", threadId, "AWAITING_DEPOSIT", callerId,
            Map.of("paymentId", pending.paymentId().toString(), "gross", pending.gross().toPlainString(),
                "currency", thread.getCurrency(), "expiresAt", pending.expiresAt().toString()));
        eventPublisher.publishEvent(new NegotiationDepositPendingEvent(threadId, request.getId(), request.getSenderId(),
            thread.getTravelerId(), pending.gross(), thread.getCurrency(), pending.expiresAt()));
        return new PreparedDeposit(threadId, pending.paymentId(), thread.getTravelerId(), pending.gross(), thread.getCurrency(), pending.expiresAt());
    }

    /**
     * Taux de l'écran du fil : celui figé sur le fil s'il existe, sinon le taux global de la
     * plateforme ({@code platform_settings}, celui que sert {@code /config/commission-rate} et que
     * débite {@link CommissionRateResolver}). Jamais {@code yadony.commission.rate} seul : dès que
     * l'admin règle un autre taux, l'en-tête et le bouton annonçaient un brut que personne ne paie,
     * à un centime des bulles calculées par l'app (FLUTTER-Q4).
     */
    private BigDecimal displayRate(NegotiationThreadEntity thread) {
        return thread.getCommissionRate() != null
            ? thread.getCommissionRate() : commissionRateResolver.globalRate();
    }

    /**
     * Commission espèces du fil, prélevée au voyageur au règlement. Fil à grille (figée à sa
     * création, spec §4.4) : {@link ThreadCommissionPricing}, la source que lit aussi
     * {@code CashCommissionService.settleNegotiationCommission}, pour que le montant annoncé soit
     * celui prélevé. Sans grille : le calcul hérité du prélèvement
     * ({@link CommissionRateResolver#legacyCommission}), avec le taux que le règlement résout.
     */
    private BigDecimal cashCommission(NegotiationThreadEntity thread, UUID senderId) {
        if (thread.getCommissionGridId() == null) {
            // Même taux (taux spécial, bon du fil compris) et même arrondi que le prélèvement.
            BigDecimal rate = commissionRateResolver.resolve(
                thread.getTravelerId(), senderId, null, null, thread.getId());
            return CommissionRateResolver.legacyCommission(thread.getCurrentPriceEur(), rate);
        }
        return threadCommissionPricing.price(thread.getCommissionGridId(), thread.getCurrentPriceEur(),
                thread.getCurrency(), thread.getTravelerId(), senderId, thread.getId()).commission();
    }

    /**
     * Brut payé par l'expéditeur pour un net du fil, avant scellement : les notifications à
     * l'expéditeur annoncent ce montant, pas le net du voyageur, et l'écran du fil le montre
     * ({@link #displayedGross}). Fil à grille : {@link ThreadCommissionPricing} avec le code promo du
     * fil, le calcul des rails carte et mobile money ; affichage seulement, un code devenu invalide
     * n'y est journalisé qu'en DEBUG. Sans grille : taux figé sur le fil s'il existe, sinon le taux
     * de base, calcul hérité inchangé.
     */
    private BigDecimal senderGross(NegotiationThreadEntity thread, UUID senderId, BigDecimal net) {
        if (net == null) {
            return null;
        }
        if (thread.getCommissionGridId() != null) {
            return threadCommissionPricing.displayPrice(thread.getCommissionGridId(), net, thread.getCurrency(),
                thread.getTravelerId(), senderId, thread.getId(), thread.getPromoCode()).gross();
        }
        BigDecimal rate = displayRate(thread);
        return PriceBreakdown.fromNet(net, rate).gross();
    }

    /**
     * Total réellement payé, figé au scellement d'un fil à grille (V337) :
     * <ul>
     *   <li>carte et mobile money : le montant du paiement du fil, celui débité, lu par
     *       {@link NegotiationEscrowPort#paidAmount} ; recalculé (brut des rails avec le code du
     *       fil, avant son rachat) seulement si ce paiement est introuvable, ce qui ne devrait pas
     *       arriver puisque le scellement suit sa confirmation. Recalculer d'office annoncerait un
     *       autre montant si le taux spécial, le bon ou le code ont changé depuis l'initiation ;</li>
     *   <li>espèces : net + commission prélevée au voyageur ({@link #cashCommission}).</li>
     * </ul>
     */
    private BigDecimal sealedGross(NegotiationThreadEntity thread, UUID senderId) {
        BigDecimal net = thread.getCurrentPriceEur();
        if (thread.getPaymentMethod() == PaymentMethod.CASH) {
            return net.add(cashCommission(thread, senderId));
        }
        return escrowPort.paidAmount(thread.getId()).orElseGet(() -> {
            log.warn("Fil {} scellé sans paiement lisible : brut recalculé sur la grille figée", thread.getId());
            return threadCommissionPricing.price(thread.getCommissionGridId(), net, thread.getCurrency(),
                thread.getTravelerId(), senderId, thread.getId(), thread.getPromoCode()).gross();
        });
    }

    /**
     * Brut affiché sur le fil ({@code grossPriceEur}). Sans grille : {@link #senderGross}, calcul
     * hérité inchangé. Fil à grille :
     * <ul>
     *   <li>tout lecteur autre que l'expéditeur (le voyageur) : brut public sans aucune réduction
     *       personnelle, même après scellement, pour ne révéler ni taux spécial, ni bon, ni code
     *       de l'expéditeur ;</li>
     *   <li>l'expéditeur, fil scellé : le total figé au scellement, jamais re-tarifé (le code est
     *       racheté et le bon consommé depuis : les relire annoncerait plus que le débit) ;</li>
     *   <li>l'expéditeur avant scellement : {@link #senderGross}, le calcul des rails.</li>
     * </ul>
     */
    private BigDecimal displayedGross(NegotiationThreadEntity thread, UUID senderId, UUID viewerId) {
        BigDecimal net = thread.getCurrentPriceEur();
        if (net == null || thread.getCommissionGridId() == null) {
            return senderGross(thread, senderId, net);
        }
        if (!senderId.equals(viewerId)) {
            return threadCommissionPricing.publicGross(thread.getCommissionGridId(), net, thread.getCurrency());
        }
        return thread.getSealedGrossEur() != null
            ? thread.getSealedGrossEur()
            : senderGross(thread, senderId, net);
    }

    /**
     * Commission du dépôt mobile money d'un fil à grille : {@link ThreadCommissionPricing}, avec le
     * code promo copié sur le fil comme la carte ({@code PaymentService.createNegotiationEscrow}),
     * un code invalide retombant sur les réductions sans code. Recalculée à chaque essai sur la
     * grille figée : le taux enregistré sur le fil, borné sous 1, n'est qu'informatif.
     */
    private CommissionResult depositGridQuote(NegotiationThreadEntity thread, UUID senderId) {
        String code = thread.getPromoCode() != null ? thread.getPromoCode().strip() : null;
        return threadCommissionPricing.price(thread.getCommissionGridId(), thread.getCurrentPriceEur(),
            thread.getCurrency(), thread.getTravelerId(), senderId, thread.getId(), code);
    }

    /**
     * Taux figé sur le fil au dépôt, même contrat que la carte ({@code PaymentService.createNegotiationEscrow}) :
     * le taux déjà persisté prime ; sinon le promo copié sur le fil à {@link #start} est résolu, et s'il
     * est invalide on replie sur le taux de base ET on l'efface du fil, sinon {@code sealAcceptedThread}
     * l'émettrait dans {@code PackageRequestAcceptedEvent} et {@code ThreadAcceptedBidListener} le
     * rachèterait au taux non remisé.
     */
    private BigDecimal resolveDepositCommissionRate(NegotiationThreadEntity thread, UUID senderId) {
        if (thread.getCommissionRate() != null) {
            return thread.getCommissionRate();
        }
        String code = thread.getPromoCode() != null ? thread.getPromoCode().strip() : null;
        if (code == null || code.isBlank()) {
            return commissionRateResolver.resolve(thread.getTravelerId(), senderId);
        }
        try {
            return commissionRateResolver.resolve(thread.getTravelerId(), senderId, code);
        } catch (YadonyBusinessException e) {
            log.warn("Promo {} invalide pour le dépôt mobile money de la négociation {} ({}) : repli sur le taux sans promo",
                code, thread.getId(), e.getErrorCode());
            thread.setPromoCode(null);
            return commissionRateResolver.resolve(thread.getTravelerId(), senderId);
        }
    }

    /**
     * Dépôt confirmé (séquestre posé côté payments). Scelle le fil comme la carte, avec
     * {@code paymentIntentId = null}. Si le fil n'est plus scellable (auto-rejeté par un accord
     * concurrent, annulé), le séquestre est orphelin : remboursement par le port.
     */
    @Transactional
    public void finalizeAfterMobileMoneyDeposit(UUID threadId) {
        UUID lockedRequestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findByIdForUpdate(lockedRequestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (thread.getStatus() == NegotiationThreadStatus.ACCEPTED) {
            return; // rejeu (rappel + poller)
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_DEPOSIT) {
            boolean refunded = mobileMoneyPort.refundEscrowedDeposit(threadId);
            auditService.log("NEGOTIATION_THREAD", threadId, "DEPOSIT_ORPHANED", null,
                Map.of("status", thread.getStatus().name(), "refunded", String.valueOf(refunded)));
            return;
        }
        thread.setDepositExpiresAt(null);
        sealAcceptedThread(thread, request, request.getSenderId(), null);
    }

    /** AWAITING_DEPOSIT → AWAITING_PAYMENT : l'accord tient, l'expéditeur pourra relancer. No-op ailleurs. */
    @Transactional
    public void revertMobileMoneyDeposit(UUID threadId, String reason) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId).orElse(null);
        if (thread == null || thread.getStatus() != NegotiationThreadStatus.AWAITING_DEPOSIT) {
            return;
        }
        thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
        thread.setDepositExpiresAt(null);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);
        auditService.log("NEGOTIATION_THREAD", threadId, "DEPOSIT_REVERTED", null, Map.of("reason", reason));
        UUID senderId = requestRepo.findById(thread.getPackageRequestId()).map(PackageRequestEntity::getSenderId).orElse(null);
        eventPublisher.publishEvent(new NegotiationDepositRevertedEvent(threadId, thread.getPackageRequestId(),
            senderId, thread.getTravelerId(), reason));
    }

    /**
     * Dépôt FAILED côté pawaPay. Passe par le port avant de ramener le fil à payer (revue finale,
     * I3) : entre l'échec de l'opération A et ce rejeu asynchrone, l'expéditeur a pu relancer et
     * soumettre une opération B ; un retour aveugle à AWAITING_PAYMENT ferait ensuite rembourser
     * ce dépôt B valide par {@link #finalizeAfterMobileMoneyDeposit}. Si un dépôt est en vol, un
     * dépôt encaissé pas encore confirmé ou un séquestre pas encore scellé, le fil ne bouge pas.
     * Sinon le paiement PENDING passe CANCELLED (recyclé en PENDING au prochain essai) et le fil
     * revient à AWAITING_PAYMENT.
     */
    @Transactional
    public void failMobileMoneyDeposit(UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId).orElse(null);
        if (thread == null || thread.getStatus() != NegotiationThreadStatus.AWAITING_DEPOSIT) {
            return;
        }
        switch (mobileMoneyPort.releasePendingDeposit(threadId)) {
            case DEPOSIT_OPEN, DEPOSIT_COMPLETED_NOT_APPLIED, ESCROW_NOT_SEALED ->
                log.info("Fil {} : dépôt échoué mais un autre dépôt est en vol ou encaissé, fil conservé en AWAITING_DEPOSIT", threadId);
            case CANCELLED, NOTHING_PENDING -> revertMobileMoneyDeposit(threadId, "deposit-failed");
        }
    }

    /** L'expéditeur renonce au dépôt en cours (avant son issue). */
    @Transactional
    public void cancelMobileMoneyDeposit(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_DEPOSIT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/not-awaiting-deposit");
        }
        switch (mobileMoneyPort.releasePendingDeposit(threadId)) {
            case DEPOSIT_OPEN, DEPOSIT_COMPLETED_NOT_APPLIED, ESCROW_NOT_SEALED ->
                throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/deposit-in-flight");
            case CANCELLED, NOTHING_PENDING -> revertMobileMoneyDeposit(threadId, "sender-cancelled");
        }
    }

    /**
     * Balayage d'expiration : idempotent, chaque fil dans sa propre transaction. Verrouille la
     * demande avant de lire le fil, comme {@link #prepareMobileMoneyDeposit} et
     * {@link #finalizeAfterMobileMoneyDeposit} : lecture fraîche sous le même verrou que celui que
     * prend le scellement, ordre des verrous aligné (demande puis fil). Répare aussi les deux
     * maillons asynchrones à un seul coup (revue finale, I2) : séquestre posé mais scellement
     * jamais passé (rejoué ici), dépôt COMPLETED mais confirmation jamais appliquée (rejouée par
     * le port, dont l'événement scellera le fil dès son commit). Une réparation qui lève remonte
     * à l'appelant, qui alerte.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public DepositExpiryOutcome expireMobileMoneyDeposit(UUID threadId) {
        // Même ordre de verrous que prepareMobileMoneyDeposit et finalizeAfterMobileMoneyDeposit :
        // verrouiller la demande avant de lire le fil. Sur ESCROW_NOT_SEALED ci-dessous, le
        // scellement légitime peut avoir commité entre l'échéance constatée et cet appel (dépôt
        // encaissé juste après l'échéance) ; sans ce verrou, finalizeAfterMobileMoneyDeposit
        // relirait une instance de fil déjà en cache dans CETTE transaction (version périmée) au
        // lieu d'une lecture fraîche, et le rescellement échouerait sur l'optimistic locking
        // (@Version), remontant une fausse alerte admin sur un fil pourtant sain.
        UUID lockedRequestId = threadRepo.findPackageRequestIdById(threadId).orElse(null);
        if (lockedRequestId == null) {
            return DepositExpiryOutcome.IGNORED;
        }
        if (requestRepo.findByIdForUpdate(lockedRequestId).isEmpty()) {
            return DepositExpiryOutcome.IGNORED;
        }
        NegotiationThreadEntity thread = threadRepo.findById(threadId).orElse(null);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (thread == null || thread.getStatus() != NegotiationThreadStatus.AWAITING_DEPOSIT
            || thread.getDepositExpiresAt() == null || thread.getDepositExpiresAt().isAfter(now)) {
            return DepositExpiryOutcome.IGNORED;
        }
        return switch (mobileMoneyPort.releasePendingDeposit(threadId)) {
            case DEPOSIT_OPEN -> DepositExpiryOutcome.IGNORED;
            case ESCROW_NOT_SEALED -> {
                log.warn("Fil {} : séquestre posé mais scellement jamais passé, rejoué par le balayage", threadId);
                finalizeAfterMobileMoneyDeposit(threadId);
                yield DepositExpiryOutcome.REPAIRED;
            }
            case DEPOSIT_COMPLETED_NOT_APPLIED -> {
                log.warn("Fil {} : dépôt COMPLETED mais confirmation jamais appliquée, rejouée par le balayage", threadId);
                mobileMoneyPort.repairDepositCompletedNotApplied(threadId);
                yield DepositExpiryOutcome.REPAIRED;
            }
            case CANCELLED, NOTHING_PENDING -> {
                revertMobileMoneyDeposit(threadId, "deposit-expired");
                yield DepositExpiryOutcome.REVERTED;
            }
        };
    }

    /** Fil lu par un participant (expéditeur ou voyageur), 403 sinon. Sert au statut du dépôt. */
    @Transactional(readOnly = true)
    public NegotiationThreadEntity requireParticipantThread(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (!callerId.equals(request.getSenderId()) && !callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        return thread;
    }

    private NegotiationThreadResponse finalizeInternal(UUID callerId, UUID threadId,
                                                       String paymentIntentId, PaymentMethod chosenMethod,
                                                       boolean verifyEscrow) {
        // Verrou pessimiste sur la demande AVANT toute lecture du fil : c'est le
        // quatrième chemin qui scelle un accord, il doit suivre le même ordre que
        // settleCommission, declineCommission et l'expiration. Sans lui, ce
        // paiement verrouille le fil puis attend la demande pendant qu'un
        // règlement de commission concurrent détient la demande et attend le fil :
        // interblocage réel, détecté par PostgreSQL, qui tue l'une des deux
        // transactions. Si c'est celle du règlement, son rollback efface le
        // PaymentIntent, le statut de commission et l'audit alors que le débit
        // Stripe est bien parti, et le fil se retrouve sans
        // commissionPaymentIntentId, donc invisible pour le balayage de
        // rattrapage. Voyageur débité, aucune contrepartie, aucune trace.
        UUID lockedRequestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findByIdForUpdate(lockedRequestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        // Idempotent: the synchronous /checkout and the Stripe webhook both finalize the same
        // payment. The first already accepted this thread with THIS exact PaymentIntent — return
        // the finalized state instead of a 409. Re-finalizing would re-publish
        // PackageRequestAcceptedEvent (duplicate bid/QR/tracking) and, on the webhook path,
        // surfaces a "409 + UnexpectedRollbackException". A genuine bad state (REJECTED, or a
        // different PaymentIntent) still falls through to the 409 below.
        if (thread.getStatus() == NegotiationThreadStatus.ACCEPTED
                && paymentIntentId != null
                && paymentIntentId.equals(thread.getPaymentIntentId())) {
            return buildFinalizedResponse(thread, request, callerId, paymentIntentId);
        }
        // Idempotent (CASH) : le premier appel a déjà suspendu ce thread en
        // AWAITING_COMMISSION (double tap de l'expéditeur, relance après timeout
        // réseau). Rien n'est scellé à ce stade donc il n'y a pas de PaymentIntent à
        // comparer comme pour la carte — le statut du thread suffit à prouver que le
        // premier appel a déjà réussi. Sans ce garde-fou, le second appel retombe sur
        // la 409 ci-dessous et l'expéditeur voit une erreur pour une action qui a
        // pourtant fonctionné.
        if (thread.getStatus() == NegotiationThreadStatus.AWAITING_COMMISSION
                && thread.getPaymentMethod() == PaymentMethod.CASH) {
            return buildFinalizedResponse(thread, request, callerId, paymentIntentId);
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_PAYMENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-payment");
        }

        // Résolution du mode final. L'expéditeur choisit au checkout (chosenMethod).
        // Sur le webhook Stripe (chosenMethod null), amount_capturable_updated ne se produit
        // que pour un escrow CARTE → le mode est STRIPE par définition ; thread.paymentMethod
        // peut être null (modèle SET : le voyageur ne fixe plus de mode au trip-linking).
        PaymentMethod method = chosenMethod != null
            ? chosenMethod
            : (thread.getPaymentMethod() != null ? thread.getPaymentMethod() : PaymentMethod.STRIPE);

        // Le mode retenu doit appartenir au SET fournissable (null = thread legacy → on
        // s'appuie seulement sur la validation "accepté par la demande" ci-dessous).
        java.util.Set<PaymentMethod> available = thread.getAvailablePaymentMethods();
        if (available != null && !available.contains(method)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "payment-method/not-in-available-set");
        }
        // Défense en profondeur : reste dans les méthodes acceptées par la demande.
        if (!request.getAcceptedPaymentMethods().contains(method)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "payment-method/not-accepted");
        }

        // Bascule vers CASH : si un hold CARTE est en vol (l'expéditeur avait initié un escrow
        // Stripe puis choisi cash), on l'annule pour ne pas le laisser orphelin. STRIPE→STRIPE
        // n'est PAS une bascule (thread.paymentMethod est null jusqu'ici sous le modèle SET),
        // donc on ne touche jamais un escrow carte valide.
        if (method == PaymentMethod.CASH) {
            if (!escrowPort.releaseEscrowForMethodSwitch(threadId)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "payment-method/escrow-release-failed");
            }
        }
        thread.setPaymentMethod(method);

        if (request.getRecipientName() == null || request.getRecipientPhone() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "request/details-incomplete");
        }

        // STRIPE (online /checkout non fiable uniquement — jamais le webhook, déjà
        // vérifié par Stripe) : ne JAMAIS faire confiance au paymentIntentId fourni
        // par le client. On confirme auprès de Stripe qu'il s'agit d'un escrow réel
        // et autorisé (requires_capture) lié à CE thread avant de finaliser. Ferme
        // le bypass où un expéditeur finalisait une expédition (voyageur engagé +
        // QR + tracking) sans avoir payé. CASH n'a aucun escrow à vérifier ici —
        // son sort se joue juste en dessous.
        if (thread.getPaymentMethod() != PaymentMethod.CASH && verifyEscrow) {
            if (!escrowPort.verifyNegotiationEscrow(threadId, paymentIntentId)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "payment/escrow-not-verified");
            }
        }

        if (thread.getPaymentMethod() == PaymentMethod.CASH) {
            // Un accord en espèces ne scelle rien : Yadony n'a pas encore encaissé sa
            // commission, et le voyageur peut encore renoncer. La demande reste donc
            // ouverte et les offres concurrentes vivantes, jusqu'au règlement ou à
            // l'expiration du délai.
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
            threadRepo.save(thread);
            BigDecimal commission = cashCommission(thread, request.getSenderId());
            LocalDateTime expiresAt = LocalDateTime.now(ZoneOffset.UTC)
                .plusMinutes(negotiationProperties.commissionWindowMinutes());
            eventPublisher.publishEvent(new NegotiationCommissionPendingEvent(
                thread.getId(), request.getId(), thread.getTravelerId(),
                request.getSenderId(), commission, thread.getCurrency(), expiresAt));
            auditService.log("NEGOTIATION_THREAD", thread.getId(), "AWAITING_COMMISSION", callerId,
                Map.of("commission", commission.toPlainString()));
        } else {
            sealAcceptedThread(thread, request, callerId, paymentIntentId);
        }

        return buildFinalizedResponse(thread, request, callerId, paymentIntentId);
    }

    /**
     * Scelle définitivement un accord : c'est ici que la demande se ferme, que les
     * offres concurrentes tombent et que le colis est matérialisé. Appelée par le
     * paiement carte de l'expéditeur, et par le règlement de la commission du
     * voyageur pour les accords en espèces.
     */
    private void sealAcceptedThread(NegotiationThreadEntity thread, PackageRequestEntity request,
                                    UUID callerId, String paymentIntentId) {
        if (thread.getCommissionGridId() != null) {
            // Figé avant que ThreadAcceptedBidListener ne rachète le code et ne consomme le bon :
            // l'affichage du fil scellé le reprend tel quel, sans jamais re-tarifer.
            thread.setSealedGrossEur(sealedGross(thread, request.getSenderId()));
        }
        thread.setPaymentIntentId(paymentIntentId);
        thread.setStatus(NegotiationThreadStatus.ACCEPTED);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        // Trajet dédié → le voyageur peut désormais ouvrir sa capacité restante au public.
        UUID annId = thread.getTravelerAnnouncementId();
        if (annId != null) {
            announcementRepo.findById(annId).ifPresent(ann -> {
                if (ann.getLinkedPackageRequestId() != null) {
                    ann.setSurplusEligible(true);
                    announcementRepo.save(ann);
                }
            });
        }

        request.setStatus(PackageRequestStatus.ACCEPTED);
        requestRepo.save(request);

        // AWAITING_COMMISSION balayé au même titre que les autres statuts en attente :
        // la demande reste disponible tant qu'un accord cash n'est pas scellé, donc un
        // autre voyageur peut très bien avoir conclu entre-temps. Sans ce statut ici,
        // un thread cash resterait AWAITING_COMMISSION sur une demande déjà emportée —
        // le voyageur perdant ne serait jamais prévenu, son trajet dédié resterait
        // bloqué, et il pourrait tenter de régler la commission d'une demande qui n'est
        // plus libre (Task 5 s'appuie sur ce statut pour refuser ce règlement).
        threadRepo.findByPackageRequestId(request.getId()).stream()
            .filter(t -> !t.getId().equals(thread.getId()) && t.getStatus().isActive())
            .forEach(t -> {
                t.setStatus(NegotiationThreadStatus.AUTO_REJECTED);
                t.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
                threadRepo.save(t);
                softDeleteOrphanedDedicatedTrip(t.getTravelerAnnouncementId(), request, callerId, t.getId(),
                    "DEDICATED_TRIP_ORPHANED_ON_AUTO_REJECT");
                auditService.log("NEGOTIATION_THREAD", t.getId(), "AUTO_REJECTED", callerId,
                    Map.of("reason", "competing-accepted",
                        "winningThreadId", thread.getId().toString()));
            });

        eventPublisher.publishEvent(new PackageRequestAcceptedEvent(
            thread.getId(), request.getId(), request.getSenderId(),
            thread.getTravelerId(), thread.getCurrentPriceEur(),
            thread.getTravelerAnnouncementId(),
            request.getWeightKg(),
            request.getDescription(),
            request.getContentCategory(),
            paymentIntentId,
            request.getRecipientName(),
            request.getRecipientPhone(),
            request.getDisclaimerSignedAt(),
            request.getDisclaimerSignedIp(),
            thread.getPaymentMethod(),
            photoService.objectKeys(request.getId()),
            thread.getCommissionChargedVia(),
            thread.getPromoCode(),
            thread.getCommissionRate(),
            thread.getCurrency(),
            thread.getCommissionGridId(),
            // Espèces : la commission est due par le voyageur, l'expéditeur paie le net.
            thread.getPaymentMethod() != PaymentMethod.CASH ? thread.getSealedGrossEur() : null,
            request.getItemSize(),
            request.getVolumeM3(),
            // La valeur estimée du colis suit la demande jusqu'au bid : devise de la valeur, sans conversion.
            request.getParcelValueAmount(),
            request.getParcelValueCurrency(),
            request.getParcelValueEur(),
            request.getCustomsRiskAcknowledgedAt()
        ));
        // paymentIntentId est null pour un accord cash scellé par settleCommission/
        // confirmCommission (aucun escrow Stripe pour ce fil) — Map.of() rejette les
        // valeurs null, d'où la substitution par "" (même convention que ailleurs
        // dans cette classe, cf. cancelNegotiation/reject).
        auditService.log("NEGOTIATION_THREAD", thread.getId(), "ACCEPTED", callerId,
            Map.of("price", thread.getCurrentPriceEur().toString(),
                "paymentIntentId", paymentIntentId != null ? paymentIntentId : ""));
        auditService.log("PACKAGE_REQUEST", request.getId(), "ACCEPTED", callerId,
            Map.of("threadId", thread.getId().toString()));
    }

    /**
     * Builds the {@link NegotiationThreadResponse} for a finalized (ACCEPTED) thread.
     * Shared by the nominal finalize path and the idempotent early-return so both produce
     * the exact same response shape.
     */
    private NegotiationThreadResponse buildFinalizedResponse(NegotiationThreadEntity thread,
                                                             PackageRequestEntity request,
                                                             UUID callerId, String paymentIntentId) {
        List<NegotiationMessageResponse> allMsgs = messageRepo.findByThreadIdOrderByCreatedAtAsc(thread.getId())
            .stream().map(this::toMessageResponse).toList();
        UserEntity finalTraveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        com.yadony.api.matching.AnnouncementEntity linkedAnn = thread.getTravelerAnnouncementId() != null
            ? announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null)
            : null;
        return toResponse(thread, allMsgs, paymentIntentId, finalTraveler, request, callerId, senderName, linkedAnn);
    }

    /**
     * Le voyageur règle la commission Yadony et emporte ainsi la demande. C'est ce
     * règlement qui scelle l'accord : tant qu'il n'a pas eu lieu, la demande reste
     * ouverte et un autre voyageur peut la conclure.
     *
     * <p>La course, traitée avec soin : la demande reste disponible tant qu'aucun
     * accord cash n'est scellé (elle passe en {@code NEGOTIATING} dès la première
     * offre, jamais en {@code OPEN} à ce stade en production), donc plusieurs
     * threads peuvent être {@code AWAITING_COMMISSION} en même temps sur la même
     * demande, et l'expéditeur peut même en conclure un autre entre-temps. Le
     * premier voyageur qui règle l'emporte. La demande est donc vérifiée encore
     * disponible AVANT tout débit : débiter puis découvrir qu'elle est prise
     * obligerait à rembourser un voyageur qui n'a rien à se reprocher.
     *
     * <p>Verrou pessimiste ({@link PackageRequestRepository#findByIdForUpdate})
     * plutôt qu'une simple lecture : {@code PackageRequestEntity} ne porte aucun
     * {@code @Version}, donc sans ce verrou, deux voyageurs tous deux {@code
     * AWAITING_COMMISSION} sur la même demande peuvent tous deux lire "disponible"
     * avant que l'un ou l'autre n'ait débité, débiter chacun, puis sceller chacun
     * — deux fils {@code ACCEPTED}, deux colis matérialisés pour un seul colis
     * physique. Le verrou sérialise : le second lecteur bloque jusqu'au commit du
     * premier, puis relit "déjà pris" avant tout débit. Même mécanisme que {@link
     * #start}.
     */
    @Transactional
    public AcceptBidResponse settleCommission(UUID callerId, UUID threadId, CommissionSource source) {
        return settleCommission(callerId, threadId, source, null);
    }

    /**
     * Variante où le voyageur désigne le portefeuille de complément
     * ({@code fundingCurrency}, {@code null} = devise active), après une réponse
     * {@code INSUFFICIENT_WALLET} qui lui a proposé des {@code alternatives}.
     */
    @Transactional
    public AcceptBidResponse settleCommission(UUID callerId, UUID threadId, CommissionSource source,
                                              String fundingCurrency) {
        LockedCommissionThread locked = lockAwaitingCommissionThread(callerId, threadId);
        NegotiationThreadEntity thread = locked.thread();
        PackageRequestEntity request = locked.request();

        // Garde de course : ne jamais débiter pour une demande déjà emportée par un
        // autre voyageur. OPEN et NEGOTIATING sont tous deux "encore disponibles" —
        // exiger OPEN seul refuserait tous les règlements en production, la demande
        // étant déjà passée en NEGOTIATING dès la toute première offre (start()).
        if (request.getStatus() != PackageRequestStatus.OPEN
                && request.getStatus() != PackageRequestStatus.NEGOTIATING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/already-accepted");
        }

        // Lot B (revue round 3 — inventaire, trouvaille non pointée explicitement) : même
        // exposition que initiatePayment, côté voyageur cette fois. settleCommission ne
        // débite pas l'expéditeur (aucun escrow en cash) mais engage l'argent DU VOYAGEUR
        // (wallet ou carte) pour sceller un accord sur SON PROPRE trajet — qui peut avoir
        // été retiré par la modération entre l'accord de prix et ce règlement, sans que
        // removeByAdmin ait pu le voir (même raison : aucun BidEntity n'existe encore pour
        // ce fil). Même garde, avant tout débit.
        assertTravelerAnnouncementActive(thread.getTravelerAnnouncementId());
        // Trajet au m³ : le volume de la demande doit encore tenir avant de débiter la commission (409
        // insufficient-volume, rien n'est prélevé).
        assertLinkedTripVolume(thread, request);

        AcceptBidResponse resp = cashGatePort.settleNegotiationCommission(
            thread.getTravelerId(), request.getSenderId(), threadId, thread.getCurrentPriceEur(), source,
            fundingCurrency);

        if (resp.status() == AcceptanceStatusDto.ACCEPTED) {
            sealAcceptedThread(thread, request, callerId, null);
            auditService.log("NEGOTIATION_THREAD", threadId, "CASH_COMMISSION_SETTLED", callerId,
                Map.of("via", String.valueOf(thread.getCommissionChargedVia())));
        }
        return resp;
    }

    /**
     * Confirme un règlement de commission passé par une authentification 3D
     * Secure : relit le PaymentIntent auprès de Stripe (via {@link CashGatePort},
     * {@code CashCommissionService.confirmCommissionAcceptance} en miroir pour le
     * flux classique) et scelle l'accord si Stripe confirme "succeeded". Ne
     * rappelle jamais {@link #settleCommission} : la clé d'idempotence Stripe
     * rejouerait la réponse "authentification requise" en boucle et le voyageur ne
     * pourrait jamais aboutir.
     *
     * <p>La 3DS est asynchrone : le voyageur peut mettre plusieurs secondes (ou
     * plus, entre deux ouvertures d'app) à la compléter dans son app bancaire,
     * pendant lesquelles un concurrent peut très bien avoir scellé la même
     * demande. Deux issues à traiter sans perdre l'argent du voyageur :
     * <ul>
     *   <li>ce thread a déjà scellé par le passé (double appel) → succès
     *       idempotent, rien à rembourser, c'est LUI qui a gagné ;</li>
     *   <li>un AUTRE thread a scellé entre temps (ce thread n'est plus {@code
     *       AWAITING_COMMISSION}, ou la demande n'est plus disponible malgré le
     *       verrou) → la 3DS a pu réussir quand même : on relit Stripe et on
     *       rembourse plutôt que de laisser Yadony encaisser une commission sans
     *       contrepartie, et le voyageur reçoit "place déjà prise", pas une
     *       erreur technique de concurrence.
     * </ul>
     */
    @Transactional
    public ConfirmAcceptanceResponse confirmCommission(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (thread.getStatus() == NegotiationThreadStatus.ACCEPTED) {
            // Idempotent : CE thread a déjà scellé l'accord (double appel/relance).
            // Rien à refaire, rien à rembourser — c'est lui qui a gagné.
            return ConfirmAcceptanceResponse.ok();
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_COMMISSION) {
            refundIfChargedAfterLoss(callerId, threadId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/already-accepted");
        }

        // Même verrou pessimiste que settleCommission, pour la même raison : sans
        // lui, cette confirmation pourrait sceller une demande déjà emportée par un
        // concurrent pendant l'attente de la 3DS.
        PackageRequestEntity request = requestRepo.findByIdForUpdate(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (request.getStatus() != PackageRequestStatus.OPEN
                && request.getStatus() != PackageRequestStatus.NEGOTIATING) {
            refundIfChargedAfterLoss(callerId, threadId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "request/already-accepted");
        }

        ConfirmAcceptanceResponse resp = cashGatePort.confirmNegotiationCommission(callerId, threadId);
        if (resp.accepted()) {
            sealAcceptedThread(thread, request, callerId, null);
            auditService.log("NEGOTIATION_THREAD", threadId, "CASH_COMMISSION_SETTLED", callerId,
                Map.of("via", String.valueOf(thread.getCommissionChargedVia())));
        }
        return resp;
    }

    /**
     * Rembourse une commission qui a fini par être débitée (3DS aboutie après
     * coup, côté Stripe) alors que la place est déjà partie à un concurrent —
     * jamais laisser Yadony encaisser pour un accord qui n'a pas eu lieu. No-op
     * silencieux si rien n'a été débité par carte (le port relit Stripe lui-même
     * pour trancher, jamais d'exception qui remonte).
     */
    private void refundIfChargedAfterLoss(UUID travelerId, UUID threadId) {
        cashGatePort.refundNegotiationCommissionIfCharged(travelerId, threadId);
    }

    /**
     * Le voyageur renonce explicitement à un accord en espèces avant d'avoir réglé
     * la commission Yadony. Rien n'a été scellé (thread {@code AWAITING_COMMISSION}) :
     * la demande n'est donc pas perdue, elle redevient disponible pour d'autres
     * voyageurs — exactement comme {@link #cancelNegotiation}, mais restreint à ce
     * statut précis puisque {@code cancelNegotiation} ne couvre pas AWAITING_COMMISSION.
     *
     * <p>Un renoncement peut parfaitement survenir APRÈS un débit réel, contrairement
     * à ce qu'on croirait : {@code settleCommission} crée le PaymentIntent avec
     * {@code confirm=true} et le persiste quel que soit son statut. Le voyageur qui
     * lance un règlement par carte, part authentifier sa 3DS dans son application
     * bancaire (Stripe encaisse), ne revient jamais dans dony — donc
     * {@code confirmCommission} n'est jamais appelée — puis renonce, aurait vu sa
     * commission encaissée pour un accord qu'il a explicitement refusé. Le
     * remboursement n'est PAS lancé ici : il est confié à un écouteur
     * {@code AFTER_COMMIT} de {@code NegotiationCommissionDeclinedEvent}. Appeler
     * Stripe en ligne depuis cette méthode ouvrirait une transaction
     * {@code REQUIRES_NEW} sur une ligne que cette transaction vient de muter et
     * détient : elle se bloquerait sur elle-même, sans qu'aucun cycle ne soit
     * visible pour PostgreSQL, donc sans détection d'interblocage. Même discipline
     * que {@link #cancelNegotiation}. Le statut {@code CANCELLED} est en outre repris
     * par le balayage de {@code CommissionWindowExpiryRunner}, filet pour la course
     * étroite où la 3DS aboutit après le commit de ce renoncement.
     */
    @Transactional
    public void declineCommission(UUID callerId, UUID threadId) {
        LockedCommissionThread locked = lockAwaitingCommissionThread(callerId, threadId);
        NegotiationThreadEntity thread = locked.thread();
        PackageRequestEntity request = locked.request();

        thread.setStatus(NegotiationThreadStatus.CANCELLED);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);
        reopenRequestWhenNoActiveNegotiation(request);
        softDeleteOrphanedDedicatedTrip(thread.getTravelerAnnouncementId(), request, callerId, threadId,
            "DEDICATED_TRIP_ORPHANED_ON_COMMISSION_DECLINE");

        auditService.log("NEGOTIATION_THREAD", threadId, "COMMISSION_DECLINED", callerId,
            Map.of("packageRequestId", request.getId().toString()));

        // Le remboursement éventuel est déclenché par l'écouteur AFTER_COMMIT de cet
        // événement, jamais en ligne ici (cf. javadoc).
        eventPublisher.publishEvent(new com.yadony.api.requests.event.NegotiationCommissionDeclinedEvent(
            thread.getId(), request.getId(), request.getSenderId(), thread.getTravelerId()));
    }

    /** Fil en attente de commission, avec sa demande déjà verrouillée. */
    private record LockedCommissionThread(NegotiationThreadEntity thread, PackageRequestEntity request) {}

    /**
     * Verrouille la demande, puis charge le fil et vérifie qu'il attend bien sa
     * commission au nom de l'appelant. Partagé par {@link #settleCommission} et
     * {@link #declineCommission} : les deux doivent verrouiller dans le même ordre
     * et refuser dans le même ordre, et une divergence entre les deux ne se verrait
     * qu'en production.
     *
     * <p>Le verrou est pris AVANT toute lecture du fil, via une projection qui ne
     * charge pas l'entité. Lire le fil d'abord le mettrait dans le contexte de
     * persistance : les gardes d'état ci-dessous jugeraient alors sur l'état
     * d'avant le verrou, et un balayage d'expiration acquérant le verrou entre les
     * deux ferait échouer le règlement au commit — après le débit Stripe, en
     * rollbackant le PaymentIntent, le statut de commission et l'audit. Le voyageur
     * serait débité sans aucune trace locale.
     *
     * <p>Verrouiller dans l'ordre inverse (fil puis demande) exposerait à un
     * interblocage avec le balayage d'expiration quand un voyageur agit à la
     * seconde où sa fenêtre expire.
     *
     * <p>L'absence de la demande n'est signalée qu'APRÈS les gardes du fil : un
     * appelant qui n'est même pas le voyageur du fil ne doit pas apprendre par un
     * 404 qu'une demande a disparu, il doit recevoir son 403.
     */
    private LockedCommissionThread lockAwaitingCommissionThread(UUID callerId, UUID threadId) {
        UUID packageRequestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity lockedRequest = requestRepo.findByIdForUpdate(packageRequestId).orElse(null);

        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        if (!callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_COMMISSION) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-commission");
        }
        if (lockedRequest == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found");
        }
        return new LockedCommissionThread(thread, lockedRequest);
    }

    /**
     * Traveler opens the remaining (surplus) capacity of a DEDICATED trip to the
     * public, AFTER the negotiating sender has paid (thread status ACCEPTED).
     *
     * <p>Capacity model: the reserved part stays locked. We reuse the public
     * {@code availableKg}/{@code pricePerKg} columns for the surplus so the
     * existing search / card / bid flow works unchanged:
     * <ul>
     *   <li>{@code availableKg = surplusKg}</li>
     *   <li>{@code totalKg = reservedKg + surplusKg}</li>
     *   <li>{@code pricePerKg = surplusPricePerKg}</li>
     *   <li>{@code surplusPublished = true} (irreversible)</li>
     * </ul>
     *
     * <p>Lives here (requests/) — not in matching/ — because it needs both the
     * announcement and the negotiation thread; matching/ must never read the
     * thread. Both repos are already injected, so no new cross-package coupling.
     */
    @Transactional
    @org.springframework.cache.annotation.CacheEvict(value = "announcements-search", allEntries = true)
    public void openSurplus(UUID callerId, UUID announcementId,
                            BigDecimal surplusKg, BigDecimal pricePerKg) {
        com.yadony.api.matching.AnnouncementEntity ann = announcementRepo.findById(announcementId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "announcement/not-found"));
        if (!callerId.equals(ann.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-traveler");
        }
        if (ann.getLinkedPackageRequestId() == null) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "surplus/not-dedicated");
        }
        if (ann.isSurplusPublished()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "surplus/already-open");
        }
        // Le surplus se vend au kilo (availableKg, pricePerKg) : un trajet dédié bateau au m³ n'a aucun
        // kilo (chk_announcements_kg_or_m3), l'ouvrir au kilo le rendrait incohérent.
        if (ann.isPricedPerM3()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "surplus/volume-trip-unsupported");
        }
        if (surplusKg == null || surplusKg.compareTo(BigDecimal.ONE) < 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "surplus/invalid-kg");
        }
        if (pricePerKg == null || pricePerKg.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "surplus/invalid-price");
        }
        threadRepo.findByTravelerAnnouncementIdAndStatus(announcementId, NegotiationThreadStatus.ACCEPTED)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "surplus/negotiation-not-accepted"));
        // Capacité totale du trajet dédié après ouverture (réservé + surplus), bornée par mode (V380) :
        // 999,99 kg en avion (avant : 500 SQL au-delà), tonnes en route et bateau.
        com.yadony.api.matching.WeightLimits.assertTripCapacity(
            ann.getReservedKg().add(surplusKg), ann.getTransportMode());

        ann.setAvailableKg(surplusKg);
        ann.setTotalKg(ann.getReservedKg().add(surplusKg));
        ann.setPricePerKg(pricePerKg);
        ann.setPricePerKgEur(exchangeRateService.toEurPivot(pricePerKg, ann.getCurrency()));
        ann.setSurplusPublished(true);
        announcementRepo.save(ann);

        auditService.log("ANNOUNCEMENT", announcementId, "SURPLUS_OPENED", callerId,
            Map.of("surplusKg", surplusKg.toPlainString(), "pricePerKg", pricePerKg.toPlainString()));
    }

    @Transactional
    public NegotiationThreadResponse refuseTrip(UUID callerId, UUID threadId, String reason) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));

        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        // Seul l'expéditeur peut refuser un trajet lié
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/sender-only");
        }

        if (thread.getStatus() != NegotiationThreadStatus.AWAITING_PAYMENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/not-awaiting-payment");
        }

        if (thread.getTravelerAnnouncementId() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "thread/no-trip-linked");
        }
        UUID oldAnnouncementId = thread.getTravelerAnnouncementId();

        // Effacer le trajet lié et repasser en AWAITING_TRIP
        thread.setTravelerAnnouncementId(null);
        thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
        thread.setLastActivityAt(LocalDateTime.now(ZoneOffset.UTC));
        threadRepo.save(thread);

        // Si le trajet détaché est un trajet DÉDIÉ créé exclusivement pour cette
        // demande (via createDedicatedTrip — linkedPackageRequestId == request.id ;
        // jamais le cas pour un trajet existant lié via submitTrip), il n'a plus
        // aucune utilité une fois détaché : availableKg=0 pour toujours, personne
        // ne pourra jamais le réserver. Sans ce nettoyage il reste ACTIVE pour
        // toujours, orphelin dans « Mes trajets » du voyageur avec reservedKg figé.
        softDeleteOrphanedDedicatedTrip(oldAnnouncementId, request, callerId, threadId,
            "DEDICATED_TRIP_ORPHANED_ON_REFUSAL");

        // Persister la raison du refus comme message visible dans le thread
        String visibleReason = visibleWords(callerId, reason);
        if (visibleReason != null && !visibleReason.isBlank()) {
            NegotiationMessageEntity refusalMsg = new NegotiationMessageEntity();
            refusalMsg.setThreadId(threadId);
            refusalMsg.setFromUserId(callerId);
            refusalMsg.setKind(NegotiationMessageKind.REJECT);
            refusalMsg.setBody(visibleReason);
            messageRepo.save(refusalMsg);
        }

        auditService.log("NEGOTIATION_THREAD", threadId, "TRIP_REFUSED", callerId,
            Map.of("reason", reason != null ? reason : "sender-refused"));

        // Notifier le voyageur via l'event existant NegotiationAwaitingTripEvent
        eventPublisher.publishEvent(new NegotiationAwaitingTripEvent(
            thread.getId(), request.getId(),
            request.getSenderId(), thread.getTravelerId(),
            thread.getCurrentPriceEur(), thread.getCurrency()
        ));

        List<NegotiationMessageResponse> messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        UserEntity traveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        // linkedAnn est null car on vient de clear le travelerAnnouncementId
        return toResponse(thread, messages, null, traveler, request, callerId, senderName, null);
    }

    /**
     * The waiting party nudges the party who must act, reminding them to
     * respond. Guards MIRROR the {@code canNudge} eligibility computed in
     * {@link #toResponse} so the endpoint and the button agree on when a
     * nudge is allowed.
     */
    @Transactional
    public NegotiationThreadResponse nudge(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        boolean isTraveler = callerId.equals(thread.getTravelerId());
        boolean isSender = callerId.equals(request.getSenderId());
        if (!isTraveler && !isSender) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        if (thread.getStatus() != NegotiationThreadStatus.OPEN
                && thread.getStatus() != NegotiationThreadStatus.AWAITING_TRIP) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "nudge/not-active");
        }

        // Qui doit agir (la cible de la relance) ? En AWAITING_TRIP : le voyageur.
        // En OPEN : le destinataire du dernier message (l'autre que l'émetteur).
        UUID mustActUserId;
        if (thread.getStatus() == NegotiationThreadStatus.AWAITING_TRIP) {
            mustActUserId = thread.getTravelerId();
        } else {
            List<NegotiationMessageEntity> messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId);
            if (messages.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "nudge/not-active");
            }
            UUID lastFrom = messages.get(messages.size() - 1).getFromUserId();
            mustActUserId = lastFrom.equals(thread.getTravelerId())
                ? request.getSenderId() : thread.getTravelerId();
        }
        // Le caller doit être la partie qui ATTEND (donc PAS celle qui doit agir).
        if (callerId.equals(mustActUserId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "nudge/not-your-wait");
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (thread.getLastActivityAt() != null && thread.getLastActivityAt().isAfter(now.minusHours(1))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "nudge/too-early");
        }
        if (thread.getLastNudgeAt() != null && thread.getLastNudgeAt().isAfter(now.minusHours(1))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "nudge/rate-limited");
        }

        String callerName = userRepository.findById(callerId).map(this::buildDisplayName).orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        eventPublisher.publishEvent(new NegotiationNudgeSentEvent(
            thread.getId(), request.getId(), callerId, mustActUserId, callerName));

        thread.setLastNudgeAt(now); // NE PAS toucher lastActivityAt
        threadRepo.save(thread);
        auditService.log("NEGOTIATION_THREAD", threadId, "NUDGE_SENT", callerId,
            Map.of("target", mustActUserId.toString()));

        List<NegotiationMessageResponse> msgs = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        UserEntity travelerEntity = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName).orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        com.yadony.api.matching.AnnouncementEntity linkedAnn = thread.getTravelerAnnouncementId() != null
            ? announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null) : null;
        return toResponse(thread, msgs, null, travelerEntity, request, callerId, senderName, linkedAnn);
    }

    /**
     * Devis transparent pour l'expéditeur avant paiement : net voyageur, commission
     * Yadony (taux de base, jamais affecté par le promo — la remise n'apparaît que
     * sur le total, cf. {@code BidService.quote}), et prévisualisation d'un code
     * promo optionnel. Sender-only : seul celui qui paie peut appliquer un promo.
     */
    @Transactional(readOnly = true)
    public NegotiationQuoteResponse quote(UUID callerId, UUID threadId, String promoCode) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }

        BigDecimal net = thread.getCurrentPriceEur();
        UUID travelerId = thread.getTravelerId();
        // Auto-appliqué : à défaut d'un override explicite, reflète le code porté par
        // le thread depuis la publication de la demande (jamais resaisi par défaut).
        String rawCode = promoCode != null ? promoCode : thread.getPromoCode();
        String code = rawCode != null ? rawCode.strip() : null;
        if (thread.getCommissionGridId() != null) {
            return quoteWithGrid(thread, callerId, code);
        }

        boolean promoApplied = false;
        String promoLabel = null;
        BigDecimal rate;
        BigDecimal commissionEur;
        BigDecimal totalEur;

        if (code != null && !code.isBlank()) {
            // Résolu EN PREMIER : promo invalide → propage avant de calculer quoi que ce
            // soit d'autre (même contrat que BidService.quote — cf. régression WELCOME05).
            BigDecimal finalRate = commissionRateResolver.resolve(travelerId, callerId, code);
            promoApplied = true;

            rate = commissionRateResolver.resolve(travelerId, callerId);
            commissionEur = net.multiply(rate).setScale(2, RoundingMode.HALF_UP);
            BigDecimal finalCommissionEur = net.multiply(finalRate).setScale(2, RoundingMode.HALF_UP);
            totalEur = net.add(finalCommissionEur).setScale(2, RoundingMode.HALF_UP);

            promoLabel = CommissionPromoLabel.ofRates(messagesResolver.forRequest(), code,
                    commissionRateResolver.promoKind(code, callerId).orElse(null), rate, finalRate);
        } else {
            rate = commissionRateResolver.resolve(travelerId, callerId);
            commissionEur = net.multiply(rate).setScale(2, RoundingMode.HALF_UP);
            totalEur = net.add(commissionEur).setScale(2, RoundingMode.HALF_UP);
        }

        return new NegotiationQuoteResponse(net, rate, commissionEur, totalEur, promoApplied, promoLabel,
            false, null, null, null);
    }

    /**
     * Devis d'un fil à grille figée (spec §4.4, §5.4) par {@link ThreadCommissionPricing}, la
     * source des rails : le total affiché est celui que la carte ou le mobile money prélèvera.
     * Sémantique des champs hérités conservée : {@code commissionEur} et {@code rate} hors code,
     * {@code totalEur} code déduit.
     *
     * <p>Le code est validé strictement d'abord, comme le devis hérité et {@code BidService.quote} :
     * un code refusé remonte en 422, sinon l'expéditeur ne saurait jamais qu'il l'est (les rails,
     * eux, retombent sans bruit sur le tarif sans code). Un code valide que le minimum rend sans
     * effet n'est pas appliqué ({@code promoIneffectiveReason = COMMISSION_MINIMUM}).
     *
     * @throws ResponseStatusException 409 {@code negotiation/thread-sealed} sur un fil scellé.
     */
    private NegotiationQuoteResponse quoteWithGrid(NegotiationThreadEntity thread, UUID senderId, String code) {
        if (thread.getSealedGrossEur() != null) {
            // Fil scellé : le paiement est fait, il n'y a plus rien à chiffrer. Re-tarifer est exclu
            // (code racheté, bon consommé) et les montants scellés ne disent ni la commission hors
            // code ni l'effet du code : renvoyer des champs approximatifs serait pire qu'un refus.
            throw new ResponseStatusException(HttpStatus.CONFLICT, "negotiation/thread-sealed");
        }
        boolean withCode = code != null && !code.isBlank();
        CommissionReductions reductions = withCode
            ? commissionRateResolver.reductions(thread.getTravelerId(), senderId, code, senderId, thread.getId())
            : null;
        BigDecimal net = thread.getCurrentPriceEur();
        CommissionResult base = threadCommissionPricing.price(thread.getCommissionGridId(), net,
            thread.getCurrency(), thread.getTravelerId(), senderId, thread.getId());
        CommissionResult result = withCode
            ? threadCommissionPricing.price(thread.getCommissionGridId(), net, thread.getCurrency(),
                thread.getTravelerId(), senderId, thread.getId(), code)
            : base;

        boolean promoApplied = result.promoEffective();
        String promoLabel = CommissionPromoLabel.of(messagesResolver.forRequest(), code,
            reductions == null ? null : reductions.promoKind(), base, result);
        return new NegotiationQuoteResponse(result.net(), base.effectiveRate(), base.commission(), result.gross(),
            promoApplied, promoLabel, result.minimumApplied(),
            threadCommissionPricing.minimum(thread.getCommissionGridId(), thread.getCurrency()),
            thread.getCommissionGridId(),
            withCode && !promoApplied && result.minimumApplied() ? "COMMISSION_MINIMUM" : null);
    }

    /**
     * Stamp le code promo et le taux appliqués sur le thread après une création
     * d'escrow réussie (initiate-payment) — voir {@link #quote} et le javadoc de
     * {@code NegotiationThreadEntity.promoCode}. Consommé par {@code ThreadAcceptedBidListener}
     * pour déclencher le rachat une fois le bid matérialisé.
     *
     * <p>Fil à grille : le taux effectif est borné sous 1 à l'écriture
     * ({@link com.yadony.api.common.commission.CommissionResult#storableRate(BigDecimal)}), le
     * minimum le faisant dépasser 100 % sur un petit net. Il passe tel quel au bid matérialisé
     * et au rachat ; les montants restent ceux du paiement.
     */
    @Transactional
    public void recordAppliedPromo(UUID threadId, String promoCode, BigDecimal rate) {
        threadRepo.findById(threadId).ifPresent(thread -> {
            thread.setPromoCode(promoCode != null ? promoCode.strip().toUpperCase() : null);
            thread.setCommissionRate(rate != null && thread.getCommissionGridId() != null
                    ? com.yadony.api.common.commission.CommissionResult.storableRate(rate)
                    : rate);
            threadRepo.save(thread);
        });
    }

    /**
     * Grille de commission figée sur le fil (héritée de sa demande) ; {@code null} pour un fil
     * antérieur aux grilles, qui garde le calcul hérité. Lecture seule : l'appartenance du
     * fil est vérifiée par l'appelant.
     */
    @Transactional(readOnly = true)
    public UUID commissionGridIdOf(UUID threadId) {
        return threadRepo.findById(threadId).map(NegotiationThreadEntity::getCommissionGridId).orElse(null);
    }

    /**
     * Réserve une action à l'expéditeur du fil. Tout compte porte SENDER et TRAVELER : le
     * {@code hasRole('SENDER')} du contrôleur ne distingue pas les deux côtés, et
     * {@link #getById} accepte aussi le voyageur. Même code d'erreur que
     * {@code prepareMobileMoneyDeposit} et {@code finalizeInternal}.
     */
    @Transactional(readOnly = true)
    public void assertThreadSender(UUID callerId, UUID threadId) {
        UUID requestId = threadRepo.findPackageRequestIdById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (!callerId.equals(request.getSenderId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
    }

    @Transactional
    public NegotiationThreadResponse getById(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));

        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));

        if (!callerId.equals(request.getSenderId()) && !callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }

        if (thread.getStatus().isActive()) {
            LocalDateTime readAt = LocalDateTime.now(ZoneOffset.UTC);
            if (callerId.equals(request.getSenderId())) {
                thread.setSenderLastReadAt(readAt);
            } else {
                thread.setTravelerLastReadAt(readAt);
            }
            threadRepo.save(thread);
        }

        List<NegotiationMessageResponse> messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)
            .stream().map(this::toMessageResponse).toList();
        UserEntity threadTraveler = userRepository.findById(thread.getTravelerId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        com.yadony.api.matching.AnnouncementEntity linkedAnn = thread.getTravelerAnnouncementId() != null
            ? announcementRepo.findById(thread.getTravelerAnnouncementId()).orElse(null)
            : null;
        return toResponse(thread, messages, null, threadTraveler, request, callerId, senderName, linkedAnn, true);
    }

    // TTL courte (8 s, cf. CacheConfig), sans @CacheEvict : un thread de
    // négociation est bilatéral (expéditeur + voyageur) et une douzaine de
    // méthodes le mutent (accept/counter/reject/cancel/submitTrip/...) — les
    // évincer toutes pour les DEUX participants à chaque fois serait fragile.
    // L'expiration courte suffit, le client tolère déjà ce délai.
    //
    // Clé « userId:archived » : la liste courante et le filtre « Archivées » sont deux
    // entrées distinctes, toutes deux évincées par archive/unarchive/hide de l'appelant
    // (la vue de l'autre participant n'en dépend pas, son entrée reste juste).
    @Transactional(readOnly = true)
    @Cacheable(value = "negotiations-me", key = "#userId + ':' + #archived")
    public List<NegotiationThreadResponse> listMine(UUID userId, boolean archived) {
        List<NegotiationThreadEntity> threads = archived
            ? threadRepo.findArchivedByParticipant(userId)
            : threadRepo.findVisibleByParticipant(userId);

        // Batch-load announcements to avoid N+1
        List<UUID> announcementIds = threads.stream()
            .map(NegotiationThreadEntity::getTravelerAnnouncementId)
            .filter(java.util.Objects::nonNull)
            .toList();
        Map<UUID, com.yadony.api.matching.AnnouncementEntity> annMap =
            announcementRepo.findAllById(announcementIds).stream()
                .collect(java.util.stream.Collectors.toMap(
                    com.yadony.api.matching.AnnouncementEntity::getId, a -> a));

        return threads.stream()
            .flatMap(t -> {
                var messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(t.getId())
                    .stream().map(this::toMessageResponse).toList();
                var travelerOpt = userRepository.findById(t.getTravelerId());
                var requestOpt = requestRepo.findById(t.getPackageRequestId());
                // Skip orphaned threads (soft-deleted request or unknown user) instead of failing the whole list
                if (travelerOpt.isEmpty() || requestOpt.isEmpty()) {
                    return java.util.stream.Stream.empty();
                }
                String senderName = userRepository.findById(requestOpt.get().getSenderId())
                    .map(this::buildDisplayName)
                    .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
                com.yadony.api.matching.AnnouncementEntity linkedAnn = t.getTravelerAnnouncementId() != null
                    ? annMap.get(t.getTravelerAnnouncementId())
                    : null;
                return java.util.stream.Stream.of(toResponse(t, messages, null, travelerOpt.get(), requestOpt.get(), userId, senderName, linkedAnn, true));
            })
            .toList();
    }

    // ─── Rangement / retrait par un participant (FLUTTER-EJ) ─────────────────────
    //
    // Même modèle que les conversations (ConversationService#archiveConversation /
    // #deleteConversation) : seule la vue de l'appelant change, l'autre participant
    // garde le fil intact. Deux écarts voulus : seul un fil TERMINÉ se range ou se
    // retire (409 negotiation-still-open sinon), et le retrait n'est jamais une purge
    // physique — le fil reste pour l'autre partie, le back-office et l'audit.

    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':false'"),
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':true'")
    })
    public void archiveForUser(UUID callerId, UUID threadId) {
        ThreadViewer v = loadVisibleThread(callerId, threadId);
        assertTerminal(v.thread());
        if (v.thread().isArchivedBy(v.asSender())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (v.asSender()) {
            threadRepo.updateSenderArchivedAt(threadId, now);
        } else {
            threadRepo.updateTravelerArchivedAt(threadId, now);
        }
        auditService.log("NEGOTIATION_THREAD", threadId, "ARCHIVED_BY_USER", callerId, v.auditPayload());
    }

    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':false'"),
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':true'")
    })
    public void unarchiveForUser(UUID callerId, UUID threadId) {
        ThreadViewer v = loadVisibleThread(callerId, threadId);
        if (!v.thread().isArchivedBy(v.asSender())) {
            return;
        }
        if (v.asSender()) {
            threadRepo.updateSenderArchivedAt(threadId, null);
        } else {
            threadRepo.updateTravelerArchivedAt(threadId, null);
        }
        auditService.log("NEGOTIATION_THREAD", threadId, "UNARCHIVED_BY_USER", callerId, v.auditPayload());
    }

    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':false'"),
        @CacheEvict(value = "negotiations-me", key = "#callerId + ':true'")
    })
    public void hideForUser(UUID callerId, UUID threadId) {
        ThreadViewer v = loadParticipantThread(callerId, threadId);
        if (v.thread().isHiddenBy(v.asSender())) {
            return;
        }
        assertTerminal(v.thread());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (v.asSender()) {
            threadRepo.updateSenderHiddenAt(threadId, now);
        } else {
            threadRepo.updateTravelerHiddenAt(threadId, now);
        }
        auditService.log("NEGOTIATION_THREAD", threadId, "HIDDEN_BY_USER", callerId, v.auditPayload());
    }

    /** Fil vu par un participant, avec son côté (expéditeur de la demande ou voyageur). */
    private record ThreadViewer(NegotiationThreadEntity thread, boolean asSender) {
        Map<String, Object> auditPayload() {
            return Map.of("role", asSender ? "SENDER" : "TRAVELER",
                          "status", thread.getStatus().name());
        }
    }

    private ThreadViewer loadParticipantThread(UUID callerId, UUID threadId) {
        NegotiationThreadEntity thread = threadRepo.findById(threadId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found"));
        PackageRequestEntity request = requestRepo.findById(thread.getPackageRequestId())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        boolean asSender = callerId.equals(request.getSenderId());
        if (!asSender && !callerId.equals(thread.getTravelerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "negotiation/not-thread-participant");
        }
        return new ThreadViewer(thread, asSender);
    }

    /** Un fil retiré par l'appelant n'existe plus pour lui : ni rangement ni sortie des archives. */
    private ThreadViewer loadVisibleThread(UUID callerId, UUID threadId) {
        ThreadViewer v = loadParticipantThread(callerId, threadId);
        if (v.thread().isHiddenBy(v.asSender())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "thread/not-found");
        }
        return v;
    }

    /**
     * Terminé = n'attend plus rien de personne : ACCEPTED, REJECTED, CANCELLED,
     * AUTO_REJECTED, EXPIRED. Source unique : {@link NegotiationThreadStatus#isActive()}.
     */
    private static void assertTerminal(NegotiationThreadEntity thread) {
        if (thread.getStatus().isActive()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "negotiation-still-open", "problem.negotiation-still-open", Map.of("negotiationStatus", thread.getStatus().name()));
        }
    }

    /**
     * All threads attached to a single package_request (sender's inbox view
     * for one of their requests). Caller must be the sender of the request
     * — ownership check is enforced.
     */
    @Transactional(readOnly = true)
    public List<NegotiationThreadResponse> listForRequest(UUID callerId, UUID requestId) {
        PackageRequestEntity request = requestRepo.findById(requestId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "request/not-found"));
        if (!request.getSenderId().equals(callerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "request/forbidden");
        }
        String senderName = userRepository.findById(request.getSenderId())
            .map(this::buildDisplayName)
            .orElse(UserEntity.UNKNOWN_DISPLAY_NAME);
        var threads = threadRepo.findByPackageRequestId(requestId);
        // Batch-load announcements pour éviter N+1
        List<UUID> announcementIds = threads.stream()
            .map(t -> t.getTravelerAnnouncementId())
            .filter(java.util.Objects::nonNull)
            .toList();
        Map<UUID, com.yadony.api.matching.AnnouncementEntity> annMap = announcementRepo.findAllById(announcementIds).stream()
            .collect(java.util.stream.Collectors.toMap(
                com.yadony.api.matching.AnnouncementEntity::getId, a -> a));
        return threads.stream()
            .map(t -> {
                var messages = messageRepo.findByThreadIdOrderByCreatedAtAsc(t.getId())
                    .stream().map(this::toMessageResponse).toList();
                UserEntity lt_traveler = userRepository.findById(t.getTravelerId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "user/not-found"));
                com.yadony.api.matching.AnnouncementEntity linkedAnn = t.getTravelerAnnouncementId() != null
                    ? annMap.get(t.getTravelerAnnouncementId())
                    : null;
                return toResponse(t, messages, null, lt_traveler, request, callerId, senderName, linkedAnn, true);
            })
            .toList();
    }

    NegotiationThreadResponse toResponse(NegotiationThreadEntity t,
                                          List<NegotiationMessageResponse> messages,
                                          String paymentIntentClientSecret,
                                          UserEntity traveler,
                                          PackageRequestEntity request,
                                          UUID callerId,
                                          String senderName,
                                          com.yadony.api.matching.AnnouncementEntity linkedAnn) {
        return toResponse(t, messages, paymentIntentClientSecret, traveler, request, callerId,
            senderName, linkedAnn, false);
    }

    /**
     * @param checkCashAvailability whether to consult {@link CashGatePort} to compute
     *        {@code cashCommissionAvailable}. Only the read paths that actually feed the
     *        mobile payment-method picker ({@code getById}/{@code listMine}/{@code
     *        listForRequest}) need this — action methods (start/accept/counter/submitTrip/
     *        finalize…) skip it to avoid an extra wallet/card lookup on every write, and to
     *        keep the existing "cash gate untouched for non-cash flows" test invariants.
     */
    NegotiationThreadResponse toResponse(NegotiationThreadEntity t,
                                          List<NegotiationMessageResponse> messages,
                                          String paymentIntentClientSecret,
                                          UserEntity traveler,
                                          PackageRequestEntity request,
                                          UUID callerId,
                                          String senderName,
                                          com.yadony.api.matching.AnnouncementEntity linkedAnn,
                                          boolean checkCashAvailability) {
        boolean isMyTurn = false;
        boolean canAccept = false;
        boolean canCounter = false;

        if (t.getStatus() == NegotiationThreadStatus.OPEN && callerId != null && !messages.isEmpty()) {
            NegotiationMessageResponse last = messages.get(messages.size() - 1);
            isMyTurn = !last.fromUserId().equals(callerId);
            boolean lastIsTarifaire = last.kind() == com.yadony.api.requests.entity.NegotiationMessageKind.PROPOSAL
                || last.kind() == com.yadony.api.requests.entity.NegotiationMessageKind.COUNTER;
            canAccept = isMyTurn && lastIsTarifaire;
            canCounter = isMyTurn && t.getRoundsCount() < config.maxNegotiationRounds()
                         && request.isNegotiable();
        }
        int roundsRemaining = Math.max(0, config.maxNegotiationRounds() - t.getRoundsCount().intValue());

        com.yadony.api.requests.dto.LinkedTripSummary linkedTrip = null;
        if (linkedAnn != null) {
            linkedTrip = new com.yadony.api.requests.dto.LinkedTripSummary(
                linkedAnn.getId(),
                linkedAnn.getDepartureCity(),
                linkedAnn.getArrivalCity(),
                linkedAnn.getDepartureDate() != null ? linkedAnn.getDepartureDate().toString() : null,
                linkedAnn.getDepartureTime() != null ? linkedAnn.getDepartureTime().toString() : null,
                linkedAnn.getTransportMode() != null ? linkedAnn.getTransportMode().name() : null,
                linkedAnn.getPickupAddressLabel(),
                linkedAnn.getDeliveryAddressLabel(),
                linkedAnn.getAvailableKg() != null ? linkedAnn.getAvailableKg().intValue() : 0,
                linkedAnn.getCapacityUnit() != null ? linkedAnn.getCapacityUnit().name() : null,
                linkedAnn.getDescription()
            );
        }

        BigDecimal gross = displayedGross(t, request.getSenderId(), callerId);

        UserEntity senderUser = userRepository.findById(request.getSenderId()).orElse(null);
        String senderPhotoUrl = storageService.avatarUrl(
            senderUser != null ? senderUser.getAvatarUrl() : null);

        // Default true (non-blocking) when unchecked: action responses aren't used to
        // render the payment-method picker, so we don't want a stale "false" here to
        // ever be mistaken for an authoritative "cash unavailable".
        boolean cashCommissionAvailable = true;
        // Commission annoncée au voyageur sur le bandeau « Réglez la commission » : le fil attend
        // son règlement (AWAITING_COMMISSION) et c'est lui qui lit. Même valeur que celle qui
        // sert la disponibilité ci-dessous, calculée une seule fois.
        boolean travelerAwaitsCommission = t.getStatus() == NegotiationThreadStatus.AWAITING_COMMISSION
            && callerId != null && callerId.equals(t.getTravelerId());
        BigDecimal cashCommissionEur = null;
        if ((checkCashAvailability || travelerAwaitsCommission) && t.getCurrentPriceEur() != null) {
            cashCommissionEur = cashCommission(t, request.getSenderId());
        }
        if (checkCashAvailability && cashCommissionEur != null) {
            cashCommissionAvailable = cashGatePort.hasSufficientFunds(t.getTravelerId(), cashCommissionEur, t.getCurrency())
                || cashGatePort.hasCommissionCard(t.getTravelerId());
        }
        BigDecimal travelerCashCommissionEur = travelerAwaitsCommission ? cashCommissionEur : null;

        // canNudge : le viewer peut relancer l'autre partie si le thread est encore en
        // négociation (OPEN/AWAITING_TRIP), que ce n'est pas son tour d'agir, que la dernière
        // activité date de plus d'1h, et qu'aucune relance n'a déjà été envoyée depuis moins d'1h.
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        boolean nudgeStatus = t.getStatus() == NegotiationThreadStatus.OPEN
                           || t.getStatus() == NegotiationThreadStatus.AWAITING_TRIP;
        boolean waitedEnough = t.getLastActivityAt() != null
                && !t.getLastActivityAt().isAfter(nowUtc.minusHours(1));
        boolean nudgeNotRecent = t.getLastNudgeAt() == null
                || !t.getLastNudgeAt().isAfter(nowUtc.minusHours(1));
        // La partie qui attend n'est pas la même selon l'état : en AWAITING_TRIP,
        // isMyTurn vaut toujours false (calculé seulement pour OPEN plus haut), donc
        // !isMyTurn serait vrai pour les DEUX viewers — y compris le voyageur, qui
        // doit pourtant AGIR (lier un trajet) et non attendre. Seul l'expéditeur attend.
        boolean callerIsWaiting = t.getStatus() == NegotiationThreadStatus.AWAITING_TRIP
                ? !callerId.equals(t.getTravelerId())   // en AWAITING_TRIP, le voyageur doit agir -> l'expéditeur attend
                : !isMyTurn;                             // en OPEN, la partie qui n'a pas la main attend
        boolean canNudge = nudgeStatus && callerIsWaiting && waitedEnough && nudgeNotRecent;

        LocalDateTime lastReadAt = callerId.equals(request.getSenderId())
            ? t.getSenderLastReadAt()
            : t.getTravelerLastReadAt();
        boolean hasUnread = messages.stream().anyMatch(message ->
            !message.fromUserId().equals(callerId)
                && (lastReadAt == null
                    || message.createdAt() == null
                    || message.createdAt().isAfter(lastReadAt)));

        // Échéance calculée exactement comme CommissionWindowExpiryRunner détermine
        // l'expiration (lastActivityAt + fenêtre configurée), sinon le compte à rebours
        // affiché par l'app ne correspondrait pas au moment réel où le fil expire.
        LocalDateTime commissionDeadline = t.getStatus() == NegotiationThreadStatus.AWAITING_COMMISSION
                && t.getLastActivityAt() != null
            ? t.getLastActivityAt().plusMinutes(negotiationProperties.commissionWindowMinutes())
            : null;

        // Échéance du dépôt mobile money en cours. revertMobileMoneyDeposit remet la colonne
        // à null dès qu'elle repasse par AWAITING_PAYMENT (échec, annulation dépôt, expiration),
        // donc pas de valeur périmée à filtrer sur ce chemin. Les cas résiduels où la colonne
        // reste renseignée hors AWAITING_DEPOSIT sont CANCELLED (négociation terminée pendant
        // le dépôt en cours) et AUTO_REJECTED (accord concurrent accepté, celui-ci perd) : le
        // filtre reste nécessaire pour eux, sous peine d'afficher un compte à rebours périmé.
        LocalDateTime depositExpiresAt = t.getStatus() == NegotiationThreadStatus.AWAITING_DEPOSIT
            ? t.getDepositExpiresAt()
            : null;

        // Rangement propre au demandeur : l'autre participant a sa propre colonne.
        boolean archived = callerId != null && (callerId.equals(request.getSenderId())
            ? t.isArchivedBy(true)
            : callerId.equals(t.getTravelerId()) && t.isArchivedBy(false));

        return new NegotiationThreadResponse(
            t.getId(), t.getPackageRequestId(), t.getTravelerId(),
            t.getTravelerAnnouncementId(), t.getTravelerTravelDate(), t.getTravelerAvailableKg(),
            linkedAnn != null && linkedAnn.getCapacityUnit() != null ? linkedAnn.getCapacityUnit().name() : null,
            t.getStatus(), t.getCurrentPriceEur(), t.getRoundsCount().intValue(),
            t.getLastActivityAt(), t.getCreatedAt(),
            messages, paymentIntentClientSecret,
            buildDisplayName(traveler), traveler.getAverageRating(),
            traveler.getTotalTrips(), storageService.avatarUrl(traveler.getAvatarUrl()),
            request.getDepartureCity(), request.getArrivalCity(), request.getWeightKg(),
            senderName,
            senderPhotoUrl,
            isMyTurn, canAccept, canCounter, roundsRemaining,
            linkedTrip,
            gross,
            t.getPaymentMethod(),
            t.getMaterializedBidId(),
            cashCommissionAvailable,
            t.getAvailablePaymentMethods(),
            canNudge,
            hasUnread,
            t.getPromoCode(),
            t.getCommissionRate(),
            t.getCurrency(),
            t.getCommissionStatus(),
            commissionDeadline,
            depositExpiresAt,
            request.getSenderId(),
            archived,
            traveler.isGpPro(),
            senderUser != null && senderUser.isGpPro(),
            t.getCommissionGridId(),
            travelerCashCommissionEur,
            autoReminderSentAt(t),
            threadTransportMode(request, linkedAnn),
            request.getVolumeM3()
        );
    }

    /**
     * Kilos annoncés par le voyageur dans son offre. Une offre sur une demande bateau, ou liée à un trajet vendu au m³,
     * peut s'en passer : la place s'y compte en volume (celui de la demande, contrôlé à la liaison du trajet), et le fil
     * reprend le poids de la demande (colonne obligatoire, purement informative ici). Ailleurs, les kilos restent
     * obligatoires : 400 {@code validation}, comme l'ancienne contrainte du DTO.
     */
    static java.math.BigDecimal offerTravelerKg(java.math.BigDecimal travelerAvailableKg, PackageRequestEntity request,
                                                com.yadony.api.matching.AnnouncementEntity linkedTrip) {
        if (travelerAvailableKg != null) {
            return travelerAvailableKg;
        }
        boolean boat = request.getTransportMode() == com.yadony.api.matching.TransportMode.BOAT
            || (linkedTrip != null && linkedTrip.isPricedPerM3());
        if (boat && request.getWeightKg() != null && request.getWeightKg().signum() > 0) {
            return request.getWeightKg();
        }
        throw YadonyBusinessException.localized(HttpStatus.BAD_REQUEST, "validation",
            "problem.validation.traveler-available-kg-required");
    }

    /**
     * Mode du fil servi à l'app : celui de la demande de colis, sinon celui du trajet lié (l'offre
     * d'un voyageur sur une demande « peu importe »), sinon null. Aucun repli sur l'avion : null veut
     * dire « inconnu », et l'app affiche alors une icône neutre.
     */
    static String threadTransportMode(PackageRequestEntity request,
                                      com.yadony.api.matching.AnnouncementEntity linkedAnn) {
        if (request.getTransportMode() != null) {
            return request.getTransportMode().name();
        }
        return linkedAnn != null && linkedAnn.getTransportMode() != null
            ? linkedAnn.getTransportMode().name() : null;
    }

    /**
     * Le rappel automatique n'est montré que tant qu'il reste d'actualité : un message arrivé
     * depuis (dernière activité postérieure au rappel) remet le fil en attente d'un nouveau
     * rappel, l'ancien ne doit plus s'afficher.
     */
    static LocalDateTime autoReminderSentAt(NegotiationThreadEntity t) {
        LocalDateTime sent = t.getAutoReminderAt();
        return sent != null && t.getLastActivityAt() != null && !sent.isBefore(t.getLastActivityAt())
            ? sent : null;
    }

    /**
     * Délègue à {@link UserEntity#publicDisplayName()} : le repli est le username du compte,
     * pas le rôle qu'il tient dans ce fil. Un même compte apparaissait sinon « Voyageur » ici
     * et « Expéditeur » ailleurs selon le sens de la négociation.
     */
    private String buildDisplayName(UserEntity user) {
        return user.publicDisplayName();
    }

    NegotiationMessageResponse toMessageResponse(NegotiationMessageEntity m) {
        return new NegotiationMessageResponse(
            m.getId(), m.getThreadId(), m.getFromUserId(),
            m.getKind(), m.getProposedPriceEur(), m.getBody(),
            m.getCreatedAt()
        );
    }

    /**
     * Vrai si le voyageur peut techniquement fournir ce moyen de paiement sur une demande
     * libellée dans {@code currency}.
     * <ul>
     *   <li>STRIPE : compte Stripe Connect onboardé.</li>
     *   <li>MOBILE_MONEY : compte de versement actif DANS LA DEVISE de la demande
     *       ({@link UserEntity#canReceiveMobileMoney}) : c'est la condition que
     *       {@code prepareMobileMoneyDeposit} ré-exige avant que l'argent bouge, l'annoncer
     *       plus large mènerait l'expéditeur à un 422 au moment de payer.</li>
     *   <li>CASH / WAVE / ORANGE_MONEY : toujours.</li>
     * </ul>
     */
    private boolean travelerCanOffer(UserEntity t, PaymentMethod m, String currency) {
        return switch (m) {
            case STRIPE -> t.getStripeAccountStatus() == StripeAccountStatus.ONBOARDING_COMPLETE;
            case MOBILE_MONEY -> t.canReceiveMobileMoney(currency);
            case CASH, WAVE, ORANGE_MONEY -> true;
        };
    }

    /**
     * SET des modes réellement fournissables = colis.acceptedPaymentMethods ∩ capacité voyageur.
     *
     * STRIPE : exige un compte Connect onboardé — sans lui le voyageur ne peut structurellement
     * pas être payé, le blocage doit donc tomber ici, avant tout engagement.
     *
     * CASH : jamais conditionné au solde du portefeuille. Le solde n'est qu'une modalité de
     * règlement de la commission, pas une capacité : il peut être rechargé à tout moment et
     * n'a de sens qu'au moment où le voyageur règle lui-même la commission
     * ({@code settleCommission}, wallet puis carte), une fois l'accord conclu.
     *
     * MOBILE_MONEY : exige un compte de versement actif dans la devise de la demande ; le
     * filtre devise final le retire de toute façon hors zone CFA.
     */
    private java.util.Set<PaymentMethod> computeAvailableMethods(
            PackageRequestEntity request, UserEntity traveler) {
        java.util.Set<PaymentMethod> set = java.util.EnumSet.noneOf(PaymentMethod.class);
        java.util.Set<PaymentMethod> accepted = request.getAcceptedPaymentMethods();

        if (accepted.contains(PaymentMethod.STRIPE)
                && travelerCanOffer(traveler, PaymentMethod.STRIPE, request.getCurrency())) {
            set.add(PaymentMethod.STRIPE);
        }
        if (accepted.contains(PaymentMethod.CASH)) {
            set.add(PaymentMethod.CASH);
        }
        if (accepted.contains(PaymentMethod.MOBILE_MONEY)
                && travelerCanOffer(traveler, PaymentMethod.MOBILE_MONEY, request.getCurrency())) {
            set.add(PaymentMethod.MOBILE_MONEY);
        }
        // La devise borne les rails : une demande en francs CFA (données antérieures au filtrage
        // à l'écriture, ou devise changée) ne propose jamais la carte, que createNegotiationEscrow
        // refuserait de toute façon au moment de payer. L'espèce reste toujours possible.
        set.removeIf(method -> !com.yadony.api.payments.currency.CurrencyPaymentRails
                .allowsCode(request.getCurrency(), method));
        return set;
    }

    /**
     * 422 discriminant quand aucun mode n'est fournissable, selon ce que le colis exigeait.
     *
     * <p>Un seul rail voulu → code dédié à ce rail (carte, espèce ou mobile money). Plusieurs
     * rails voulus mais tous indisponibles → {@code none-available} générique (comportement
     * historique, avant l'ajout du mobile money). Le cas « seul le mobile money était voulu »
     * doit avoir son propre code : sans lui, un voyageur sans compte de versement dans la
     * devise de la demande retombait dans la branche par défaut {@code cash-funds-required},
     * un message faux puisqu'aucune espèce n'était même acceptée.
     */
    private void assertNonEmptyOrThrow(
            java.util.Set<PaymentMethod> set, java.util.Set<PaymentMethod> accepted) {
        if (!set.isEmpty()) {
            return;
        }
        boolean wantsCard = accepted.contains(PaymentMethod.STRIPE);
        boolean wantsCash = accepted.contains(PaymentMethod.CASH);
        boolean wantsMobileMoney = accepted.contains(PaymentMethod.MOBILE_MONEY);
        int wantedRailsCount = (wantsCard ? 1 : 0) + (wantsCash ? 1 : 0) + (wantsMobileMoney ? 1 : 0);
        String reason = wantedRailsCount >= 2  ? "payment-method/none-available"
                      : wantsCard               ? "payment-method/card-capability-required"
                      : wantsMobileMoney        ? "payment-method/mobile-money-capability-required"
                      :                           "payment-method/cash-funds-required";
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, reason);
    }
}
