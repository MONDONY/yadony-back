package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.payments.cash.CommissionSource;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.cash.dto.AcceptBidResponse;
import com.yadony.api.payments.cash.dto.AcceptanceStatusDto;
import com.yadony.api.payments.cash.dto.ConfirmAcceptanceResponse;
import com.yadony.api.requests.CashGatePort;
import com.yadony.api.requests.RequestsConfig;
import com.yadony.api.requests.dto.NegotiationStartRequest;
import com.yadony.api.requests.dto.NegotiationThreadResponse;
import com.yadony.api.requests.entity.*;
import com.yadony.api.requests.event.NegotiationStartedEvent;
import com.yadony.api.requests.event.PackageRequestAcceptedEvent;
import com.yadony.api.requests.event.NegotiationAwaitingTripEvent;
import com.yadony.api.requests.repository.*;
import com.yadony.api.settings.UserBusinessPrefsEntity;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NegotiationServiceTest {

    @Mock private PackageRequestRepository requestRepo;
    @Mock private NegotiationThreadRepository threadRepo;
    @Mock private NegotiationMessageRepository messageRepo;
    @Mock private UserRepository userRepository;
    @Mock private com.yadony.api.matching.AnnouncementRepository announcementRepo;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private AuditService auditService;
    @Mock private RequestsConfig config;
    @Mock private com.yadony.api.requests.NegotiationProperties negotiationProperties;
    @Mock private CashGatePort cashGatePort;
    @Mock private com.yadony.api.requests.NegotiationEscrowPort escrowPort;
    @Mock private StorageService storageService;
    @Mock private PackageRequestPhotoService photoService;
    @Mock private com.yadony.api.common.CommissionRateResolver commissionRateResolver;
    @Mock private com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    @Mock private com.yadony.api.requests.NegotiationMobileMoneyPort mobileMoneyPort;
    @Mock private com.yadony.api.matching.TransportModeGuard transportModeGuard;

    private NegotiationService service;

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    private final UUID SENDER_ID = UUID.randomUUID();
    private final UUID TRAVELER_ID = UUID.randomUUID();
    private final UUID REQUEST_ID = UUID.randomUUID();
    private final UUID THREAD_GRID_ID = UUID.randomUUID();

    /** Grille figée sur les fils des tests espèces à grille. */
    private static final UUID CASH_GRID_ID = UUID.randomUUID();

    /**
     * Injecte un {@link com.yadony.api.common.commission.ThreadCommissionPricing} simulé qui sert
     * {@code commission} pour ce fil (le calcul lui-même est couvert par ThreadCommissionPricingTest).
     */
    private com.yadony.api.common.commission.ThreadCommissionPricing threadPricing(
            UUID gridId, String net, String currency, UUID threadId, String commission) {
        var pricing = mock(com.yadony.api.common.commission.ThreadCommissionPricing.class);
        BigDecimal n = new BigDecimal(net);
        BigDecimal c = new BigDecimal(commission);
        var result = new com.yadony.api.common.commission.CommissionResult(n, c, n.add(c), BigDecimal.ZERO, false, false);
        when(pricing.price(gridId, n, currency, TRAVELER_ID, SENDER_ID, threadId)).thenReturn(result);
        // Brut affiché du fil (code du fil compris), même devis dans ces tests.
        lenient().when(pricing.price(eq(gridId), eq(n), eq(currency), eq(TRAVELER_ID), eq(SENDER_ID), eq(threadId), any()))
            .thenReturn(result);
        lenient().when(pricing.displayPrice(eq(gridId), eq(n), eq(currency), eq(TRAVELER_ID), eq(SENDER_ID), eq(threadId), any()))
            .thenReturn(result);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "threadCommissionPricing", pricing);
        return pricing;
    }

    /** Fil à grille dont seul le brut affiché importe : commission nulle pour tout net. */
    private void anyThreadPricing() {
        var pricing = mock(com.yadony.api.common.commission.ThreadCommissionPricing.class);
        org.mockito.stubbing.Answer<Object> netOnly = inv -> {
            BigDecimal n = inv.getArgument(1);
            return new com.yadony.api.common.commission.CommissionResult(n, BigDecimal.ZERO, n, BigDecimal.ZERO, false, false);
        };
        lenient().when(pricing.price(any(), any(), any(), any(), any(), any(), any())).thenAnswer(netOnly);
        lenient().when(pricing.displayPrice(any(), any(), any(), any(), any(), any(), any())).thenAnswer(netOnly);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "threadCommissionPricing", pricing);
    }

    private PackageRequestEntity request;
    private UserEntity traveler;

    @BeforeEach
    void setup() {
        traveler = new UserEntity();
        traveler.setKycStatus(KycStatus.VERIFIED);
        traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
        // Set id via reflection (BaseEntity has no public setId)
        try {
            var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(traveler, TRAVELER_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        request = new PackageRequestEntity();
        request.setSenderId(SENDER_ID);
        request.setStatus(PackageRequestStatus.OPEN);
        try {
            var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(request, REQUEST_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        // Les chemins qui scellent un accord (finalize, règlement, renoncement)
        // résolvent la demande par projection puis la verrouillent, avant toute
        // lecture du fil : charger le fil d'abord le mettrait dans le contexte de
        // persistance et rendrait leurs gardes d'état aveugles au verrou.
        lenient().when(threadRepo.findPackageRequestIdById(any()))
            .thenReturn(Optional.of(REQUEST_ID));
        lenient().when(requestRepo.findByIdForUpdate(REQUEST_ID))
            .thenReturn(Optional.of(request));

        // Default commission rate used whenever toResponse() is called.
        // Lenient to avoid UnnecessaryStubbingException in error-path tests that never reach toResponse().
        lenient().when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
        // Fil sans grille : taux que résout le règlement espèces (12 % par défaut dans ces tests).
        lenient().when(commissionRateResolver.resolve(any(), any(), isNull(), isNull(), any()))
            .thenReturn(new BigDecimal("0.12"));
        // Délai par défaut (miroir de application.yml) — lenient car seuls les tests CASH
        // du chemin AWAITING_COMMISSION l'exercent réellement.
        lenient().when(negotiationProperties.commissionWindowMinutes()).thenReturn(120);
        // Pass-through for presigned avatar URLs
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));

        service = new NegotiationService(requestRepo, threadRepo, messageRepo, userRepository,
                announcementRepo, eventPublisher, auditService, config, negotiationProperties,
                cashGatePort, escrowPort, storageService, photoService,
                commissionRateResolver, exchangeRateService, mobileMoneyPort, TestMessages.resolver(),
                transportModeGuard);
    }

    private UserBusinessPrefsEntity prefsWithCurrency(UUID userId, String code) {
        UserBusinessPrefsEntity prefs = new UserBusinessPrefsEntity();
        prefs.setUserId(userId);
        prefs.setCurrencyCode(code);
        return prefs;
    }

    /** UUID d'annonce par défaut utilisé par {@link #validStartReq()} pour fournir
     *  le trajet désormais obligatoire dès start(). */
    private final UUID TRIP_ANNOUNCEMENT_ID = UUID.randomUUID();

    /** Configure {@code request} (corridor/poids/date/tolérance) et stub
     *  announcementRepo pour que {@link #TRIP_ANNOUNCEMENT_ID} pointe une
     *  annonce qui valide sans erreur via validateAndFetchExistingTrip. */
    private void stubMatchingTrip() {
        request.setWeightKg(new BigDecimal("10"));
        request.setDesiredDate(LocalDate.now().plusDays(5));
        request.setDateToleranceDays((short) 2);
        com.yadony.api.matching.AnnouncementEntity ann = matchingAnnouncementFor(request, TRAVELER_ID);
        try {
            var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(ann, TRIP_ANNOUNCEMENT_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        lenient().when(announcementRepo.findById(TRIP_ANNOUNCEMENT_ID)).thenReturn(Optional.of(ann));
    }

    /** Construit une annonce (non persistée) dont le corridor/poids/date matchent
     *  exactement {@code req}, pour {@code travelerId}, statut ACTIVE. */
    private com.yadony.api.matching.AnnouncementEntity matchingAnnouncementFor(
            PackageRequestEntity req, UUID travelerId) {
        com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
        ann.setTravelerId(travelerId);
        ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
        ann.setAvailableKg(req.getWeightKg() != null ? req.getWeightKg() : new BigDecimal("20"));
        ann.setDepartureCity(req.getDepartureCity());
        ann.setArrivalCity(req.getArrivalCity());
        ann.setDepartureDate(req.getDesiredDate());
        return ann;
    }

    @Nested
    @DisplayName("start() — happy path")
    class StartHappyPath {
        @Test
        @DisplayName("traveler ouvre thread → status OPEN, rounds=1, message PROPOSAL, event")
        void start_valid_createsThreadWithProposalMessage() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return t;
            });
            stubMatchingTrip();

            var req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"),
                TRIP_ANNOUNCEMENT_ID, "Pas de problème", false, null
            );
            var response = service.start(TRAVELER_ID, req);

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.OPEN);
            assertThat(response.roundsCount()).isEqualTo(1);
            assertThat(response.currentPriceEur()).isEqualByComparingTo("30");
            verify(messageRepo).save(argThat(m -> m.getKind() == NegotiationMessageKind.PROPOSAL));
            verify(eventPublisher).publishEvent(any(NegotiationStartedEvent.class));
        }

        @Test
        @DisplayName("demande avec promoCode → copié sur le thread créé (auto-application au paiement)")
        void start_requestHasPromoCode_copiedOntoThread() {
            request.setPromoCode("WELCOME6");

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return t;
            });
            stubMatchingTrip();

            var req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"),
                TRIP_ANNOUNCEMENT_ID, "Pas de problème", false, null
            );
            service.start(TRAVELER_ID, req);

            ArgumentCaptor<NegotiationThreadEntity> captor =
                ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(captor.getValue().getPromoCode()).isEqualTo("WELCOME6");
        }

        @Test
        @DisplayName("le fil hérite de la grille de sa demande, pas de la grille du jour")
        void threadStart_inheritsRequestGrid() {
            UUID gridId = UUID.randomUUID();
            request.setCommissionGridId(gridId);
            anyThreadPricing();

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return t;
            });
            stubMatchingTrip();

            service.start(TRAVELER_ID, new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"),
                TRIP_ANNOUNCEMENT_ID, "Pas de problème", false, null));

            ArgumentCaptor<NegotiationThreadEntity> captor =
                ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(captor.getValue().getCommissionGridId()).isEqualTo(gridId);
        }

        @Test
        @DisplayName("devise par défaut de la demande (EUR) → le thread copie EUR")
        void start_defaultRequestCurrencyCopiesEur() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            stubMatchingTrip();

            var response = service.start(TRAVELER_ID, validStartReq());

            ArgumentCaptor<NegotiationThreadEntity> captor =
                ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(response).isNotNull();
            assertThat(captor.getValue().getCurrency()).isEqualTo("EUR");
        }

        @Test
        @DisplayName("le thread copie la devise du TRAJET lié, qui est celle de la demande — le prix payé par "
            + "l'expéditeur reste toujours dans la devise de l'annonce (régression bug devise-par-annonce)")
        void start_copiesTripCurrencyNeverRequestCurrency() {
            // Demande et trajet lié partagent la même devise (un trajet d'une autre devise est
            // refusé, cf. start_crossCurrency_isRefused…) : le fil suit le trajet, ici en CAD,
            // lu sur l'annonce et non sur un défaut d'entité.
            request.setCurrency("CAD");

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            stubMatchingTrip();
            com.yadony.api.matching.AnnouncementEntity tripAnn =
                announcementRepo.findById(TRIP_ANNOUNCEMENT_ID).orElseThrow();
            tripAnn.setCurrency("CAD");

            service.start(TRAVELER_ID, validStartReq());

            ArgumentCaptor<NegotiationThreadEntity> captor =
                ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("CAD");
        }
    }

    @Nested
    @DisplayName("start() — validation errors")
    class StartValidationErrors {
        @Test
        @DisplayName("traveler bid sa propre request → 403")
        void start_ownRequest_throws403() {
            request.setSenderId(TRAVELER_ID);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("cannot-bid-own-request");
        }

        @Test
        @DisplayName("KYC non vérifié → 403")
        void start_kycNotVerified_throws403() {
            traveler.setKycStatus(KycStatus.PENDING);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("kyc/not-verified");
        }

        @Test
        @DisplayName("thread existant → 409 duplicate")
        void start_duplicate_throws409() {
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.of(new NegotiationThreadEntity()));

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("duplicate-thread");
        }

        @Test
        @DisplayName("request status EXPIRED → 410")
        void start_requestExpired_throws410() {
            request.setStatus(PackageRequestStatus.EXPIRED);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/expired");
        }

        @Test
        @DisplayName("rate limit dépassé → 429")
        void start_rateLimitExceeded_throws429() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(2L);

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("rate-limit");
        }

        @Test
        @DisplayName("max-open-threads atteint → 409")
        void start_atMaxOpenThreads_throws409() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(5L);

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("max-open-reached");
        }

        @Test
        @DisplayName("voyageur sans Stripe sur une demande card-only avec trajet fourni → 422 immédiat "
            + "(le trajet étant désormais obligatoire dès start(), le mode de paiement se calcule "
            + "tout de suite, il n'y a plus d'étape de trip-linking différée)")
        void start_blocksImmediately_whenNoPaymentMethodAvailableOnTripAttach() {
            // Request only accepts STRIPE
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            // Traveler is NOT onboarded on Stripe (default stripeAccountStatus = NOT_CREATED)
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(any(), any()))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(any(), any())).thenReturn(0L);
            when(threadRepo.countCreatedBy(any(), any())).thenReturn(0L);
            stubMatchingTrip();

            var req = new NegotiationStartRequest(REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"), TRIP_ANNOUNCEMENT_ID, "x", false, null);

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("payment-method/card-capability-required");
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("voyageur sans Stripe mais avec fonds cash suffisants sur une demande STRIPE+CASH "
            + "et trajet fourni → thread OPEN (le mode CASH reste disponible)")
        void start_allowsTravelerWithoutStripe_whenCashAvailableAndTripProvided() {
            // Request accepts both STRIPE and CASH
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            // Traveler is NOT onboarded on Stripe (default stripeAccountStatus = NOT_CREATED)
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            lenient().when(cashGatePort.hasSufficientFunds(eq(TRAVELER_ID), any(), any())).thenReturn(true);

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(any(), any()))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(any(), any())).thenReturn(0L);
            when(threadRepo.countCreatedBy(any(), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return t;
            });
            stubMatchingTrip();

            var req = new NegotiationStartRequest(REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"), TRIP_ANNOUNCEMENT_ID, "x", false, null);

            var response = service.start(TRAVELER_ID, req);

            assertThat(response).isNotNull();
            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.OPEN);
            verify(messageRepo).save(argThat(m -> m.getKind() == NegotiationMessageKind.PROPOSAL));
        }

        @Test
        @DisplayName("devise de la demande différente de celle du trajet lié → 422 announcement/currency-mismatch, "
            + "le prix proposé ne change jamais de devise sans conversion")
        void start_crossCurrency_isRefused_priceNeverChangesCurrencyWithoutConversion() {
            // Le prix proposé est validé dans la devise de la DEMANDE (bornes, égalité au budget
            // ferme) puis copié tel quel sur le fil : lier un trajet d'une autre devise faisait de
            // 50 000 XOF un séquestre Stripe de 50 000 USD. Un voyageur peut toujours répondre à
            // une demande d'une autre devise, mais par un trajet dédié, qui naît dans la devise
            // de la demande (buildDedicatedTripAnnouncement).
            request.setCurrency("USD");

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            stubMatchingTrip();
            com.yadony.api.matching.AnnouncementEntity tripAnn =
                announcementRepo.findById(TRIP_ANNOUNCEMENT_ID).orElseThrow();
            tripAnn.setCurrency("CAD");

            assertThatThrownBy(() -> service.start(TRAVELER_ID, validStartReq()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getReason())
                    .isEqualTo("announcement/currency-mismatch"));
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("demande en XOF acceptant la carte (donnée ancienne) → le fil ne propose que les espèces")
        void start_cfaRequest_neverOffersTheCard() {
            request.setCurrency("XOF");
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));

            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            stubMatchingTrip();
            announcementRepo.findById(TRIP_ANNOUNCEMENT_ID).orElseThrow().setCurrency("XOF");

            service.start(TRAVELER_ID, validStartReq());

            ArgumentCaptor<NegotiationThreadEntity> captor =
                ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("XOF");
            assertThat(captor.getValue().getAvailablePaymentMethods()).containsExactly(PaymentMethod.CASH);
        }

        @Test
        @DisplayName("ni travelerAnnouncementId ni createDedicatedTrip → 422 trip-required")
        void start_throws422_whenNoTripProvided() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("42.00"), LocalDate.now().plusDays(5),
                new BigDecimal("3.0"), null, null, false, null
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("trip-required");
        }

        @Test
        @DisplayName("travelerAnnouncementId ET createDedicatedTrip=true → 422 trip-not-eligible-both")
        void start_throws422_whenBothTripSourcesProvided() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("42.00"), LocalDate.now().plusDays(5),
                new BigDecimal("3.0"), UUID.randomUUID(), null, true, null
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("trip-not-eligible-both");
        }

        @Test
        @DisplayName("travelerAnnouncementId pointant un trajet valide → attaché au thread créé")
        void start_attachesExistingValidatedTrip() {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            stubMatchingTrip();

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("42.00"), LocalDate.now().plusDays(5),
                new BigDecimal("3.0"), TRIP_ANNOUNCEMENT_ID, null, false, null
            );

            NegotiationThreadResponse response = service.start(TRAVELER_ID, req);

            assertThat(response.travelerAnnouncementId()).isEqualTo(TRIP_ANNOUNCEMENT_ID);
            ArgumentCaptor<NegotiationThreadEntity> captor = ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(captor.capture());
            assertThat(captor.getValue().getTravelerAnnouncementId()).isEqualTo(TRIP_ANNOUNCEMENT_ID);
        }

        private com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest dedicatedTripPayload(LocalDate date) {
            return new com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest(
                date,
                java.time.LocalTime.of(8, 0),
                java.time.LocalTime.of(14, 30),
                new com.yadony.api.matching.dto.AddressDto("CDG T2E", 49.0097, 2.5479),
                new com.yadony.api.matching.dto.AddressDto("DSS Diass", 14.6708, -17.0734),
                "Bagage en soute",
                java.util.List.of("vetements", "documents"),
                java.util.List.of("liquides")
            );
        }

        private void stubDedicatedTripRequestFields() {
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));
            request.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
        }

        @Test
        @DisplayName("createDedicatedTrip=true → annonce dédiée créée et attachée au thread OPEN + audit DEDICATED_TRIP_CREATED_AT_OFFER")
        void start_createsDedicatedTripAndAttachesIt() {
            stubDedicatedTripRequestFields();
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            UUID newAnnId = UUID.randomUUID();
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, newAnnId);
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return t;
            });

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );

            when(announcementRepo.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            when(announcementRepo.findCountryCodeByCityName("Dakar")).thenReturn(Optional.of("SN"));

            NegotiationThreadResponse response = service.start(TRAVELER_ID, req);

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.OPEN);
            assertThat(response.travelerAnnouncementId()).isEqualTo(newAnnId);
            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            // FLUTTER-EH : la demande de colis ne porte pas de code pays, le trajet dédié
            // le tient du référentiel des villes au lieu de naître sans pays.
            assertThat(annCaptor.getValue().getDepartureCountryCode()).isEqualTo("FR");
            assertThat(annCaptor.getValue().getArrivalCountryCode()).isEqualTo("SN");
            ArgumentCaptor<NegotiationThreadEntity> threadCaptor = ArgumentCaptor.forClass(NegotiationThreadEntity.class);
            verify(threadRepo).save(threadCaptor.capture());
            assertThat(threadCaptor.getValue().getTravelerAnnouncementId()).isEqualTo(newAnnId);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(newAnnId), eq("DEDICATED_TRIP_CREATED_AT_OFFER"),
                eq(TRAVELER_ID), anyMap());
        }

        /** Payload avec mode facultatif et date d'arrivée choisie (11 paramètres, canonique). */
        private com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest dedicatedTripPayload(
                LocalDate date, LocalDate arrivalDate, com.yadony.api.matching.TransportMode offerMode) {
            return new com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest(
                date,
                java.time.LocalTime.of(8, 0),
                java.time.LocalTime.of(14, 30),
                new com.yadony.api.matching.dto.AddressDto("CDG T2E", 49.0097, 2.5479),
                new com.yadony.api.matching.dto.AddressDto("DSS Diass", 14.6708, -17.0734),
                "Bagage en soute",
                java.util.List.of("vetements", "documents"),
                java.util.List.of("liquides"),
                false, arrivalDate, offerMode
            );
        }

        /** Démarre une négociation avec trajet dédié et renvoie l'annonce enregistrée. */
        private com.yadony.api.matching.AnnouncementEntity startDedicatedTripAndCaptureAnnouncement(
                com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest payload) {
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return t;
            });
            when(announcementRepo.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            when(announcementRepo.findCountryCodeByCityName("Dakar")).thenReturn(Optional.of("SN"));

            service.start(TRAVELER_ID, new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, payload));

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            return annCaptor.getValue();
        }

        @Test
        @DisplayName("demande « peu importe » : le trajet dédié prend le mode de l'offre, contrôlé par la garde et par la durée d'arrivée de ce mode")
        void dedicatedTrip_usesOfferMode_whenRequestIsAny() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(null);
            LocalDate departure = request.getDesiredDate();

            // Arrivée 10 jours après : refusée pour l'avion (3 jours), acceptée pour la voiture (14).
            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(
                departure, departure.plusDays(10), com.yadony.api.matching.TransportMode.CAR));

            assertThat(ann.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.CAR);
            verify(transportModeGuard).assertTripModeAllowed(com.yadony.api.matching.TransportMode.CAR, null);
        }

        @Test
        @DisplayName("demande « peu importe » et offre sans mode : le trajet dédié est un vol (PLANE), jamais null")
        void dedicatedTrip_defaultsToPlane_whenRequestAnyAndOfferWithoutMode() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(null);

            var ann = startDedicatedTripAndCaptureAnnouncement(
                dedicatedTripPayload(request.getDesiredDate()));

            assertThat(ann.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.PLANE);
            verify(transportModeGuard).assertTripModeAllowed(com.yadony.api.matching.TransportMode.PLANE, null);
        }

        @Test
        @DisplayName("la demande fixe un mode : il l'emporte, le mode de l'offre est ignoré")
        void dedicatedTrip_keepsRequestMode_whenRequestHasOne() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(com.yadony.api.matching.TransportMode.TRAIN);
            LocalDate departure = request.getDesiredDate();

            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(
                departure, departure, com.yadony.api.matching.TransportMode.BOAT));

            assertThat(ann.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.TRAIN);
            verify(transportModeGuard).assertTripModeAllowed(com.yadony.api.matching.TransportMode.TRAIN, null);
            verify(transportModeGuard, never()).assertTripModeAllowed(
                eq(com.yadony.api.matching.TransportMode.BOAT), any());
        }

        @Test
        @DisplayName("demande route 1 200 kg taille L : le trajet dédié reprend le poids (total 1 200) et la taille (max L)")
        void dedicatedRoadTrip_takesRequestSizeAndWeight() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(com.yadony.api.matching.TransportMode.CAR);
            request.setWeightKg(new BigDecimal("1200"));
            request.setItemSize(com.yadony.api.matching.ItemSize.L);

            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(request.getDesiredDate()));

            assertThat(ann.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.CAR);
            assertThat(ann.getTotalKg()).isEqualByComparingTo("1200");
            assertThat(ann.getReservedKg()).isEqualByComparingTo("1200");
            assertThat(ann.getMaxItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.L);
        }

        @Test
        @DisplayName("demande route sans taille : le trajet dédié n'a pas de taille max")
        void dedicatedRoadTrip_requestWithoutSize_tripWithoutSize() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(com.yadony.api.matching.TransportMode.BUS);
            request.setItemSize(null);

            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(request.getDesiredDate()));

            assertThat(ann.getMaxItemSize()).isNull();
        }

        @Test
        @DisplayName("demande « peu importe » avec taille, offre en voiture : le trajet dédié reçoit la taille")
        void dedicatedTrip_anyModeRequest_offerCar_takesSize() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(null);
            request.setItemSize(com.yadony.api.matching.ItemSize.XL);
            LocalDate departure = request.getDesiredDate();

            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(
                departure, departure, com.yadony.api.matching.TransportMode.CAR));

            assertThat(ann.getMaxItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.XL);
        }

        @Test
        @DisplayName("trajet dédié avion : jamais de taille max, même si la demande en porte une")
        void dedicatedPlaneTrip_neverKeepsMaxItemSize() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            request.setItemSize(com.yadony.api.matching.ItemSize.L);

            var ann = startDedicatedTripAndCaptureAnnouncement(dedicatedTripPayload(request.getDesiredDate()));

            assertThat(ann.getMaxItemSize()).isNull();
        }

        @Test
        @DisplayName("la garde refuse le mode (bateau éteint) → 422 transport-mode-disabled, aucun trajet enregistré")
        void dedicatedTrip_boatRefusedByGuard_savesNothing() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(null);
            LocalDate departure = request.getDesiredDate();
            lenient().when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            lenient().when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            lenient().when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            lenient().when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            lenient().when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            lenient().when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            lenient().when(announcementRepo.findCountryCodeByCityName(anyString())).thenReturn(Optional.empty());
            doThrow(new YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "transport-mode-disabled",
                "Mode de transport indisponible", "Le transport par bateau n'est pas encore ouvert."))
                .when(transportModeGuard).assertTripModeAllowed(
                    eq(com.yadony.api.matching.TransportMode.BOAT), any());
            var payload = dedicatedTripPayload(
                departure, departure, com.yadony.api.matching.TransportMode.BOAT);

            assertThatThrownBy(() -> service.start(TRAVELER_ID, new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, payload)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled");
                });

            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("trajet dédié bateau d'un voyageur non vérifié → 403 boat-carrier-not-verified, rien d'écrit")
        void start_dedicatedBoatTrip_unverifiedCarrier_403() {
            stubDedicatedTripRequestFields();
            request.setTransportMode(null);
            LocalDate departure = request.getDesiredDate();
            lenient().when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            lenient().when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            lenient().when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            lenient().when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            lenient().when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            lenient().when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            lenient().when(announcementRepo.findCountryCodeByCityName(anyString())).thenReturn(Optional.empty());
            doThrow(new YadonyBusinessException(HttpStatus.FORBIDDEN, "boat-carrier-not-verified",
                "Transport par bateau réservé", "Réservé aux transporteurs vérifiés."))
                .when(transportModeGuard).assertBoatCarrierAllowed(
                    eq(com.yadony.api.matching.TransportMode.BOAT), eq(null), eq(traveler));
            var payload = dedicatedTripPayload(
                departure, departure, com.yadony.api.matching.TransportMode.BOAT);

            assertThatThrownBy(() -> service.start(TRAVELER_ID, new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, payload)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(ex.getErrorCode()).isEqualTo("boat-carrier-not-verified");
                });

            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("trajet dédié d'un voyageur GP Pro → annonce créée avec travelerIsGpPro=true")
        void start_dedicatedTrip_copiesGpProOntoAnnouncement() {
            stubDedicatedTripRequestFields();
            traveler.setGpPro(true);
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            UUID newAnnId = UUID.randomUUID();
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, newAnnId);
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(threadRepo.save(any())).thenAnswer(inv -> {
                NegotiationThreadEntity t = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(t, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return t;
            });

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );

            when(announcementRepo.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            when(announcementRepo.findCountryCodeByCityName("Dakar")).thenReturn(Optional.of("SN"));

            NegotiationThreadResponse response = service.start(TRAVELER_ID, req);

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.OPEN);
            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            assertThat(annCaptor.getValue().isTravelerIsGpPro()).isTrue();
        }


        @Test
        @DisplayName("trajet dédié depuis Abidjan → fuseau Africa/Abidjan et departureAt posé (il restait nul)")
        void start_dedicatedTrip_usesDepartureCityTimezone() {
            stubDedicatedTripRequestFields();
            request.setDepartureCity("Abidjan");
            request.setArrivalCity("Paris");
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(a, UUID.randomUUID());
                return a;
            });
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(announcementRepo.findCountryCodeByCityName("Abidjan")).thenReturn(Optional.of("CI"));
            when(announcementRepo.findTimezoneByCityName("Abidjan", "CI"))
                .thenReturn(Optional.of("Africa/Abidjan"));

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );
            service.start(TRAVELER_ID, req);

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            com.yadony.api.matching.AnnouncementEntity ann = annCaptor.getValue();
            assertThat(ann.getTimezone()).isEqualTo("Africa/Abidjan");
            // 08:00 à Abidjan (UTC+0), et non 08:00 à Paris (06:00 ou 07:00 UTC).
            assertThat(ann.getDepartureAt().toInstant()).isEqualTo(
                request.getDesiredDate().atTime(8, 0).toInstant(java.time.ZoneOffset.UTC));
        }

        private void publishingDecision(com.yadony.api.travelerstatus.PublishingEligibilityReason reason) {
            service.setPublishingLimitGate(
                com.yadony.api.travelerstatus.PublishingLimitGateStubs.gateReturning(reason));
        }

        private void stubStartUntilDedicatedTrip() {
            stubDedicatedTripRequestFields();
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);
        }

        @Test
        @DisplayName("limite atteinte, statut non déclaré : trajet dédié créé à l'offre refusé (403 traveler-status-required)")
        void start_dedicatedTrip_statusRequired_isRefused() {
            stubStartUntilDedicatedTrip();
            publishingDecision(com.yadony.api.travelerstatus.PublishingEligibilityReason.STATUS_REQUIRED);
            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("traveler-status-required");
                });
            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any(NegotiationThreadEntity.class));
        }

        @Test
        @DisplayName("limite atteinte par un particulier : trajet dédié créé à l'offre refusé (403 monthly-limit-reached)")
        void start_dedicatedTrip_limitReached_isRefused() {
            stubStartUntilDedicatedTrip();
            publishingDecision(com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED);
            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("monthly-limit-reached");
                });
            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any(NegotiationThreadEntity.class));
        }

        @Test
        @DisplayName("limite atteinte, demande GP Pro en attente : trajet dédié créé à l'offre refusé (403 gp-pro-pending)")
        void start_dedicatedTrip_gpProPending_isRefused() {
            stubStartUntilDedicatedTrip();
            publishingDecision(com.yadony.api.travelerstatus.PublishingEligibilityReason.GP_PRO_PENDING);
            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(request.getDesiredDate())
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                    e -> assertThat(e.getErrorCode()).isEqualTo("gp-pro-pending"));
            verify(announcementRepo, never()).save(any());
        }

        @Test
        @DisplayName("éligible : le garde laisse passer (la suite du contrôle s'exécute)")
        void start_dedicatedTrip_eligible_passesTheGate() {
            stubStartUntilDedicatedTrip();
            publishingDecision(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, null
            );

            // Le garde est franchi : l'échec vient du contrôle suivant (payload du trajet absent).
            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("dedicated-trip-invalid");
        }

        @Test
        @DisplayName("createDedicatedTrip=true sans dedicatedTrip → 422 dedicated-trip-invalid")
        void start_throws422_whenDedicatedTripPayloadMissing() {
            stubDedicatedTripRequestFields();
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);

            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), request.getDesiredDate(),
                new BigDecimal("5"), null, null, true, null
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("dedicated-trip-invalid");
            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any(NegotiationThreadEntity.class));
        }

        @Test
        @DisplayName("createDedicatedTrip=true, date hors fenêtre de tolérance → 422 announcement/date-mismatch")
        void start_throws422_whenDedicatedDateOutsideToleranceWindow() {
            stubDedicatedTripRequestFields();
            when(config.maxOpenThreadsPerTraveler()).thenReturn(5);
            when(config.threadsPerMinuteRateLimit()).thenReturn(1);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findActiveByPackageRequestIdAndTravelerId(REQUEST_ID, TRAVELER_ID))
                .thenReturn(Optional.empty());
            when(threadRepo.countByTravelerIdAndStatus(eq(TRAVELER_ID), eq(NegotiationThreadStatus.OPEN)))
                .thenReturn(0L);
            when(threadRepo.countCreatedBy(eq(TRAVELER_ID), any())).thenReturn(0L);

            LocalDate outOfWindow = request.getDesiredDate().plusDays(30);
            NegotiationStartRequest req = new NegotiationStartRequest(
                REQUEST_ID, new BigDecimal("80"), outOfWindow,
                new BigDecimal("5"), null, null, true, dedicatedTripPayload(outOfWindow)
            );

            assertThatThrownBy(() -> service.start(TRAVELER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("announcement/date-mismatch");
            verify(announcementRepo, never()).save(any());
            verify(threadRepo, never()).save(any(NegotiationThreadEntity.class));
        }
    }

    private NegotiationStartRequest validStartReq() {
        return new NegotiationStartRequest(
            REQUEST_ID, new BigDecimal("30"),
            LocalDate.now().plusDays(5), new BigDecimal("10"),
            TRIP_ANNOUNCEMENT_ID, null, false, null
        );
    }

    @Nested
    @DisplayName("counter() — alternance + rounds")
    class CounterTests {
        private NegotiationThreadEntity thread;
        private final UUID THREAD_ID = UUID.randomUUID();

        @org.junit.jupiter.api.BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("sender counter après PROPOSAL traveler → OK, rounds++, message COUNTER")
        void counter_validAlternance_savesAndIncrementsRounds() {
            // Lu parce que la contre-offre porte un texte (sanction de messagerie).
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.empty());
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));

            // Last message was PROPOSAL by traveler
            var lastMsg = NegotiationMessageEntity.create(THREAD_ID, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("25"), "Mon contre");
            var response = service.counter(SENDER_ID, THREAD_ID, req);

            assertThat(response.roundsCount()).isEqualTo(2);
            assertThat(response.currentPriceEur()).isEqualByComparingTo("25");
            verify(messageRepo).save(argThat(m -> m.getKind() == NegotiationMessageKind.COUNTER
                && m.getFromUserId().equals(SENDER_ID)));
            verify(eventPublisher).publishEvent(any(com.yadony.api.requests.event.NegotiationCounterPostedEvent.class));
        }

        @Test
        @DisplayName("counter_anyRequest_exposesOfferMode : demande « peu importe », la contre-offre garde le mode et le résumé du trajet lié")
        void counter_anyRequest_exposesOfferMode() {
            // Lu parce que la contre-offre porte un texte (sanction de messagerie).
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.empty());
            UUID tripId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(tripId);
            request.setTransportMode(null);
            com.yadony.api.matching.AnnouncementEntity trip = new com.yadony.api.matching.AnnouncementEntity();
            trip.setDepartureCity("Marseille");
            trip.setArrivalCity("Dakar");
            trip.setAvailableKg(new BigDecimal("5"));
            trip.setTransportMode(com.yadony.api.matching.TransportMode.BOAT);
            when(announcementRepo.findById(tripId)).thenReturn(java.util.Optional.of(trip));
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            var lastMsg = NegotiationMessageEntity.create(THREAD_ID, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            var response = service.counter(SENDER_ID, THREAD_ID,
                new com.yadony.api.requests.dto.NegotiationCounterRequest(new BigDecimal("25"), "Mon contre"));

            assertThat(response.transportMode()).isEqualTo("BOAT");
            assertThat(response.linkedTrip()).isNotNull();
            assertThat(response.linkedTrip().arrivalCity()).isEqualTo("Dakar");
        }

        @Test
        @DisplayName("35 000 F CFA sur un fil XOF → accepté, aucun plafond métier")
        void counter_largeXofAmount_hasNoBusinessCeiling() {
            // Recette TestFlight du 2026-09-19 : le plafond de 500 € mis à l'échelle
            // par devise a été retiré, seul le garde-fou technique du DTO et du CHECK
            // SQL (1 000 000) subsiste.
            thread.setCurrency("XOF");
            thread.setCurrentPriceEur(new BigDecimal("18708"));
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            var lastMsg = NegotiationMessageEntity.create(THREAD_ID, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("18708"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("35000"), null);
            var response = service.counter(SENDER_ID, THREAD_ID, req);

            assertThat(response.currentPriceEur()).isEqualByComparingTo("35000");
        }

        @Test
        @DisplayName("800 € sur un fil EUR → accepté, aucun plafond métier")
        void counter_aboveFormerEuroCeiling_isAccepted() {
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            var lastMsg = NegotiationMessageEntity.create(THREAD_ID, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("800"), null);
            var response = service.counter(SENDER_ID, THREAD_ID, req);

            assertThat(response.currentPriceEur()).isEqualByComparingTo("800");
        }

        @Test
        @DisplayName("sous le plus petit montant de la devise → 422 price-out-of-bounds")
        void counter_belowSmallestUnit_throws422() {
            thread.setCurrency("XOF");
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("0.5"), null);

            assertThatThrownBy(() -> service.counter(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getReason())
                    .isEqualTo("negotiation/price-out-of-bounds"));
        }

        @Test
        @DisplayName("même partie 2 fois d'affilée → 409 not-your-turn")
        void counter_sameSideTwice_throws409() {
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            var lastMsg = NegotiationMessageEntity.create(THREAD_ID, SENDER_ID,
                NegotiationMessageKind.COUNTER, new BigDecimal("28"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("27"), null);

            assertThatThrownBy(() -> service.counter(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-your-turn");
        }

        @Test
        @DisplayName("rounds_count >= max → 409 max-rounds-reached")
        void counter_atMaxRounds_throws409() {
            when(config.maxNegotiationRounds()).thenReturn(5);
            thread.setRoundsCount((short) 5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("25"), null);

            assertThatThrownBy(() -> service.counter(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("max-rounds-reached");
        }

        @Test
        @DisplayName("thread status REJECTED → 410 expired")
        void counter_threadNotOpen_throws410() {
            thread.setStatus(NegotiationThreadStatus.REJECTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));

            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("25"), null);

            assertThatThrownBy(() -> service.counter(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/expired");
        }

        @Test
        @DisplayName("non-participant → 403")
        void counter_outsider_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            UUID OUTSIDER = UUID.randomUUID();
            var req = new com.yadony.api.requests.dto.NegotiationCounterRequest(
                new BigDecimal("25"), null);

            assertThatThrownBy(() -> service.counter(OUTSIDER, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }
    }

    @Nested
    @DisplayName("reject() — manual rejection")
    class RejectTests {
        private NegotiationThreadEntity thread;
        private final UUID THREAD_ID = UUID.randomUUID();

        @org.junit.jupiter.api.BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("traveler reject → thread REJECTED, message REJECT")
        void reject_byTraveler_marksRejected() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            var req = new com.yadony.api.requests.dto.NegotiationRejectRequest("Trop cher pour moi");
            service.reject(TRAVELER_ID, THREAD_ID, req);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.REJECTED);
            verify(messageRepo).save(argThat(m -> m.getKind() == NegotiationMessageKind.REJECT
                && "Trop cher pour moi".equals(m.getBody())));
            verify(threadRepo).save(thread);
        }

        @Test
        @DisplayName("dernière négociation rejetée → demande de nouveau OPEN")
        void reject_lastActiveThread_reopensRequest() {
            request.setStatus(PackageRequestStatus.NEGOTIATING);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));

            service.reject(TRAVELER_ID, THREAD_ID,
                new com.yadony.api.requests.dto.NegotiationRejectRequest("Terminé"));

            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verify(requestRepo).save(request);
        }

        @Test
        @DisplayName("non-participant → 403")
        void reject_outsider_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            UUID OUTSIDER = UUID.randomUUID();
            var req = new com.yadony.api.requests.dto.NegotiationRejectRequest("nope");

            assertThatThrownBy(() -> service.reject(OUTSIDER, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }

        @Test
        @DisplayName("thread status REJECTED → 409 already-finalized")
        void reject_alreadyRejected_throws409() {
            thread.setStatus(NegotiationThreadStatus.REJECTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));

            var req = new com.yadony.api.requests.dto.NegotiationRejectRequest("dup");
            assertThatThrownBy(() -> service.reject(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("already-finalized");
        }

        @Test
        @DisplayName("thread OPEN avec trajet dédié déjà attaché (offre atomique) → rejeté par le sender → trajet soft-deleted")
        void reject_withDedicatedTripAttachedFromStart_softDeletesIt() {
            UUID announcementId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(announcementId);
            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(dedicatedAnn, announcementId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(dedicatedAnn));

            service.reject(SENDER_ID, THREAD_ID,
                new com.yadony.api.requests.dto.NegotiationRejectRequest("Pas intéressé"));

            assertThat(dedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(dedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(announcementId),
                eq("DEDICATED_TRIP_ORPHANED_ON_REJECT"), eq(SENDER_ID), anyMap());
        }
    }

    @Nested
    @DisplayName("cancelNegotiation() — end negotiation before payment")
    class CancelNegotiationTests {
        private NegotiationThreadEntity thread;
        private final UUID THREAD_ID = UUID.randomUUID();

        @org.junit.jupiter.api.BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("non-participant → 403 negotiation/not-thread-participant")
        void cancel_nonParticipant_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            UUID outsider = UUID.randomUUID();
            assertThatThrownBy(() -> service.cancelNegotiation(outsider, THREAD_ID, "nope"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }

        /**
         * declineCommission est la sortie du voyageur ; sans ce statut ici,
         * l'expéditeur n'avait aucun moyen de fermer un fil dont le voyageur s'est
         * simplement tu, sinon attendre toute la fenêtre de commission. Le drapeau
         * de remboursement est ce qui rend l'ouverture sûre : une commission déjà
         * débitée doit repartir, sinon on facture un accord qui n'aura pas lieu.
         */
        @Test
        @DisplayName("status AWAITING_COMMISSION → annulable, et le remboursement est demandé")
        void cancel_statusAwaitingCommission_cancellableAndRefunds() {
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, "le voyageur ne règle pas");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCancelledEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().refundCommission()).isTrue();
            assertThat(captor.getValue().releaseEscrow()).isFalse();
        }

        /**
         * Le remboursement ne doit partir QUE depuis AWAITING_COMMISSION : le
         * déclencher sur une annulation ordinaire ferait relire Stripe pour rien
         * à chaque fin de négociation.
         */
        @Test
        @DisplayName("status OPEN → aucun remboursement demandé")
        void cancel_statusOpen_doesNotAskForRefund() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, null);

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCancelledEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().refundCommission()).isFalse();
        }

        @Test
        @DisplayName("status ACCEPTED → 409 negotiation/not-cancellable")
        void cancel_statusAccepted_throws409NotCancellable() {
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.cancelNegotiation(SENDER_ID, THREAD_ID, "nope"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-cancellable");
        }

        @Test
        @DisplayName("status OPEN, caller = sender → CANCELLED, event vers traveler, audit, escrowPort jamais appelé")
        void cancel_open_setsCancelled_publishesEventToOtherParty_audits() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, "Je change d'avis");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            verify(threadRepo).save(thread);
            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCancelledEvent> eventCaptor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            var publishedEvent = eventCaptor.getValue();
            assertThat(publishedEvent.threadId()).isEqualTo(THREAD_ID);
            assertThat(publishedEvent.packageRequestId()).isEqualTo(REQUEST_ID);
            assertThat(publishedEvent.byUserId()).isEqualTo(SENDER_ID);
            assertThat(publishedEvent.toUserId()).isEqualTo(TRAVELER_ID);
            assertThat(publishedEvent.releaseEscrow()).isFalse();
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("CANCELLED"), eq(SENDER_ID), any());
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
        }

        @Test
        @DisplayName("une autre négociation active demeure → demande reste NEGOTIATING")
        void cancel_withAnotherActiveThread_keepsRequestNegotiating() {
            request.setStatus(PackageRequestStatus.NEGOTIATING);
            NegotiationThreadEntity other = new NegotiationThreadEntity();
            other.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, other));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, null);

            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.NEGOTIATING);
            verify(requestRepo, never()).save(request);
        }

        @Test
        @DisplayName("status AWAITING_PAYMENT, caller = sender → escrow NON libéré inline (releaseEscrow=true) + trajet dédié soft-deleted + CANCELLED")
        void cancel_awaitingPayment_defersEscrow_softDeletesDedicatedTrip_setsCancelled() {
            UUID announcementId = UUID.randomUUID();
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setTravelerAnnouncementId(announcementId);

            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(dedicatedAnn, announcementId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(dedicatedAnn));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            // Le hold Stripe n'est PLUS annulé inline : cela se fait dans un listener
            // paiements AFTER_COMMIT (règle #18). Le service ne touche jamais escrowPort ici.
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
            assertThat(dedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(dedicatedAnn);
            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCancelledEvent> eventCaptor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getValue().toUserId()).isEqualTo(TRAVELER_ID);
            assertThat(eventCaptor.getValue().byUserId()).isEqualTo(SENDER_ID);
            // L'event porte le drapeau qui déclenchera la libération de l'escrow après commit.
            assertThat(eventCaptor.getValue().releaseEscrow()).isTrue();
        }

        /**
         * FLUTTER-F9 : l'expéditeur a accepté l'offre et paie. Le voyageur qui retirait son
         * offre 18 s plus tard faisait échouer le paiement sur une 409 générique.
         */
        @ParameterizedTest
        @EnumSource(value = NegotiationThreadStatus.class, names = {"AWAITING_PAYMENT", "AWAITING_DEPOSIT"})
        @DisplayName("FLUTTER-F9 — voyageur pendant l'attente de paiement → 409 offer-accepted-awaiting-payment, rien ne bouge")
        void cancel_travelerWhileAwaitingSenderPayment_throws409(NegotiationThreadStatus status) {
            thread.setStatus(status);
            thread.setTravelerAnnouncementId(UUID.randomUUID());
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.cancelNegotiation(TRAVELER_ID, THREAD_ID, "je retire"))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .satisfies(e -> {
                    var ex = (com.yadony.api.common.YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                    assertThat(ex.getErrorCode()).isEqualTo("offer-accepted-awaiting-payment");
                    assertThat(ex.getProperties()).containsEntry("negotiationStatus", status.name());
                });

            assertThat(thread.getStatus()).isEqualTo(status);
            verify(threadRepo, never()).save(any());
            verify(announcementRepo, never()).findById(any());
            verify(eventPublisher, never()).publishEvent(any());
            verify(auditService, never()).log(any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("status AWAITING_TRIP, caller = traveler → CANCELLED, event vers sender")
        void cancel_awaitingTrip_setsCancelled() {
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            service.cancelNegotiation(TRAVELER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCancelledEvent> eventCaptor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getValue().toUserId()).isEqualTo(SENDER_ID);
            assertThat(eventCaptor.getValue().byUserId()).isEqualTo(TRAVELER_ID);
            assertThat(eventCaptor.getValue().releaseEscrow()).isFalse();
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
        }

        @Test
        @DisplayName("status OPEN avec trajet dédié attaché dès l'offre → soft-deleted à l'annulation (pas seulement AWAITING_PAYMENT)")
        void cancel_open_withDedicatedTripAttachedFromStart_softDeletesIt() {
            UUID announcementId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(announcementId);
            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(dedicatedAnn, announcementId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(dedicatedAnn));

            service.cancelNegotiation(SENDER_ID, THREAD_ID, null);

            assertThat(dedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(dedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(announcementId),
                eq("DEDICATED_TRIP_ORPHANED_ON_CANCEL"), eq(SENDER_ID), anyMap());
        }
    }

    @Nested
    @DisplayName("accept() — atomic acceptance")
    class AcceptTests {
        private NegotiationThreadEntity thread;
        private final UUID THREAD_ID = UUID.randomUUID();

        @org.junit.jupiter.api.BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new java.math.BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("sender accept → thread AWAITING_TRIP, request still NEGOTIATING, competing threads untouched, event")
        void accept_byOwner_movesToAwaitingTrip() {
            UUID OTHER_THREAD_ID = UUID.randomUUID();
            var otherThread = new NegotiationThreadEntity();
            otherThread.setPackageRequestId(REQUEST_ID);
            otherThread.setTravelerId(UUID.randomUUID());
            otherThread.setStatus(NegotiationThreadStatus.OPEN);
            otherThread.setCurrentPriceEur(new java.math.BigDecimal("32"));
            otherThread.setRoundsCount((short) 1);
            otherThread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(otherThread, OTHER_THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }

            // Last message from the traveler — sender can now accept it (bilateral contract)
            var travelerProposal = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(travelerProposal));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);

            var req = new com.yadony.api.requests.dto.NegotiationAcceptRequest("Deal!");
            var response = service.accept(SENDER_ID, THREAD_ID, req);

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
            assertThat(response.paymentIntentClientSecret()).isNull();
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
            // Request unchanged at accept time — only finalizes to ACCEPTED after payment
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            // Competing threads untouched at accept time — auto-reject only at finalize
            assertThat(otherThread.getStatus()).isEqualTo(NegotiationThreadStatus.OPEN);
            verify(eventPublisher).publishEvent(any(com.yadony.api.requests.event.NegotiationAwaitingTripEvent.class));
            verify(messageRepo, atLeastOnce()).save(argThat(m -> m.getKind() == NegotiationMessageKind.ACCEPT));
            // Mapper: thread sans bid matérialisé → DTO.materializedBidId == null
            assertThat(response.materializedBidId()).isNull();
        }

        @Test
        @DisplayName("toResponse propage materializedBidId du thread vers le DTO")
        void accept_mapsMaterializedBidId() {
            UUID materializedBidId = UUID.randomUUID();
            thread.setMaterializedBidId(materializedBidId);

            var travelerProposal = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(travelerProposal));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);

            var req = new com.yadony.api.requests.dto.NegotiationAcceptRequest("Deal!");
            var response = service.accept(SENDER_ID, THREAD_ID, req);

            assertThat(response.materializedBidId()).isEqualTo(materializedBidId);
        }

        @Test
        @DisplayName("non-sender → 403")
        void accept_nonSender_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            UUID OUTSIDER = UUID.randomUUID();
            var req = new com.yadony.api.requests.dto.NegotiationAcceptRequest(null);

            assertThatThrownBy(() -> service.accept(OUTSIDER, THREAD_ID, req))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }

        @Test
        @DisplayName("voyageur accepte sans messages → 409 inconsistent-thread (contrat bilatéral)")
        void traveler_accepts_noMessages_throwsInconsistent() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of());

            var req = new com.yadony.api.requests.dto.NegotiationAcceptRequest(null);

            assertThatThrownBy(() -> service.accept(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("inconsistent-thread");
        }

        @Test
        @DisplayName("thread déjà ACCEPTED → 409 already-finalized")
        void accept_alreadyAccepted_throws409() {
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            var req = new com.yadony.api.requests.dto.NegotiationAcceptRequest(null);

            assertThatThrownBy(() -> service.accept(SENDER_ID, THREAD_ID, req))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("already-finalized");
        }

        @Test
        @DisplayName("expéditeur accepte le dernier message du voyageur → AWAITING_TRIP")
        void sender_accepts_travelerMessage_setsAwaitingTrip() {
            NegotiationMessageEntity lastMsg = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(config.maxNegotiationRounds()).thenReturn(5);

            var result = service.accept(SENDER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
            assertThat(result.status()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
        }

        @Test
        @DisplayName("voyageur accepte le dernier message du sender sans trajet lié → AWAITING_TRIP")
        void traveler_accepts_senderMessage_noTrip_setsAwaitingTrip() {
            thread.setTravelerAnnouncementId(null);
            NegotiationMessageEntity lastMsg = NegotiationMessageEntity.create(
                THREAD_ID, SENDER_ID, NegotiationMessageKind.COUNTER,
                new java.math.BigDecimal("28"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(config.maxNegotiationRounds()).thenReturn(5);

            service.accept(TRAVELER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
        }

        @Test
        @DisplayName("voyageur accepte avec trajet déjà lié → AWAITING_PAYMENT direct")
        void traveler_accepts_withLinkedTrip_setsAwaitingPayment() {
            thread.setTravelerAnnouncementId(UUID.randomUUID());
            NegotiationMessageEntity lastMsg = NegotiationMessageEntity.create(
                THREAD_ID, SENDER_ID, NegotiationMessageKind.COUNTER,
                new java.math.BigDecimal("28"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(config.maxNegotiationRounds()).thenReturn(5);

            service.accept(TRAVELER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
        }

        @Test
        @DisplayName("expéditeur accepte avec trajet déjà lié → AWAITING_PAYMENT direct (plus de branchement sur l'accepteur)")
        void sender_accepts_withLinkedTrip_setsAwaitingPayment() {
            // Le trajet est garanti présent depuis start() (Task 4) : que ce soit le
            // voyageur OU l'expéditeur qui accepte, un thread avec travelerAnnouncementId
            // déjà lié doit toujours sauter directement à AWAITING_PAYMENT.
            thread.setTravelerAnnouncementId(UUID.randomUUID());
            NegotiationMessageEntity lastMsg = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));
            when(messageRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(threadRepo.save(any())).thenReturn(thread);
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));

            var response = service.accept(SENDER_ID, THREAD_ID, null);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
        }

        @Test
        @DisplayName("accepter son propre message → 409 not-your-turn")
        void accept_ownMessage_throwsNotYourTurn() {
            NegotiationMessageEntity lastMsg = NegotiationMessageEntity.create(
                THREAD_ID, SENDER_ID, NegotiationMessageKind.COUNTER,
                new java.math.BigDecimal("28"), null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(lastMsg));

            assertThatThrownBy(() -> service.accept(SENDER_ID, THREAD_ID, null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-your-turn");
        }

        @Test
        @DisplayName("accord sur un trajet terminé → 422 announcement/not-active, fil laissé OPEN")
        void accept_onCompletedTrip_throws422AndKeepsThreadOpen() {
            var ann = new com.yadony.api.matching.AnnouncementEntity();
            UUID annId = UUID.randomUUID();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.COMPLETED);
            thread.setTravelerAnnouncementId(annId);
            var travelerProposal = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(travelerProposal));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));

            assertThatThrownBy(() -> service.accept(SENDER_ID, THREAD_ID, null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("announcement/not-active");
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.OPEN);
            verify(messageRepo, never()).save(any());
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("accord après la date limite de remise → 409 handover-deadline-passed, fil laissé OPEN")
        void accept_afterHandoverDeadline_throws409() {
            var ann = new com.yadony.api.matching.AnnouncementEntity();
            UUID annId = UUID.randomUUID();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setTimezone("UTC");
            ann.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(30));
            thread.setTravelerAnnouncementId(annId);
            var travelerProposal = NegotiationMessageEntity.create(
                THREAD_ID, TRAVELER_ID, NegotiationMessageKind.PROPOSAL,
                new java.math.BigDecimal("30"), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID))
                .thenReturn(java.util.List.of(travelerProposal));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));

            assertThatThrownBy(() -> service.accept(SENDER_ID, THREAD_ID, null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("handover-deadline-passed");
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.OPEN);
            verify(messageRepo, never()).save(any());
        }

        @Test
        @DisplayName("tiers non participant → 403 not-thread-participant")
        void accept_thirdParty_throwsForbidden() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            UUID stranger = UUID.randomUUID();
            assertThatThrownBy(() -> service.accept(stranger, THREAD_ID, null))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }
    }

    @Nested
    @DisplayName("getById() / listMine()")
    class GetByIdAndListTests {
        @Test
        @DisplayName("getById — participant → response avec messages")
        void getById_participant_returnsThreadWithMessages() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setPromoCode("WELCOME6");
            thread.setCommissionRate(new BigDecimal("0.06"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var resp = service.getById(TRAVELER_ID, THREAD_ID);
            assertThat(resp.id()).isEqualTo(THREAD_ID);
            assertThat(resp.promoCode()).isEqualTo("WELCOME6");
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(resp)
                    .path("commissionRate").decimalValue()).isEqualByComparingTo("0.06");
            assertThat(thread.getTravelerLastReadAt()).isNotNull();
            assertThat(resp.hasUnread()).isFalse();
            verify(threadRepo).save(thread);
        }

        @Test
        @DisplayName("getById — non-participant → 403")
        void getById_outsider_throws403() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            UUID OUTSIDER = UUID.randomUUID();
            assertThatThrownBy(() -> service.getById(OUTSIDER, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }

        @Test
        @DisplayName("assertThreadSender — l'expéditeur du fil passe")
        void assertThreadSender_sender_passes() {
            UUID THREAD_ID = UUID.randomUUID();
            when(threadRepo.findPackageRequestIdById(THREAD_ID)).thenReturn(java.util.Optional.of(REQUEST_ID));
            when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            org.assertj.core.api.Assertions.assertThatCode(() -> service.assertThreadSender(SENDER_ID, THREAD_ID))
                .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("assertThreadSender — le voyageur du fil est refusé (403)")
        void assertThreadSender_traveler_throws403() {
            UUID THREAD_ID = UUID.randomUUID();
            when(threadRepo.findPackageRequestIdById(THREAD_ID)).thenReturn(java.util.Optional.of(REQUEST_ID));
            when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));

            assertThatThrownBy(() -> service.assertThreadSender(TRAVELER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant")
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(403));
        }

        @Test
        @DisplayName("assertThreadSender — fil inconnu → 404")
        void assertThreadSender_unknownThread_throws404() {
            UUID THREAD_ID = UUID.randomUUID();
            when(threadRepo.findPackageRequestIdById(THREAD_ID)).thenReturn(java.util.Optional.empty());

            assertThatThrownBy(() -> service.assertThreadSender(SENDER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/not-found");
        }

        private NegotiationThreadEntity threadFor(UUID threadId) {
            var thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            return thread;
        }

        @Test
        @DisplayName("cashCommissionAvailable = true — solde wallet suffisant")
        void getById_cashCommissionAvailable_trueWhenWalletSufficient() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());
            when(cashGatePort.hasSufficientFunds(eq(TRAVELER_ID), any(), any())).thenReturn(true);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            assertThat(resp.cashCommissionAvailable()).isTrue();
        }

        @Test
        @DisplayName("cashCommissionAvailable = false — pas de solde ni de carte")
        void getById_cashCommissionAvailable_falseWhenNoWalletAndNoCard() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());
            when(cashGatePort.hasSufficientFunds(eq(TRAVELER_ID), any(), any())).thenReturn(false);
            when(cashGatePort.hasCommissionCard(eq(TRAVELER_ID))).thenReturn(false);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            assertThat(resp.cashCommissionAvailable()).isFalse();
        }

        @Test
        @DisplayName("cashCommissionAvailable = true — solde insuffisant mais carte enregistrée")
        void getById_cashCommissionAvailable_trueWhenCardEvenIfWalletInsufficient() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());
            when(cashGatePort.hasSufficientFunds(eq(TRAVELER_ID), any(), any())).thenReturn(false);
            when(cashGatePort.hasCommissionCard(eq(TRAVELER_ID))).thenReturn(true);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            assertThat(resp.cashCommissionAvailable()).isTrue();
        }

        @Test
        @DisplayName("fil à grille — le solde est comparé à la commission de la grille figée")
        void getById_cashGrid_checksFundsAgainstGridCommission() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setCurrency("XOF");
            thread.setCurrentPriceEur(new BigDecimal("5000"));
            thread.setCommissionGridId(CASH_GRID_ID);
            var pricing = threadPricing(CASH_GRID_ID, "5000", "XOF", THREAD_ID, "650");

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());
            when(cashGatePort.hasSufficientFunds(eq(TRAVELER_ID), any(), any())).thenReturn(true);

            service.getById(TRAVELER_ID, THREAD_ID);

            // Le devis partagé avec le rail espèces (le montant que
            // CashCommissionService.settleNegotiationCommission prélèvera).
            verify(pricing).price(CASH_GRID_ID, new BigDecimal("5000"), "XOF", TRAVELER_ID, SENDER_ID, THREAD_ID);
            verify(cashGatePort).hasSufficientFunds(eq(TRAVELER_ID),
                argThat(c -> c.compareTo(new BigDecimal("650")) == 0), eq("XOF"));
        }

        private void stubReadPath(UUID threadId, NegotiationThreadEntity thread) {
            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(java.util.List.of());
        }

        @Test
        @DisplayName("fil à grille AWAITING_COMMISSION : le voyageur reçoit la commission réduite par son taux spécial, celle que le règlement prélèvera")
        void getById_traveler_awaitingCommissionGrid_exposesSettledCommission() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setCurrency("XOF");
            thread.setCurrentPriceEur(new BigDecimal("5000"));
            thread.setCommissionGridId(CASH_GRID_ID);
            // 400 au lieu des 650 du palier standard : le taux spécial du voyageur est déjà dans le devis.
            var pricing = threadPricing(CASH_GRID_ID, "5000", "XOF", THREAD_ID, "400");
            stubReadPath(THREAD_ID, thread);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            assertThat(resp.travelerCashCommissionEur()).isEqualByComparingTo("400");
            // Mêmes méthode et mêmes arguments que CashCommissionService.settleNegotiationCommission
            // (grille figée, net du fil, devise du fil, voyageur, expéditeur, fil), et un seul devis.
            verify(pricing, times(1)).price(CASH_GRID_ID, new BigDecimal("5000"), "XOF",
                TRAVELER_ID, SENDER_ID, THREAD_ID);
        }

        @Test
        @DisplayName("fil sans grille AWAITING_COMMISSION : net x taux résolu par le règlement, pas le taux global")
        void getById_traveler_awaitingCommissionNoGrid_usesResolvedRateNotGlobalRate() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            // Taux résolu (10 %) volontairement différent du globalRate du setup (12 %).
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, null, null, THREAD_ID))
                .thenReturn(new BigDecimal("0.10"));
            stubReadPath(THREAD_ID, thread);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            // 30 x 10 % = 3,00 ; au globalRate on aurait 3,60.
            assertThat(resp.travelerCashCommissionEur()).isEqualByComparingTo("3.00");
        }

        @Test
        @DisplayName("fil sans grille avec taux spécial : le montant exposé est celui que settleNegotiationCommission prélève")
        void getById_traveler_awaitingCommissionNoGridSpecialRate_matchesSettledAmount() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setCurrentPriceEur(new BigDecimal("47.30"));
            // Le règlement résout 3,75 % (taux spécial) : ni les 12 % globaux ni le taux figé du fil.
            thread.setCommissionRate(new BigDecimal("0.12"));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, null, null, THREAD_ID))
                .thenReturn(new BigDecimal("0.0375"));
            stubReadPath(THREAD_ID, thread);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            // 47,30 x 0,0375 = 1,77375 -> 1,77 : le débit asserté par
            // CashCommissionServiceNegotiationTest (même taux, même net, même arrondi).
            assertThat(resp.travelerCashCommissionEur()).isEqualByComparingTo("1.77");
            verify(commissionRateResolver, times(1)).resolve(TRAVELER_ID, SENDER_ID, null, null, THREAD_ID);
        }

        @Test
        @DisplayName("fil AWAITING_COMMISSION lu par l'expéditeur : travelerCashCommissionEur reste nul")
        void getById_sender_awaitingCommission_hidesTravelerCommission() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            stubReadPath(THREAD_ID, thread);

            var resp = service.getById(SENDER_ID, THREAD_ID);

            assertThat(resp.travelerCashCommissionEur()).isNull();
        }

        @Test
        @DisplayName("voyageur sur un fil qui n'attend pas sa commission : travelerCashCommissionEur reste nul")
        void getById_traveler_notAwaitingCommission_isNull() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            stubReadPath(THREAD_ID, thread);

            var resp = service.getById(TRAVELER_ID, THREAD_ID);

            assertThat(resp.travelerCashCommissionEur()).isNull();
        }

        @Test
        @DisplayName("fil AWAITING_DEPOSIT : la réponse porte l'échéance du dépôt")
        void getById_awaitingDeposit_exposesDepositExpiresAt() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            java.time.LocalDateTime expires = java.time.LocalDateTime.of(2026, 9, 11, 10, 30);
            thread.setStatus(NegotiationThreadStatus.AWAITING_DEPOSIT);
            thread.setDepositExpiresAt(expires);

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var resp = service.getById(SENDER_ID, THREAD_ID);

            assertThat(resp.depositExpiresAt()).isEqualTo(expires);
        }

        @Test
        @DisplayName("fil hors AWAITING_DEPOSIT : depositExpiresAt reste nul même si la colonne est renseignée")
        void getById_otherStatus_hidesStaleDepositExpiresAt() {
            UUID THREAD_ID = UUID.randomUUID();
            var thread = threadFor(THREAD_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setDepositExpiresAt(java.time.LocalDateTime.of(2026, 9, 11, 10, 30));

            when(threadRepo.findById(THREAD_ID)).thenReturn(java.util.Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var resp = service.getById(SENDER_ID, THREAD_ID);

            assertThat(resp.depositExpiresAt()).isNull();
        }
    }

    @Nested
    @DisplayName("quote() — devis transparent expéditeur (breakdown + promo)")
    class QuoteTests {
        private NegotiationThreadEntity threadFor(UUID threadId, BigDecimal net) {
            var thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(net);
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            return thread;
        }

        @Test
        @DisplayName("sans promo — commission au taux de base")
        void quote_noPromo_baseRate() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.05"));

            var quote = service.quote(SENDER_ID, threadId, null);

            assertThat(quote.netEur()).isEqualByComparingTo("40.00");
            assertThat(quote.rate()).isEqualByComparingTo("0.05");
            assertThat(quote.commissionEur()).isEqualByComparingTo("2.00");
            assertThat(quote.totalEur()).isEqualByComparingTo("42.00");
            assertThat(quote.promoApplied()).isFalse();
        }

        @Test
        @DisplayName("promo valide — remise réelle en points, base toujours affichée")
        void quote_validPromo_discountsTotal() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, "WELCOME6"))
                    .thenReturn(new BigDecimal("0.06"));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.12"));

            var quote = service.quote(SENDER_ID, threadId, "WELCOME6");

            assertThat(quote.rate()).isEqualByComparingTo("0.12");       // base, jamais affecté
            assertThat(quote.commissionEur()).isEqualByComparingTo("4.80");
            assertThat(quote.totalEur()).isEqualByComparingTo("42.40"); // 40 + 40*0.06
            assertThat(quote.promoApplied()).isTrue();
            assertThat(quote.promoLabel()).contains("6 % de réduction");
        }

        @Test
        @DisplayName("promo en part des frais, sans grille — libellé en part des frais (6 % sur 12 % = 50 %)")
        void quote_feeCode_labelIsTheShareOfFees() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, "MERCI")).thenReturn(new BigDecimal("0.06"));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.12"));
            when(commissionRateResolver.promoKind("MERCI", SENDER_ID))
                    .thenReturn(Optional.of(com.yadony.api.promo.PromoDiscountKind.COMMISSION_PERCENT));

            var quote = service.quote(SENDER_ID, threadId, "MERCI");

            assertThat(quote.promoLabel()).isEqualTo("Code MERCI : 50 % de réduction sur les frais Yadony");
        }

        @Test
        @DisplayName("promo valide, requête anglaise — libellé traduit")
        void quote_validPromo_englishRequest_returnsEnglishLabel() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, "welcome"))
                    .thenReturn(new BigDecimal("0.07"));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.12"));
            TestMessages.requestWithAcceptLanguage("en");

            var quote = service.quote(SENDER_ID, threadId, "welcome");

            assertThat(quote.promoLabel()).isEqualTo("Code WELCOME: 5% off");
        }

        @Test
        @DisplayName("promo invalide — propage l'exception avant tout calcul")
        void quote_invalidPromo_propagates() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, "BADCODE"))
                    .thenThrow(new com.yadony.api.common.YadonyBusinessException(
                            HttpStatus.NOT_FOUND, "promo-not-found", "Promo Not Found", "Introuvable"));

            assertThatThrownBy(() -> service.quote(SENDER_ID, threadId, "BADCODE"))
                    .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        }

        @Test
        @DisplayName("traveler (non-payeur) — 403")
        void quote_travelerCaller_throws403() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.quote(TRAVELER_ID, threadId, null))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("not-thread-participant");
        }

        @Test
        @DisplayName("aucun param explicite → applique le code déjà porté par le thread")
        void quote_noExplicitPromo_usesThreadStoredCode() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, new BigDecimal("40.00"));
            thread.setPromoCode("AUTOCODE");
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, "AUTOCODE"))
                    .thenReturn(new BigDecimal("0.06"));
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID)).thenReturn(new BigDecimal("0.12"));

            var quote = service.quote(SENDER_ID, threadId, null);

            assertThat(quote.promoApplied()).isTrue();
        }
    }

    @Nested
    @DisplayName("recordAppliedPromo() — persistance promo/rate sur le thread")
    class RecordAppliedPromoTests {
        @Test
        @DisplayName("thread existant — promoCode normalisé (upper/strip) et rate stampés")
        void recordAppliedPromo_persistsNormalizedCode() {
            UUID threadId = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));

            service.recordAppliedPromo(threadId, " welcome6 ", new BigDecimal("0.06"));

            assertThat(thread.getPromoCode()).isEqualTo("WELCOME6");
            assertThat(thread.getCommissionRate()).isEqualByComparingTo("0.06");
            verify(threadRepo).save(thread);
        }

        @Test
        @DisplayName("fil à grille — taux effectif au-delà de 100 % borné à 0,999999 (CHECK [0, 1[)")
        void recordAppliedPromo_gridThread_capsRate() {
            UUID threadId = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            thread.setCommissionGridId(UUID.randomUUID());
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));

            service.recordAppliedPromo(threadId, "WELCOME6", new BigDecimal("2.000000"));

            assertThat(thread.getCommissionRate()).isEqualByComparingTo("0.999999");
        }

        @Test
        @DisplayName("fil à grille, code effacé — taux nul conservé")
        void recordAppliedPromo_gridThread_nullRateStaysNull() {
            UUID threadId = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            thread.setCommissionGridId(UUID.randomUUID());
            thread.setCommissionRate(new BigDecimal("0.05"));
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));

            service.recordAppliedPromo(threadId, null, null);

            assertThat(thread.getCommissionRate()).isNull();
        }

        @Test
        @DisplayName("thread introuvable — no-op silencieux")
        void recordAppliedPromo_threadNotFound_noop() {
            UUID threadId = UUID.randomUUID();
            when(threadRepo.findById(threadId)).thenReturn(Optional.empty());

            service.recordAppliedPromo(threadId, "WELCOME6", new BigDecimal("0.06"));

            verify(threadRepo, never()).save(any());
        }
    }

    @Nested
    @DisplayName("commissionGridIdOf() — grille figée sur le fil")
    class CommissionGridIdOfTests {
        @Test
        @DisplayName("fil à grille — rend la grille héritée de la demande")
        void commissionGridIdOf_returnsFrozenGrid() {
            UUID threadId = UUID.randomUUID();
            UUID gridId = UUID.randomUUID();
            var thread = new NegotiationThreadEntity();
            thread.setCommissionGridId(gridId);
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));

            assertThat(service.commissionGridIdOf(threadId)).isEqualTo(gridId);
        }

        @Test
        @DisplayName("fil antérieur aux grilles ou introuvable — null, calcul hérité")
        void commissionGridIdOf_legacyOrMissing_returnsNull() {
            UUID legacy = UUID.randomUUID();
            when(threadRepo.findById(legacy)).thenReturn(Optional.of(new NegotiationThreadEntity()));
            UUID missing = UUID.randomUUID();
            when(threadRepo.findById(missing)).thenReturn(Optional.empty());

            assertThat(service.commissionGridIdOf(legacy)).isNull();
            assertThat(service.commissionGridIdOf(missing)).isNull();
        }
    }

    @Nested
    @DisplayName("canNudge — flag calculé sur la réponse du thread")
    class CanNudgeTests {

        /**
         * @param status thread status
         * @param lastActivityAt when the thread last saw activity
         * @param lastNudgeAt when the viewer last nudged (null if never)
         */
        private NegotiationThreadEntity threadFor(UUID threadId, NegotiationThreadStatus status,
                                                   java.time.LocalDateTime lastActivityAt,
                                                   java.time.LocalDateTime lastNudgeAt) {
            var thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(status);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(lastActivityAt);
            thread.setLastNudgeAt(lastNudgeAt);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            return thread;
        }

        private void stubCommonLookups(UUID threadId, NegotiationThreadEntity thread) {
            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
        }

        @Test
        @DisplayName("true — statut OPEN, en attente >1h, pas de relance récente")
        void canNudge_trueWhenWaitingOverAnHour_noRecentNudge() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.OPEN,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            stubCommonLookups(threadId, thread);

            // Dernier message posté par le caller (TRAVELER_ID) lui-même : il attend la réponse
            // de l'autre partie → isMyTurn = false pour ce viewer.
            var lastMsg = NegotiationMessageEntity.create(threadId, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of(lastMsg));

            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isTrue();
        }

        @Test
        @DisplayName("false — moins d'1h depuis la dernière activité")
        void canNudge_falseWhenLessThanAnHour() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.OPEN,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(30), null);
            stubCommonLookups(threadId, thread);

            var lastMsg = NegotiationMessageEntity.create(threadId, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of(lastMsg));

            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isFalse();
        }

        @Test
        @DisplayName("false — rate-limité, relance déjà envoyée il y a moins d'1h")
        void canNudge_falseWhenRateLimited() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.OPEN,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(20));
            stubCommonLookups(threadId, thread);

            var lastMsg = NegotiationMessageEntity.create(threadId, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of(lastMsg));

            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isFalse();
        }

        @Test
        @DisplayName("false — c'est le tour du viewer d'agir")
        void canNudge_falseWhenMyTurn() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.OPEN,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            stubCommonLookups(threadId, thread);

            // Dernier message posté par l'autre partie (SENDER_ID) : c'est au caller
            // (TRAVELER_ID) d'agir → isMyTurn = true, donc pas de nudge (il doit répondre).
            var lastMsg = NegotiationMessageEntity.create(threadId, SENDER_ID,
                NegotiationMessageKind.COUNTER, new BigDecimal("28"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of(lastMsg));

            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isFalse();
        }

        @Test
        @DisplayName("false — statut ni OPEN ni AWAITING_TRIP")
        void canNudge_falseWhenStatusNotOpenOrAwaitingTrip() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.AWAITING_PAYMENT,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            stubCommonLookups(threadId, thread);

            var lastMsg = NegotiationMessageEntity.create(threadId, TRAVELER_ID,
                NegotiationMessageKind.PROPOSAL, new BigDecimal("30"), null);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of(lastMsg));

            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isFalse();
        }

        @Test
        @DisplayName("true — AWAITING_TRIP, viewer = expéditeur (partie qui attend le voyageur)")
        void canNudge_trueWhenAwaitingTrip_viewerIsSender() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.AWAITING_TRIP,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            stubCommonLookups(threadId, thread);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            // En AWAITING_TRIP le voyageur doit lier un trajet -> l'expéditeur attend.
            var resp = service.getById(SENDER_ID, threadId);

            assertThat(resp.canNudge()).isTrue();
        }

        @Test
        @DisplayName("false — AWAITING_TRIP, viewer = voyageur (partie qui doit agir, jamais relancée)")
        void canNudge_falseWhenAwaitingTrip_viewerIsTraveler() {
            UUID threadId = UUID.randomUUID();
            var thread = threadFor(threadId, NegotiationThreadStatus.AWAITING_TRIP,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            stubCommonLookups(threadId, thread);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            // Le voyageur est celui qui doit agir (lier un trajet) : jamais canNudge=true
            // pour lui, sinon il verrait un bouton "Relancer" que /nudge rejetterait en 409.
            var resp = service.getById(TRAVELER_ID, threadId);

            assertThat(resp.canNudge()).isFalse();
        }
    }

    @Nested
    class RefuseTripTests {

        @Test
        void refuseTrip_asSender_movesToAwaitingTrip() {
            UUID threadId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setTravelerAnnouncementId(announcementId);
            thread.setTravelerTravelDate(java.time.LocalDate.now());
            thread.setTravelerAvailableKg(new BigDecimal("5"));
            thread.setCurrentPriceEur(new BigDecimal("45"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());

            // Trajet lié via submitTrip() (existant, pas dédié) — pas de
            // linkedPackageRequestId, donc ne doit PAS être soft-delete.
            com.yadony.api.matching.AnnouncementEntity existingAnn = new com.yadony.api.matching.AnnouncementEntity();

            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(existingAnn));

            NegotiationThreadResponse resp = service.refuseTrip(SENDER_ID, threadId, "Trajet non adapté");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
            assertThat(thread.getTravelerAnnouncementId()).isNull();
            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
            assertThat(resp.linkedTrip()).isNull();
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(threadId), eq("TRIP_REFUSED"), eq(SENDER_ID), any());
            verify(eventPublisher).publishEvent(any(NegotiationAwaitingTripEvent.class));
            verify(threadRepo).save(thread);
            assertThat(existingAnn.getDeletedAt()).isNull();
            verify(announcementRepo, never()).save(any());
        }

        @Test
        void refuseTrip_dedicatedTrip_softDeletesOrphanedAnnouncement() {
            UUID threadId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setTravelerAnnouncementId(announcementId);
            thread.setTravelerTravelDate(java.time.LocalDate.now());
            thread.setTravelerAvailableKg(new BigDecimal("5"));
            thread.setCurrentPriceEur(new BigDecimal("45"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());

            // Trajet DÉDIÉ créé exclusivement pour cette demande (createDedicatedTrip) —
            // n'a plus aucune utilité une fois détaché, doit être soft-delete.
            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(dedicatedAnn, announcementId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(config.maxNegotiationRounds()).thenReturn(5);
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(dedicatedAnn));

            service.refuseTrip(SENDER_ID, threadId, "Trajet non adapté");

            assertThat(dedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(dedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(announcementId),
                eq("DEDICATED_TRIP_ORPHANED_ON_REFUSAL"), eq(SENDER_ID), any());
        }

        @Test
        void refuseTrip_asTraveler_throws403() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setTravelerAnnouncementId(UUID.randomUUID());
            thread.setTravelerTravelDate(java.time.LocalDate.now());
            thread.setTravelerAvailableKg(new BigDecimal("5"));
            thread.setCurrentPriceEur(new BigDecimal("45"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());

            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.refuseTrip(TRAVELER_ID, threadId, null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("403");
        }

        @Test
        void refuseTrip_noTripLinked_throws409() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setTravelerAnnouncementId(null);
            thread.setTravelerTravelDate(java.time.LocalDate.now());
            thread.setTravelerAvailableKg(new BigDecimal("5"));
            thread.setCurrentPriceEur(new BigDecimal("45"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());

            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.refuseTrip(SENDER_ID, threadId, null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("409");
        }

        @Test
        void refuseTrip_wrongStatus_throws409() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setTravelerAnnouncementId(UUID.randomUUID());
            thread.setTravelerTravelDate(java.time.LocalDate.now());
            thread.setTravelerAvailableKg(new BigDecimal("5"));
            thread.setCurrentPriceEur(new BigDecimal("45"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());

            when(threadRepo.findById(threadId)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.refuseTrip(SENDER_ID, threadId, null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("409");
        }
    }

    @Nested
    @DisplayName("createDedicatedTrip()")
    class CreateDedicatedTripTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));
            request.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("80"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        private com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest buildRequest(LocalDate date) {
            return new com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest(
                date,
                java.time.LocalTime.of(8, 0),
                java.time.LocalTime.of(14, 30),
                new com.yadony.api.matching.dto.AddressDto("CDG T2E", 49.0097, 2.5479),
                new com.yadony.api.matching.dto.AddressDto("DSS Diass", 14.6708, -17.0734),
                "Bagage en soute",
                java.util.List.of("vetements", "documents"),
                java.util.List.of("liquides")
            );
        }

        @Test
        @DisplayName("happy path — date dans la fenêtre → annonce dédiée créée + thread → AWAITING_PAYMENT + event")
        void createDedicatedTrip_valid_createsAnnouncementAndTransitionsThread() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            UUID newAnnId = UUID.randomUUID();
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, newAnnId);
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var resp = service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                buildRequest(request.getDesiredDate())); // exact desired date — within tolerance

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(resp.travelerAnnouncementId()).isEqualTo(newAnnId);

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            com.yadony.api.matching.AnnouncementEntity savedAnn = annCaptor.getValue();
            // Locked fields derived server-side
            assertThat(savedAnn.getDepartureCity()).isEqualTo("Paris");
            assertThat(savedAnn.getArrivalCity()).isEqualTo("Dakar");
            // Avant ouverture du surplus : aucune capacité dispo pour des tiers,
            // tout est réservé au sender → availableKg = 0 (carte « 5/5 réservés »).
            assertThat(savedAnn.getAvailableKg()).isEqualByComparingTo("0");
            assertThat(savedAnn.getTotalKg()).isEqualByComparingTo("5");
            // Les moyens du trajet dédié sont ceux que le voyageur peut réellement fournir sur
            // cette demande (fixture : demande carte + espèces, voyageur Connect actif), jamais le
            // défaut d'entité {STRIPE} publié même en zone CFA ou sans compte Connect.
            assertThat(savedAnn.getAcceptedPaymentMethods())
                .isEqualTo(java.util.EnumSet.copyOf(
                    com.yadony.api.payments.currency.AnnouncementPaymentRails.offerable(
                        request.getAcceptedPaymentMethods(), request.getCurrency(), true, false)));
            assertThat(savedAnn.getAcceptedPaymentMethods()).doesNotContain(PaymentMethod.MOBILE_MONEY);
            assertThat(savedAnn.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.PLANE);
            assertThat(savedAnn.getLinkedPackageRequestId()).isEqualTo(REQUEST_ID);
            // Surplus capacity: reservedKg = request weight, surplus locked at creation
            assertThat(savedAnn.getReservedKg()).isEqualByComparingTo("5");
            assertThat(savedAnn.isSurplusEligible()).isFalse();
            assertThat(savedAnn.isSurplusPublished()).isFalse();
            // Sender réservé mémorisé → il ne pourra pas re-bidder sur le surplus.
            assertThat(savedAnn.getReservedSenderId()).isEqualTo(SENDER_ID);
            // Price-per-kg derived from agreed total (80 / 5 = 16)
            assertThat(savedAnn.getPricePerKg()).isEqualByComparingTo("16.00");
            assertThat(savedAnn.getStatus()).isEqualTo(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            // Date limite de dépôt dérivée du jour de départ (héritée par le bid dédié).
            assertThat(savedAnn.getHandoverDeadline()).isNotNull();
            assertThat(savedAnn.getHandoverDeadline().toLocalDate())
                .isEqualTo(savedAnn.getDepartureDate());
            // PROD-1R : départ 08:00 heure murale du trajet, date limite écrite en UTC.
            assertThat(savedAnn.getHandoverDeadline())
                .isEqualTo(savedAnn.getDepartureDate().atTime(8, 0)
                    .atZone(java.time.ZoneId.of(savedAnn.getTimezone()))
                    .withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime());

            verify(eventPublisher).publishEvent(any(com.yadony.api.requests.event.NegotiationAwaitingPaymentEvent.class));
        }

        @Test
        @DisplayName("demande XOF, voyageur versable en XAF seulement → le trajet dédié ne déclare pas MOBILE_MONEY "
            + "(canReceiveMobileMoney exige la devise de la demande, pas juste un compte actif)")
        void createDedicatedTrip_travelerPayoutCurrencyMismatch_doesNotExposeMobileMoney() {
            request.setCurrency("XOF");
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY));
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XAF"); // devise différente de la demande (XOF)
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XAF"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                buildRequest(request.getDesiredDate()));

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            assertThat(annCaptor.getValue().getAcceptedPaymentMethods())
                .doesNotContain(PaymentMethod.MOBILE_MONEY)
                .contains(PaymentMethod.CASH);
        }

        @Test
        @DisplayName("types acceptés/refusés legacy normalisés vers le vocabulaire canonique, texte libre préservé")
        void createDedicatedTrip_normalisesLegacyContentTypes() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var req = new com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest(
                request.getDesiredDate(),
                java.time.LocalTime.of(8, 0),
                java.time.LocalTime.of(14, 30),
                new com.yadony.api.matching.dto.AddressDto("CDG T2E", 49.0097, 2.5479),
                new com.yadony.api.matching.dto.AddressDto("DSS Diass", 14.6708, -17.0734),
                "Bagage en soute",
                java.util.List.of("Hi-fi", "Vêtements"),
                java.util.List.of("Nourriture", "Poissons")
            );

            service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, req);

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            assertThat(annCaptor.getValue().getAcceptedContentTypes())
                .containsExactly("Téléphone & électronique", "Vêtements & tissus");
            assertThat(annCaptor.getValue().getRefusedTypes())
                .containsExactly("Alimentation sèche", "Poissons");
        }

        @Test
        @DisplayName("demande « Date flexible » → trajet dédié accepté à n'importe quelle date future")
        void createDedicatedTrip_flexibleRequest_acceptsAnyFutureDate() {
            request.setDesiredDate(null);
            request.setDateToleranceDays(null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());
            LocalDate farDate = LocalDate.now().plusDays(75);

            var resp = service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, buildRequest(farDate));

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> annCaptor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(annCaptor.capture());
            // La date du trajet dédié est celle choisie par le voyageur.
            assertThat(annCaptor.getValue().getDepartureDate()).isEqualTo(farDate);
        }

        @Test
        @DisplayName("limite atteinte : createDedicatedTrip refusé (403 monthly-limit-reached), rien d'écrit")
        void createDedicatedTrip_limitReached_isRefused() {
            service.setPublishingLimitGate(com.yadony.api.travelerstatus.PublishingLimitGateStubs.gateReturning(
                com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                    buildRequest(request.getDesiredDate())))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                    assertThat(e.getErrorCode()).isEqualTo("monthly-limit-reached");
                });
            verifyNoInteractions(announcementRepo);
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_TRIP);
        }

        @Test
        @DisplayName("éligible : createDedicatedTrip non bloqué")
        void createDedicatedTrip_eligible_neverBlocks() {
            service.setPublishingLimitGate(com.yadony.api.travelerstatus.PublishingLimitGateStubs.gateReturning(
                com.yadony.api.travelerstatus.PublishingEligibilityReason.OK));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity ann = inv.getArgument(0);
                org.springframework.test.util.ReflectionTestUtils.setField(ann, "id", UUID.randomUUID());
                return ann;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            var resp = service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, buildRequest(request.getDesiredDate()));

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
        }

        @Test
        @DisplayName("demande « Date flexible » → trajet dédié dans le passé refusé (422 date-mismatch)")
        void createDedicatedTrip_flexibleRequest_pastDate_throws422() {
            request.setDesiredDate(null);
            request.setDateToleranceDays(null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            var req = buildRequest(LocalDate.now().minusDays(1));
            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("date-mismatch");
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("date avant la fenêtre de tolérance → 422 date-mismatch")
        void createDedicatedTrip_dateBeforeWindow_throws422() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            var req = buildRequest(request.getDesiredDate().minusDays(3));
            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("date-mismatch");
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("date après la fenêtre de tolérance → 422 date-mismatch")
        void createDedicatedTrip_dateAfterWindow_throws422() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            var req = buildRequest(request.getDesiredDate().plusDays(3));
            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("date-mismatch");
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("caller n'est pas le traveler → 403 not-traveler")
        void createDedicatedTrip_notTraveler_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            UUID OUTSIDER = UUID.randomUUID();
            assertThatThrownBy(() -> service.createDedicatedTrip(OUTSIDER, THREAD_ID,
                buildRequest(request.getDesiredDate())))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-traveler");
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("thread status != AWAITING_TRIP → 409 not-awaiting-trip")
        void createDedicatedTrip_wrongStatus_throws409() {
            thread.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                buildRequest(request.getDesiredDate())))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-awaiting-trip");
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("thread introuvable → 404 thread/not-found")
        void createDedicatedTrip_threadMissing_throws404() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                buildRequest(LocalDate.now().plusDays(10))))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/not-found");
        }

        @Test
        @DisplayName("voyageur choisit CASH avec wallet vide → liaison OK quand même "
            + "(le solde n'est plus une condition de disponibilité, il n'est vérifié qu'au paiement)")
        void createDedicatedTrip_allowsCashEvenWhenWalletShort() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, UUID.randomUUID());
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            // request only accepts CASH — CASH is now unconditionally in the available SET,
            // regardless of the traveler's wallet balance or commission card.
            var resp = service.createDedicatedTrip(TRAVELER_ID, THREAD_ID,
                buildRequest(request.getDesiredDate()));

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            verify(announcementRepo).save(any());
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("createDedicatedTrip persiste les champs dérivés et verrouillés après extraction")
        void createDedicatedTrip_stillDerivesLockedFieldsFromRequest() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
            UUID newAnnId = UUID.randomUUID();
            when(announcementRepo.save(any())).thenAnswer(inv -> {
                com.yadony.api.matching.AnnouncementEntity a = inv.getArgument(0);
                try {
                    var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                    idField.setAccessible(true);
                    idField.set(a, newAnnId);
                } catch (Exception e) { throw new RuntimeException(e); }
                return a;
            });
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(java.util.List.of());

            service.createDedicatedTrip(TRAVELER_ID, THREAD_ID, buildRequest(request.getDesiredDate()));

            ArgumentCaptor<com.yadony.api.matching.AnnouncementEntity> captor =
                ArgumentCaptor.forClass(com.yadony.api.matching.AnnouncementEntity.class);
            verify(announcementRepo).save(captor.capture());
            com.yadony.api.matching.AnnouncementEntity saved = captor.getValue();
            assertThat(saved.getAvailableKg()).isEqualByComparingTo(java.math.BigDecimal.ZERO);
            assertThat(saved.getReservedKg()).isEqualByComparingTo(request.getWeightKg());
            assertThat(saved.getTotalKg()).isEqualByComparingTo(request.getWeightKg());
            assertThat(saved.getLinkedPackageRequestId()).isEqualTo(request.getId());
            assertThat(saved.getReservedSenderId()).isEqualTo(request.getSenderId());
        }
    }

    @Nested
    @DisplayName("changeTrip()")
    class ChangeTripTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("80"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("thread AWAITING_PAYMENT → 409 negotiation-trip-locked")
        void changeTrip_throws409_whenThreadAwaitingPayment() {
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            UUID newAnnId = UUID.randomUUID();
            assertThatThrownBy(() -> service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation-trip-locked");
        }

        @Test
        @DisplayName("thread OPEN → trajet remplacé, event émis, réponse à jour")
        void changeTrip_updatesLinkedTrip_whenThreadOpen() {
            com.yadony.api.matching.AnnouncementEntity newAnn = matchingAnnouncementFor(request, TRAVELER_ID);
            UUID newAnnId = UUID.randomUUID();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(newAnn, newAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(newAnnId)).thenReturn(Optional.of(newAnn));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var response = service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId));

            assertThat(response.travelerAnnouncementId()).isEqualTo(newAnnId);
            assertThat(thread.getTravelerAnnouncementId()).isEqualTo(newAnnId);
            verify(eventPublisher).publishEvent(
                any(com.yadony.api.requests.event.NegotiationTripChangedEvent.class));
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("TRIP_CHANGED"),
                eq(TRAVELER_ID), any());
        }

        @Test
        @DisplayName("demande « Date flexible » → n'importe quel trajet futur du corridor peut être lié")
        void changeTrip_flexibleRequest_acceptsTripWithoutDateWindow() {
            com.yadony.api.matching.AnnouncementEntity newAnn = matchingAnnouncementFor(request, TRAVELER_ID);
            newAnn.setDepartureDate(LocalDate.now().plusDays(45));
            request.setDesiredDate(null);
            request.setDateToleranceDays(null);
            UUID newAnnId = UUID.randomUUID();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(newAnn, newAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(newAnnId)).thenReturn(Optional.of(newAnn));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var response = service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId));

            assertThat(response.travelerAnnouncementId()).isEqualTo(newAnnId);
        }

        @Test
        @DisplayName("fitsRequestDateWindow : datée = date ± tolérance ; flexible = toute date non passée")
        void fitsRequestDateWindow_datedAndFlexible() {
            LocalDate today = LocalDate.now();
            request.setDesiredDate(today.plusDays(10));
            request.setDateToleranceDays((short) 2);
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(12))).isTrue();
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(13))).isFalse();
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(7))).isFalse();
            assertThat(NegotiationService.fitsRequestDateWindow(request, null)).isFalse();

            request.setDateToleranceDays(null);
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(10))).isTrue();
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(11))).isFalse();

            request.setDesiredDate(null);
            assertThat(NegotiationService.fitsRequestDateWindow(request, today)).isTrue();
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.plusDays(200))).isTrue();
            assertThat(NegotiationService.fitsRequestDateWindow(request, today.minusDays(1))).isFalse();
        }

        @Test
        @DisplayName("thread AWAITING_TRIP (flux legacy) → 409 negotiation-trip-locked, réservé à submitTrip")
        void changeTrip_throws409_whenThreadAwaitingTrip() {
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            UUID newAnnId = UUID.randomUUID();
            assertThatThrownBy(() -> service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation-trip-locked");
            verify(threadRepo, never()).save(any());
        }

        @ParameterizedTest
        @EnumSource(value = NegotiationThreadStatus.class,
            names = {"ACCEPTED", "REJECTED", "CANCELLED", "AUTO_REJECTED", "EXPIRED"})
        @DisplayName("statut terminal → 409 negotiation-trip-locked")
        void changeTrip_throws409_whenThreadTerminal(NegotiationThreadStatus status) {
            thread.setStatus(status);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            UUID newAnnId = UUID.randomUUID();
            assertThatThrownBy(() -> service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation-trip-locked");
        }

        @Test
        @DisplayName("caller ≠ voyageur du thread → 403 negotiation/not-traveler")
        void changeTrip_throws403_whenCallerNotTraveler() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            UUID newAnnId = UUID.randomUUID();
            assertThatThrownBy(() -> service.changeTrip(
                SENDER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation/not-traveler");
            verify(threadRepo, never()).save(any());
        }

        @Test
        @DisplayName("thread introuvable → 404 thread/not-found")
        void changeTrip_throws404_whenThreadNotFound() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.empty());

            UUID newAnnId = UUID.randomUUID();
            assertThatThrownBy(() -> service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId)))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/not-found");
        }

        @Test
        @DisplayName("ancien trajet dédié détaché → soft-deleted (orphelin), nouveau trajet non touché")
        void changeTrip_softDeletesOrphanedPreviousDedicatedTrip() {
            UUID oldDedicatedAnnId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(oldDedicatedAnnId);

            com.yadony.api.matching.AnnouncementEntity oldDedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            oldDedicatedAnn.setTravelerId(TRAVELER_ID);
            oldDedicatedAnn.setLinkedPackageRequestId(REQUEST_ID); // dédié à CETTE demande
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(oldDedicatedAnn, oldDedicatedAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            com.yadony.api.matching.AnnouncementEntity newAnn = matchingAnnouncementFor(request, TRAVELER_ID);
            UUID newAnnId = UUID.randomUUID();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(newAnn, newAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(newAnnId)).thenReturn(Optional.of(newAnn));
            when(announcementRepo.findById(oldDedicatedAnnId)).thenReturn(Optional.of(oldDedicatedAnn));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            service.changeTrip(
                TRAVELER_ID, THREAD_ID, new com.yadony.api.requests.dto.NegotiationChangeTripRequest(newAnnId));

            assertThat(oldDedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(oldDedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(oldDedicatedAnnId),
                eq("DEDICATED_TRIP_ORPHANED_ON_TRIP_CHANGE"), eq(TRAVELER_ID), anyMap());
        }
    }

    @Nested
    @DisplayName("submitTrip() — payment method validation")
    class SubmitTripPaymentMethodTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));
            // Request only accepts STRIPE
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));

            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("80"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("req.paymentMethod() est ignoré pour la décision → SET calculé depuis accepted ∩ capacité voyageur")
        void submitTrip_ignoresPaymentMethodField_usesRequestAcceptedAndCapability() {
            UUID annId = UUID.randomUUID();

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            // Request only accepts STRIPE, traveler is Stripe-capable (fixture default);
            // req.paymentMethod() = CASH is ignored — the SET is still computed correctly.
            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.CASH);
            var resp = service.submitTrip(TRAVELER_ID, THREAD_ID, req);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.STRIPE));
            assertThat(thread.getPaymentMethod()).isNull();
        }

        @Test
        @DisplayName("FLUTTER-KV : le trajet est verrouillé AVANT d'être lu, devise comparée sous verrou")
        void submitTrip_locksAnnouncementBeforeReadingIt() {
            UUID annId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            service.submitTrip(TRAVELER_ID, THREAD_ID,
                    new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, null));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(announcementRepo);
            order.verify(announcementRepo).lockForUpdate(annId);
            order.verify(announcementRepo).findById(annId);
        }

        @Test
        @DisplayName("sans paymentMethod (charge utile du portail PRO) → liaison OK, SET calculé, moyen laissé au checkout")
        void submitTrip_withoutPaymentMethod_linksTrip() {
            UUID annId = UUID.randomUUID();

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId);
            var resp = service.submitTrip(TRAVELER_ID, THREAD_ID, req);

            assertThat(req.paymentMethod()).isNull();
            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.STRIPE));
            assertThat(thread.getPaymentMethod()).isNull();
        }

        @Test
        @DisplayName("voyageur CASH avec wallet vide et sans consentement carte → liaison OK quand même "
            + "(le solde n'est vérifié qu'au paiement, pas au trip-linking)")
        void submitTrip_allowsCashEvenWhenWalletShort() {
            // Request accepts CASH only — CASH is now unconditionally in the SET, no wallet/card
            // lookup happens at trip-linking time.
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            UUID annId = UUID.randomUUID();

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.CASH);
            var resp = service.submitTrip(TRAVELER_ID, THREAD_ID, req);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.CASH));
            assertThat(thread.getPaymentMethod()).isNull();
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("CASH + consentement carte demandé mais aucune carte enregistrée ni fonds → "
            + "liaison OK quand même (le champ useCardForCommission est ignoré au trip-linking)")
        void submitTrip_cashWithCardConsent_linksEvenIfWalletShort() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            UUID annId = UUID.randomUUID();

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5")); // request weight is 5 → linkable

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(
                annId, PaymentMethod.CASH, true);
            var resp = service.submitTrip(TRAVELER_ID, THREAD_ID, req);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.CASH));
            assertThat(thread.getPaymentMethod()).isNull();
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("colis STRIPE+CASH, voyageur non onboardé Stripe, sans consentement carte ni fonds → "
            + "SET={CASH} quand même (STRIPE exclu par incapacité voyageur, CASH jamais conditionné)")
        void submitTrip_cashAvailable_evenWithoutCardConsentOrFunds() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            UUID annId = UUID.randomUUID();

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(
                annId, PaymentMethod.CASH, false);
            var resp = service.submitTrip(TRAVELER_ID, THREAD_ID, req);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.CASH));
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("annonce non ACTIVE (ex. COMPLETED) → 422 announcement/not-active")
        void submitTrip_rejectsWhenAnnouncementNotActive() {
            UUID annId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));
            // Trip already finished: linking it would leave it stuck out of "À venir".
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.COMPLETED);

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE);

            assertThatThrownBy(() -> service.submitTrip(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("announcement/not-active");
        }

        @Test
        @DisplayName("annonce ACTIVE mais capacité insuffisante → 422 announcement/insufficient-capacity")
        void submitTrip_rejectsWhenInsufficientCapacity() {
            UUID annId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setAvailableKg(new BigDecimal("2")); // request weight is 5 → too small

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            var req = new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE);

            assertThatThrownBy(() -> service.submitTrip(TRAVELER_ID, THREAD_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("announcement/insufficient-capacity");
        }

        /** BaseEntity.id has no public setter — mirrors the reflection helper used throughout this file. */
        private void setEntityId(com.yadony.api.common.BaseEntity entity, UUID id) {
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(entity, id);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Test
        @DisplayName("colis card-only, voyageur non onboardé Stripe → 422 discriminant card-capability-required")
        void submitTrip_cardOnlyRequest_travelerNoStripe_throws422CardCapability() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));

            PackageRequestEntity request = new PackageRequestEntity();
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED); // pas onboardé (tout statut ≠ ONBOARDING_COMPLETE)

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));

            com.yadony.api.requests.dto.NegotiationSubmitTripRequest req =
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE, false);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.submitTrip(travelerId, threadId, req));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatusCode());
            assertEquals("payment-method/card-capability-required", ex.getReason());
        }

        @Test
        @DisplayName("colis XOF mobile-money-only, voyageur sans compte de versement XOF → "
            + "422 discriminant mobile-money-capability-required")
        void submitTrip_xofMobileMoneyOnlyRequest_travelerWithoutXofPayout_throws422MobileMoneyCapability() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));

            PackageRequestEntity request = new PackageRequestEntity();
            request.setCurrency("XOF");
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.MOBILE_MONEY));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            // Aucun compte de versement mobile money actif : hasActiveMobileMoney() = false.

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));

            com.yadony.api.requests.dto.NegotiationSubmitTripRequest req =
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.MOBILE_MONEY, false);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.submitTrip(travelerId, threadId, req));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatusCode());
            assertEquals("payment-method/mobile-money-capability-required", ex.getReason());
        }

        @Test
        @DisplayName("colis EUR STRIPE+MOBILE_MONEY, voyageur sans Connect (mobile money hors zone CFA "
            + "de toute façon) → 422 discriminant none-available (plusieurs rails voulus)")
        void submitTrip_eurStripeAndMobileMoneyRequest_travelerNoStripe_throws422NoneAvailable() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));

            PackageRequestEntity request = new PackageRequestEntity();
            request.setCurrency("EUR");
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.MOBILE_MONEY));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED); // pas onboardé

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));

            com.yadony.api.requests.dto.NegotiationSubmitTripRequest req =
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE, false);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.submitTrip(travelerId, threadId, req));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatusCode());
            assertEquals("payment-method/none-available", ex.getReason());
        }

        @Test
        @DisplayName("colis cash-only, voyageur sans fonds ni consentement carte → liaison OK quand même "
            + "(le solde n'est vérifié qu'au paiement, pas au trip-linking)")
        void submitTrip_cashOnlyRequest_noFundsNoConsent_linksAnyway() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            com.yadony.api.requests.dto.NegotiationSubmitTripRequest req =
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.CASH, false); // pas de consentement

            var resp = service.submitTrip(travelerId, threadId, req);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(thread.getAvailablePaymentMethods()).isEqualTo(java.util.EnumSet.of(PaymentMethod.CASH));
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("colis STRIPE+CASH, voyageur onboardé Stripe → SET={STRIPE, CASH} persisté "
            + "(CASH n'est plus conditionné à la capacité du voyageur), champ paymentMethod requête ignoré")
        void submitTrip_bothAccepted_travelerStripeOnboarded_persistsBothInSet() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            service.submitTrip(travelerId, threadId,
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE, false));

            assertEquals(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH),
                thread.getAvailablePaymentMethods());
            assertNull(thread.getPaymentMethod());
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("colis STRIPE+CASH, voyageur STRIPE seulement → SET exposé dans la réponse")
        void submitTrip_response_exposesAvailableSet() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            NegotiationThreadResponse res = service.submitTrip(travelerId, threadId,
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, PaymentMethod.STRIPE, false));

            assertEquals(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH),
                res.availablePaymentMethods());
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("demande XOF acceptant MOBILE_MONEY + voyageur versable en XOF → MOBILE_MONEY fournissable")
        void submitTrip_xofRequest_travelerWithXofAccount_offersMobileMoney() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setCurrency("XOF");
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XOF");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XOF"));

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));
            ann.setCurrency("XOF");

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            NegotiationThreadResponse res = service.submitTrip(travelerId, threadId,
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, null, false));

            assertEquals(java.util.EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH),
                res.availablePaymentMethods());
        }

        @Test
        @DisplayName("compte de versement dans une autre devise que la demande → MOBILE_MONEY absent")
        void submitTrip_xofRequest_travelerWithXafAccount_hidesMobileMoney() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setCurrency("XOF");
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XAF");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XAF"));

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));
            ann.setCurrency("XOF");

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            NegotiationThreadResponse res = service.submitTrip(travelerId, threadId,
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, null, false));

            assertEquals(java.util.EnumSet.of(PaymentMethod.CASH), res.availablePaymentMethods());
        }

        @Test
        @DisplayName("demande EUR acceptant MOBILE_MONEY → retiré par le filtre devise même avec un compte actif")
        void submitTrip_eurRequest_neverOffersMobileMoney() {
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setEntityId(thread, threadId);
            thread.setTravelerId(travelerId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_TRIP);
            thread.setCurrentPriceEur(new BigDecimal("100.00"));
            thread.setRoundsCount((short) 1);

            PackageRequestEntity request = new PackageRequestEntity();
            request.setSenderId(SENDER_ID);
            request.setCurrency("EUR");
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("5"));

            UserEntity traveler = new UserEntity();
            setEntityId(traveler, travelerId);
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("EUR");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("EUR"));

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(request.getDesiredDate());
            ann.setAvailableKg(new BigDecimal("5"));
            ann.setCurrency("EUR");

            when(threadRepo.findById(threadId)).thenReturn(java.util.Optional.of(thread));
            when(requestRepo.findById(any())).thenReturn(java.util.Optional.of(request));
            when(userRepository.findById(travelerId)).thenReturn(java.util.Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(java.util.Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(java.util.Optional.of(ann));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());

            NegotiationThreadResponse res = service.submitTrip(travelerId, threadId,
                new com.yadony.api.requests.dto.NegotiationSubmitTripRequest(annId, null, false));

            assertEquals(java.util.EnumSet.of(PaymentMethod.CASH), res.availablePaymentMethods());
        }
    }

    @Nested
    @DisplayName("validateAndFetchExistingTrip()")
    class ValidateAndFetchExistingTripTests {

        @Test
        @DisplayName("rejectsCorridorMismatch : annonce Lyon vers Dakar sans code pays, colis Paris vers Dakar")
        void validateAndFetchExistingTrip_rejectsCorridorMismatch() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();

            PackageRequestEntity req = new PackageRequestEntity();
            req.setDepartureCity("Paris");
            req.setArrivalCity("Dakar");
            req.setDesiredDate(LocalDate.now().plusDays(5));
            req.setDateToleranceDays((short) 1);
            req.setWeightKg(new BigDecimal("10"));

            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setAvailableKg(new BigDecimal("20"));
            ann.setDepartureCity("Lyon"); // mismatch!
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(req.getDesiredDate());

            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() ->
                service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("announcement/corridor-mismatch");
        }

        private PackageRequestEntity parisDakarRequest(String weightKg) {
            PackageRequestEntity req = new PackageRequestEntity();
            req.setDepartureCity("Paris");
            req.setArrivalCity("Dakar");
            req.setDesiredDate(LocalDate.now().plusDays(5));
            req.setDateToleranceDays((short) 1);
            req.setWeightKg(new BigDecimal(weightKg));
            return req;
        }

        private com.yadony.api.matching.AnnouncementEntity parisDakarTrip(UUID travelerId, String availableKg) {
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(travelerId);
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setAvailableKg(new BigDecimal(availableKg));
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setDepartureDate(LocalDate.now().plusDays(5));
            return ann;
        }

        private void nearbyEnabled(boolean enabled) {
            var settings = org.mockito.Mockito.mock(com.yadony.api.config.PlatformSettingsService.class);
            org.mockito.Mockito.lenient().when(settings.nearbyPackageMatchEnabled()).thenReturn(enabled);
            service.setPlatformSettings(settings);
        }

        @Test
        @DisplayName("réglage éteint : un trajet proche est refusé comme avant")
        void nearbyTrip_settingOff_isRefused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setArrivalCity("Thiès");
            nearbyTrip(travelerId, annId);
            nearbyEnabled(false);

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .hasMessageContaining("announcement/corridor-mismatch");
        }

        @Test
        @DisplayName("villes du trajet dites à l'expéditeur seulement quand une ville diffère")
        void otherCityTrip_onlyWhenACityDiffers() {
            PackageRequestEntity req = parisDakarRequest("10");
            var trip = parisDakarTrip(UUID.randomUUID(), "20");

            assertThat(NegotiationService.otherCityTrip(trip, req)).isNull();
            assertThat(NegotiationService.otherCityTrip(null, req)).isNull();
            req.setArrivalCity("Thiès");
            assertThat(NegotiationService.otherCityTrip(trip, req)).isEqualTo("Paris → Dakar");
        }

        /** Demande Paris → Thiès, trajet Paris → Dakar (FR → SN), pays connus. */
        private com.yadony.api.matching.AnnouncementEntity nearbyTrip(UUID travelerId, UUID annId) {
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "20");
            ann.setDepartureCountryCode("FR");
            ann.setArrivalCountryCode("SN");
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));
            nearbyEnabled(true);
            org.mockito.Mockito.lenient().when(announcementRepo.findCountryCodeByCityName("Paris"))
                .thenReturn(Optional.of("FR"));
            org.mockito.Mockito.lenient().when(announcementRepo.findCountryCodeByCityName("Thiès"))
                .thenReturn(Optional.of("SN"));
            return ann;
        }

        @Test
        @DisplayName("trajet proche : une ville identique, l'autre dans le même pays, l'offre passe")
        void nearbyTrip_isAccepted() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setArrivalCity("Thiès");
            com.yadony.api.matching.AnnouncementEntity ann = nearbyTrip(travelerId, annId);

            assertThat(service.validateAndFetchExistingTrip(annId, travelerId, req)).isSameAs(ann);
        }

        @Test
        @DisplayName("trajet vers un autre pays : toujours refusé")
        void tripToAnotherCountry_isRefused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setArrivalCity("Thiès");
            com.yadony.api.matching.AnnouncementEntity ann = nearbyTrip(travelerId, annId);
            ann.setArrivalCity("Abidjan");
            ann.setArrivalCountryCode("CI");

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .hasMessageContaining("announcement/corridor-mismatch");
        }

        @Test
        @DisplayName("trajet proche dans une autre devise : toujours refusé")
        void nearbyTrip_inAnotherCurrency_isStillRefused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setArrivalCity("Thiès");
            nearbyTrip(travelerId, annId).setCurrency("XOF");

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .hasMessageContaining("announcement/currency-mismatch");
        }

        @Test
        @DisplayName("deux villes identiques : le référentiel des pays n'est pas lu")
        void exactTrip_neverLooksUpCountries() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            nearbyTrip(travelerId, annId);

            service.validateAndFetchExistingTrip(annId, travelerId, parisDakarRequest("10"));

            verify(announcementRepo, never()).findCountryCodeByCityName(any());
        }

        @Test
        @DisplayName("offerWithExistingTrip_requestTooBig_refused — taille L sur un trajet de taille max M → 422 parcel-too-big")
        void offerWithExistingTrip_requestTooBig_refused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setItemSize(com.yadony.api.matching.ItemSize.L);
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "20");
            ann.setMaxItemSize(com.yadony.api.matching.ItemSize.M);
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("parcel-too-big");
                });
        }

        @Test
        @DisplayName("offerWithExistingTrip_requestTooHeavy_refused — 25 kg sur un trajet à 20 kg max par colis → 422 parcel-too-heavy")
        void offerWithExistingTrip_requestTooHeavy_refused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("25");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "500");
            ann.setMaxParcelWeightKg(new BigDecimal("20.00"));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy"));
        }

        @Test
        @DisplayName("demande sans taille sur un trajet avec taille et poids max → acceptée (inconnu ne bloque rien)")
        void offerWithExistingTrip_requestWithoutSize_onSizedTrip_accepted() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "20");
            ann.setMaxItemSize(com.yadony.api.matching.ItemSize.M);
            ann.setMaxParcelWeightKg(new BigDecimal("20.00"));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThat(service.validateAndFetchExistingTrip(annId, travelerId, req)).isSameAs(ann);
        }

        private com.yadony.api.matching.AnnouncementEntity boatPerM3Trip(UUID travelerId, String availableVolumeM3) {
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "1");
            ann.setAvailableKg(null);
            ann.setTotalKg(null);
            ann.setPricePerKg(null);
            ann.setTransportMode(com.yadony.api.matching.TransportMode.BOAT);
            ann.setPricePerM3(new BigDecimal("600"));
            ann.setVolumeCapacityM3(new BigDecimal("2.000"));
            ann.setAvailableVolumeM3(new BigDecimal(availableVolumeM3));
            return ann;
        }

        @Test
        @DisplayName("trajet bateau au m³ (sans kilos) : liaison acceptée quand le volume de la demande tient, sans NPE")
        void offerWithExistingBoatPerM3Trip_volumeFits_linked() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setVolumeM3(new BigDecimal("0.500"));
            com.yadony.api.matching.AnnouncementEntity ann = boatPerM3Trip(travelerId, "0.500");
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThat(service.validateAndFetchExistingTrip(annId, travelerId, req)).isSameAs(ann);
        }

        @Test
        @DisplayName("trajet bateau au m³ : demande sans dimensions → 422 boat-dimensions-required")
        void offerWithExistingBoatPerM3Trip_requestWithoutVolume_422() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            com.yadony.api.matching.AnnouncementEntity ann = boatPerM3Trip(travelerId, "2");
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("boat-dimensions-required");
                });
        }

        @Test
        @DisplayName("trajet bateau au m³ : volume de la demande au-delà du restant → 422 insufficient-volume")
        void offerWithExistingBoatPerM3Trip_volumeTooLarge_422() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("10");
            req.setVolumeM3(new BigDecimal("0.501"));
            com.yadony.api.matching.AnnouncementEntity ann = boatPerM3Trip(travelerId, "0.500");
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("insufficient-volume");
                });
        }

        @Test
        @DisplayName("offerOnKgFreeTrip_25kg_accepted — kilo libre : availableKg technique (1) ne refuse plus une demande de 25 kg (D9)")
        void offerOnKgFreeTrip_25kg_accepted() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("25");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "1");
            ann.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_FREE);
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThat(service.validateAndFetchExistingTrip(annId, travelerId, req)).isSameAs(ann);
        }

        @Test
        @DisplayName("kilo libre avion : une demande de 40 kg est acceptée de bout en bout (même bug que la route)")
        void offerOnKgFreePlaneTrip_40kg_accepted() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("40");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "1");
            ann.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_FREE);
            ann.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThat(service.validateAndFetchExistingTrip(annId, travelerId, req)).isSameAs(ann);
        }

        @Test
        @DisplayName("kilo libre avec 20 kg max par colis : 25 kg refusé parcel-too-heavy (le poids max reste appliqué)")
        void offerOnKgFreeTrip_overMaxParcelWeight_refused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("25");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "1");
            ann.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_FREE);
            ann.setMaxParcelWeightKg(new BigDecimal("20.00"));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy"));
        }

        @Test
        @DisplayName("kilos exacts : la capacité insuffisante reste refusée announcement/insufficient-capacity (non-régression)")
        void offerOnExactTrip_insufficientCapacity_stillRefused() {
            UUID travelerId = UUID.randomUUID();
            UUID annId = UUID.randomUUID();
            PackageRequestEntity req = parisDakarRequest("25");
            com.yadony.api.matching.AnnouncementEntity ann = parisDakarTrip(travelerId, "20");
            ann.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_EXACT);
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.validateAndFetchExistingTrip(annId, travelerId, req))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("announcement/insufficient-capacity");
        }
    }

    @Nested
    @DisplayName("Firm-price (negotiable=false)")
    class FirmPriceTests {

        @Test
        @DisplayName("start() avec prix ferme et prix proposé ≠ targetPrice → 422 firm-price")
        void start_firmRequest_priceMustEqualTarget() {
            request.setNegotiable(false);
            request.setTargetPriceEur(new BigDecimal("35"));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));

            var bad = new NegotiationStartRequest(REQUEST_ID, new BigDecimal("30"),
                LocalDate.now().plusDays(5), new BigDecimal("10"), null, "x");
            assertThatThrownBy(() -> service.start(TRAVELER_ID, bad))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("firm-price");
        }

        @Test
        @DisplayName("counter() sur request avec prix ferme → 409 counter-not-allowed-firm-price")
        void counter_firmRequest_forbidden() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setRoundsCount((short) 1);
            request.setNegotiable(false);
            when(threadRepo.findById(any())).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.counter(SENDER_ID, UUID.randomUUID(),
                    new com.yadony.api.requests.dto.NegotiationCounterRequest(new BigDecimal("33"), "non")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("counter-not-allowed-firm-price");
        }
    }

    @Nested
    @DisplayName("finalizeAfterPayment() — details completeness check")
    class FinalizeAfterPaymentTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @Test
        @DisplayName("détails incomplets (recipientName null) → 422 details-incomplete")
        void finalize_requiresCompleteDetails() {
            request.setRecipientName(null); // détails incomplets intentionnellement
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("details-incomplete");
        }

        @Test
        @DisplayName("détails incomplets (recipientPhone null) → 422 details-incomplete")
        void finalize_requiresRecipientPhone() {
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone(null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("details-incomplete");
        }

        @Test
        @DisplayName("name + phone seuls (sans adresse/declaredValue) → finalize OK")
        void finalize_onlyNameAndPhone_succeeds() {
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            // address, declaredValue, disclaimer left null on purpose
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_789");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);
        }

        // En espèces, conclure ne scelle plus rien : c'est le règlement de la
        // commission par le voyageur qui scellera, ou le délai qui libérera.
        @Test
        @DisplayName("thread CASH — finalize suspend l'accord en AWAITING_COMMISSION sans rien sceller")
        void finalize_cashThread_movesToAwaitingCommission_withoutSealing() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            // Mode final CASH → on tente de libérer tout escrow carte en vol (ici aucun : no-op → true).
            // Ce mécanisme est indépendant du scellement et reste inchangé par cette tâche.
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verify(eventPublisher, never()).publishEvent(any(PackageRequestAcceptedEvent.class));
            // sealAcceptedThread n'a jamais été appelée : ni fermeture de la demande, ni
            // parcours (donc ni auto-rejet) des threads concurrents.
            verify(requestRepo, never()).save(any());
            verify(threadRepo, never()).findByPackageRequestId(any());
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("thread CASH — publie NegotiationCommissionPendingEvent avec la commission et un délai")
        void finalize_cashThread_publishesCommissionPendingEventWithDeadline() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(negotiationProperties.commissionWindowMinutes()).thenReturn(120);

            java.time.LocalDateTime before = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x");

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCommissionPendingEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCommissionPendingEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            var published = captor.getValue();
            assertThat(published.threadId()).isEqualTo(THREAD_ID);
            assertThat(published.packageRequestId()).isEqualTo(REQUEST_ID);
            assertThat(published.travelerId()).isEqualTo(TRAVELER_ID);
            assertThat(published.senderId()).isEqualTo(SENDER_ID);
            assertThat(published.currency()).isEqualTo(thread.getCurrency());
            assertThat(published.commissionAmount())
                .isEqualByComparingTo(com.yadony.api.payments.PriceBreakdown
                    .fromNet(thread.getCurrentPriceEur(), new BigDecimal("0.12")).commission());
            // Délai réglable (dony.negotiation.commission-window-minutes, stubbé à 120 ici) —
            // jamais en dur : l'échéance doit être strictement future.
            assertThat(published.expiresAt()).isAfter(before);
        }

        @Test
        @DisplayName("thread CASH sans grille à taux spécial — l'événement et l'audit portent le montant réellement débité")
        void finalizeInternal_cashNoGridSpecialRate_pendingEventCarriesSettledCommission() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(commissionRateResolver.resolve(TRAVELER_ID, SENDER_ID, null, null, THREAD_ID))
                .thenReturn(new BigDecimal("0.0375"));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x");

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCommissionPendingEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCommissionPendingEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            // Net du fil x taux résolu par le règlement, arrondi HALF_UP : le débit de
            // settleNegotiationCommission, et non le net x 12 % du taux global.
            BigDecimal expected = thread.getCurrentPriceEur().multiply(new BigDecimal("0.0375"))
                .setScale(2, java.math.RoundingMode.HALF_UP);
            assertThat(expected).isNotEqualByComparingTo(
                thread.getCurrentPriceEur().multiply(new BigDecimal("0.12")).setScale(2, java.math.RoundingMode.HALF_UP));
            assertThat(captor.getValue().commissionAmount()).isEqualByComparingTo(expected);
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("AWAITING_COMMISSION"),
                eq(SENDER_ID), eq(java.util.Map.of("commission", expected.toPlainString())));
        }

        @Test
        @DisplayName("thread CASH à grille — l'événement et l'audit portent la commission de la grille figée")
        void finalizeInternal_cashGrid_pendingEventCarriesGridCommission() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            thread.setCommissionGridId(CASH_GRID_ID);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            var pricing = threadPricing(CASH_GRID_ID, "35", thread.getCurrency(), THREAD_ID, "2.45");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x");

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCommissionPendingEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCommissionPendingEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            // Devis partagé avec le règlement (2,45 € sur la grille 7/6/5), et non
            // 35 € × 12 % = 4,20 € (taux global).
            verify(pricing).price(CASH_GRID_ID, new BigDecimal("35"), thread.getCurrency(),
                TRAVELER_ID, SENDER_ID, THREAD_ID);
            assertThat(captor.getValue().commissionAmount()).isEqualByComparingTo("2.45");
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("AWAITING_COMMISSION"),
                eq(SENDER_ID), eq(java.util.Map.of("commission", "2.45")));
        }

        // Idempotence : un double tap de l'expéditeur (ou une relance après timeout réseau)
        // ne doit jamais lui montrer une erreur pour une action qui a déjà réussi.
        @Test
        @DisplayName("thread CASH déjà AWAITING_COMMISSION — un second checkout est idempotent, pas de 409")
        void finalize_cashThread_retryWhileAwaitingCommission_isIdempotent() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            var response = service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x");

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            // Retour immédiat par la garde d'idempotence : aucune re-mutation, aucun
            // ré-appel des ports de paiement.
            verify(threadRepo, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
            verifyNoInteractions(cashGatePort);
            verifyNoInteractions(escrowPort);
        }

        // Non-régression : la carte scelle toujours immédiatement, via sealAcceptedThread.
        @Test
        @DisplayName("thread STRIPE — non-régression : la carte scelle toujours immédiatement")
        void finalize_stripeThread_stillSealsImmediately() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
            // Posé avant l'appel pour prouver que sealAcceptedThread propage bien cette
            // valeur dans PackageRequestAcceptedEvent (comportement vivant, consommé par
            // ThreadAcceptedBidListener pour rembourser la commission si le colis
            // matérialisé est annulé avant remise — sans elle le remboursement est
            // silencieusement sauté).
            thread.setCommissionChargedVia("CARD");
            thread.setCommissionGridId(THREAD_GRID_ID);
            anyThreadPricing();

            NegotiationThreadEntity competing = new NegotiationThreadEntity();
            competing.setPackageRequestId(REQUEST_ID);
            competing.setTravelerId(UUID.randomUUID());
            competing.setStatus(NegotiationThreadStatus.OPEN);
            competing.setCurrentPriceEur(new BigDecimal("40"));
            competing.setRoundsCount((short) 1);
            competing.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competing, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, competing));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_stripe");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);
            assertThat(competing.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            org.mockito.ArgumentCaptor<PackageRequestAcceptedEvent> sealedCaptor =
                org.mockito.ArgumentCaptor.forClass(PackageRequestAcceptedEvent.class);
            verify(eventPublisher).publishEvent(sealedCaptor.capture());
            // Sans cette propagation, ThreadAcceptedBidListener ne saurait pas comment
            // rembourser la commission si le bid matérialisé est annulé avant remise.
            assertThat(sealedCaptor.getValue().commissionChargedVia()).isEqualTo("CARD");
            // La grille du fil voyage dans l'événement : le bid matérialisé la recopie.
            assertThat(sealedCaptor.getValue().commissionGridId()).isEqualTo(THREAD_GRID_ID);
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("un accord scellé balaie aussi les threads concurrents AWAITING_COMMISSION (cash en attente)")
        void finalize_stripeThread_autoRejectsCompetingAwaitingCommissionThread() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            // Un autre voyageur a conclu en espèces et attend encore le règlement de sa
            // commission (Task 4) — cette demande vient d'être emportée par le paiement
            // carte de l'expéditeur pendant cette attente.
            NegotiationThreadEntity competingCash = new NegotiationThreadEntity();
            competingCash.setPackageRequestId(REQUEST_ID);
            competingCash.setTravelerId(UUID.randomUUID());
            competingCash.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            competingCash.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            competingCash.setCurrentPriceEur(new BigDecimal("40"));
            competingCash.setRoundsCount((short) 1);
            competingCash.setLastActivityAt(java.time.LocalDateTime.now());
            UUID competingCashDedicatedAnnId = UUID.randomUUID();
            competingCash.setTravelerAnnouncementId(competingCashDedicatedAnnId);
            UUID competingCashId = UUID.randomUUID();
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competingCash, competingCashId);
            } catch (Exception e) { throw new RuntimeException(e); }

            com.yadony.api.matching.AnnouncementEntity competingCashDedicatedAnn =
                new com.yadony.api.matching.AnnouncementEntity();
            competingCashDedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competingCashDedicatedAnn, competingCashDedicatedAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, competingCash));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(competingCashDedicatedAnnId))
                .thenReturn(Optional.of(competingCashDedicatedAnn));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_stripe_2");

            assertThat(competingCash.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            assertThat(competingCashDedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(competingCashDedicatedAnn);
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(competingCashId), eq("AUTO_REJECTED"),
                eq(SENDER_ID), anyMap());
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(competingCashDedicatedAnnId),
                eq("DEDICATED_TRIP_ORPHANED_ON_AUTO_REJECT"), eq(SENDER_ID), anyMap());
        }

        @Test
        @DisplayName("idempotent : thread déjà ACCEPTED avec le même PaymentIntent → succès sans 409 ni event ré-publié")
        void finalize_alreadyAcceptedSamePaymentIntent_isIdempotent() {
            // Race du double finalize (/checkout synchrone + webhook Stripe) : le premier a
            // déjà accepté ce thread avec CE PaymentIntent. Le second ne doit PAS lever 409 ni
            // re-publier l'event (sinon bid/QR/tracking en double) → retour idempotent ACCEPTED.
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            thread.setPaymentIntentId("pi_already");
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            var resp = service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_already");

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            verify(eventPublisher, never()).publishEvent(any(PackageRequestAcceptedEvent.class));
            verify(threadRepo, never()).save(any()); // pas de re-finalize
        }

        @Test
        @DisplayName("vrai conflit : thread REJECTED → 409 not-awaiting-payment (pas idempotent)")
        void finalize_rejectedThread_throws409() {
            thread.setStatus(NegotiationThreadStatus.REJECTED);
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-awaiting-payment");
        }

        @Test
        @DisplayName("trajet dédié finalisé → l'annonce liée devient surplusEligible")
        void finalize_dedicatedTrip_marksAnnouncementSurplusEligible() {
            UUID annId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(annId);
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID); // dédié
            dedicatedAnn.setReservedKg(new BigDecimal("5"));

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(dedicatedAnn));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_dedicated");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(dedicatedAnn.isSurplusEligible()).isTrue();
            verify(announcementRepo).save(dedicatedAnn);
        }

        @Test
        @DisplayName("trajet existant (non dédié) finalisé → l'annonce n'est PAS marquée éligible")
        void finalize_nonDedicatedTrip_doesNotMarkSurplusEligible() {
            UUID annId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(annId);
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            com.yadony.api.matching.AnnouncementEntity publicAnn = new com.yadony.api.matching.AnnouncementEntity();
            publicAnn.setLinkedPackageRequestId(null); // trajet public/existant

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(publicAnn));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_public");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(publicAnn.isSurplusEligible()).isFalse();
            // not a dedicated trip → no surplus-eligibility save on the announcement
            verify(announcementRepo, never()).save(publicAnn);
        }
    }

    @Nested
    @DisplayName("checkout() — idempotence vs finalize webhook concurrent")
    class CheckoutIdempotencyTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
        }

        @Test
        @DisplayName("webhook gagne la course du @Version (optimistic lock) → succès ACCEPTED, pas de 409")
        void checkout_optimisticLockLoser_returnsAcceptedSuccess() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.verifyNegotiationEscrow(eq(THREAD_ID), any())).thenReturn(true);
            // Le webhook concurrent a déjà commité → notre save perd la course du @Version.
            when(threadRepo.save(any())).thenThrow(
                new org.springframework.orm.ObjectOptimisticLockingFailureException(
                    NegotiationThreadEntity.class, THREAD_ID));
            // Relecture (getById) : finalizeInternal a déjà passé le thread à ACCEPTED en
            // mémoire avant le save qui échoue — comme le webhook gagnant l'a fait en base.
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            var resp = service.checkout(SENDER_ID, THREAD_ID, "pi_real", null);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
        }

        @Test
        @DisplayName("CASH — un finalize concurrent gagne la course du @Version → succès AWAITING_COMMISSION, pas de 409")
        void checkout_cashOptimisticLockLoser_returnsAwaitingCommissionSuccess() {
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);
            // Le finalize concurrent (autre onglet, relance réseau) a déjà commité →
            // notre premier save (passage à AWAITING_COMMISSION) perd la course du
            // @Version. La relecture (getById) qui suit re-sauvegarde juste la marque de
            // lecture — sur l'entité déjà mutée en mémoire, comme si on relisait l'état
            // que le gagnant a effectivement commité — donc réussit.
            when(threadRepo.save(any()))
                .thenThrow(new org.springframework.orm.ObjectOptimisticLockingFailureException(
                    NegotiationThreadEntity.class, THREAD_ID))
                .thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            var resp = service.checkout(SENDER_ID, THREAD_ID, "CASH", PaymentMethod.CASH);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
        }

        @Test
        @DisplayName("thread déjà ACCEPTED (webhook a finalisé avant la lecture) → succès idempotent")
        void checkout_threadAlreadyAccepted_returnsSuccess() {
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            var resp = service.checkout(SENDER_ID, THREAD_ID, "pi_real", null);

            assertThat(resp.status()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            // pas de re-finalize → aucun event ré-publié (pas de bid/QR/tracking en double)
            verify(eventPublisher, never()).publishEvent(any(PackageRequestAcceptedEvent.class));
        }

        @Test
        @DisplayName("vrai conflit (thread REJECTED, pas une course) → 409 propagé au caller")
        void checkout_genuineConflict_rethrows() {
            thread.setStatus(NegotiationThreadStatus.REJECTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> service.checkout(SENDER_ID, THREAD_ID, "pi_real", null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-awaiting-payment");
        }
    }

    @Nested
    @DisplayName("settleCommission() / confirmCommission() — le voyageur règle la commission cash")
    class SettleCommissionTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void stubRequestProjection() {
            // Le verrou pessimiste est pris avant toute lecture du fil : la demande est
            // resolue par projection, sinon la garde d etat jugerait sur le cache L1.
            lenient().when(threadRepo.findPackageRequestIdById(THREAD_ID))
                .thenReturn(java.util.Optional.of(REQUEST_ID));
        }

        @BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            thread.setCurrentPriceEur(new BigDecimal("40"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
            // Dès la première offre, la demande passe en NEGOTIATING (start()) — jamais
            // OPEN à ce stade en production. La garde de course doit accepter les deux.
            request.setStatus(PackageRequestStatus.NEGOTIATING);
            request.setRecipientName("Fatou Diop");
            request.setRecipientPhone("+221771234567");
        }

        @Test
        @DisplayName("appelant n'est pas le voyageur du thread → 403 negotiation/not-traveler")
        void settleCommission_notTraveler_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.settleCommission(SENDER_ID, THREAD_ID, CommissionSource.WALLET_FIRST))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation/not-traveler");
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("thread pas AWAITING_COMMISSION (encore OPEN) → 409 thread/not-awaiting-commission")
        void settleCommission_threadNotAwaitingCommission_throws409() {
            thread.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/not-awaiting-commission");
            verifyNoInteractions(cashGatePort);
        }

        // La garde de course : on ne débite jamais un voyageur pour une demande déjà prise.
        @Test
        @DisplayName("demande déjà emportée par un thread concurrent (ACCEPTED) → 409 sans débiter")
        void settleCommission_requestAlreadyAccepted_throws409WithoutCharging() {
            request.setStatus(PackageRequestStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/already-accepted");
            verifyNoInteractions(cashGatePort);
        }

        // Lot B (revue round 3 — inventaire, trouvaille non pointée explicitement) : même
        // exposition que initiatePayment, côté voyageur cette fois — settleCommission engage
        // l'argent DU VOYAGEUR (wallet/carte) pour sceller un accord sur son propre trajet,
        // qui peut avoir été retiré par la modération entretemps sans que removeByAdmin ait
        // pu le voir (aucun BidEntity n'existe encore pour ce fil).
        @Test
        @DisplayName("trajet lié REMOVED_BY_ADMIN → 422 announcement/not-active, avant tout débit")
        void settleCommission_travelerAnnouncementRemovedByAdmin_rejectsBeforeAnyCharge() {
            UUID announcementId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(announcementId);
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.REMOVED_BY_ADMIN);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("announcement/not-active");
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("date du voyage passée → 409 handover-deadline-passed, avant tout débit (FLUTTER-44)")
        void settleCommission_tripAlreadyGone_rejectsBeforeAnyCharge() {
            UUID announcementId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(announcementId);
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneId.of("Europe/Paris")).minusDays(2));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("handover-deadline-passed");
            verifyNoInteractions(cashGatePort);
        }

        // Revue task 5, critique 1 : sans verrou pessimiste, deux voyageurs
        // AWAITING_COMMISSION sur la même demande peuvent tous deux lire
        // "disponible" avant que l'un n'ait débité — PackageRequestEntity n'a pas
        // de @Version pour rattraper la double écriture au commit. Preuve directe
        // que la garde s'appuie sur findByIdForUpdate, pas sur un simple findById.
        @Test
        @DisplayName("la garde de course verrouille la demande via findByIdForUpdate, jamais findById")
        void settleCommission_locksRequestViaFindByIdForUpdate() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(cashGatePort.settleNegotiationCommission(any(), any(), any(), any(), any(), any()))
                .thenReturn(AcceptBidResponse.insufficientWallet(
                    new BigDecimal("1.00"), new BigDecimal("5.00"), true, "EUR"));

            service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST);

            verify(requestRepo).findByIdForUpdate(REQUEST_ID);
            verify(requestRepo, never()).findById(any());
        }

        @Test
        @DisplayName("cashGatePort renvoie ACCEPTED → scelle l'accord, ferme la demande, rejette les concurrents")
        void settleCommission_success_sealsTheDeal() {
            NegotiationThreadEntity competing = new NegotiationThreadEntity();
            competing.setPackageRequestId(REQUEST_ID);
            competing.setTravelerId(UUID.randomUUID());
            competing.setStatus(NegotiationThreadStatus.OPEN);
            competing.setCurrentPriceEur(new BigDecimal("35"));
            competing.setRoundsCount((short) 1);
            competing.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competing, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, competing));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(cashGatePort.settleNegotiationCommission(
                    eq(TRAVELER_ID), eq(SENDER_ID), eq(THREAD_ID), eq(new BigDecimal("40")),
                    eq(CommissionSource.WALLET_FIRST), isNull()))
                .thenAnswer(inv -> {
                    // Même transaction en production : CashCommissionService mute la MÊME
                    // entité thread (persistence context partagé) — on le simule ici.
                    thread.setCommissionChargedVia("WALLET");
                    return AcceptBidResponse.accepted();
                });

            AcceptBidResponse resp = service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.ACCEPTED);
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);
            assertThat(competing.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            verify(eventPublisher).publishEvent(any(PackageRequestAcceptedEvent.class));
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("CASH_COMMISSION_SETTLED"),
                eq(TRAVELER_ID), any());
        }

        @Test
        @DisplayName("cashGatePort renvoie INSUFFICIENT_WALLET → thread reste AWAITING_COMMISSION, demande dispo")
        void settleCommission_insufficientWallet_leavesThreadAwaitingCommission() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(cashGatePort.settleNegotiationCommission(
                    eq(TRAVELER_ID), eq(SENDER_ID), eq(THREAD_ID), eq(new BigDecimal("40")),
                    eq(CommissionSource.WALLET_FIRST), isNull()))
                .thenReturn(AcceptBidResponse.insufficientWallet(
                    new BigDecimal("1.00"), new BigDecimal("5.00"), true, "EUR"));

            AcceptBidResponse resp = service.settleCommission(TRAVELER_ID, THREAD_ID, CommissionSource.WALLET_FIRST);

            assertThat(resp.status()).isEqualTo(AcceptanceStatusDto.INSUFFICIENT_WALLET);
            assertThat(resp.requiredCommission()).isEqualByComparingTo("5.00");
            assertThat(resp.availableBalance()).isEqualByComparingTo("1.00");
            assertThat(resp.hasCard()).isTrue();
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.NEGOTIATING);
            verify(threadRepo, never()).save(any());
            verify(requestRepo, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("confirmCommission après 3DS réussi (relecture Stripe) → scelle l'accord")
        void confirmCommission_after3ds_sealsTheDeal() {
            thread.setCommissionPaymentIntentId("pi_nego_3ds");
            thread.setCommissionStatus("REQUIRES_3DS");
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(cashGatePort.confirmNegotiationCommission(TRAVELER_ID, THREAD_ID))
                .thenAnswer(inv -> {
                    thread.setCommissionStatus("CHARGED");
                    thread.setCommissionChargedVia("CARD");
                    return ConfirmAcceptanceResponse.ok();
                });

            ConfirmAcceptanceResponse resp = service.confirmCommission(TRAVELER_ID, THREAD_ID);

            assertThat(resp.accepted()).isTrue();
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);
            verify(eventPublisher).publishEvent(any(PackageRequestAcceptedEvent.class));
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("CASH_COMMISSION_SETTLED"),
                eq(TRAVELER_ID), any());
        }

        // Mêmes gardes d'appartenance et de statut que settleCommission.
        @Test
        @DisplayName("confirmCommission — appelant n'est pas le voyageur → 403")
        void confirmCommission_notTraveler_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.confirmCommission(SENDER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation/not-traveler");
            verifyNoInteractions(cashGatePort);
        }

        // Revue task 5, critique 2 : contrairement à l'ancienne règle (409 générique
        // pour tout statut non-AWAITING_COMMISSION), un thread déjà ACCEPTED par
        // LUI-MÊME (double appel/relance) doit être un succès idempotent — c'est ce
        // thread qui a gagné, rien à rembourser, jamais d'appel au port.
        @Test
        @DisplayName("confirmCommission — thread déjà ACCEPTED par lui-même → succès idempotent, aucun remboursement")
        void confirmCommission_alreadyAcceptedBySelf_isIdempotentNoRefund() {
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            ConfirmAcceptanceResponse resp = service.confirmCommission(TRAVELER_ID, THREAD_ID);

            assertThat(resp.accepted()).isTrue();
            verifyNoInteractions(cashGatePort);
        }

        // Revue task 5, critique 2 (chemin « la place a été prise pendant la 3DS ») :
        // un concurrent a scellé pendant que ce thread attendait encore
        // l'authentification — il est désormais AUTO_REJECTED. La 3DS a pu réussir
        // quand même côté Stripe : il faut rembourser plutôt que de laisser Yadony
        // encaisser sans contrepartie, et répondre "place déjà prise", pas une
        // erreur technique.
        @Test
        @DisplayName("confirmCommission — place prise par un concurrent (AUTO_REJECTED) → rembourse et 409 place-prise")
        void confirmCommission_spotTakenByCompetitor_refundsAndThrows409() {
            thread.setStatus(NegotiationThreadStatus.AUTO_REJECTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(cashGatePort.refundNegotiationCommissionIfCharged(TRAVELER_ID, THREAD_ID)).thenReturn(true);

            assertThatThrownBy(() -> service.confirmCommission(TRAVELER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/already-accepted");

            verify(cashGatePort).refundNegotiationCommissionIfCharged(TRAVELER_ID, THREAD_ID);
            verify(cashGatePort, never()).confirmNegotiationCommission(any(), any());
            verify(requestRepo, never()).findByIdForUpdate(any());
        }

        // Revue task 5, critique 2/3 : le thread lit encore AWAITING_COMMISSION,
        // mais le verrou pessimiste sur la demande révèle qu'un concurrent a scellé
        // entre-temps (course fermée par le verrou, pas par le statut du thread).
        // Même traitement : remboursement puis "place déjà prise".
        @Test
        @DisplayName("confirmCommission — course fermée par le verrou (demande déjà ACCEPTED) → rembourse et 409")
        void confirmCommission_requestRaceClosedByLock_refundsAndThrows409() {
            request.setStatus(PackageRequestStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(cashGatePort.refundNegotiationCommissionIfCharged(TRAVELER_ID, THREAD_ID)).thenReturn(true);

            assertThatThrownBy(() -> service.confirmCommission(TRAVELER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/already-accepted");

            verify(cashGatePort).refundNegotiationCommissionIfCharged(TRAVELER_ID, THREAD_ID);
            verify(cashGatePort, never()).confirmNegotiationCommission(any(), any());
        }

        @Test
        @DisplayName("confirmCommission — 3DS toujours pas confirmée → ne scelle rien, thread inchangé, pas de remboursement")
        void confirmCommission_stillFailing_doesNotSeal() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(cashGatePort.confirmNegotiationCommission(TRAVELER_ID, THREAD_ID))
                .thenReturn(ConfirmAcceptanceResponse.fail("PaymentIntent status: requires_payment_method"));

            ConfirmAcceptanceResponse resp = service.confirmCommission(TRAVELER_ID, THREAD_ID);

            assertThat(resp.accepted()).isFalse();
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.NEGOTIATING);
            verify(threadRepo, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
            verify(cashGatePort, never()).refundNegotiationCommissionIfCharged(any(), any());
        }
    }

    @Nested
    @DisplayName("declineCommission() — le voyageur renonce à un accord cash avant de régler")
    class DeclineCommissionTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void stubRequestProjection() {
            // Le verrou pessimiste est pris avant toute lecture du fil : la demande est
            // resolue par projection, sinon la garde d etat jugerait sur le cache L1.
            lenient().when(threadRepo.findPackageRequestIdById(THREAD_ID))
                .thenReturn(java.util.Optional.of(REQUEST_ID));
        }

        @BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            thread.setCurrentPriceEur(new BigDecimal("40"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
            // Dès la première offre, la demande passe en NEGOTIATING — jamais OPEN à ce
            // stade en production. Même setup que SettleCommissionTests.
            request.setStatus(PackageRequestStatus.NEGOTIATING);
        }

        @Test
        @DisplayName("appelant n'est pas le voyageur du thread → 403 negotiation/not-traveler")
        void declineCommission_notTraveler_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.declineCommission(SENDER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation/not-traveler");
            verify(threadRepo, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("thread pas AWAITING_COMMISSION (déjà ACCEPTED) → 409 thread/not-awaiting-commission")
        void declineCommission_wrongStatus_throws409() {
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.declineCommission(TRAVELER_ID, THREAD_ID))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("thread/not-awaiting-commission");
            verify(threadRepo, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("renoncement → thread CANCELLED, demande redevient OPEN, trajet dédié soft-deleted, expéditeur notifié")
        void declineCommission_releasesRequestAndSoftDeletesDedicatedTrip() {
            UUID announcementId = UUID.randomUUID();
            thread.setTravelerAnnouncementId(announcementId);
            com.yadony.api.matching.AnnouncementEntity dedicatedAnn = new com.yadony.api.matching.AnnouncementEntity();
            dedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(dedicatedAnn, announcementId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(dedicatedAnn));

            service.declineCommission(TRAVELER_ID, THREAD_ID);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(dedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(dedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(announcementId),
                eq("DEDICATED_TRIP_ORPHANED_ON_COMMISSION_DECLINE"), eq(TRAVELER_ID), anyMap());
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID),
                eq("COMMISSION_DECLINED"), eq(TRAVELER_ID), anyMap());

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCommissionDeclinedEvent> eventCaptor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCommissionDeclinedEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getValue().senderId()).isEqualTo(SENDER_ID);
            assertThat(eventCaptor.getValue().travelerId()).isEqualTo(TRAVELER_ID);
            assertThat(eventCaptor.getValue().threadId()).isEqualTo(THREAD_ID);
        }

        @Test
        @DisplayName("sans trajet dédié attaché → aucune interaction avec announcementRepo")
        void declineCommission_withoutDedicatedTrip_skipsAnnouncementCleanup() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));

            service.declineCommission(TRAVELER_ID, THREAD_ID);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            verifyNoInteractions(announcementRepo);
        }

        @Test
        @DisplayName("renoncement après un débit réel → le remboursement passe par l'événement, jamais par un appel en ligne")
        void declineCommission_delegatesRefundToAfterCommitListener() {
            // settleCommission crée le PaymentIntent avec confirm=true et le persiste
            // quel que soit son statut. Le voyageur qui lance un règlement par carte,
            // valide sa 3DS dans son application bancaire (Stripe encaisse), ne revient
            // jamais dans dony (donc confirmCommission n'est jamais appelée) puis renonce,
            // verrait sinon Yadony garder sa commission pour un accord qu'il a refusé.
            //
            // Le remboursement ne doit PAS partir d'ici : cette transaction vient de
            // muter la ligne du fil et la détient. Une transaction REQUIRES_NEW qui
            // écrirait la même ligne bloquerait sur une connexion que l'appelant ne
            // libérera jamais, sans cycle visible pour PostgreSQL, donc sans détection
            // d'interblocage. C'est l'écouteur AFTER_COMMIT qui rembourse.
            thread.setCommissionStatus("REQUIRES_3DS");
            thread.setCommissionPaymentIntentId("pi_decline_after_charge");

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));

            service.declineCommission(TRAVELER_ID, THREAD_ID);

            verify(cashGatePort, never()).refundNegotiationCommissionIfCharged(any(), any());
            ArgumentCaptor<com.yadony.api.requests.event.NegotiationCommissionDeclinedEvent> captor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationCommissionDeclinedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().threadId()).isEqualTo(THREAD_ID);
            assertThat(captor.getValue().travelerId()).isEqualTo(TRAVELER_ID);
        }

        @Test
        @DisplayName("une offre concurrente encore active → la demande reste NEGOTIATING, pas de retour à OPEN")
        void declineCommission_withOtherActiveThread_keepsRequestNegotiating() {
            NegotiationThreadEntity rival = new NegotiationThreadEntity();
            rival.setPackageRequestId(REQUEST_ID);
            rival.setTravelerId(UUID.randomUUID());
            rival.setStatus(NegotiationThreadStatus.OPEN);

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            when(requestRepo.findByIdForUpdate(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, rival));

            service.declineCommission(TRAVELER_ID, THREAD_ID);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            assertThat(request.getStatus())
                .as("une negociation vivante subsiste, la demande ne repart pas de zero")
                .isEqualTo(PackageRequestStatus.NEGOTIATING);
        }
    }

    @Nested
    @DisplayName("openSurplus()")
    class OpenSurplusTests {

        private final UUID ANN_ID = UUID.randomUUID();
        private com.yadony.api.matching.AnnouncementEntity ann;
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupAnnAndThread() {
            ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTravelerId(TRAVELER_ID);
            ann.setLinkedPackageRequestId(REQUEST_ID); // dédié
            ann.setReservedKg(new BigDecimal("5"));
            ann.setAvailableKg(new BigDecimal("5"));
            ann.setTotalKg(new BigDecimal("5"));
            ann.setPricePerKg(new BigDecimal("16.00"));
            ann.setSurplusEligible(true);
            ann.setSurplusPublished(false);

            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            thread.setCurrentPriceEur(new BigDecimal("80"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
        }

        @Test
        @DisplayName("succès → availableKg=surplus, totalKg=reserved+surplus, pricePerKg=surplusPrice, surplusPublished")
        void openSurplus_success() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            when(threadRepo.findByTravelerAnnouncementIdAndStatus(ANN_ID, NegotiationThreadStatus.ACCEPTED))
                .thenReturn(Optional.of(thread));
            when(announcementRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.openSurplus(TRAVELER_ID, ANN_ID, new BigDecimal("8"), new BigDecimal("7"));

            assertThat(ann.getAvailableKg()).isEqualByComparingTo("8");
            assertThat(ann.getTotalKg()).isEqualByComparingTo("13"); // reserved 5 + surplus 8
            assertThat(ann.getPricePerKg()).isEqualByComparingTo("7");
            assertThat(ann.isSurplusPublished()).isTrue();
            verify(announcementRepo).save(ann);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(ANN_ID), eq("SURPLUS_OPENED"), eq(TRAVELER_ID), anyMap());
        }

        @Test
        @DisplayName("trajet dédié avion : réservé 5 + surplus 995 = 1 000 kg → 422 trip-capacity-too-high, rien d'écrit")
        void openSurplus_planeTotalAbove999_99_throws422() {
            ann.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            org.mockito.Mockito.lenient().when(threadRepo.findByTravelerAnnouncementIdAndStatus(
                    ANN_ID, NegotiationThreadStatus.ACCEPTED)).thenReturn(Optional.of(thread));

            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("995"), new BigDecimal("7")))
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("trip-capacity-too-high"));
            verify(announcementRepo, never()).save(any());
            assertThat(ann.isSurplusPublished()).isFalse();
        }

        @Test
        @DisplayName("trajet dédié route : réservé 5 + surplus 1 200 kg → ouvert")
        void openSurplus_road1200kg_accepted() {
            ann.setTransportMode(com.yadony.api.matching.TransportMode.CAR);
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            when(threadRepo.findByTravelerAnnouncementIdAndStatus(ANN_ID, NegotiationThreadStatus.ACCEPTED))
                .thenReturn(Optional.of(thread));
            when(announcementRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.openSurplus(TRAVELER_ID, ANN_ID, new BigDecimal("1200"), new BigDecimal("2"));

            assertThat(ann.getTotalKg()).isEqualByComparingTo("1205");
        }

        @Test
        @DisplayName("annonce introuvable → 404")
        void openSurplus_notFound_throws404() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("announcement/not-found");
        }

        @Test
        @DisplayName("caller ≠ voyageur → 403 negotiation/not-traveler")
        void openSurplus_notTraveler_throws403() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(UUID.randomUUID(), ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("negotiation/not-traveler");
            verify(announcementRepo, never()).save(any());
        }

        @Test
        @DisplayName("trajet non dédié (linkedPackageRequestId null) → 422 surplus/not-dedicated")
        void openSurplus_notDedicated_throws422() {
            ann.setLinkedPackageRequestId(null);
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/not-dedicated");
        }

        @Test
        @DisplayName("déjà publié → 409 surplus/already-open")
        void openSurplus_alreadyOpen_throws409() {
            ann.setSurplusPublished(true);
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/already-open");
        }

        @Test
        @DisplayName("surplusKg < 1 → 422 surplus/invalid-kg")
        void openSurplus_invalidKg_throws422() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("0.5"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/invalid-kg");
        }

        @Test
        @DisplayName("surplusKg null → 422 surplus/invalid-kg")
        void openSurplus_nullKg_throws422() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                null, new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/invalid-kg");
        }

        @Test
        @DisplayName("pricePerKg <= 0 → 422 surplus/invalid-price")
        void openSurplus_invalidPrice_throws422() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), BigDecimal.ZERO))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/invalid-price");
        }

        @Test
        @DisplayName("pricePerKg null → 422 surplus/invalid-price")
        void openSurplus_nullPrice_throws422() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/invalid-price");
        }

        @Test
        @DisplayName("aucun thread pour le trajet → 409 surplus/negotiation-not-accepted")
        void openSurplus_noThread_throws409() {
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            when(threadRepo.findByTravelerAnnouncementIdAndStatus(ANN_ID, NegotiationThreadStatus.ACCEPTED))
                .thenReturn(Optional.empty());
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/negotiation-not-accepted");
            verify(announcementRepo, never()).save(any());
        }

        @Test
        @DisplayName("thread non ACCEPTED → 409 surplus/negotiation-not-accepted")
        void openSurplus_threadNotAccepted_throws409() {
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            when(announcementRepo.findById(ANN_ID)).thenReturn(Optional.of(ann));
            when(threadRepo.findByTravelerAnnouncementIdAndStatus(ANN_ID, NegotiationThreadStatus.ACCEPTED))
                .thenReturn(Optional.empty());
            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, ANN_ID,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/negotiation-not-accepted");
            verify(announcementRepo, never()).save(any());
        }
    }

    @Nested
    @DisplayName("toResponse() — Modèle B champs calculés")
    class ToResponseModelBTests {

        @Test
        @DisplayName("grossPriceEur exposé = net * (1 + rate) — modèle B")
        void toResponse_exposesGrossPrice_modelB() {
            // Préparer un thread OPEN avec currentPriceEur (net) = 35
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrency("CAD");
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            // commission rate = 0.12 (already stubbed in @BeforeEach)

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            // Appeler toResponse directement
            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            // Asserter: grossPriceEur ≈ 39.20 (35 * 1.12)
            assertThat(response.grossPriceEur())
                .isNotNull()
                .isEqualByComparingTo("39.20");

            // paymentMethod is null (not set on entity)
            assertThat(response.paymentMethod()).isNull();
            assertThat(response.currency()).isEqualTo("CAD");
        }

        @Test
        @DisplayName("GP Pro : travelerGpPro et senderGpPro suivent les badges des comptes")
        void toResponse_exposesGpProBadges() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrency("EUR");
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
            UserEntity sender = new UserEntity();
            sender.setGpPro(true);
            when(userRepository.findById(request.getSenderId())).thenReturn(Optional.of(sender));
            traveler.setGpPro(false);

            NegotiationThreadResponse json = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);
            assertThat(json.travelerGpPro()).isFalse();
            assertThat(json.senderGpPro()).isTrue();

            traveler.setGpPro(true);
            NegotiationThreadResponse json2 = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);
            assertThat(json2.travelerGpPro()).isTrue();
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                .findAndRegisterModules().valueToTree(json2);
            assertThat(node.get("travelerGpPro").asBoolean()).isTrue();
            assertThat(node.get("senderGpPro").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("grille figée : commissionGridId reprend celle du fil, null sans grille")
        void toResponse_exposesFrozenCommissionGridId() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrency("EUR");
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
            when(userRepository.findById(request.getSenderId())).thenReturn(Optional.of(new UserEntity()));

            assertThat(service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null)
                .commissionGridId()).isNull();

            UUID gridId = UUID.randomUUID();
            thread.setCommissionGridId(gridId);
            anyThreadPricing();
            NegotiationThreadResponse json = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);
            assertThat(json.commissionGridId()).isEqualTo(gridId);
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .valueToTree(json).get("commissionGridId").asText()).isEqualTo(gridId.toString());
        }

        @Test
        @DisplayName("FLUTTER-Q4 : le brut suit le taux de la plateforme, puis le taux figé sur le fil")
        void toResponse_grossFollowsPlatformRateThenFrozenRate() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrency("USD");
            thread.setCurrentPriceEur(new BigDecimal("70.00"));
            thread.setRoundsCount((short) 3);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }
            request.setDepartureCity("New York City");
            request.setArrivalCity("Paris");
            request.setWeightKg(new BigDecimal("5"));

            // Réglage admin 4,99 % : l'app calcule les bulles avec ce taux, le débit aussi.
            when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.0499"));
            assertThat(service.toResponse(thread, List.of(), null, traveler, request, SENDER_ID, "Expéditeur", null)
                .grossPriceEur()).isEqualByComparingTo("73.49");

            // Une fois le taux figé (dépôt, promo), c'est lui qui prime.
            thread.setCommissionRate(new BigDecimal("0.025"));
            assertThat(service.toResponse(thread, List.of(), null, traveler, request, SENDER_ID, "Expéditeur", null)
                .grossPriceEur()).isEqualByComparingTo("71.75");
        }

        @Test
        @DisplayName("currentPriceEur null → grossPriceEur null (pas de NPE)")
        void toResponse_nullCurrentPrice_returnsNullGross() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(null); // prix non encore fixé
            thread.setRoundsCount((short) 0);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            // Ne doit pas lancer de NullPointerException
            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            assertThat(response.grossPriceEur()).isNull();
            assertThat(response.currentPriceEur()).isNull();
        }

        @Test
        @DisplayName("paymentMethod exposé depuis l'entité thread")
        void toResponse_exposesPaymentMethod() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("40"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.WAVE);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            assertThat(response.paymentMethod()).isEqualTo(com.yadony.api.payments.cash.PaymentMethod.WAVE);
        }

        @Test
        @DisplayName("linkedAnn KG_FREE → capacityUnit exposé dans linkedTrip ET travelerCapacityUnit")
        void toResponse_kgFree_exposesCapacityUnit() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            com.yadony.api.matching.AnnouncementEntity linkedAnn =
                new com.yadony.api.matching.AnnouncementEntity();
            linkedAnn.setDepartureCity("Paris");
            linkedAnn.setArrivalCity("Dakar");
            linkedAnn.setAvailableKg(new BigDecimal("1"));
            linkedAnn.setCapacityUnit(com.yadony.api.matching.CapacityUnit.KG_FREE);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(linkedAnn, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", linkedAnn);

            assertThat(response.linkedTrip()).isNotNull();
            assertThat(response.linkedTrip().capacityUnit()).isEqualTo("KG_FREE");
            assertThat(response.travelerCapacityUnit()).isEqualTo("KG_FREE");
        }

        @Test
        @DisplayName("linkedAnn null → travelerCapacityUnit null (fallback kg côté front)")
        void toResponse_nullLinkedAnn_nullCapacityUnit() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            assertThat(response.linkedTrip()).isNull();
            assertThat(response.travelerCapacityUnit()).isNull();
        }
    }

    @Nested
    @DisplayName("toResponse() — état et échéance de la commission cash (Task 7)")
    class ToResponseCommissionTests {

        @Test
        @DisplayName("thread AWAITING_COMMISSION → commissionStatus et commissionDeadline exposés")
        void toResponse_awaitingCommissionThread_exposesStatusAndDeadline() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            thread.setCommissionStatus("PENDING");
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            java.time.LocalDateTime lastActivityAt = java.time.LocalDateTime.now().minusMinutes(10);
            thread.setLastActivityAt(lastActivityAt);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            assertThat(response.status()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(response.commissionStatus()).isEqualTo("PENDING");
            // 120 min stubbé en @BeforeEach — même calcul que CommissionWindowExpiryRunner.
            assertThat(response.commissionDeadline()).isEqualTo(lastActivityAt.plusMinutes(120));
        }

        @Test
        @DisplayName("thread Stripe (hors AWAITING_COMMISSION) → commissionDeadline null")
        void toResponse_stripeThread_hasNoCommissionDeadline() {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.ACCEPTED);
            thread.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            NegotiationThreadResponse response = service.toResponse(
                thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", null);

            assertThat(response.commissionStatus()).isNull();
            assertThat(response.commissionDeadline()).isNull();
        }
    }

    // ─── Task 13 — tests supplémentaires pour couvrir listMine, listForRequest,
    //              finalizeAfterPayment happy-path, et NegotiationPaymentAuthorizedEvent ─────────

    @Nested
    @DisplayName("listMine() — threads du participant")
    class ListMineTests {

        @Test
        @DisplayName("listMine() retourne les threads de l'utilisateur avec toResponse mappé")
        void listMine_returnsThreadsForUser() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));

            when(threadRepo.findVisibleByParticipant(TRAVELER_ID)).thenReturn(List.of(thread));
            when(announcementRepo.findAllById(any())).thenReturn(List.of());
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler)); // reuse as sender

            List<com.yadony.api.requests.dto.NegotiationThreadResponse> result = service.listMine(TRAVELER_ID, false);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).currentPriceEur()).isEqualByComparingTo("30");
        }

        @Test
        @DisplayName("listMine() ignore les threads avec request ou traveler soft-deleted (retourne vide)")
        void listMine_skipsOrphanedThreads() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("25"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findVisibleByParticipant(TRAVELER_ID)).thenReturn(List.of(thread));
            when(announcementRepo.findAllById(any())).thenReturn(List.of());
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.empty()); // orphaned

            List<com.yadony.api.requests.dto.NegotiationThreadResponse> result = service.listMine(TRAVELER_ID, false);

            assertThat(result).isEmpty();
        }
    }

    @Nested
    @DisplayName("listForRequest() — threads d'une demande")
    class ListForRequestTests {

        @Test
        @DisplayName("listForRequest() retourne les threads quand le caller est le sender")
        void listForRequest_returnThreadsForSender() {
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("28"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, threadId);
            } catch (Exception e) { throw new RuntimeException(e); }

            request.setDepartureCity("Lyon");
            request.setArrivalCity("Abidjan");
            request.setWeightKg(new BigDecimal("3"));

            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread));
            when(announcementRepo.findAllById(any())).thenReturn(List.of());
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(threadId)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            List<com.yadony.api.requests.dto.NegotiationThreadResponse> result =
                service.listForRequest(SENDER_ID, REQUEST_ID);

            assertThat(result).hasSize(1);
        }

        @Test
        @DisplayName("listForRequest() throws 403 si le caller n'est pas le sender")
        void listForRequest_throwsForbiddenForNonSender() {
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.listForRequest(TRAVELER_ID, REQUEST_ID))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("forbidden");
        }

        @Test
        @DisplayName("listForRequest() throws 404 si la request n'existe pas")
        void listForRequest_throwsNotFoundForMissingRequest() {
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.listForRequest(SENDER_ID, REQUEST_ID))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-found");
        }
    }

    @Nested
    @DisplayName("finalizeAfterPayment() — chemin nominal")
    class FinalizeAfterPaymentHappyPathTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        @BeforeEach
        void setupThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 2);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }

            // Complet request details
            request.setRecipientName("Mamadou Diallo");
            request.setRecipientPhone("+221771234567");
            request.setPickupAddressLabel("10 rue de la Paix, Paris");
            request.setDeliveryAddressLabel("Plateau, Dakar");
            request.setDisclaimerSignedAt(java.time.LocalDateTime.now());
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
        }

        @Test
        @DisplayName("finalize avec détails complets → thread ACCEPTED, request ACCEPTED, event publié")
        void finalize_completeDetails_acceptsThread() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of()); // no competing
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            // thread.getTravelerAnnouncementId() is null → announcementRepo not called

            com.yadony.api.requests.dto.NegotiationThreadResponse result =
                service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_123");

            assertThat(result).isNotNull();
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);

            org.mockito.ArgumentCaptor<PackageRequestAcceptedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(PackageRequestAcceptedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            PackageRequestAcceptedEvent published = captor.getValue();
            assertThat(published.recipientName()).isEqualTo("Mamadou Diallo");
            assertThat(published.recipientPhone()).isEqualTo("+221771234567");
            assertThat(published.disclaimerSignedAt()).isEqualTo(request.getDisclaimerSignedAt());
        }

        @Test
        @DisplayName("D8 : l'événement d'acceptation porte la taille de la demande (et null sans taille)")
        void finalize_eventCarriesRequestItemSize() {
            request.setItemSize(com.yadony.api.matching.ItemSize.XL);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_123");

            org.mockito.ArgumentCaptor<PackageRequestAcceptedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(PackageRequestAcceptedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().itemSize()).isEqualTo(com.yadony.api.matching.ItemSize.XL);
        }

        @Test
        @DisplayName("l'événement d'acceptation porte la valeur du colis et la signature douane de la demande")
        void finalize_eventCarriesRequestParcelValue() {
            java.time.LocalDateTime ackAt = java.time.LocalDateTime.of(2026, 12, 1, 9, 0);
            request.setParcelValueAmount(new BigDecimal("750.00"));
            request.setParcelValueCurrency("EUR");
            request.setParcelValueEur(new BigDecimal("750.00"));
            request.setCustomsRiskAcknowledgedAt(ackAt);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_123");

            org.mockito.ArgumentCaptor<PackageRequestAcceptedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(PackageRequestAcceptedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            PackageRequestAcceptedEvent published = captor.getValue();
            assertThat(published.parcelValueAmount()).isEqualByComparingTo("750.00");
            assertThat(published.parcelValueCurrency()).isEqualTo("EUR");
            assertThat(published.parcelValueEur()).isEqualByComparingTo("750.00");
            assertThat(published.customsRiskAcknowledgedAt()).isEqualTo(ackAt);
        }

        @Test
        @DisplayName("finalize auto-rejette les threads concurrents OPEN/AWAITING_TRIP/AWAITING_PAYMENT et soft-delete leurs trajets dédiés orphelins")
        void finalize_autoRejectsCompetingThreads() {
            NegotiationThreadEntity competing = new NegotiationThreadEntity();
            competing.setPackageRequestId(REQUEST_ID);
            competing.setTravelerId(UUID.randomUUID());
            competing.setStatus(NegotiationThreadStatus.OPEN);
            competing.setCurrentPriceEur(new BigDecimal("40"));
            competing.setRoundsCount((short) 1);
            competing.setLastActivityAt(java.time.LocalDateTime.now());
            UUID competingId = UUID.randomUUID();
            UUID competingDedicatedAnnId = UUID.randomUUID();
            competing.setTravelerAnnouncementId(competingDedicatedAnnId);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competing, competingId);
            } catch (Exception e) { throw new RuntimeException(e); }

            com.yadony.api.matching.AnnouncementEntity competingDedicatedAnn =
                new com.yadony.api.matching.AnnouncementEntity();
            competingDedicatedAnn.setLinkedPackageRequestId(REQUEST_ID);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(competingDedicatedAnn, competingDedicatedAnnId);
            } catch (Exception e) { throw new RuntimeException(e); }

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of(thread, competing));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepo.findById(competingDedicatedAnnId)).thenReturn(Optional.of(competingDedicatedAnn));
            // thread.getTravelerAnnouncementId() is null → announcementRepo not called for the winner

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_456");

            assertThat(competing.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            assertThat(competingDedicatedAnn.getDeletedAt()).isNotNull();
            verify(announcementRepo).save(competingDedicatedAnn);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(competingDedicatedAnnId),
                eq("DEDICATED_TRIP_ORPHANED_ON_AUTO_REJECT"), eq(SENDER_ID), anyMap());
        }

        @Test
        @DisplayName("finalize throws 409 si le thread n'est pas en AWAITING_PAYMENT")
        void finalize_wrongStatus_throws409() {
            thread.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-awaiting-payment");
        }

        @Test
        @DisplayName("finalize throws 403 si le caller n'est pas le sender")
        void finalize_nonSender_throws403() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() -> service.finalizeAfterPayment(TRAVELER_ID, THREAD_ID, "pi_x"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("not-thread-participant");
        }

        @Test
        @DisplayName("finalize avec un mode de paiement non autorisé par la demande → 422")
        void finalize_chosenMethodNotAccepted_throws422() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            assertThatThrownBy(() ->
                    service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x", PaymentMethod.CASH))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("payment-method/not-accepted");
        }

        @Test
        @DisplayName("finalize avec un mode hors du SET fournissable par le voyageur (availablePaymentMethods) → 422")
        void finalize_chosenMethodNotInAvailableSet_throws422() {
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            // Voyageur non onboardé Stripe : seul CASH est réellement fournissable,
            // bien que STRIPE reste accepté par la demande.
            thread.setAvailablePaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            thread.setPaymentMethod(null);

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            org.springframework.web.server.ResponseStatusException ex = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x", PaymentMethod.STRIPE));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatusCode());
            assertEquals("payment-method/not-in-available-set", ex.getReason());
        }

        @Test
        @DisplayName("finalize STRIPE ne libère JAMAIS l'escrow carte (choisir STRIPE n'est pas une bascule)")
        void finalize_chosenMethodStripe_neverReleasesEscrow() {
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            thread.setPaymentMethod(PaymentMethod.CASH);

            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            // Mode final STRIPE → /checkout vérifie l'escrow online (jamais de libération).
            when(escrowPort.verifyNegotiationEscrow(THREAD_ID, "pi_real_override")).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_override", PaymentMethod.STRIPE);

            // Le mode retenu est STRIPE ; la branche cash (commission) n'est PAS déclenchée
            // et surtout l'escrow carte de l'expéditeur n'est JAMAIS annulé (sécurité escrow).
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.STRIPE);
            org.mockito.Mockito.verifyNoInteractions(cashGatePort);
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
        }
    }

    @Nested
    @DisplayName("checkout() — vérification de l'escrow online (anti-bypass paiement)")
    class CheckoutEscrowVerificationTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        private void setId(Object entity, UUID id) {
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(entity, id);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @BeforeEach
        void setupAwaitingPaymentThread() {
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 2);
            thread.setPaymentMethod(PaymentMethod.STRIPE);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            setId(thread, THREAD_ID);

            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            request.setRecipientName("Mamadou Diallo");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
        }

        @Test
        @DisplayName("PaymentIntent non vérifié par Stripe → 422, thread reste AWAITING_PAYMENT, aucun event")
        void checkout_stripeUnverifiedEscrow_throws422_doesNotFinalize() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.verifyNegotiationEscrow(THREAD_ID, "x")).thenReturn(false);

            assertThatThrownBy(() ->
                    service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "x", PaymentMethod.STRIPE))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("escrow-not-verified");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            assertThat(request.getStatus()).isNotEqualTo(PackageRequestStatus.ACCEPTED);
            verify(eventPublisher, never()).publishEvent(any(PackageRequestAcceptedEvent.class));
        }

        @Test
        @DisplayName("PaymentIntent vérifié (requires_capture) → thread ACCEPTED + event")
        void checkout_stripeVerifiedEscrow_finalizes() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(escrowPort.verifyNegotiationEscrow(THREAD_ID, "pi_real_ok")).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_real_ok", PaymentMethod.STRIPE);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            verify(eventPublisher).publishEvent(any(PackageRequestAcceptedEvent.class));
        }

        @Test
        @DisplayName("switch vers CASH → libère l'escrow Stripe puis suspend en AWAITING_COMMISSION (ne finalise plus)")
        void checkout_switchToCash_releasesEscrowThenAwaitsCommission() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "CASH", PaymentMethod.CASH);

            verify(escrowPort).releaseEscrowForMethodSwitch(THREAD_ID);
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.CASH);
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("switch vers CASH mais escrow Stripe impossible à libérer → 409, pas de bascule ni de finalize")
        void checkout_switchToCash_releaseFails_throws409() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(false);

            assertThatThrownBy(() ->
                    service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "CASH", PaymentMethod.CASH))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("escrow-release-failed");

            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.STRIPE); // pas de bascule
            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_PAYMENT);
            verifyNoInteractions(cashGatePort);
            verify(eventPublisher, never()).publishEvent(any(PackageRequestAcceptedEvent.class));
        }

        @Test
        @DisplayName("webhook (3-arg) finalise un thread STRIPE sans appeler escrowPort (déjà vérifié par Stripe)")
        void webhookFinalize_stripe_doesNotCallEscrowPort() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_webhook");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            verifyNoInteractions(escrowPort);
        }
    }

    @Nested
    @DisplayName("finalizeInternal() — modèle SET (thread.paymentMethod null post-linking)")
    class SetModelFinalizeTests {

        private final UUID THREAD_ID = UUID.randomUUID();
        private NegotiationThreadEntity thread;

        private void setId(Object entity, UUID id) {
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(entity, id);
            } catch (Exception e) { throw new RuntimeException(e); }
        }

        @BeforeEach
        void setupPostLinkingThread() {
            // Forme RÉELLE post-trip-linking : le voyageur ne fixe plus de mode → paymentMethod
            // null, et le SET fournissable est persisté sur le thread.
            thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            thread.setCurrentPriceEur(new BigDecimal("35"));
            thread.setRoundsCount((short) 2);
            thread.setPaymentMethod(null);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            setId(thread, THREAD_ID);

            request.setRecipientName("Mamadou Diallo");
            request.setRecipientPhone("+221771234567");
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
        }

        private void stubFinalizeCollaborators() {
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            // Lenient : seuls les scénarios STRIPE (qui scellent via sealAcceptedThread)
            // exercent findByPackageRequestId/requestRepo.save — les scénarios CASH
            // suspendent en AWAITING_COMMISSION sans y toucher.
            lenient().when(threadRepo.findByPackageRequestId(REQUEST_ID)).thenReturn(List.of());
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            lenient().when(requestRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
        }

        @Test
        @DisplayName("1. webhook STRIPE (chosenMethod null, paymentMethod null, SET={STRIPE}) → ACCEPTED en STRIPE, pas de release")
        void webhookStripe_postLinking_finalizesToStripe() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            thread.setAvailablePaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            stubFinalizeCollaborators();

            // Chemin webhook (3-arg) : le sender a déjà payé (carte autorisée), Stripe a émis
            // amount_capturable_updated. Le thread DOIT finaliser malgré paymentMethod null.
            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_webhook_set");

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.ACCEPTED);
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.STRIPE);
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
            verify(eventPublisher).publishEvent(any(PackageRequestAcceptedEvent.class));
        }

        @Test
        @DisplayName("2. checkout STRIPE (chosenMethod STRIPE, paymentMethod null, SET={STRIPE}) → ACCEPTED, escrow vérifié, jamais libéré")
        void checkoutStripe_postLinking_verifiesEscrowNeverReleases() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            thread.setAvailablePaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE));
            stubFinalizeCollaborators();
            when(escrowPort.verifyNegotiationEscrow(THREAD_ID, "pi_sync_set")).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_sync_set", PaymentMethod.STRIPE);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.ACCEPTED);
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.STRIPE);
            // L'escrow live du sender NE DOIT JAMAIS être annulé sur un checkout STRIPE.
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
            verify(escrowPort).verifyNegotiationEscrow(THREAD_ID, "pi_sync_set");
        }

        @Test
        @DisplayName("3. checkout CASH (chosenMethod CASH, paymentMethod null, SET={CASH}) → AWAITING_COMMISSION, aucun prélèvement")
        void checkoutCash_postLinking_awaitsCommission() {
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            thread.setAvailablePaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            stubFinalizeCollaborators();
            // Pas d'escrow carte en vol → release no-op (true).
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "CASH", PaymentMethod.CASH);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.CASH);
            assertThat(request.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("4. bascule STRIPE→CASH (chosenMethod CASH, SET={STRIPE,CASH}) → CASH, release appelé UNE fois, AWAITING_COMMISSION")
        void switchStripeToCash_postLinking_releasesEscrowOnce() {
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            thread.setAvailablePaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            stubFinalizeCollaborators();
            // Le sender avait initié un escrow carte puis choisi cash → hold carte annulé.
            when(escrowPort.releaseEscrowForMethodSwitch(THREAD_ID)).thenReturn(true);

            service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "CASH", PaymentMethod.CASH);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AWAITING_COMMISSION);
            assertThat(thread.getPaymentMethod()).isEqualTo(PaymentMethod.CASH);
            verify(escrowPort, times(1)).releaseEscrowForMethodSwitch(THREAD_ID);
            verifyNoInteractions(cashGatePort);
        }

        @Test
        @DisplayName("5. Task 5 préservée : SET={CASH}, chosenMethod STRIPE → 422 not-in-available-set")
        void chosenMethodNotInSet_postLinking_throws422() {
            request.setAcceptedPaymentMethods(
                java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            thread.setAvailablePaymentMethods(java.util.EnumSet.of(PaymentMethod.CASH));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.finalizeAfterPayment(SENDER_ID, THREAD_ID, "pi_x", PaymentMethod.STRIPE));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatusCode());
            assertEquals("payment-method/not-in-available-set", ex.getReason());
            verify(escrowPort, never()).releaseEscrowForMethodSwitch(any());
        }
    }

    // ========== AvatarUrl in NegotiationThreadResponse ==========

    @Nested
    @DisplayName("toResponse() — photo URLs")
    class PhotoUrlTests {

        private final UUID THREAD_ID = UUID.randomUUID();

        private NegotiationThreadEntity buildThread() {
            NegotiationThreadEntity t = new NegotiationThreadEntity();
            t.setPackageRequestId(REQUEST_ID);
            t.setTravelerId(TRAVELER_ID);
            t.setStatus(NegotiationThreadStatus.OPEN);
            t.setCurrentPriceEur(new BigDecimal("30"));
            t.setRoundsCount((short) 1);
            t.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(t, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
            return t;
        }

        @Test
        @DisplayName("travelerPhotoUrl mappé depuis UserEntity du voyageur")
        void toResponse_travelerPhotoUrl_isMapped() {
            traveler.setAvatarUrl("https://cdn.example.com/traveler.jpg");
            request.setNegotiable(true);
            NegotiationThreadEntity thread = buildThread();

            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler)); // sender returns same user

            var response = service.getById(SENDER_ID, THREAD_ID);

            assertThat(response.travelerPhotoUrl()).isEqualTo("https://cdn.example.com/traveler.jpg");
        }

        @Test
        @DisplayName("senderPhotoUrl mappé depuis UserEntity de l'expéditeur")
        void toResponse_senderPhotoUrl_isMapped() {
            UserEntity sender = new UserEntity();
            sender.setAvatarUrl("https://cdn.example.com/sender.jpg");
            request.setNegotiable(true);
            NegotiationThreadEntity thread = buildThread();

            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            var response = service.getById(SENDER_ID, THREAD_ID);

            assertThat(response.senderPhotoUrl()).isEqualTo("https://cdn.example.com/sender.jpg");
            // FLUTTER-7K/7M : le voyageur ouvre le profil de l'expéditeur depuis l'en-tête
            assertThat(response.senderId()).isEqualTo(SENDER_ID);
        }

        @Test
        @DisplayName("sender introuvable → senderPhotoUrl null")
        void toResponse_senderNotFound_senderPhotoUrlNull() {
            request.setNegotiable(true);
            NegotiationThreadEntity thread = buildThread();

            when(config.maxNegotiationRounds()).thenReturn(5);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            var response = service.getById(SENDER_ID, THREAD_ID);

            assertThat(response.senderPhotoUrl()).isNull();
        }
    }

    @Nested
    @DisplayName("nudge()")
    class NudgeTests {

        private final UUID THREAD_ID = UUID.randomUUID();

        private NegotiationThreadEntity buildThread(NegotiationThreadStatus status,
                                                     java.time.LocalDateTime lastActivityAt,
                                                     java.time.LocalDateTime lastNudgeAt) {
            NegotiationThreadEntity t = new NegotiationThreadEntity();
            t.setPackageRequestId(REQUEST_ID);
            t.setTravelerId(TRAVELER_ID);
            t.setStatus(status);
            t.setCurrentPriceEur(new BigDecimal("30"));
            t.setRoundsCount((short) 1);
            t.setLastActivityAt(lastActivityAt);
            t.setLastNudgeAt(lastNudgeAt);
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(t, THREAD_ID);
            } catch (Exception e) { throw new RuntimeException(e); }
            return t;
        }

        @Test
        @DisplayName("caller ni sender ni traveler => 403")
        void nudge_nonParticipant_throws403() {
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.OPEN,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            UUID stranger = UUID.randomUUID();
            var ex = assertThrows(ResponseStatusException.class, () -> service.nudge(stranger, THREAD_ID));

            assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
            assertThat(ex.getReason()).isEqualTo("negotiation/not-thread-participant");
        }

        @Test
        @DisplayName("status AWAITING_PAYMENT => 409 nudge/not-active")
        void nudge_statusNotOpenOrAwaitingTrip_throws409NotActive() {
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.AWAITING_PAYMENT,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            var ex = assertThrows(ResponseStatusException.class, () -> service.nudge(SENDER_ID, THREAD_ID));

            assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
            assertThat(ex.getReason()).isEqualTo("nudge/not-active");
        }

        @Test
        @DisplayName("caller est celui qui doit agir (voyageur en AWAITING_TRIP) => 409 nudge/not-your-wait")
        void nudge_callerIsTheOneWhoMustAct_throws409NotYourWait() {
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.AWAITING_TRIP,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            // Le voyageur doit agir en AWAITING_TRIP -> il ne peut pas relancer.
            var ex = assertThrows(ResponseStatusException.class, () -> service.nudge(TRAVELER_ID, THREAD_ID));

            assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
            assertThat(ex.getReason()).isEqualTo("nudge/not-your-wait");
        }

        @Test
        @DisplayName("lastActivityAt il y a 20 min => 409 nudge/too-early")
        void nudge_beforeOneHour_throws409TooEarly() {
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.AWAITING_TRIP,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(20), null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            // Le sender attend (le voyageur doit agir) mais l'activité est trop récente.
            var ex = assertThrows(ResponseStatusException.class, () -> service.nudge(SENDER_ID, THREAD_ID));

            assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
            assertThat(ex.getReason()).isEqualTo("nudge/too-early");
        }

        @Test
        @DisplayName("lastNudgeAt il y a 20 min => 429 nudge/rate-limited")
        void nudge_rateLimited_throws429() {
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.AWAITING_TRIP,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2),
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(20));
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));

            var ex = assertThrows(ResponseStatusException.class, () -> service.nudge(SENDER_ID, THREAD_ID));

            assertEquals(HttpStatus.TOO_MANY_REQUESTS, ex.getStatusCode());
            assertThat(ex.getReason()).isEqualTo("nudge/rate-limited");
        }

        @Test
        @DisplayName("succès : notifie la partie qui attend, set lastNudgeAt, garde lastActivityAt, canNudge=false")
        void nudge_success_notifiesOtherParty_setsLastNudgeAt_keepsLastActivityAt() {
            java.time.LocalDateTime oldActivity =
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2);
            NegotiationThreadEntity thread = buildThread(NegotiationThreadStatus.AWAITING_TRIP, oldActivity, null);
            when(threadRepo.findById(THREAD_ID)).thenReturn(Optional.of(thread));
            lenient().when(requestRepo.findById(REQUEST_ID)).thenReturn(Optional.of(request));
            when(messageRepo.findByThreadIdOrderByCreatedAtAsc(THREAD_ID)).thenReturn(List.of());
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(threadRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(config.maxNegotiationRounds()).thenReturn(5);

            var response = service.nudge(SENDER_ID, THREAD_ID);

            ArgumentCaptor<com.yadony.api.requests.event.NegotiationNudgeSentEvent> eventCaptor =
                ArgumentCaptor.forClass(com.yadony.api.requests.event.NegotiationNudgeSentEvent.class);
            verify(eventPublisher).publishEvent(eventCaptor.capture());
            var publishedEvent = eventCaptor.getValue();
            assertThat(publishedEvent.toUserId()).isEqualTo(TRAVELER_ID);
            assertThat(publishedEvent.fromUserId()).isEqualTo(SENDER_ID);
            assertThat(publishedEvent.threadId()).isEqualTo(THREAD_ID);
            verify(auditService).log(eq("NEGOTIATION_THREAD"), eq(THREAD_ID), eq("NUDGE_SENT"), eq(SENDER_ID), any());
            assertThat(thread.getLastNudgeAt()).isNotNull();
            assertThat(thread.getLastActivityAt()).isEqualTo(oldActivity);
            assertThat(response.canNudge()).isFalse();
        }
    }

    @Nested
    @DisplayName("assertTravelerAnnouncementActive() — Lot B (correction 2, round 2)")
    class AssertTravelerAnnouncementActiveTests {

        @Test
        @DisplayName("annonce REMOVED_BY_ADMIN → 422 announcement/not-active, avant tout appel escrow")
        void removedByAdmin_throwsUnprocessableEntity() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.REMOVED_BY_ADMIN);
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(e -> {
                        var rse = (org.springframework.web.server.ResponseStatusException) e;
                        assertThat(rse.getStatusCode())
                                .isEqualTo(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(rse.getReason()).isEqualTo("announcement/not-active");
                    });
        }

        @Test
        @DisplayName("annonce ACTIVE → aucune exception")
        void active_doesNotThrow() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatCode(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .doesNotThrowAnyException();
        }

        // Feedback FLUTTER-44 : un trajet parti reste ACTIVE, et le voyageur pouvait
        // encore régler sa commission après la date du voyage.
        @Test
        @DisplayName("remise passée → 409 handover-deadline-passed")
        void handoverDeadlinePassed_throwsConflict() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setTimezone("Africa/Bamako");
            ann.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneId.of("Africa/Bamako")).minusHours(1));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(e -> {
                        var rse = (org.springframework.web.server.ResponseStatusException) e;
                        assertThat(rse.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                        assertThat(rse.getReason()).isEqualTo("handover-deadline-passed");
                    });
        }

        @Test
        @DisplayName("remise à venir → aucune exception")
        void handoverDeadlineAhead_doesNotThrow() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            ann.setTimezone("Africa/Bamako");
            ann.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneId.of("Africa/Bamako")).plusHours(1));
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatCode(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("sans date limite de remise : départ d'hier → 409, départ du jour → accepté")
        void noHandoverDeadline_fallsBackOnDepartureDate() {
            java.time.ZoneId paris = java.time.ZoneId.of("Europe/Paris");
            com.yadony.api.matching.AnnouncementEntity yesterday = new com.yadony.api.matching.AnnouncementEntity();
            yesterday.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            yesterday.setDepartureDate(java.time.LocalDate.now(paris).minusDays(1));
            com.yadony.api.matching.AnnouncementEntity today = new com.yadony.api.matching.AnnouncementEntity();
            today.setStatus(com.yadony.api.matching.AnnouncementStatus.ACTIVE);
            today.setDepartureDate(java.time.LocalDate.now(paris));
            UUID yesterdayId = UUID.randomUUID();
            UUID todayId = UUID.randomUUID();
            when(announcementRepo.findById(yesterdayId)).thenReturn(Optional.of(yesterday));
            when(announcementRepo.findById(todayId)).thenReturn(Optional.of(today));

            assertThatThrownBy(() -> service.assertTravelerAnnouncementActive(yesterdayId))
                    .hasMessageContaining("handover-deadline-passed");
            assertThatCode(() -> service.assertTravelerAnnouncementActive(todayId))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("travelerAnnouncementId null (fil pas encore lié à un trajet) → no-op")
        void nullAnnouncementId_doesNotThrow() {
            assertThatCode(() -> service.assertTravelerAnnouncementActive(null))
                    .doesNotThrowAnyException();
            verifyNoInteractions(announcementRepo);
        }

        // Important (revue round 3, décision utilisateur) : FULL ne doit PAS être bloqué —
        // un trajet partagé peut légitimement se remplir entre l'attachement du fil et son
        // paiement (autre expéditeur payé entretemps). La garde initiale (!= ACTIVE) était
        // trop large et aurait cassé ce chemin fonctionnel.
        @Test
        @DisplayName("annonce FULL → aucune exception (trajet partagé légitimement rempli)")
        void full_doesNotThrow() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.FULL);
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatCode(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("annonce CANCELLED → 422 announcement/not-active (sortie du marché)")
        void cancelled_throwsUnprocessableEntity() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.CANCELLED);
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(e -> assertThat(((org.springframework.web.server.ResponseStatusException) e).getReason())
                            .isEqualTo("announcement/not-active"));
        }

        @Test
        @DisplayName("annonce COMPLETED → 422 announcement/not-active (sortie du marché)")
        void completed_throwsUnprocessableEntity() {
            UUID announcementId = UUID.randomUUID();
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setStatus(com.yadony.api.matching.AnnouncementStatus.COMPLETED);
            when(announcementRepo.findById(announcementId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.assertTravelerAnnouncementActive(announcementId))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(e -> assertThat(((org.springframework.web.server.ResponseStatusException) e).getReason())
                            .isEqualTo("announcement/not-active"));
        }
    }

    /** PROD-1R : la date limite d'un trajet dédié est écrite en UTC, plus en heure murale. */
    @Nested
    @DisplayName("dedicatedHandoverDeadline — date limite d'un trajet dédié en UTC")
    class DedicatedHandoverDeadlineUtc {

        @Test
        @DisplayName("Paris en été : départ 20:30 locale → 18:30 UTC")
        void parisSummer() {
            assertThat(NegotiationService.dedicatedHandoverDeadline(
                    LocalDate.of(2026, 10, 19), java.time.LocalTime.of(20, 30), "Europe/Paris"))
                .isEqualTo(java.time.LocalDateTime.of(2026, 10, 19, 18, 30));
        }

        @Test
        @DisplayName("Toronto (UTC-4) : départ 22:00 locale → 02:00 UTC le lendemain")
        void toronto() {
            assertThat(NegotiationService.dedicatedHandoverDeadline(
                    LocalDate.of(2026, 10, 19), java.time.LocalTime.of(22, 0), "America/Toronto"))
                .isEqualTo(java.time.LocalDateTime.of(2026, 10, 20, 2, 0));
        }

        @Test
        @DisplayName("Dakar (UTC+0), sans heure : 23:59 locale = 23:59 UTC")
        void dakarWithoutTime() {
            assertThat(NegotiationService.dedicatedHandoverDeadline(
                    LocalDate.of(2026, 10, 19), null, "Africa/Dakar"))
                .isEqualTo(java.time.LocalDateTime.of(2026, 10, 19, 23, 59));
        }

        @Test
        @DisplayName("la date limite écrite n'est pas close avant l'heure : 18:30Z ouverte à 16:33Z")
        void notClosedEarly() {
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setTimezone("Europe/Paris");
            ann.setHandoverDeadline(NegotiationService.dedicatedHandoverDeadline(
                    LocalDate.of(2026, 10, 19), java.time.LocalTime.of(20, 30), "Europe/Paris"));
            assertThat(NegotiationService.isTripHandoverOver(ann, java.time.Instant.parse("2026-10-19T16:33:00Z"))).isFalse();
            assertThat(NegotiationService.isTripHandoverOver(ann, java.time.Instant.parse("2026-10-19T18:31:00Z"))).isTrue();
        }
    }

    @Nested
    @DisplayName("Fil de négociation : mode de transport servi tel quel (lot 3, BA7)")
    class ThreadTransportModeTests {

        private NegotiationThreadResponse respond(com.yadony.api.matching.AnnouncementEntity linkedAnn) {
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setPackageRequestId(REQUEST_ID);
            thread.setTravelerId(TRAVELER_ID);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            thread.setCurrentPriceEur(new BigDecimal("30"));
            thread.setRoundsCount((short) 1);
            thread.setLastActivityAt(java.time.LocalDateTime.now());
            try {
                var idField = com.yadony.api.common.BaseEntity.class.getDeclaredField("id");
                idField.setAccessible(true);
                idField.set(thread, UUID.randomUUID());
            } catch (Exception e) { throw new RuntimeException(e); }
            request.setDepartureCity("Paris");
            request.setArrivalCity("Dakar");
            request.setWeightKg(new BigDecimal("5"));
            return service.toResponse(thread, List.of(), null, traveler, request, TRAVELER_ID, "Expéditeur", linkedAnn);
        }

        private com.yadony.api.matching.AnnouncementEntity tripWithMode(com.yadony.api.matching.TransportMode mode) {
            com.yadony.api.matching.AnnouncementEntity ann = new com.yadony.api.matching.AnnouncementEntity();
            ann.setDepartureCity("Paris");
            ann.setArrivalCity("Dakar");
            ann.setAvailableKg(new BigDecimal("5"));
            ann.setTransportMode(mode);
            return ann;
        }

        @Test
        @DisplayName("thread_exposesRequestMode : la demande fixe le mode, il l'emporte sur celui du trajet lié")
        void thread_exposesRequestMode() {
            request.setTransportMode(com.yadony.api.matching.TransportMode.BOAT);

            NegotiationThreadResponse response = respond(tripWithMode(com.yadony.api.matching.TransportMode.PLANE));

            assertThat(response.transportMode()).isEqualTo("BOAT");
        }

        @Test
        @DisplayName("thread_anyRequest_exposesOfferMode : demande « peu importe », le mode du trajet lié est servi")
        void thread_anyRequest_exposesOfferMode() {
            request.setTransportMode(null);

            NegotiationThreadResponse response = respond(tripWithMode(com.yadony.api.matching.TransportMode.CAR));

            assertThat(response.transportMode()).isEqualTo("CAR");
        }

        @Test
        @DisplayName("thread_noMode_null : ni mode de demande ni trajet lié, null, jamais l'avion")
        void thread_noMode_null() {
            request.setTransportMode(null);

            assertThat(respond(null).transportMode()).isNull();
            assertThat(respond(tripWithMode(null)).transportMode()).isNull();
        }

        @Test
        @DisplayName("la clé transportMode est toujours sérialisée, null compris")
        void thread_nullMode_keyStillSerialized() throws Exception {
            request.setTransportMode(null);

            String json = new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                .writeValueAsString(respond(null));

            assertThat(json).contains("\"transportMode\":null");
        }
    }

    @Nested
    @DisplayName("Trajet dédié bateau au m³ (lot 3, BA7)")
    class DedicatedBoatTripTests {

        private com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest boatPayload(
                LocalDate departure, LocalDate arrival, LocalDate arrivalMax) {
            return new com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest(
                departure, null, null,
                new com.yadony.api.matching.dto.AddressDto("Port de Marseille", 43.3, 5.35),
                new com.yadony.api.matching.dto.AddressDto("Port de Dakar", 14.68, -17.43),
                "Conteneur groupé",
                java.util.List.of("vetements"), java.util.List.of(),
                false, arrival, null, arrivalMax);
        }

        private void boatRequest(String volumeM3) {
            request.setDepartureCity("Marseille");
            request.setArrivalCity("Dakar");
            request.setDesiredDate(LocalDate.now().plusDays(10));
            request.setDateToleranceDays((short) 2);
            request.setWeightKg(new BigDecimal("40"));
            request.setCurrency("EUR");
            request.setTransportMode(com.yadony.api.matching.TransportMode.BOAT);
            request.setVolumeM3(volumeM3 == null ? null : new BigDecimal(volumeM3));
            request.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
        }

        private com.yadony.api.matching.AnnouncementEntity build(BigDecimal price,
                com.yadony.api.requests.dto.NegotiationCreateDedicatedTripRequest payload) {
            return service.buildDedicatedTripAnnouncement(request, traveler, price, payload);
        }

        @Test
        @DisplayName("dedicatedBoatTrip_copiesRequestVolume : volume de la demande, prix au m³ dérivé, aucun kilo")
        void dedicatedBoatTrip_copiesRequestVolume() {
            boatRequest("0.800");
            LocalDate departure = request.getDesiredDate();

            var ann = build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(30)));

            assertThat(ann.getTransportMode()).isEqualTo(com.yadony.api.matching.TransportMode.BOAT);
            assertThat(ann.getVolumeCapacityM3()).isEqualByComparingTo("0.800");
            assertThat(ann.getAvailableVolumeM3()).isEqualByComparingTo("0.800");
            // 500 / 0,8 = 625 : le prix du fil (offre totale) divisé par le volume.
            assertThat(ann.getPricePerM3()).isEqualByComparingTo("625.00");
            assertThat(ann.isPricedPerM3()).isTrue();
            assertThat(ann.getAvailableKg()).isNull();
            assertThat(ann.getTotalKg()).isNull();
            assertThat(ann.getPricePerKg()).isNull();
            assertThat(ann.getPricePerKgEur()).isNull();
            assertThat(ann.getReservedKg()).isEqualByComparingTo("0");
            assertThat(ann.getArrivalDate()).isEqualTo(departure.plusDays(20));
            assertThat(ann.getArrivalDateMax()).isEqualTo(departure.plusDays(30));
            assertThat(ann.getLinkedPackageRequestId()).isEqualTo(REQUEST_ID);
            assertThat(ann.getCurrency()).isEqualTo("EUR");
        }

        @Test
        @DisplayName("prix au m³ arrondi à 2 décimales (HALF_UP) et jamais sous 0,01")
        void dedicatedBoatTrip_pricePerM3_roundedAndFloored() {
            boatRequest("3.000");
            LocalDate departure = request.getDesiredDate();
            var payload = boatPayload(departure, departure.plusDays(20), departure.plusDays(30));

            // 100 / 3 = 33,333... → 33,33 ; 0,01 / 64 → 0 → plancher 0,01.
            assertThat(build(new BigDecimal("100"), payload).getPricePerM3()).isEqualByComparingTo("33.33");
            boatRequest("64.000");
            assertThat(build(new BigDecimal("0.01"), payload).getPricePerM3()).isEqualByComparingTo("0.01");
        }

        @Test
        @DisplayName("dedicatedBoatTrip_withoutArrivalMax_422 : fourchette d'arrivée obligatoire (arrival-range-invalid)")
        void dedicatedBoatTrip_withoutArrivalMax_422() {
            boatRequest("0.800");
            LocalDate departure = request.getDesiredDate();

            assertThatThrownBy(() -> build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), null)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("arrival-range-invalid");
                });
        }

        @Test
        @DisplayName("fin de fourchette avant le début ou au-delà de départ + 120 j : 422")
        void dedicatedBoatTrip_invalidRange_422() {
            boatRequest("0.800");
            LocalDate departure = request.getDesiredDate();

            assertThatThrownBy(() -> build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(10))))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("arrival-range-invalid"));
            assertThatThrownBy(() -> build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(121))))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("arrival-too-far"));
        }

        @Test
        @DisplayName("demande sans volume : 422 boat-dimensions-required")
        void dedicatedBoatTrip_requestWithoutVolume_422() {
            boatRequest(null);
            LocalDate departure = request.getDesiredDate();

            assertThatThrownBy(() -> build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(30))))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("boat-dimensions-required");
                });
        }

        @Test
        @DisplayName("hors bateau, la fourchette envoyée est ignorée : trajet au kilo, pas de volume")
        void dedicatedPlaneTrip_ignoresBoatFields() {
            boatRequest("0.800");
            request.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
            LocalDate departure = request.getDesiredDate();

            var ann = build(new BigDecimal("80"), boatPayload(departure, departure, departure.plusDays(30)));

            assertThat(ann.getArrivalDateMax()).isNull();
            assertThat(ann.getVolumeCapacityM3()).isNull();
            assertThat(ann.getPricePerM3()).isNull();
            assertThat(ann.isPricedPerM3()).isFalse();
            assertThat(ann.getTotalKg()).isEqualByComparingTo("40");
            assertThat(ann.getPricePerKg()).isEqualByComparingTo("2.00");
        }

        @Test
        @DisplayName("très petit volume et prix convenu élevé : prix au m³ dérivé > NUMERIC(10,2) → 422 volume-price-too-high")
        void dedicatedBoatTrip_derivedPricePerM3BeyondNumeric_422() {
            boatRequest("0.001");
            LocalDate departure = request.getDesiredDate();

            // 100 000 / 0,001 = 100 000 000 au m³ : un centime au-delà de 99 999 999,99.
            assertThatThrownBy(() -> build(new BigDecimal("100000"),
                    boatPayload(departure, departure.plusDays(20), departure.plusDays(30))))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("volume-price-too-high");
                });
        }

        @Test
        @DisplayName("prix au m³ dérivé exactement à la borne technique (99 999 999,99) : accepté")
        void dedicatedBoatTrip_derivedPricePerM3AtBound_accepted() {
            boatRequest("0.001");
            LocalDate departure = request.getDesiredDate();

            var ann = build(new BigDecimal("99999.99999"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(30)));

            assertThat(ann.getPricePerM3()).isEqualByComparingTo("99999999.99");
        }

        @Test
        @DisplayName("openSurplus d'un trajet dédié au m³ : 422 surplus/volume-trip-unsupported, rien d'écrit")
        void openSurplus_perM3Trip_refused() {
            boatRequest("0.800");
            LocalDate departure = request.getDesiredDate();
            var ann = build(new BigDecimal("500"),
                boatPayload(departure, departure.plusDays(20), departure.plusDays(30)));
            ann.setTravelerId(TRAVELER_ID);
            UUID annId = UUID.randomUUID();
            when(announcementRepo.findById(annId)).thenReturn(Optional.of(ann));

            assertThatThrownBy(() -> service.openSurplus(TRAVELER_ID, annId,
                new BigDecimal("8"), new BigDecimal("7")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("surplus/volume-trip-unsupported");

            verify(announcementRepo, never()).save(any());
        }
    }
}
