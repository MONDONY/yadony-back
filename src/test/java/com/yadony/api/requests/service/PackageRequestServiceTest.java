package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.favorites.FavoriteTargetType;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.RequestsConfig;
import com.yadony.api.requests.dto.PackageRequestCompleteDetailsRequest;
import com.yadony.api.requests.dto.PackageRequestCreateRequest;
import com.yadony.api.requests.dto.PackageRequestSearchResponse;
import com.yadony.api.requests.entity.*;
import com.yadony.api.requests.event.NegotiationCancelledEvent;
import com.yadony.api.requests.event.PackageRequestCreatedEvent;
import com.yadony.api.requests.repository.NegotiationThreadRepository;
import com.yadony.api.requests.repository.PackageRequestRepository;
import com.yadony.api.requests.specification.PackageRequestSpecifications;
import com.yadony.api.settings.UserBusinessPrefsEntity;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.mockito.ArgumentCaptor;
import org.assertj.core.api.ThrowableAssert;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PackageRequestServiceTest {

    @Mock private PackageRequestRepository repository;
    @Mock private UserRepository userRepository;
    @Mock private com.yadony.api.payments.currency.ExchangeRateService exchangeRateService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private AuditService auditService;
    @Mock private RequestsConfig config;
    @Mock private NegotiationThreadRepository threadRepository;
    @Mock private com.yadony.api.city.CityRepository cityRepository;
    @Mock private StorageService storageService;
    @Mock private PackageRequestPhotoService photoService;
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private ActiveCurrencyResolver activeCurrencyResolver;

    @org.junit.jupiter.api.BeforeEach
    void stubDefaultActiveCurrency() {
        org.mockito.Mockito.lenient()
                .when(activeCurrencyResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn("EUR");
        org.mockito.Mockito.lenient()
                .when(activeCurrencyResolver.resolveDisplay(org.mockito.ArgumentMatchers.any()))
                .thenReturn("EUR");
    }
    @Mock private com.yadony.api.matching.MatchingService matchingService;
    @Mock private com.yadony.api.matching.AnnouncementRepository announcementRepository;
    @Mock private com.yadony.api.common.CommissionRateResolver commissionRateResolver;
    /** Masquage mutuel : par défaut le mock ne masque rien (assertVisible ne lève pas). */
    @Mock private com.yadony.api.common.BlockVisibility blockVisibility;
    @Mock private PackageRequestInsightService insightService;
    @Mock private TravelerNegotiationLookup negotiationLookup;
    @Mock private com.yadony.api.common.commission.CommissionGridService commissionGridService;
    @Mock private com.yadony.api.matching.TransportModeGuard transportModeGuard;
    /** Taux de change de la vraie règle douane : l'euro se convertit sans lecture, les autres devises sont bouchonnées. */
    @Mock private com.yadony.api.payments.currency.ExchangeRateLookup exchangeRateLookup;
    /** Real record (not mocked) — threshold-days=3 mirrors application-test.yml (yadony.urgency.threshold-days). */
    private final YadonyConfigProperties yadonyConfig =
            new YadonyConfigProperties(null, null, new YadonyConfigProperties.Urgency(3), null);
    private PackageRequestService service;

    private UserEntity sender;
    private final UUID SENDER_ID = UUID.randomUUID();

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private static void setId(Object entity, UUID id) {
        try {
            Class<?> c = entity.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("id");
                    f.setAccessible(true);
                    f.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @BeforeEach
    void setup() {
        sender = new UserEntity();
        setId(sender, SENDER_ID);
        sender.setKycStatus(KycStatus.VERIFIED);
        // Default commission rate = 12% — lenient because only create-related tests use it
        lenient().when(commissionRateResolver.globalRate()).thenReturn(new BigDecimal("0.12"));
        // Pass-through for presigned avatar URLs
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));
        // Aucune photo par défaut (les mappers appellent activePhotos ou activePhotosBatch)
        lenient().when(photoService.activePhotos(any())).thenReturn(List.of());
        lenient().when(photoService.activePhotosBatch(any())).thenReturn(java.util.Map.of());
        // Default batch stubs for search (batch API used by search/searchNearMe)
        lenient().when(userRepository.findAllById(any())).thenReturn(List.of(sender));
        lenient().when(cityRepository.findByNamesIgnoreCaseBatch(any())).thenReturn(java.util.Map.of());
        // Real mapper wired to the same mocks so SearchTests assertions remain valid
        PackageRequestSearchMapper realMapper = new PackageRequestSearchMapper(
                userRepository, cityRepository, storageService, photoService,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                commissionGridService);
        service = serviceWithProEnabled(realMapper, true);
    }

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    /**
     * Le feature flag PRO decide si les quotas des comptes standard s'appliquent : offre
     * ouverte par defaut ici (comportement historique), fermee pour les tests dedies.
     */
    private com.yadony.api.config.PlatformSettingsService settings;

    private PackageRequestService serviceWithProEnabled(PackageRequestSearchMapper mapper, boolean proEnabled) {
        return new PackageRequestService(
                repository, userRepository, eventPublisher, auditService, config,
                threadRepository, cityRepository, storageService, photoService, favoriteRepository, activeCurrencyResolver,
                exchangeRateService, mapper, matchingService,
                yadonyConfig, announcementRepository, commissionRateResolver,
                settings = com.yadony.api.config.PlatformSettingsTestFactory.withProEnabled(proEnabled),
                blockVisibility, TestMessages.resolver(), insightService, negotiationLookup,
                commissionGridService, transportModeGuard,
                // Vraie règle de valeur du colis (seuil 500 €), branchée sur un taux de change bouchonné.
                new com.yadony.api.common.customs.CustomsValuePolicy(
                        new com.yadony.api.payments.currency.ExchangeRateService(exchangeRateLookup)));
    }

    // ========== Task 12: create() tests ==========

    @Nested @DisplayName("create() — happy path")
    class CreateHappyPath {
        @Test @DisplayName("création : le pays choisi est enregistré, un code inexploitable est ignoré")
        void create_storesTheChosenCountry() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            service.create(SENDER_ID, new PackageRequestCreateRequest(
                "Saint-Denis", "Dakar", LocalDate.now().plusDays(10), 3,
                new BigDecimal("8"), "electronique", "desc", new BigDecimal("56.00"), null, null, null, true,
                EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null, null, null, null, null,
                null, null, null, null, null, null, "fr", "Sénégal"));

            org.mockito.ArgumentCaptor<PackageRequestEntity> captor =
                org.mockito.ArgumentCaptor.forClass(PackageRequestEntity.class);
            verify(repository).save(captor.capture());
            PackageRequestEntity saved = captor.getValue();
            assertThat(saved.getDepartureCountryCode()).isEqualTo("FR");
            assertThat(saved.getArrivalCountryCode()).isNull();
        }

        @Test @DisplayName("création valide → persist + event PackageRequestCreatedEvent + audit log")
        void create_valid_persistsAndPublishesEvent() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            PackageRequestCreateRequest req = validRequest();
            var response = service.create(SENDER_ID, req);

            assertThat(response.status()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(response.departureCity()).isEqualTo("Paris");
            verify(eventPublisher).publishEvent(any(PackageRequestCreatedEvent.class));
            // Détection automatique d'envoi d'argent : la description part après le commit.
            verify(eventPublisher).publishEvent(any(
                com.yadony.api.requests.event.PackageRequestDescriptionSubmittedEvent.class));
            verify(auditService).log(eq("PACKAGE_REQUEST"), any(UUID.class), eq("CREATED"), eq(SENDER_ID), anyMap());
        }

        @Test @DisplayName("création sans date (« Date flexible ») → date et tolérance nulles, event + 0 en sortie")
        void create_withoutDesiredDate_persistsFlexibleRequest() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            when(repository.save(captor.capture())).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar", null, null,
                new BigDecimal("5"), "vetements", null, new BigDecimal("30.00"),
                null, null, null, true, EnumSet.of(PaymentMethod.STRIPE),
                List.of(), null, null, null);
            var response = service.create(SENDER_ID, req);

            assertThat(captor.getValue().getDesiredDate()).isNull();
            assertThat(captor.getValue().getDateToleranceDays()).isNull();
            assertThat(response.desiredDate()).isNull();
            assertThat(response.dateToleranceDays()).isZero();
            assertThat(response.status()).isEqualTo(PackageRequestStatus.OPEN);
            ArgumentCaptor<PackageRequestCreatedEvent> event = ArgumentCaptor.forClass(PackageRequestCreatedEvent.class);
            verify(eventPublisher).publishEvent(event.capture());
            assertThat(event.getValue().desiredDate()).isNull();
        }

        @Test @DisplayName("création avec date mais sans tolérance → tolérance par défaut 2 jours")
        void create_withDateWithoutTolerance_defaultsToTwoDays() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            when(repository.save(captor.capture())).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });
            LocalDate date = LocalDate.now().plusDays(10);

            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar", date, null,
                new BigDecimal("5"), "vetements", null, new BigDecimal("30.00"),
                null, null, null, true, EnumSet.of(PaymentMethod.STRIPE),
                List.of(), null, null, null);
            service.create(SENDER_ID, req);

            assertThat(captor.getValue().getDesiredDate()).isEqualTo(date);
            assertThat(captor.getValue().getDateToleranceDays()).isEqualTo((short) 2);
        }

        @Test @DisplayName("resolveDateTolerance : sans date → null, quelle que soit la tolérance reçue")
        void resolveDateTolerance_ignoresToleranceWithoutDate() {
            assertThat(PackageRequestService.resolveDateTolerance(null, 5)).isNull();
            assertThat(PackageRequestService.resolveDateTolerance(LocalDate.now(), 5)).isEqualTo((short) 5);
            assertThat(PackageRequestService.resolveDateTolerance(LocalDate.now(), null)).isEqualTo((short) 2);
        }

        // La devise borne les rails : une demande en francs CFA n'enregistre jamais la carte,
        // sinon le fil de négociation la propose et le paiement échoue au dernier moment.
        @Test @DisplayName("création en XOF déclarant la carte → carte retirée, espèces gardées")
        void create_cfaCurrency_dropsTheCard() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            when(repository.save(captor.capture())).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            service.create(SENDER_ID, new PackageRequestCreateRequest(
                "Paris", "Dakar",
                LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements",
                "Cadeau pour ma mère", new BigDecimal("28.00"), null,
                "10e arr", "Plateau",
                true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null, null, "XOF"));

            assertThat(captor.getValue().getCurrency()).isEqualTo("XOF");
            assertThat(captor.getValue().getAcceptedPaymentMethods()).containsExactly(PaymentMethod.CASH);
        }

        @Test @DisplayName("création → attache les photoKeys via replacePhotos(reqId, sender, keys)")
        void create_attachesPhotoKeys() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            UUID reqId = UUID.randomUUID();
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, reqId);
                return e;
            });

            List<String> keys = List.of("package_requests/" + SENDER_ID + "/1.jpg",
                                        "package_requests/" + SENDER_ID + "/2.jpg");
            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("5"), "vetements", null, new BigDecimal("28.00"),
                null, null, null, true, EnumSet.of(PaymentMethod.STRIPE), keys, null);

            service.create(SENDER_ID, req);

            verify(photoService).replacePhotos(reqId, SENDER_ID, keys);
        }

        @Test @DisplayName("promoCode fourni → persisté normalisé (trim + upper), validation différée au paiement")
        void create_withPromoCode_persistsNormalized() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("5"), "vetements", null, new BigDecimal("28.00"),
                null, null, null, true, EnumSet.of(PaymentMethod.STRIPE), List.of(),
                null, " welcome6 ");

            service.create(SENDER_ID, req);

            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            verify(repository).save(captor.capture());
            assertThat(captor.getValue().getPromoCode()).isEqualTo("WELCOME6");
        }

        @Test @DisplayName("promoCode absent → null persisté (pas de code promo requis)")
        void create_withoutPromoCode_persistsNull() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            service.create(SENDER_ID, validRequest());

            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            verify(repository).save(captor.capture());
            assertThat(captor.getValue().getPromoCode()).isNull();
        }
    }

    @Nested @DisplayName("quote() — devis budget transparent (avant tout voyageur)")
    class QuoteTests {
        @Test @DisplayName("sans promo — commission au taux de base, net dérivé du budget")
        void quote_noPromo_baseRate() {
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID))).thenReturn(new BigDecimal("0.05"));

            var quote = service.quote(SENDER_ID, new BigDecimal("40.00"), null, null);

            assertThat(quote.totalEur()).isEqualByComparingTo("40.00");
            assertThat(quote.rate()).isEqualByComparingTo("0.05");
            assertThat(quote.commissionEur()).isEqualByComparingTo("1.90");
            assertThat(quote.netEur()).isEqualByComparingTo("38.10");
            assertThat(quote.promoApplied()).isFalse();
        }

        @Test @DisplayName("promo valide — commission toujours au taux de base, net du voyageur augmente")
        void quote_validPromo_increasesNet() {
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID))).thenReturn(new BigDecimal("0.12"));
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID), eq("WELCOME6")))
                .thenReturn(new BigDecimal("0.06"));

            var quote = service.quote(SENDER_ID, new BigDecimal("40.00"), "WELCOME6", null);

            assertThat(quote.rate()).isEqualByComparingTo("0.12"); // base, jamais affecté
            assertThat(quote.commissionEur()).isEqualByComparingTo("4.29"); // 40 - 40/1.12
            assertThat(quote.totalEur()).isEqualByComparingTo("40.00"); // budget fixe
            assertThat(quote.netEur()).isEqualByComparingTo("37.74"); // 40/1.06 > 40/1.12
            assertThat(quote.promoApplied()).isTrue();
            assertThat(quote.promoLabel()).contains("6 % de réduction");
        }

        @Test @DisplayName("promo en part des frais, sans grille — libellé en part des frais (6 % sur 12 % = 50 %)")
        void quote_feeCode_labelIsTheShareOfFees() {
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID))).thenReturn(new BigDecimal("0.12"));
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID), eq("MERCI")))
                .thenReturn(new BigDecimal("0.06"));
            when(commissionRateResolver.promoKind("MERCI", SENDER_ID))
                .thenReturn(Optional.of(com.yadony.api.promo.PromoDiscountKind.COMMISSION_PERCENT));

            var quote = service.quote(SENDER_ID, new BigDecimal("40.00"), "MERCI", null);

            assertThat(quote.promoLabel()).isEqualTo("Code MERCI : 50 % de réduction sur les frais Yadony");
        }

        @Test @DisplayName("promo valide, requête anglaise — libellé traduit")
        void quote_validPromo_englishRequest_returnsEnglishLabel() {
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID))).thenReturn(new BigDecimal("0.12"));
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID), eq("welcome")))
                .thenReturn(new BigDecimal("0.07"));
            TestMessages.requestWithAcceptLanguage("en");

            var quote = service.quote(SENDER_ID, new BigDecimal("40.00"), "welcome", null);

            assertThat(quote.promoLabel()).isEqualTo("Code WELCOME: 5% off");
        }

        @Test @DisplayName("promo invalide — propage l'exception")
        void quote_invalidPromo_propagates() {
            when(commissionRateResolver.resolve(isNull(), eq(SENDER_ID), eq("BADCODE")))
                .thenThrow(new com.yadony.api.common.YadonyBusinessException(
                    HttpStatus.NOT_FOUND, "promo-not-found", "Promo Not Found", "Introuvable"));

            assertThatThrownBy(() -> service.quote(SENDER_ID, new BigDecimal("40.00"), "BADCODE", null))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);
        }
    }

    @Nested @DisplayName("create() — validation errors")
    class CreateValidationErrors {
        @Test @DisplayName("KYC non vérifié → 403")
        void create_kycNotVerified_throws403() {
            sender.setKycStatus(KycStatus.PENDING);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> service.create(SENDER_ID, validRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("kyc/not-verified");
        }

        @Test @DisplayName("departure == arrival → 422")
        void create_sameCorridor_throws422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Paris",
                LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements",
                null, null, null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE)
            , List.of(), null);

            assertThatThrownBy(() -> service.create(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("invalid-corridor");
        }

        @Test @DisplayName("limite atteinte (10 requests OPEN) → 409")
        void create_atOpenLimit_throws409() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(10L);

            assertThatThrownBy(() -> service.create(SENDER_ID, validRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("max-open-reached");
        }

        @Test @DisplayName("acceptedPaymentMethods contient WAVE → 422 mobile money retiré")
        void create_waveAccepted_throws422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar",
                LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements",
                null, null, null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.WAVE)
            , List.of(), null);

            assertThatThrownBy(() -> service.create(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("mobile-money-payment-retired");
        }

        @Test @DisplayName("acceptedPaymentMethods contient ORANGE_MONEY → 422 mobile money retiré")
        void create_orangeMoneyAccepted_throws422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar",
                LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements",
                null, null, null, null, null,
                true, EnumSet.of(PaymentMethod.ORANGE_MONEY)
            , List.of(), null);

            assertThatThrownBy(() -> service.create(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("mobile-money-payment-retired");
        }

        // Le budget se borne dans la devise de la demande : 560 € de référence, soit
        // 367 335 F CFA. Avant, le DTO plafonnait à 560 quelle que soit la devise, et
        // 560 F CFA valent 0,85 € : aucune demande en franc CFA ne passait.
        @Test @DisplayName("budget au-dessus du plafond de la devise (EUR) → 422 request/budget-out-of-bounds")
        void create_budgetAboveEurCeiling_throws422() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);

            assertThatThrownBy(() -> service.create(SENDER_ID, requestWithBudget("600.00", "EUR")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/budget-out-of-bounds");
        }

        @Test @DisplayName("budget au-dessus du plafond de la devise (XOF) → 422 request/budget-out-of-bounds")
        void create_budgetAboveXofCeiling_throws422() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);

            assertThatThrownBy(() -> service.create(SENDER_ID, requestWithBudget("400000", "XOF")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/budget-out-of-bounds");
        }

        @Test @DisplayName("budget de 30 000 F CFA (au-dessus du chiffre 560, sous le plafond XOF) → accepté")
        void create_xofBudgetAboveEurFigure_isAccepted() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            ArgumentCaptor<PackageRequestEntity> captor = ArgumentCaptor.forClass(PackageRequestEntity.class);
            when(repository.save(captor.capture())).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });

            service.create(SENDER_ID, requestWithBudget("30000", "XOF"));

            assertThat(captor.getValue().getCurrency()).isEqualTo("XOF");
            // net = 30 000 / 1,12
            assertThat(captor.getValue().getTargetPriceEur()).isEqualByComparingTo("26785.71");
        }

        @Test @DisplayName("desired_date > 90j → 422")
        void create_desiredDateTooFar_throws422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar",
                LocalDate.now().plusDays(95), 2,
                new BigDecimal("5"), "vetements",
                null, null, null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE)
            , List.of(), null);

            assertThatThrownBy(() -> service.create(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("date-too-far");
        }

        @Test @DisplayName("photoUrl legacy = URL absolue → 422 (anti-injection contenu externe)")
        void create_photoUrlAbsolute_throws422() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            // photoUrl (arg 9) = URL externe arbitraire : doit être rejetée avant
            // persistance (sinon pixel de tracking / phishing affiché dans le feed).
            PackageRequestCreateRequest req = new PackageRequestCreateRequest(
                "Paris", "Dakar",
                LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements",
                "desc", new BigDecimal("30.00"), "https://evil.example/pixel.gif",
                "10e arr", "Plateau",
                true, EnumSet.of(PaymentMethod.STRIPE)
            , List.of(), null);

            assertThatThrownBy(() -> service.create(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("invalid-photo-url");
            verify(repository, never()).save(any(PackageRequestEntity.class));
        }
    }

    // ========== Task 5: createAndReturnEntity() — derived size, forced PLANE, gross→net, negotiable ==========

    @Nested @DisplayName("createAndReturnEntity() — avion forcé, taille dérivée, gross→net, négociable")
    class CreateAndReturnEntityTests {

        @Test @DisplayName("23kg → LARGE, transport=PLANE, net=gross/1.12, negotiable propagé")
        void create_derivesSize_forcesAvion_storesNetFromGross() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("23"), "Médicaments", "desc",
                new BigDecimal("39.20"), null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null);

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, req);

            assertThat(saved.getParcelSize()).isEqualTo(ParcelSize.LARGE);   // 23 kg → LARGE
            assertThat(saved.getTransportMode()).isEqualTo(TransportMode.PLANE);
            assertThat(saved.getTargetPriceEur()).isEqualByComparingTo("35.00"); // 39.20 / 1.12
            assertThat(saved.isNegotiable()).isTrue();
        }

        private void stubCreateSaves() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        @Test @DisplayName("sans mode (anciennes apps) → PLANE")
        void create_withoutMode_isPlane() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, requestWithMode(null));

            assertThat(saved.getTransportMode()).isEqualTo(TransportMode.PLANE);
            verify(transportModeGuard).assertRequestModeAllowed(TransportMode.PLANE);
        }

        @Test @DisplayName("« ANY » (peu importe) → mode nul en base")
        void create_any_storesNull() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, requestWithMode("ANY"));

            assertThat(saved.getTransportMode()).isNull();
            verify(transportModeGuard).assertRequestModeAllowed(null);
        }

        @Test @DisplayName("BOAT avec le bateau éteint → le garde lève 422, rien n'est enregistré")
        void create_boat_whenBoatDisabled_throws422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            doThrow(new com.yadony.api.common.YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "transport-mode-disabled", "Mode de transport indisponible", "bateau"))
                .when(transportModeGuard).assertRequestModeAllowed(TransportMode.BOAT);

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, requestWithMode("BOAT")))
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled"));
            verify(repository, never()).save(any());
        }

        @Test @DisplayName("CAR avec la route ouverte → mode CAR enregistré")
        void create_car_whenRoadEnabled_storesCar() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, requestWithMode("CAR"));

            assertThat(saved.getTransportMode()).isEqualTo(TransportMode.CAR);
            verify(transportModeGuard).assertRequestModeAllowed(TransportMode.CAR);
        }

        @Test @DisplayName("resolveRequestedMode : null → PLANE, ANY → null, sinon valueOf")
        void resolveRequestedMode_rules() {
            assertThat(PackageRequestService.resolveRequestedMode(null)).isEqualTo(TransportMode.PLANE);
            assertThat(PackageRequestService.resolveRequestedMode("ANY")).isNull();
            assertThat(PackageRequestService.resolveRequestedMode("TRAIN")).isEqualTo(TransportMode.TRAIN);
        }

        @Test @DisplayName("grille en vigueur → son id est figé sur la demande à la création")
        void packageRequestCreate_freezesGrid() {
            UUID gridId = UUID.randomUUID();
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(commissionGridService.current()).thenReturn(Optional.of(
                new com.yadony.api.common.commission.CommissionGrid(
                    gridId, java.time.LocalDateTime.MIN, List.of(), java.util.Map.of())));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, validRequest());

            assertThat(saved.getCommissionGridId()).isEqualTo(gridId);
        }

        @Test @DisplayName("aucune grille en vigueur → la demande reste sans grille (chemin hérité)")
        void packageRequestCreate_noGrid_null() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(commissionGridService.current()).thenReturn(Optional.empty());

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, validRequest());

            assertThat(saved.getCommissionGridId()).isNull();
        }

        @Test @DisplayName("devise business CAD de l'expéditeur → assignée à la demande")
        void create_assignsCurrencyFromSenderBusinessPrefs() {
            UserBusinessPrefsEntity prefs = new UserBusinessPrefsEntity();
            prefs.setUserId(SENDER_ID);
            prefs.setCurrencyCode("CAD");
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(activeCurrencyResolver.resolve(SENDER_ID)).thenReturn(prefs.getCurrencyCode());
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, validRequest());

            assertThat(saved.getCurrency()).isEqualTo("CAD");
            verify(activeCurrencyResolver).resolve(SENDER_ID);
        }

        @Test @DisplayName("sans business prefs → fallback EUR après lookup repository")
        void create_defaultsToEurWhenSenderHasNoBusinessPrefs() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(activeCurrencyResolver.resolve(SENDER_ID)).thenReturn("EUR");
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, validRequest());

            assertThat(saved.getCurrency()).isEqualTo("EUR");
            verify(activeCurrencyResolver).resolve(SENDER_ID);
        }

        @Test @DisplayName("devise choisie explicitement (USD) → prévaut sur celle du portefeuille")
        void create_explicitCurrency_overridesResolvedCurrency() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, requestWithCurrency("USD"));

            assertThat(saved.getCurrency()).isEqualTo("USD");
            verify(activeCurrencyResolver, never()).resolve(any());
        }

        @Test @DisplayName("devise absente de la requête → repli sur ActiveCurrencyResolver (comportement historique)")
        void create_noCurrencyInRequest_fallsBackToResolver() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(activeCurrencyResolver.resolve(SENDER_ID)).thenReturn("CAD");
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, requestWithCurrency(null));

            assertThat(saved.getCurrency()).isEqualTo("CAD");
            verify(activeCurrencyResolver).resolve(SENDER_ID);
        }

        @Test @DisplayName("devise hors catalogue → 422 currency-unsupported")
        void create_unsupportedCurrency_throws422() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, requestWithCurrency("JPY")))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .satisfies(ex -> assertThat(((com.yadony.api.common.YadonyBusinessException) ex).getErrorCode())
                    .isEqualTo("currency-unsupported"));

            verify(repository, never()).save(any());
        }

        // C2 : normalisation à l'écriture — un client pas à jour envoie un libellé/code
        // legacy, la demande doit être persistée avec le libellé canonique.
        @Test @DisplayName("contentCategory legacy ('Hi-fi') → persisté normalisé ('Téléphone & électronique')")
        void create_legacyContentCategory_isNormalizedOnWrite() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("5"), "Hi-fi, Téléphone", "desc",
                new BigDecimal("28.00"), null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, req);

            assertThat(saved.getContentCategory()).isEqualTo("Téléphone & électronique");
        }

        @Test @DisplayName("budget null + non négociable → 422 target-price-required")
        void create_firmPrice_requiresBudget() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("6"), "Médicaments", null,
                null /* pas de budget */, null, null, null,
                false /* non négociable */, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("target-price-required");
        }

        @Test @DisplayName("budget null + négociable → 422 target-price-required")
        void create_negotiablePrice_requiresBudget() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(5), 2,
                new BigDecimal("6"), "Médicaments", null,
                null, null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("target-price-required");
        }
    }

    // ========== Task 13: getById() / findMine() / cancel() / completeDetails() tests ==========

    @Nested @DisplayName("getById() — ownership")
    class GetByIdTests {

        @Test @DisplayName("sender owner → OK")
        void getById_owner_returnsResponse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);

            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(SENDER_ID, entity.getId());
            assertThat(resp.id()).isEqualTo(entity.getId());
        }

        @Test
        @DisplayName("le détail porte les pays des deux villes, même avec un budget converti")
        void getById_convertedBudget_keepsCountryCodes() {
            UUID viewer = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDepartureCity("Paris, France");
            entity.setArrivalCity("Thiès");
            entity.setCurrency("XOF");
            when(settings.nearbyPackageMatchEnabled()).thenReturn(true);
            entity.setTargetPriceEur(new java.math.BigDecimal("65596"));
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(announcementRepository.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            when(announcementRepository.findCountryCodeByCityName("Thiès")).thenReturn(Optional.of("SN"));
            when(activeCurrencyResolver.resolveDisplay(viewer)).thenReturn("EUR");
            when(exchangeRateService.convert(any(java.math.BigDecimal.class),
                org.mockito.ArgumentMatchers.eq("XOF"), org.mockito.ArgumentMatchers.eq("EUR")))
                .thenReturn(new java.math.BigDecimal("100.00"));

            var resp = service.getById(viewer, entity.getId());

            assertThat(resp.departureCountryCode()).isEqualTo("FR");
            assertThat(resp.arrivalCountryCode()).isEqualTo("SN");
            assertThat(resp.convertedDisplayPrice()).isEqualByComparingTo("100.00");
        }

        @Test
        @DisplayName("réglage éteint : le détail ne porte pas les pays, l'app ne propose que les trajets exacts")
        void getById_settingOff_hidesCountryCodes() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDepartureCountryCode("FR");
            entity.setArrivalCountryCode("SN");
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(SENDER_ID, entity.getId());

            assertThat(resp.departureCountryCode()).isNull();
            assertThat(resp.arrivalCountryCode()).isNull();
        }

        @Test
        @DisplayName("ville absente du référentiel : pays nul, le détail s'ouvre")
        void getById_unknownCity_leavesCountryNull() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setArrivalCity("Villeinconnue");
            when(settings.nearbyPackageMatchEnabled()).thenReturn(true);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            assertThat(service.getById(SENDER_ID, entity.getId()).arrivalCountryCode()).isNull();
        }

        @Test
        @DisplayName("voyageur EUR sur demande XOF → budget converti « environ » joint au détail")
        void getById_readerInEur_getsConvertedBudget() {
            UUID viewer = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setCurrency("XOF");
            entity.setTargetPriceEur(new java.math.BigDecimal("65596"));
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(activeCurrencyResolver.resolveDisplay(viewer)).thenReturn("EUR");
            when(exchangeRateService.convert(any(java.math.BigDecimal.class), org.mockito.ArgumentMatchers.eq("XOF"), org.mockito.ArgumentMatchers.eq("EUR")))
                .thenReturn(new java.math.BigDecimal("100.00"));

            var resp = service.getById(viewer, entity.getId());

            assertThat(resp.targetPriceEur()).isEqualByComparingTo("65596");
            assertThat(resp.convertedDisplayPrice()).isEqualByComparingTo("100.00");
            assertThat(resp.convertedCurrency()).isEqualTo("EUR");
        }

        @Test @DisplayName("photos non vides → photos[] présignées + photoUrl = 1ère")
        void getById_withPhotos_exposesPhotosAndDerivesPhotoUrl() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(photoService.activePhotos(entity.getId())).thenReturn(List.of(
                new com.yadony.api.requests.dto.PackageRequestPhotoResponse(UUID.randomUUID(), "package_requests/s/1.jpg", "https://signed/1"),
                new com.yadony.api.requests.dto.PackageRequestPhotoResponse(UUID.randomUUID(), "package_requests/s/2.jpg", "https://signed/2")));

            var resp = service.getById(SENDER_ID, entity.getId());

            assertThat(resp.photos()).hasSize(2);
            assertThat(resp.photoUrl()).isEqualTo("https://signed/1");
        }

        @Test @DisplayName("voyageur avec offre active → viewerThreadId + statut exposés")
        void getById_travelerWithActiveThread_exposesViewerThread() {
            UUID traveler = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            UUID threadId = UUID.randomUUID();
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setId(thread, threadId);
            thread.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepository.findActiveByPackageRequestIdAndTravelerId(entity.getId(), traveler))
                .thenReturn(Optional.of(thread));

            var resp = service.getById(traveler, entity.getId());

            assertThat(resp.viewerThreadId()).isEqualTo(threadId);
            assertThat(resp.viewerThreadStatus()).isEqualTo("OPEN");
        }

        @Test @DisplayName("la fiabilité de l'expéditeur n'est plus servie, ni au voyageur ni au propriétaire")
        void getById_senderIncidentCount_notExposed() throws Exception {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            com.yadony.api.auth.UserEntity owner = new com.yadony.api.auth.UserEntity();
            owner.setSenderCancellationCount(1);
            owner.setSenderHandoverIncidentCount(1);
            // lenient : getById relit aussi le lecteur (capacités de paiement).
            org.mockito.Mockito.lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(owner));

            var mapper = com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
            assertThat(mapper.valueToTree(service.getById(UUID.randomUUID(), entity.getId()))
                .has("senderIncidentCount")).isFalse();
            assertThat(mapper.valueToTree(service.getById(SENDER_ID, entity.getId()))
                .has("senderIncidentCount")).isFalse();
        }

        @Test @DisplayName("grille figée : commissionGridId reprend celle de la demande, null sans grille")
        void getById_exposesFrozenCommissionGridId() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            org.mockito.Mockito.lenient().when(userRepository.findById(SENDER_ID))
                .thenReturn(Optional.of(new com.yadony.api.auth.UserEntity()));

            assertThat(service.getById(UUID.randomUUID(), entity.getId()).commissionGridId()).isNull();

            UUID gridId = UUID.randomUUID();
            entity.setCommissionGridId(gridId);
            assertThat(service.getById(UUID.randomUUID(), entity.getId()).commissionGridId()).isEqualTo(gridId);
        }

        @Test @DisplayName("propriétaire → pas de viewerThreadId")
        void getById_owner_noViewerThread() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(SENDER_ID, entity.getId());

            assertThat(resp.viewerThreadId()).isNull();
        }

        /**
         * Contrepartie du masquage de {@code promoCode} : il ne doit toucher QUE les tiers.
         *
         * <p>Sans ce test, quelqu'un qui durcirait le masquage demain casserait l'écran
         * d'édition du propriétaire, dont le formulaire se pré-remplit avec ce code, sans que
         * rien ne l'en avertisse. Les tests de non-fuite ne vérifient que l'absence.
         *
         * <p>Écrit ici et non dans {@code PackageRequestControllerIT} : ce dernier pose un
         * {@code @MockBean PackageRequestService}, donc {@code toResponse} n'y tourne jamais et
         * un test y aurait vérifié un mock. Ici le vrai service s'exécute.
         */
        @Test @DisplayName("propriétaire → reçoit toujours son propre promoCode")
        void getById_owner_stillReceivesOwnPromoCode() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setPromoCode("BIENVENUE10");
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(SENDER_ID, entity.getId());

            assertThat(resp.promoCode())
                .as("le code pré-remplit l'édition de son propriétaire, il doit lui rester servi")
                .isEqualTo("BIENVENUE10");
        }

        /** Le pendant négatif, au même endroit : un tiers ne l'obtient jamais. */
        @Test @DisplayName("voyageur tiers → promoCode masqué")
        void getById_thirdParty_promoCodeHidden() {
            UUID autre = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setPromoCode("BIENVENUE10");
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(autre, entity.getId());

            assertThat(resp.promoCode())
                .as("un code à usages comptés ne suit pas la consultation d'une demande")
                .isNull();
        }

        @Test @DisplayName("non-participant, demande OPEN → OK (consultable publiquement)")
        void getById_nonParticipant_openRequest_returnsResponse() {
            UUID OTHER = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), OTHER))
                .thenReturn(false);

            var resp = service.getById(OTHER, entity.getId());
            assertThat(resp.id()).isEqualTo(entity.getId());
        }

        @Test
        @DisplayName("visiteur versable en XOF : une demande XOF acceptant MOBILE_MONEY l'expose")
        void getById_viewerWithXofAccount_seesMobileMoney() {
            UUID viewer = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setCurrency("XOF");
            entity.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), viewer))
                .thenReturn(false);
            UserEntity viewerUser = new UserEntity();
            viewerUser.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            viewerUser.setMobileMoneyCurrency("XOF");
            viewerUser.setMobileMoneyCurrencyList(java.util.List.of("XOF"));
            when(userRepository.findById(viewer)).thenReturn(Optional.of(viewerUser));

            var resp = service.getById(viewer, entity.getId());

            assertThat(resp.availablePaymentMethods())
                .containsExactlyInAnyOrder(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH);
        }

        @Test
        @DisplayName("visiteur versable en XAF : la même demande XOF ne propose que l'espèce")
        void getById_viewerWithXafAccount_hidesMobileMoney() {
            UUID viewer = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setCurrency("XOF");
            entity.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), viewer))
                .thenReturn(false);
            UserEntity viewerUser = new UserEntity();
            viewerUser.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            viewerUser.setMobileMoneyCurrency("XAF");
            viewerUser.setMobileMoneyCurrencyList(java.util.List.of("XAF"));
            when(userRepository.findById(viewer)).thenReturn(Optional.of(viewerUser));

            var resp = service.getById(viewer, entity.getId());

            assertThat(resp.availablePaymentMethods()).containsExactly(PaymentMethod.CASH);
        }

        @Test
        @DisplayName("visiteur versable en XOF (compte le plus ancien) et en XAF : une demande XAF expose le mobile money")
        void getById_viewerWithXofAndXafAccounts_seesMobileMoneyOnAXafRequest() {
            UUID viewer = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setCurrency("XAF");
            entity.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH));
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), viewer))
                .thenReturn(false);
            UserEntity viewerUser = new UserEntity();
            viewerUser.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            viewerUser.setMobileMoneyCurrency("XOF");
            viewerUser.setMobileMoneyCurrencyList(java.util.List.of("XOF", "XAF"));
            when(userRepository.findById(viewer)).thenReturn(Optional.of(viewerUser));

            var resp = service.getById(viewer, entity.getId());

            assertThat(resp.availablePaymentMethods())
                .containsExactlyInAnyOrder(PaymentMethod.MOBILE_MONEY, PaymentMethod.CASH);
        }

        @Test @DisplayName("non-participant, demande NEGOTIATING → OK (consultable publiquement)")
        void getById_nonParticipant_negotiatingRequest_returnsResponse() {
            UUID OTHER = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.NEGOTIATING);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), OTHER))
                .thenReturn(false);

            var resp = service.getById(OTHER, entity.getId());
            assertThat(resp.id()).isEqualTo(entity.getId());
        }

        @Test @DisplayName("non-participant, demande ACCEPTED (non listée) → 403")
        void getById_nonParticipant_acceptedRequest_throws403() {
            UUID OTHER = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.ACCEPTED);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), OTHER))
                .thenReturn(false);

            assertThatThrownBy(() -> service.getById(OTHER, entity.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("forbidden");
        }

        @Test @DisplayName("participant d'un thread, demande ACCEPTED → OK")
        void getById_threadParticipant_acceptedRequest_returnsResponse() {
            UUID OTHER = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.ACCEPTED);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(entity.getId(), OTHER))
                .thenReturn(true);

            var resp = service.getById(OTHER, entity.getId());
            assertThat(resp.id()).isEqualTo(entity.getId());
        }
    }

    @Nested @DisplayName("getById() — brouillon")
    class GetByIdDraft {

        private PackageRequestEntity draftOwnedBySender(UUID id) {
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, id);
            e.setSenderId(SENDER_ID);
            e.setDepartureCity("Paris");
            e.setArrivalCity("Dakar");
            e.setDesiredDate(LocalDate.now().plusDays(10));
            e.setDateToleranceDays((short) 2);
            e.setWeightKg(new BigDecimal("3.0"));
            e.setContentCategory("Documents");
            e.setNegotiable(true);
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            e.setStatus(PackageRequestStatus.DRAFT);
            return e;
        }

        @Test @DisplayName("le propriétaire voit son brouillon")
        void getById_owner_seesDraft() {
            UUID id = UUID.randomUUID();
            when(repository.findById(id)).thenReturn(Optional.of(draftOwnedBySender(id)));

            assertThatCode(() -> service.getById(SENDER_ID, id)).doesNotThrowAnyException();
        }

        @Test @DisplayName("un tiers reçoit 404, pas 403")
        void getById_stranger_throws404() {
            UUID id = UUID.randomUUID();
            UUID stranger = UUID.randomUUID();
            when(repository.findById(id)).thenReturn(Optional.of(draftOwnedBySender(id)));
            when(threadRepository.existsByPackageRequestIdAndTravelerId(id, stranger))
                .thenReturn(false);

            // 403 révélerait qu'une demande existe derrière cet id.
            assertThatThrownBy(() -> service.getById(stranger, id))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/not-found");
        }
    }

    // ========== Confidentialité v2 : masquage mutuel (blocage) ==========

    @Nested @DisplayName("blocage — masquage mutuel des demandes de colis")
    class BlockVisibilityTests {

        private final UUID VIEWER = UUID.randomUUID();

        /** Même 404 silencieux que celui levé par BlockService.assertVisible. */
        private com.yadony.api.common.YadonyBusinessException hidden() {
            return new com.yadony.api.common.YadonyBusinessException(
                HttpStatus.NOT_FOUND, "not-found", "Not Found", "Ressource introuvable");
        }

        @Test @DisplayName("getById() — expéditeur masqué → 404 silencieux, jamais 403")
        void getById_hiddenSender_throwsNotFound() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            doThrow(hidden()).when(blockVisibility).assertVisible(VIEWER, SENDER_ID);

            assertThatThrownBy(() -> service.getById(VIEWER, entity.getId()))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .extracting(e -> ((com.yadony.api.common.YadonyBusinessException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);
        }

        @Test @DisplayName("getById() — expéditeur masqué : aucune donnée de la demande n'est lue")
        void getById_hiddenSender_doesNotExposeThreads() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));
            doThrow(hidden()).when(blockVisibility).assertVisible(VIEWER, SENDER_ID);

            assertThatThrownBy(() -> service.getById(VIEWER, entity.getId()))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class);

            // Le masquage tranche avant tout le reste : rien du contenu n'est chargé.
            verify(threadRepository, never())
                .findActiveByPackageRequestIdAndTravelerId(any(), any());
        }

        @Test @DisplayName("getById() — aucun blocage → la demande reste consultable")
        void getById_visibleSender_returnsResponse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(VIEWER, entity.getId());

            assertThat(resp.id()).isEqualTo(entity.getId());
            verify(blockVisibility).assertVisible(VIEWER, SENDER_ID);
        }

        @Test @DisplayName("getById() — invité (viewer null) : le masquage ne s'applique pas")
        void getById_guestViewer_notImpacted() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(null, entity.getId());

            assertThat(resp.id()).isEqualTo(entity.getId());
            verify(blockVisibility).assertVisible(null, SENDER_ID);
        }

        @Test @DisplayName("search() — viewer authentifié → le filtre de blocage est composé dans la Specification")
        void search_authenticatedViewer_composesBlockFilter() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var supplied = PackageRequestSpecifications.openOnly();
            service.search(supplied, org.springframework.data.domain.PageRequest.of(0, 20), VIEWER);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>> captor =
                ArgumentCaptor.forClass(org.springframework.data.jpa.domain.Specification.class);
            verify(repository).findAll(captor.capture(),
                                       any(org.springframework.data.domain.Pageable.class));
            // La spécification exécutée n'est plus celle fournie : notBlockedBy y a été ajoutée.
            assertThat(captor.getValue()).isNotSameAs(supplied);
        }

        @Test @DisplayName("search() — invité (viewer null) → aucune restriction ajoutée")
        void search_guestViewer_specUnchanged() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));

            var supplied = PackageRequestSpecifications.openOnly();
            service.search(supplied, org.springframework.data.domain.PageRequest.of(0, 20), null);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>> captor =
                ArgumentCaptor.forClass(org.springframework.data.jpa.domain.Specification.class);
            verify(repository).findAll(captor.capture(),
                                       any(org.springframework.data.domain.Pageable.class));
            assertThat(captor.getValue()).isSameAs(supplied);
        }

        @Test @DisplayName("searchNearMe() — viewer authentifié → le filtre de blocage est composé aussi")
        void searchNearMe_authenticatedViewer_composesBlockFilter() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of()));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var supplied = PackageRequestSpecifications.openOnly();
            service.searchNearMe(supplied, org.springframework.data.domain.PageRequest.of(0, 20),
                                 new BigDecimal("48.85"), new BigDecimal("2.35"), 50.0, VIEWER);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>> captor =
                ArgumentCaptor.forClass(org.springframework.data.jpa.domain.Specification.class);
            verify(repository).findAll(captor.capture(),
                                       any(org.springframework.data.domain.Pageable.class));
            assertThat(captor.getValue()).isNotSameAs(supplied);
        }
    }

    @Nested @DisplayName("update() — édition tant qu'aucun accord")
    class UpdateTests {

        @Test @DisplayName("OPEN → met à jour les champs, reste OPEN, audit UPDATED")
        void update_open_updatesAndStaysOpen() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var req = new PackageRequestCreateRequest(
                "Lyon", "Bamako", LocalDate.now().plusDays(10), 3,
                new BigDecimal("8"), "electronique", "desc",
                new BigDecimal("56.00"), null, "7e", "ACI 2000",
                true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null);

            var resp = service.update(SENDER_ID, entity.getId(), req);

            assertThat(entity.getDepartureCity()).isEqualTo("Lyon");
            assertThat(entity.getArrivalCity()).isEqualTo("Bamako");
            assertThat(entity.getWeightKg()).isEqualByComparingTo("8");
            assertThat(entity.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            // net = 56 / 1.12 = 50.00
            assertThat(entity.getTargetPriceEur()).isEqualByComparingTo("50.00");
            assertThat(resp.id()).isEqualTo(entity.getId());
            verify(repository).save(entity);
            verify(auditService).log(eq("PACKAGE_REQUEST"), eq(entity.getId()),
                eq("UPDATED"), eq(SENDER_ID), any());
            verify(eventPublisher).publishEvent(
                new com.yadony.api.requests.event.PackageRequestDescriptionSubmittedEvent(
                    entity.getId(), SENDER_ID, "desc"));
        }

        private PackageRequestCreateRequest withCountries(String departure, String departureCountry) {
            return new PackageRequestCreateRequest(departure, "Dakar", LocalDate.now().plusDays(10), 3,
                new BigDecimal("8"), "electronique", "desc", new BigDecimal("56.00"), null, null, null, true,
                EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null, null, null, null, null,
                null, null, null, null, null, null, departureCountry, null);
        }

        @Test @DisplayName("pays de la ville : gardé si la ville ne change pas, remplacé s'il est fourni, effacé sinon")
        void update_countryFollowsTheCity() {
            PackageRequestEntity entity = stubUpdatableEntity(TransportMode.PLANE);
            entity.setDepartureCity("Saint-Denis");
            entity.setDepartureCountryCode("FR");

            service.update(SENDER_ID, entity.getId(), withCountries("saint-denis", null));
            assertThat(entity.getDepartureCountryCode()).isEqualTo("FR");

            service.update(SENDER_ID, entity.getId(), withCountries("Montréal", "ca"));
            assertThat(entity.getDepartureCountryCode()).isEqualTo("CA");

            service.update(SENDER_ID, entity.getId(), withCountries("Lyon", null));
            assertThat(entity.getDepartureCountryCode()).isNull();
        }

        private PackageRequestEntity stubUpdatableEntity(TransportMode current) {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setTransportMode(current);
            if (current == TransportMode.BOAT) {
                // Une demande bateau porte toujours ses dimensions (lot 3) : conservées si l'app n'en envoie pas.
                entity.setLengthCm(60);
                entity.setWidthCm(40);
                entity.setHeightCm(40);
                entity.setVolumeM3(new BigDecimal("0.096"));
            }
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));
            return entity;
        }

        @Test @DisplayName("mode fourni → mode modifié, garde appelé")
        void update_changesMode_whenProvided() {
            PackageRequestEntity entity = stubUpdatableEntity(TransportMode.PLANE);

            service.update(SENDER_ID, entity.getId(), requestWithMode("BUS"));

            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.BUS);
            verify(transportModeGuard).assertRequestModeAllowed(TransportMode.BUS);
        }

        @Test @DisplayName("« ANY » fourni → mode remis à nul (peu importe)")
        void update_any_setsNull() {
            PackageRequestEntity entity = stubUpdatableEntity(TransportMode.PLANE);

            service.update(SENDER_ID, entity.getId(), requestWithMode("ANY"));

            assertThat(entity.getTransportMode()).isNull();
        }

        @Test @DisplayName("mode absent → mode existant conservé, garde non appelé")
        void update_withoutMode_keepsExistingMode() {
            PackageRequestEntity entity = stubUpdatableEntity(TransportMode.BOAT);

            service.update(SENDER_ID, entity.getId(), requestWithMode(null));

            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.BOAT);
            verifyNoInteractions(transportModeGuard);
        }

        @Test @DisplayName("mode inchangé fourni → le garde n'est pas rejoué (demande bateau déjà en base)")
        void update_sameMode_doesNotRecheckGuard() {
            PackageRequestEntity entity = stubUpdatableEntity(TransportMode.BOAT);

            service.update(SENDER_ID, entity.getId(), requestWithMode("BOAT"));

            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.BOAT);
            verifyNoInteractions(transportModeGuard);
        }

        @Test @DisplayName("update() qui retire la date → « Date flexible », tolérance nulle")
        void update_removesDesiredDate_becomesFlexible() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", null, 3,
                new BigDecimal("5"), "vetements", "desc",
                new BigDecimal("56.00"), null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, null);

            var resp = service.update(SENDER_ID, entity.getId(), req);

            assertThat(entity.getDesiredDate()).isNull();
            assertThat(entity.getDateToleranceDays()).isNull();
            assertThat(resp.desiredDate()).isNull();
        }

        @Test @DisplayName("update() avec une date à plus de 90 jours → 422 date-too-far")
        void update_dateTooFar_throws422() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(120), 3,
                new BigDecimal("5"), "vetements", "desc",
                new BigDecimal("56.00"), null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, null);

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("date-too-far");
        }

        // C2 : normalisation à l'écriture — s'applique aussi à update().
        @Test @DisplayName("update() : contentCategory legacy ('Hi-fi') → persisté normalisé")
        void update_legacyContentCategory_isNormalizedOnWrite() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var req = new PackageRequestCreateRequest(
                "Lyon", "Bamako", LocalDate.now().plusDays(10), 3,
                new BigDecimal("8"), "Hi-fi, Téléphone", "desc",
                new BigDecimal("56.00"), null, "7e", "ACI 2000",
                true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null);

            service.update(SENDER_ID, entity.getId(), req);

            assertThat(entity.getContentCategory()).isEqualTo("Téléphone & électronique");
        }

        /** Prix accepté, règlement en attente : les termes vus par le voyageur ne bougent plus, rien n'est écrit. */
        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = NegotiationThreadStatus.class,
            names = {"AWAITING_TRIP", "AWAITING_PAYMENT", "AWAITING_COMMISSION", "AWAITING_DEPOSIT"})
        void update_priceAlreadyAccepted_409NothingWritten(NegotiationThreadStatus status) {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.NEGOTIATING);
            BigDecimal weight = entity.getWeightKg();
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            NegotiationThreadEntity open = new NegotiationThreadEntity();
            open.setStatus(NegotiationThreadStatus.OPEN);
            NegotiationThreadEntity agreed = new NegotiationThreadEntity();
            agreed.setStatus(status);
            when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of(open, agreed));

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), validRequest()))
                .hasMessageContaining("request/not-editable");

            assertThat(entity.getWeightKg()).isEqualTo(weight);
            assertThat(open.getStatus()).isEqualTo(NegotiationThreadStatus.OPEN);
            verify(repository, never()).save(any(PackageRequestEntity.class));
        }

        @Test @DisplayName("NEGOTIATING → rejette les offres OPEN et repasse OPEN")
        void update_negotiating_rejectsOpenThreads() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.NEGOTIATING);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setStatus(NegotiationThreadStatus.OPEN);
            when(threadRepository.findByPackageRequestId(entity.getId()))
                .thenReturn(List.of(thread));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            service.update(SENDER_ID, entity.getId(), validRequest());

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            assertThat(entity.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verify(threadRepository).save(thread);
        }

        @Test @DisplayName("ACCEPTED → 409 not-editable")
        void update_accepted_throws409() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.ACCEPTED);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), validRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-editable");
        }

        @Test @DisplayName("autre que le propriétaire → 403")
        void update_notOwner_throws403() {
            UUID other = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.update(other, entity.getId(), validRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("forbidden");
        }

        @Test @DisplayName("prix ferme sans budget → 422")
        void update_firmWithoutBudget_throws422() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements", null, null, null, null, null,
                false, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("target-price-required");
        }

        @Test @DisplayName("budget au-dessus du plafond de la devise de la demande → 422")
        void update_budgetAboveCurrencyCeiling_throws422() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setCurrency("XOF");
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), requestWithBudget("400000", "XOF")))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/budget-out-of-bounds");
        }

        @Test @DisplayName("prix négociable sans budget → 422")
        void update_negotiableWithoutBudget_throws422() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            var req = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements", null, null, null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("target-price-required");
        }

        @Test @DisplayName("corridor invalide (mêmes villes) → 422")
        void update_sameCorridor_throws422() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));

            var req = new PackageRequestCreateRequest(
                "Paris", "Paris", LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements", null, new BigDecimal("28.00"),
                null, null, null, true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null);

            assertThatThrownBy(() -> service.update(SENDER_ID, entity.getId(), req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("invalid-corridor");
        }
    }

    @Nested @DisplayName("cancel() — soft delete + cascade threads")
    class CancelTests {
        @Test @DisplayName("status OPEN → soft delete + threads auto-rejected")
        void cancel_open_softDeletesAndCancelsThreads() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(reqId)).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(reqId)).thenReturn(List.of());

            service.cancel(SENDER_ID, reqId);

            assertThat(entity.getStatus()).isEqualTo(PackageRequestStatus.CANCELLED);
            verify(repository).save(entity);
        }

        @Test @DisplayName("status ACCEPTED → 409")
        void cancel_accepted_throws409() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.ACCEPTED);
            when(repository.findByIdForUpdate(reqId)).thenReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.cancel(SENDER_ID, reqId))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("already-accepted");
        }

        /**
         * La demande est soft-deletée donc introuvable ensuite : tout fil laissé
         * actif est perdu avec elle. Un voyageur en AWAITING_COMMISSION peut déjà
         * avoir payé sa commission — sans ce traitement il restait débité pour une
         * demande évaporée, sans notification, son trajet dédié bloqué en
         * « Mes trajets ».
         */
        @Test @DisplayName("fil en attente de commission → auto-rejeté, remboursement demandé, trajet dédié libéré")
        void cancel_awaitingCommissionThread_refundsAndCleansUp() {
            UUID reqId = UUID.randomUUID();
            UUID threadId = UUID.randomUUID();
            UUID travelerId = UUID.randomUUID();
            UUID announcementId = UUID.randomUUID();

            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.NEGOTIATING);

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setId(thread, threadId);
            thread.setPackageRequestId(reqId);
            thread.setTravelerId(travelerId);
            thread.setTravelerAnnouncementId(announcementId);
            thread.setStatus(NegotiationThreadStatus.AWAITING_COMMISSION);

            AnnouncementEntity dedicated = new AnnouncementEntity();
            setId(dedicated, announcementId);
            dedicated.setLinkedPackageRequestId(reqId);

            when(repository.findByIdForUpdate(reqId)).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(reqId)).thenReturn(List.of(thread));
            when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(dedicated));

            service.cancel(SENDER_ID, reqId);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.AUTO_REJECTED);
            assertThat(dedicated.getDeletedAt()).isNotNull();

            ArgumentCaptor<NegotiationCancelledEvent> captor =
                ArgumentCaptor.forClass(NegotiationCancelledEvent.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
            NegotiationCancelledEvent published = captor.getAllValues().stream()
                .filter(e -> e.threadId().equals(threadId))
                .findFirst()
                .orElseThrow();
            assertThat(published.refundCommission()).isTrue();
            assertThat(published.releaseEscrow()).isFalse();
            assertThat(published.toUserId()).isEqualTo(travelerId);
        }

        /**
         * Un fil déjà terminal ne doit pas être ressuscité en AUTO_REJECTED, ni
         * déclencher un remboursement pour une commission qui a déjà été soldée.
         */
        @Test @DisplayName("fil déjà terminal → laissé intact, aucun événement")
        void cancel_terminalThread_leftUntouched() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.NEGOTIATING);

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            setId(thread, UUID.randomUUID());
            thread.setPackageRequestId(reqId);
            thread.setTravelerId(UUID.randomUUID());
            thread.setStatus(NegotiationThreadStatus.REJECTED);

            when(repository.findByIdForUpdate(reqId)).thenReturn(Optional.of(entity));
            when(threadRepository.findByPackageRequestId(reqId)).thenReturn(List.of(thread));

            service.cancel(SENDER_ID, reqId);

            assertThat(thread.getStatus()).isEqualTo(NegotiationThreadStatus.REJECTED);
            verify(eventPublisher, never()).publishEvent(any(NegotiationCancelledEvent.class));
        }
    }

    @Nested @DisplayName("completeDetails() — post-acceptation")
    class CompleteDetailsTests {
        @Test @DisplayName("status ACCEPTED → renseigne recipient (name + phone + city)")
        void completeDetails_accepted_persists() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.ACCEPTED);
            when(repository.findById(reqId)).thenReturn(Optional.of(entity));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var req = new PackageRequestCompleteDetailsRequest(
                "Marie", "+221771234567", "Dakar"
            );

            service.completeDetails(SENDER_ID, reqId, req, "203.0.113.5");

            assertThat(entity.getRecipientName()).isEqualTo("Marie");
            assertThat(entity.getRecipientPhone()).isEqualTo("+221771234567");
            assertThat(entity.getRecipientCity()).isEqualTo("Dakar");
            // The entity had no disclaimerSignedAt (bare entity), so the defensive
            // branch signs it now using the client IP.
            assertThat(entity.getDisclaimerSignedAt()).isNotNull();
            assertThat(entity.getDisclaimerSignedIp()).isEqualTo("203.0.113.5");
        }

        @Test @DisplayName("status ACCEPTED + city null → succès, disclaimer déjà signé conservé")
        void completeDetails_accepted_nullCity_persists() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.ACCEPTED);
            var signedAt = java.time.LocalDateTime.now().minusDays(1);
            entity.setDisclaimerSignedAt(signedAt); // signed at creation
            when(repository.findById(reqId)).thenReturn(Optional.of(entity));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));

            var req = new PackageRequestCompleteDetailsRequest(
                "Fatou Diop", "+221771234567", null
            );

            service.completeDetails(SENDER_ID, reqId, req, "203.0.113.5");

            assertThat(entity.getRecipientName()).isEqualTo("Fatou Diop");
            assertThat(entity.getRecipientPhone()).isEqualTo("+221771234567");
            assertThat(entity.getRecipientCity()).isNull();
            // disclaimer was already signed at creation → not overwritten, no IP set
            assertThat(entity.getDisclaimerSignedAt()).isEqualTo(signedAt);
            assertThat(entity.getDisclaimerSignedIp()).isNull();
        }

        @Test @DisplayName("status OPEN → 409 not-yet-accepted")
        void completeDetails_open_throws409() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.OPEN);
            when(repository.findById(reqId)).thenReturn(Optional.of(entity));

            var req = new PackageRequestCompleteDetailsRequest(
                "Z", "+221771234567", "Dakar"
            );

            assertThatThrownBy(() -> service.completeDetails(SENDER_ID, reqId, req, "1.2.3.4"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("not-yet-accepted");
        }

        @Test @DisplayName("thread AWAITING_PAYMENT (avant paiement) → succès même si request pas ACCEPTED")
        void completeDetails_awaitingPaymentThread_persists() {
            UUID reqId = UUID.randomUUID();
            PackageRequestEntity entity = new PackageRequestEntity();
            setId(entity, reqId);
            entity.setSenderId(SENDER_ID);
            entity.setStatus(PackageRequestStatus.NEGOTIATING); // pas encore ACCEPTED
            when(repository.findById(reqId)).thenReturn(Optional.of(entity));
            when(repository.save(any(PackageRequestEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

            NegotiationThreadEntity thread = new NegotiationThreadEntity();
            thread.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            when(threadRepository.findByPackageRequestId(reqId))
                .thenReturn(List.of(thread));

            var req = new PackageRequestCompleteDetailsRequest(
                "Awa", "+221770000000", "Abobo"
            );

            service.completeDetails(SENDER_ID, reqId, req, "203.0.113.9");

            assertThat(entity.getRecipientName()).isEqualTo("Awa");
            assertThat(entity.getRecipientPhone()).isEqualTo("+221770000000");
            assertThat(entity.getRecipientCity()).isEqualTo("Abobo");
        }
    }

    @Nested @DisplayName("searchNearMe() — geo proximity filter")
    class SearchNearMeTests {

        @Test @DisplayName("filtre + tri par distance asc, exclut hors radius et coords inconnues")
        void searchNearMe_filtersAndSorts() {
            // 3 demandes : Paris (ref), Lyon, Marseille — viewer à Paris, radius 600 km → garde Paris (0km) + Lyon (~390km), exclut Marseille (~660km)
            PackageRequestEntity paris = buildEntity(UUID.randomUUID(), PackageRequestStatus.OPEN);
            paris.setDepartureCity("Paris");
            PackageRequestEntity lyon = buildEntity(UUID.randomUUID(), PackageRequestStatus.OPEN);
            lyon.setDepartureCity("Lyon");
            PackageRequestEntity marseille = buildEntity(UUID.randomUUID(), PackageRequestStatus.OPEN);
            marseille.setDepartureCity("Marseille");

            var page = new org.springframework.data.domain.PageImpl<>(List.of(marseille, lyon, paris));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(page);

            com.yadony.api.city.CityEntity cityParis = cityWith(new BigDecimal("48.8566"), new BigDecimal("2.3522"));
            cityParis.setName("Paris");
            com.yadony.api.city.CityEntity cityLyon = cityWith(new BigDecimal("45.7640"), new BigDecimal("4.8357"));
            cityLyon.setName("Lyon");
            com.yadony.api.city.CityEntity cityMarseille = cityWith(new BigDecimal("43.2965"), new BigDecimal("5.3698"));
            cityMarseille.setName("Marseille");
            // Batch version used by searchNearMe now
            when(cityRepository.findByNamesIgnoreCaseBatch(any())).thenReturn(
                    java.util.Map.of("paris", cityParis, "lyon", cityLyon, "marseille", cityMarseille));

            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.searchNearMe(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                new BigDecimal("48.8566"), new BigDecimal("2.3522"),
                600.0,
                UUID.randomUUID()
            );

            assertThat(result.getContent()).hasSize(2);
            assertThat(result.getContent().get(0).departureCity()).isEqualTo("Paris");
            assertThat(result.getContent().get(1).departureCity()).isEqualTo("Lyon");
        }

        @Test @DisplayName("toutes hors radius → page vide")
        void searchNearMe_allOutOfRadius_returnsEmpty() {
            PackageRequestEntity lyon = buildEntity(UUID.randomUUID(), PackageRequestStatus.OPEN);
            lyon.setDepartureCity("Lyon");
            var page = new org.springframework.data.domain.PageImpl<>(List.of(lyon));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(page);
            com.yadony.api.city.CityEntity cityLyon = cityWith(new BigDecimal("45.7640"), new BigDecimal("4.8357"));
            cityLyon.setName("Lyon");
            when(cityRepository.findByNamesIgnoreCaseBatch(any()))
                .thenReturn(java.util.Map.of("lyon", cityLyon));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.searchNearMe(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                new BigDecimal("48.8566"), new BigDecimal("2.3522"),
                10.0,
                UUID.randomUUID()
            );
            assertThat(result.getContent()).isEmpty();
        }

        private com.yadony.api.city.CityEntity cityWith(BigDecimal lat, BigDecimal lng) {
            com.yadony.api.city.CityEntity c = new com.yadony.api.city.CityEntity();
            c.setLatitude(lat);
            c.setLongitude(lng);
            return c;
        }
    }

    @Nested @DisplayName("search() — toSearchResponse propagation")
    class SearchTests {
        @Test @DisplayName("sender.ratingCount est propagé dans sender.totalRatings du SearchResponse")
        void search_propagatesSenderRatingCount() {
            sender.setRatingCount(7);
            sender.setAverageRating(new java.math.BigDecimal("4.30"));
            // Batch API used by search()
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));

            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            var sp = result.getContent().get(0).sender();
            assertThat(sp.totalRatings()).isEqualTo(7);
            assertThat(sp.averageRating()).isEqualTo(4.30);
            assertThat(sp.kycVerified()).isTrue();
            // negotiable is propagated from the entity (default true)
            assertThat(result.getContent().get(0).negotiable()).isTrue();
        }

        @Test @DisplayName("search() — l'expéditeur voit le nombre de personnes sur SES demandes, null sur celles des autres")
        void search_ownerSeesUniqueViewersOnOwnRequestsOnly() {
            UserEntity otherSender = new UserEntity();
            UUID otherSenderId = UUID.randomUUID();
            setId(otherSender, otherSenderId);
            when(userRepository.findAllById(any())).thenReturn(List.of(sender, otherSender));
            PackageRequestEntity mine = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            PackageRequestEntity theirs = buildEntity(otherSenderId, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(mine, theirs)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());
            when(insightService.ownerViewCounts(eq(SENDER_ID), anyCollection()))
                .thenReturn(java.util.Map.of(mine.getId(), 5L));

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent())
                .extracting(r -> r.id(), r -> r.uniqueViewerCount())
                .containsExactlyInAnyOrder(tuple(mine.getId(), 5L), tuple(theirs.getId(), null));
        }

        @Test @DisplayName("negotiable=false (demande à prix ferme) est propagé dans le SearchResponse")
        void search_propagatesFirmPriceNegotiableFalse() {
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));

            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setNegotiable(false);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).negotiable()).isFalse();
        }

        @Test @DisplayName("acceptedPaymentMethods est propagé dans le SearchResponse")
        void search_propagatesAcceptedPaymentMethods() {
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));

            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setAcceptedPaymentMethods(java.util.Set.of(
                com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                com.yadony.api.payments.cash.PaymentMethod.CASH));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).acceptedPaymentMethods())
                .containsExactlyInAnyOrder(
                    com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                    com.yadony.api.payments.cash.PaymentMethod.CASH);
        }

        @Test
        @DisplayName("visiteur au compte de versement XOF actif → mobile money proposé sur la demande XOF, "
            + "pas sur la demande XAF (décision demande par demande, page mixte)")
        void search_viewerWithXofAccount_seesMobileMoneyOnlyOnXofRequests() {
            UUID viewerId = UUID.randomUUID();
            UserEntity viewer = new UserEntity();
            setId(viewer, viewerId);
            viewer.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            viewer.setMobileMoneyCurrency("XOF");
            viewer.setMobileMoneyCurrencyList(java.util.List.of("XOF"));
            when(userRepository.findById(viewerId)).thenReturn(Optional.of(viewer));

            PackageRequestEntity xofRequest = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            xofRequest.setCurrency("XOF");
            xofRequest.setAcceptedPaymentMethods(java.util.EnumSet.of(
                com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY,
                com.yadony.api.payments.cash.PaymentMethod.CASH));

            PackageRequestEntity xafRequest = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            xafRequest.setCurrency("XAF");
            xafRequest.setAcceptedPaymentMethods(java.util.EnumSet.of(
                com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY,
                com.yadony.api.payments.cash.PaymentMethod.CASH));

            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(xofRequest, xafRequest)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                viewerId
            );

            var xofResponse = result.getContent().stream()
                .filter(r -> r.id().equals(xofRequest.getId())).findFirst().orElseThrow();
            var xafResponse = result.getContent().stream()
                .filter(r -> r.id().equals(xafRequest.getId())).findFirst().orElseThrow();
            assertThat(xofResponse.availablePaymentMethods())
                .contains(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            assertThat(xafResponse.availablePaymentMethods())
                .doesNotContain(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        }

        /**
         * Tâche 10 : le fil « demandes » n'est plus cloisonné par devise, comme celui des
         * annonces. Un lecteur résolu en EUR reçoit désormais une demande publiée en XOF,
         * sans qu'aucun filtre de devise n'intervienne (la méthode {@code hasCurrency} a
         * d'ailleurs été supprimée de {@code PackageRequestSpecifications}, faute
         * d'appelant, en même temps que ce filtre).
         */
        @Test @DisplayName("lecteur en EUR → voit aussi les demandes publiées en XOF (plus de filtre devise)")
        void search_readerInEur_seesRequestInXof() {
            UUID callerId = UUID.randomUUID();

            PackageRequestEntity xofRequest = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            xofRequest.setCurrency("XOF");
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(xofRequest)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                callerId
            );

            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).currency()).isEqualTo("XOF");
        }

        @Test
        @DisplayName("lecteur EUR sur demande XOF → budget converti « environ » joint")
        void search_readerInEur_getsConvertedBudget() {
            UUID callerId = UUID.randomUUID();
            PackageRequestEntity xofRequest = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            xofRequest.setCurrency("XOF");
            xofRequest.setTargetPriceEur(new java.math.BigDecimal("65596"));
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(xofRequest)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());
            when(activeCurrencyResolver.resolveDisplay(callerId)).thenReturn("EUR");
            when(exchangeRateService.convert(any(java.math.BigDecimal.class), org.mockito.ArgumentMatchers.eq("XOF"), org.mockito.ArgumentMatchers.eq("EUR")))
                .thenReturn(new java.math.BigDecimal("100.00"));

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                callerId
            );

            var row = result.getContent().get(0);
            // Le montant échangé reste en XOF ; le converti n'est qu'un repère de lecture.
            assertThat(row.targetPriceEur()).isEqualByComparingTo("65596");
            assertThat(row.convertedDisplayPrice()).isEqualByComparingTo("100.00");
            assertThat(row.convertedCurrency()).isEqualTo("EUR");
        }

        @Test
        @DisplayName("même devise que le lecteur → aucun converti joint (rien à convertir)")
        void search_sameCurrency_noConversion() {
            UUID callerId = UUID.randomUUID();
            PackageRequestEntity eurRequest = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            eurRequest.setCurrency("EUR");
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(eurRequest)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());
            when(activeCurrencyResolver.resolveDisplay(callerId)).thenReturn("EUR");

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                callerId
            );

            assertThat(result.getContent().get(0).convertedDisplayPrice()).isNull();
            assertThat(result.getContent().get(0).convertedCurrency()).isNull();
            org.mockito.Mockito.verify(exchangeRateService, org.mockito.Mockito.never())
                .convert(any(), any(), any());
        }

        @Test @DisplayName("N résultats → userRepository.findAllById appelé 1 fois, findById jamais")
        void search_nResults_onlyOneBatchUserQuery() {
            // Note: findAllById lenient default stub set in @BeforeEach
            PackageRequestEntity e1 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            PackageRequestEntity e2 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(e1, e2)));

            service.search(org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20), null);

            verify(userRepository, times(1)).findAllById(anyCollection());
            verify(userRepository, never()).findById(any());
        }

        @Test @DisplayName("N résultats → cityRepository.findByNamesIgnoreCaseBatch appelé 1 fois")
        void search_nResults_onlyOneBatchCityQuery() {
            // Note: findByNamesIgnoreCaseBatch lenient default stub set in @BeforeEach
            PackageRequestEntity e1 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            PackageRequestEntity e2 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(e1, e2)));

            service.search(org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20), null);

            verify(cityRepository, times(1)).findByNamesIgnoreCaseBatch(anyCollection());
        }

        @Test @DisplayName("N résultats → photoService.activePhotosBatch appelé 1 fois, activePhotos jamais")
        void search_nResults_onlyOneBatchPhotoQuery() {
            // Note: activePhotosBatch lenient default stub set in @BeforeEach
            PackageRequestEntity e1 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            PackageRequestEntity e2 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(e1, e2)));

            service.search(org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20), null);

            verify(photoService, times(1)).activePhotosBatch(anyCollection());
            verify(photoService, never()).activePhotos(any());
        }

        @Test @DisplayName("FLUTTER-NZ : négociation de l'appelant jointe à sa demande, un seul lot par page")
        void search_joinsCallerNegotiation_inOneBatch() {
            UUID travelerId = UUID.randomUUID();
            PackageRequestEntity e1 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            PackageRequestEntity e2 = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(e1, e2)));
            UUID threadId = UUID.randomUUID();
            var mine = new PackageRequestSearchResponse.MyNegotiation(threadId, NegotiationThreadStatus.OPEN, true);
            when(negotiationLookup.activeFor(eq(travelerId), anyCollection()))
                .thenReturn(java.util.Map.of(e1.getId(), mine));

            var result = service.search(org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20), travelerId);

            assertThat(result.getContent().get(0).myNegotiation()).isEqualTo(mine);
            assertThat(result.getContent().get(1).myNegotiation()).isNull();
            verify(negotiationLookup, times(1)).activeFor(eq(travelerId), anyCollection());
        }

        // ─── urgent field (Task 3) ──────────────────────────────────────────────

        @Test @DisplayName("desiredDate dans [today, today+seuil] → urgent=true")
        void search_desiredDateWithinThreshold_urgentTrue() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC).plusDays(2)); // seuil de test = 3
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isTrue();
        }

        @Test @DisplayName("desiredDate au-delà de today+seuil → urgent=false")
        void search_desiredDateBeyondThreshold_urgentFalse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC).plusDays(9)); // seuil de test = 3
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isFalse();
        }

        @Test @DisplayName("desiredDate = today (UTC) → urgent=true")
        void search_desiredDateToday_urgentTrue() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isTrue();
        }

        @Test @DisplayName("desiredDate = today+3 (borne exacte du seuil) → urgent=true")
        void search_desiredDateAtThresholdBoundary_urgentTrue() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC).plusDays(3));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isTrue();
        }

        @Test @DisplayName("desiredDate = today+4 (juste après le seuil) → urgent=false")
        void search_desiredDateJustBeyondThreshold_urgentFalse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC).plusDays(4));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isFalse();
        }

        @Test @DisplayName("desiredDate = today-1 (passé) → urgent=false")
        void search_desiredDateInPast_urgentFalse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isFalse();
        }

        @Test @DisplayName("desiredDate = null → urgent=false")
        void search_desiredDateNull_urgentFalse() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setDesiredDate(null);
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var result = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                SENDER_ID
            );

            assertThat(result.getContent().get(0).urgent()).isFalse();
        }
    }

    @Nested @DisplayName("search() — isFavorite flag")
    class SearchIsFavoriteTests {

        private PackageRequestEntity prepareEntity() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findAll(
                    org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>>any(),
                    org.mockito.ArgumentMatchers.<org.springframework.data.domain.Pageable>any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            // Batch API used by search()
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            return entity;
        }

        @Test @DisplayName("voyageur authentifié — demande en favori → isFavorite=true")
        void search_travelerWithFavorite_returnsTrueFlag() {
            PackageRequestEntity entity = prepareEntity();
            UUID travelerId = UUID.randomUUID();
            when(favoriteRepository.findTargetIds(travelerId, FavoriteTargetType.PACKAGE_REQUEST))
                .thenReturn(List.of(entity.getId()));

            var result = service.search(null,
                org.springframework.data.domain.PageRequest.of(0, 20), travelerId);

            assertThat(result.getContent().get(0).isFavorite()).isTrue();
        }

        @Test @DisplayName("voyageur authentifié — demande non mise en favori → isFavorite=false")
        void search_travelerWithoutFavorite_returnsFalseFlag() {
            prepareEntity();
            UUID travelerId = UUID.randomUUID();
            when(favoriteRepository.findTargetIds(travelerId, FavoriteTargetType.PACKAGE_REQUEST))
                .thenReturn(List.of());

            var result = service.search(null,
                org.springframework.data.domain.PageRequest.of(0, 20), travelerId);

            assertThat(result.getContent().get(0).isFavorite()).isFalse();
        }

        @Test @DisplayName("appelant anonyme (callerId=null) → isFavorite=false, findTargetIds jamais appelé")
        void search_anonymousCaller_returnsFalseFlagWithoutDbCall() {
            prepareEntity();

            var result = service.search(null,
                org.springframework.data.domain.PageRequest.of(0, 20), null);

            assertThat(result.getContent().get(0).isFavorite()).isFalse();
            verify(favoriteRepository, never()).findTargetIds(any(), any());
        }
    }

    @Nested @DisplayName("Demande retirée par la modération (REMOVED_BY_ADMIN)")
    class RemovedByAdminTests {

        @Test @DisplayName("« Mes demandes » : exposée en CANCELLED + moderationRemoved (l'app plante sur un statut inconnu)")
        void findMine_removedByAdmin_exposedAsCancelledWithFlag() {
            PackageRequestEntity removed = buildEntity(SENDER_ID, PackageRequestStatus.REMOVED_BY_ADMIN);
            PackageRequestEntity open = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            when(repository.findBySenderIdOrderByCreatedAtDesc(eq(SENDER_ID), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(removed, open)));

            var result = service.findMine(SENDER_ID, org.springframework.data.domain.PageRequest.of(0, 20));

            assertThat(result.getContent().get(0).status()).isEqualTo(PackageRequestStatus.CANCELLED);
            assertThat(result.getContent().get(0).moderationRemoved()).isTrue();
            assertThat(result.getContent().get(1).status()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(result.getContent().get(1).moderationRemoved()).isFalse();
        }

        @Test @DisplayName("détail : l'expéditeur la voit encore")
        void getById_owner_seesRemovedRequest() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.REMOVED_BY_ADMIN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            var resp = service.getById(SENDER_ID, entity.getId());

            assertThat(resp.moderationRemoved()).isTrue();
            assertThat(resp.status()).isEqualTo(PackageRequestStatus.CANCELLED);
        }

        @Test @DisplayName("détail : un tiers, même ancien participant d'un fil, reçoit 404")
        void getById_thirdParty_removedRequest_throws404() {
            UUID traveler = UUID.randomUUID();
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.REMOVED_BY_ADMIN);
            when(repository.findById(entity.getId())).thenReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.getById(traveler, entity.getId()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/not-found");
        }

        @Test @DisplayName("terminateActiveNegotiations : fils actifs fermés au statut demandé, voyageur prévenu, terminaux intacts")
        void terminateActiveNegotiations_closesActiveThreadsWithGivenStatus() {
            UUID reqId = UUID.randomUUID();
            UUID adminId = UUID.randomUUID();
            NegotiationThreadEntity open = new NegotiationThreadEntity();
            setId(open, UUID.randomUUID());
            open.setPackageRequestId(reqId);
            open.setTravelerId(UUID.randomUUID());
            open.setStatus(NegotiationThreadStatus.AWAITING_PAYMENT);
            NegotiationThreadEntity dead = new NegotiationThreadEntity();
            setId(dead, UUID.randomUUID());
            dead.setPackageRequestId(reqId);
            dead.setTravelerId(UUID.randomUUID());
            dead.setStatus(NegotiationThreadStatus.EXPIRED);
            when(threadRepository.findByPackageRequestId(reqId)).thenReturn(List.of(open, dead));

            int closed = service.terminateActiveNegotiations(reqId, adminId, "Yadony",
                NegotiationThreadStatus.CANCELLED, "request-removed-by-admin");

            assertThat(closed).isEqualTo(1);
            assertThat(open.getStatus()).isEqualTo(NegotiationThreadStatus.CANCELLED);
            assertThat(dead.getStatus()).isEqualTo(NegotiationThreadStatus.EXPIRED);
            verify(auditService).log("NEGOTIATION_THREAD", open.getId(), "CANCELLED", adminId,
                java.util.Map.of("reason", "request-removed-by-admin", "previousStatus", "AWAITING_PAYMENT"));
            ArgumentCaptor<NegotiationCancelledEvent> captor = ArgumentCaptor.forClass(NegotiationCancelledEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().threadId()).isEqualTo(open.getId());
            assertThat(captor.getValue().byUserId()).isEqualTo(adminId);
            assertThat(captor.getValue().byName()).isEqualTo("Yadony");
            assertThat(captor.getValue().toUserId()).isEqualTo(open.getTravelerId());
            assertThat(captor.getValue().releaseEscrow()).isTrue();
        }
    }

    @Nested @DisplayName("findMine() — own requests pagination")
    class FindMineTests {
        @Test @DisplayName("returns paginated responses for sender")
        void findMine_returnsPage() {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);

            var page = new org.springframework.data.domain.PageImpl<>(List.of(entity));
            when(repository.findBySenderIdOrderByCreatedAtDesc(eq(SENDER_ID), any()))
                .thenReturn(page);

            var result = service.findMine(SENDER_ID, org.springframework.data.domain.PageRequest.of(0, 20));
            assertThat(result.getTotalElements()).isEqualTo(1);
            assertThat(result.getContent().get(0).senderId()).isEqualTo(SENDER_ID);
        }

        @Test @DisplayName("lecture seule : ne répare plus une NEGOTIATING stale (délégué au scheduler)")
        void findMine_staleNegotiatingRequest_staysUntouched() {
            PackageRequestEntity entity = buildEntity(
                SENDER_ID, PackageRequestStatus.NEGOTIATING);
            when(repository.findBySenderIdOrderByCreatedAtDesc(eq(SENDER_ID), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));

            var result = service.findMine(
                SENDER_ID, org.springframework.data.domain.PageRequest.of(0, 20));

            assertThat(result.getContent().get(0).status())
                .isEqualTo(PackageRequestStatus.NEGOTIATING);
            verify(repository, never()).save(any());
            verifyNoInteractions(threadRepository);
        }

    }

    // ─── Poids par mode (V380, WeightLimits) ────────────────────────────────────

    @Nested @DisplayName("poids par mode — WeightLimits")
    class WeightByMode {

        private void stubCreateSaves() {
            lenient().when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            lenient().when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            lenient().when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        private void assertWeightTooHeavy(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String max) {
            assertThatThrownBy(call)
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("weight-too-heavy");
                    assertThat(ex.getMessage()).contains(max + " kg");
                });
        }

        @Test @DisplayName("route : 1 200 kg accepté, parcelSize LARGE")
        void create_road_1200kg_accepted() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                requestWithModeAndWeight("CAR", "1200"));

            assertThat(saved.getWeightKg()).isEqualByComparingTo("1200");
            assertThat(saved.getParcelSize()).isEqualTo(ParcelSize.LARGE);
        }

        @Test @DisplayName("route : 999 999,99 accepté, 1 000 000 refusé en 422 (jamais une 500 SQL)")
        void create_road_999999_99_accepted_1000000_refused422() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                requestWithModeAndWeight("BUS", "999999.99"));
            assertThat(saved.getWeightKg()).isEqualByComparingTo("999999.99");

            assertWeightTooHeavy(() -> service.createAndReturnEntity(SENDER_ID,
                requestWithModeAndWeight("CAR", "1000000")), "999999.99");
        }

        @Test @DisplayName("bateau : 1 200 kg accepté")
        void create_boat_1200kg_accepted() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withBoatDimensions(requestWithModeAndWeight("BOAT", "1200")));

            assertThat(saved.getWeightKg()).isEqualByComparingTo("1200");
        }

        @Test @DisplayName("avion : 32 kg accepté, 32,5 refusé en 422 weight-too-heavy, rien d'enregistré")
        void create_plane_32kg_accepted_32_5_refused() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWithModeAndWeight("PLANE", "32"))
                .getWeightKg()).isEqualByComparingTo("32");
            org.mockito.Mockito.clearInvocations(repository);

            assertWeightTooHeavy(() -> service.createAndReturnEntity(SENDER_ID,
                requestWithModeAndWeight("PLANE", "32.5")), "32");
            verify(repository, never()).save(any());
        }

        @Test @DisplayName("sans mode (anciennes apps = avion) : 33 kg refusé en 422")
        void createRequest_withoutMode_33kg_refused422() {
            stubCreateSaves();

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, requestWithModeAndWeight(null, "33")))
                .isInstanceOf(com.yadony.api.common.YadonyBusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "weight-too-heavy");
        }

        @Test @DisplayName("« peu importe » : 32,5 kg refusé, message qui invite à choisir la route")
        void create_any_32_5kg_refused422() {
            stubCreateSaves();

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID, requestWithModeAndWeight("ANY", "32.5")))
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo("weight-too-heavy");
                    assertThat(ex.getMessage()).contains("route");
                });
        }

        @Test @DisplayName("brouillon avion de 40 kg : refusé dès l'enregistrement")
        void createDraft_plane_40kg_refused422() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            PackageRequestCreateRequest draft = new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(7), 2,
                new BigDecimal("40"), "vetements", "Cadeau", null, null,
                "10e arr", "Plateau", true, EnumSet.of(PaymentMethod.STRIPE), List.of(), true,
                null, null, "PLANE");

            assertWeightTooHeavy(() -> service.createAndReturnEntity(SENDER_ID, draft), "32");
            verify(repository, never()).save(any());
        }

        private PackageRequestEntity stubUpdatable(TransportMode current, String weight) {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setTransportMode(current);
            entity.setWeightKg(new BigDecimal(weight));
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            lenient().when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            lenient().when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));
            return entity;
        }

        @Test @DisplayName("modification route → avion avec 60 kg : 422, la demande reste en route")
        void update_roadToPlane_with60kg_refused422() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, "60");

            assertWeightTooHeavy(() -> service.update(SENDER_ID, entity.getId(),
                requestWithModeAndWeight("PLANE", "60")), "32");
            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.CAR);
            verify(repository, never()).save(any());
        }

        @Test @DisplayName("modification sans mode d'une demande route : 1 200 kg accepté (mode conservé)")
        void update_withoutMode_onRoadRequest_1200kg_accepted() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, "60");

            service.update(SENDER_ID, entity.getId(), requestWithModeAndWeight(null, "1200"));

            assertThat(entity.getWeightKg()).isEqualByComparingTo("1200");
            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.CAR);
        }

        @Test @DisplayName("modification sans mode d'une demande avion : 33 kg refusé")
        void update_withoutMode_onPlaneRequest_33kg_refused() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.PLANE, "5");

            assertWeightTooHeavy(() -> service.update(SENDER_ID, entity.getId(),
                requestWithModeAndWeight(null, "33")), "32");
        }

        @Test @DisplayName("publication d'un brouillon avion de 60 kg : la règle de poids est rejouée (422), reste DRAFT")
        void publishDraft_replaysWeightRule() {
            PackageRequestEntity e = buildEntity(SENDER_ID, PackageRequestStatus.DRAFT);
            e.setTransportMode(TransportMode.PLANE);
            e.setWeightKg(new BigDecimal("60"));
            e.setTargetPriceEur(new BigDecimal("30.00"));
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertWeightTooHeavy(() -> service.publish(SENDER_ID, e.getId()), "32");
            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            verify(repository, never()).save(any());
        }

        @Test @DisplayName("publication d'un brouillon route de 1 200 kg : publiée")
        void publishDraft_road1200kg_published() {
            PackageRequestEntity e = buildEntity(SENDER_ID, PackageRequestStatus.DRAFT);
            e.setTransportMode(TransportMode.CAR);
            e.setWeightKg(new BigDecimal("1200"));
            e.setTargetPriceEur(new BigDecimal("30.00"));
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.publish(SENDER_ID, e.getId());

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
        }
    }

    // ─── Taille facultative et budget par mode (lot 2 route, B4) ────────────────

    @Nested @DisplayName("taille facultative et budget par mode")
    class ItemSizeAndBudgetByMode {

        private void stubCreateSaves() {
            lenient().when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            lenient().when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            lenient().when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        }

        private PackageRequestEntity stubUpdatable(TransportMode current, com.yadony.api.matching.ItemSize size) {
            PackageRequestEntity entity = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            entity.setTransportMode(current);
            entity.setItemSize(size);
            when(repository.findByIdForUpdate(entity.getId())).thenReturn(Optional.of(entity));
            lenient().when(threadRepository.findByPackageRequestId(entity.getId())).thenReturn(List.of());
            lenient().when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> inv.getArgument(0));
            return entity;
        }

        private void assertBudgetOutOfBounds(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call)
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/budget-out-of-bounds");
        }

        // --- taille ---

        @Test @DisplayName("route (voiture, bus) : la taille est gardée ; avion, bateau, train : ramenée à null")
        void create_road_keepsItemSize_plane_dropsIt() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("CAR", "M", "28.00")).getItemSize())
                .isEqualTo(com.yadony.api.matching.ItemSize.M);
            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("BUS", "XL", "28.00")).getItemSize())
                .isEqualTo(com.yadony.api.matching.ItemSize.XL);
            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("PLANE", "M", "28.00")).getItemSize())
                .isNull();
            assertThat(service.createAndReturnEntity(SENDER_ID,
                withBoatDimensions(requestWith("BOAT", "L", "28.00"))).getItemSize())
                .isNull();
            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("TRAIN", "S", "28.00")).getItemSize())
                .isNull();
        }

        @Test @DisplayName("ancienne app (mode absent = avion) : la taille est ignorée")
        void create_withoutMode_dropsItemSize() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith(null, "M", "28.00")).getItemSize())
                .isNull();
        }

        @Test @DisplayName("route sans taille : acceptée, taille null (jamais exigée)")
        void create_road_withoutItemSize_accepted() {
            stubCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                requestWith("CAR", null, "28.00"));

            assertThat(saved.getItemSize()).isNull();
            assertThat(saved.getTransportMode()).isEqualTo(TransportMode.CAR);
        }

        @Test @DisplayName("« peu importe » : la taille est gardée, en minuscule aussi")
        void create_any_keepsItemSize() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("ANY", "L", "28.00")).getItemSize())
                .isEqualTo(com.yadony.api.matching.ItemSize.L);
            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("ANY", "m", "28.00")).getItemSize())
                .isEqualTo(com.yadony.api.matching.ItemSize.M);
        }

        @Test @DisplayName("modification route → avion : la taille est effacée")
        void update_roadToPlane_clearsItemSize() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, com.yadony.api.matching.ItemSize.L);

            service.update(SENDER_ID, entity.getId(), requestWith("PLANE", null, "28.00"));

            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.PLANE);
            assertThat(entity.getItemSize()).isNull();
        }

        @Test @DisplayName("modification route → avion avec une taille envoyée : effacée quand même")
        void update_roadToPlane_withItemSize_clearsItemSize() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, com.yadony.api.matching.ItemSize.L);

            service.update(SENDER_ID, entity.getId(), requestWith("PLANE", "M", "28.00"));

            assertThat(entity.getItemSize()).isNull();
        }

        @Test @DisplayName("modification : taille absente = conservée (route, « peu importe » ou mode absent)")
        void update_absentItemSize_keepsCurrent() {
            PackageRequestEntity road = stubUpdatable(TransportMode.CAR, com.yadony.api.matching.ItemSize.M);
            service.update(SENDER_ID, road.getId(), requestWith("CAR", null, "28.00"));
            assertThat(road.getItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.M);

            PackageRequestEntity noMode = stubUpdatable(TransportMode.BUS, com.yadony.api.matching.ItemSize.S);
            service.update(SENDER_ID, noMode.getId(), requestWith(null, null, "28.00"));
            assertThat(noMode.getTransportMode()).isEqualTo(TransportMode.BUS);
            assertThat(noMode.getItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.S);

            PackageRequestEntity any = stubUpdatable(null, com.yadony.api.matching.ItemSize.XL);
            service.update(SENDER_ID, any.getId(), requestWith("ANY", null, "28.00"));
            assertThat(any.getItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.XL);
        }

        @Test @DisplayName("modification : « NONE » efface la taille, une valeur la remplace, avion → route sans taille reste null")
        void update_noneClears_valueReplaces() {
            PackageRequestEntity cleared = stubUpdatable(TransportMode.CAR, com.yadony.api.matching.ItemSize.M);
            service.update(SENDER_ID, cleared.getId(), requestWith("CAR", "NONE", "28.00"));
            assertThat(cleared.getItemSize()).isNull();

            PackageRequestEntity replaced = stubUpdatable(TransportMode.CAR, com.yadony.api.matching.ItemSize.M);
            service.update(SENDER_ID, replaced.getId(), requestWith("CAR", "XL", "28.00"));
            assertThat(replaced.getItemSize()).isEqualTo(com.yadony.api.matching.ItemSize.XL);

            PackageRequestEntity planeToRoad = stubUpdatable(TransportMode.PLANE, null);
            service.update(SENDER_ID, planeToRoad.getId(), requestWith("CAR", null, "28.00"));
            assertThat(planeToRoad.getItemSize()).isNull();
        }

        // --- budget ---

        @Test @DisplayName("route : budget de 900 € accepté (voiture, bus, bateau), sans plafond métier")
        void create_road_budget900Eur_accepted() {
            stubCreateSaves();

            for (String mode : List.of("CAR", "BUS", "BOAT")) {
                PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                    withBoatDimensions(requestWith(mode, null, "900.00")));
                // net = 900 / 1,12 (taux global du test)
                assertThat(saved.getTargetPriceEur()).isEqualByComparingTo("803.57");
            }
        }

        @Test @DisplayName("route : le garde-fou technique de 1 000 000 reste (422, jamais une 500 SQL)")
        void create_road_budgetAboveTechnicalGuard_refused422() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("CAR", null, "1000000"))
                .getTargetPriceEur()).isNotNull();
            assertBudgetOutOfBounds(() -> service.createAndReturnEntity(SENDER_ID,
                requestWith("CAR", null, "1000000.01")));
        }

        @Test @DisplayName("avion : 560 € accepté, 561 € refusé en 422")
        void create_plane_budget561Eur_refused422() {
            stubCreateSaves();

            assertThat(service.createAndReturnEntity(SENDER_ID, requestWith("PLANE", null, "560.00"))
                .getTargetPriceEur()).isNotNull();
            assertBudgetOutOfBounds(() -> service.createAndReturnEntity(SENDER_ID,
                requestWith("PLANE", null, "561.00")));
        }

        @Test @DisplayName("« peu importe » : 561 € refusé en 422")
        void create_any_budget561Eur_refused422() {
            stubCreateSaves();

            assertBudgetOutOfBounds(() -> service.createAndReturnEntity(SENDER_ID,
                requestWith("ANY", null, "561.00")));
        }

        @Test @DisplayName("ancienne app (mode absent = avion) : 561 € refusé en 422, comportement inchangé")
        void create_withoutMode_budget561Eur_refused422() {
            stubCreateSaves();

            assertBudgetOutOfBounds(() -> service.createAndReturnEntity(SENDER_ID,
                requestWith(null, null, "561.00")));
        }

        @Test @DisplayName("modification d'une demande route : 900 € accepté (mode conservé)")
        void update_road_budget900Eur_accepted() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, null);

            service.update(SENDER_ID, entity.getId(), requestWith(null, null, "900.00"));

            assertThat(entity.getTargetPriceEur()).isEqualByComparingTo("803.57");
        }

        @Test @DisplayName("modification route → avion avec 900 € : 422, la demande reste en route")
        void update_roadToPlane_budget900_refused422() {
            PackageRequestEntity entity = stubUpdatable(TransportMode.CAR, null);

            assertBudgetOutOfBounds(() -> service.update(SENDER_ID, entity.getId(),
                requestWith("PLANE", null, "900.00")));
            assertThat(entity.getTransportMode()).isEqualTo(TransportMode.CAR);
            verify(repository, never()).save(any());
        }

        @Test @DisplayName("publication d'un brouillon route : pas de plafond de budget rejoué (net seul connu)")
        void publishDraft_road_noBudgetCapReplayed() {
            PackageRequestEntity e = buildEntity(SENDER_ID, PackageRequestStatus.DRAFT);
            e.setTransportMode(TransportMode.CAR);
            e.setTargetPriceEur(new BigDecimal("800.00"));
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.publish(SENDER_ID, e.getId());

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
        }

        // --- réponse ---

        @Test @DisplayName("la réponse porte la taille (nom de l'enum) ; null sans taille")
        void toResponse_exposesItemSize() {
            PackageRequestEntity e = buildEntity(SENDER_ID, PackageRequestStatus.OPEN);
            e.setItemSize(com.yadony.api.matching.ItemSize.L);

            assertThat(service.toResponse(e).itemSize()).isEqualTo("L");
            e.setItemSize(null);
            assertThat(service.toResponse(e).itemSize()).isNull();
        }
    }

    /** Demande valide avec mode brut, taille brute (null = absente) et budget donnés. */
    private PackageRequestCreateRequest requestWith(String transportMode, String itemSize, String budget) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau pour ma mère", new BigDecimal(budget), null,
            "10e arr", "Plateau",
            true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, null, transportMode, itemSize);
    }

    /** Même demande avec des dimensions (60 x 40 x 40 cm), exigées en bateau depuis le lot 3. */
    private static PackageRequestCreateRequest withBoatDimensions(PackageRequestCreateRequest r) {
        return new PackageRequestCreateRequest(
            r.departureCity(), r.arrivalCity(), r.desiredDate(), r.dateToleranceDays(), r.weightKg(),
            r.contentCategory(), r.description(), r.totalBudgetEur(), r.photoUrl(), r.pickupNeighborhood(),
            r.deliveryNeighborhood(), r.negotiable(), r.acceptedPaymentMethods(), r.photoKeys(),
            r.saveAsDraft(), r.promoCode(), r.currency(), r.transportMode(), r.itemSize(), 60, 40, 40);
    }

    /** Demande valide avec un mode brut (null = absent) et un poids donnés. */
    private PackageRequestCreateRequest requestWithModeAndWeight(String transportMode, String weightKg) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal(weightKg), "vetements",
            "Cadeau pour ma mère", new BigDecimal("28.00"), null,
            "10e arr", "Plateau",
            true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, null, transportMode);
    }

    // ─── Shared helpers ─────────────────────────────────────────────────────────

    private PackageRequestEntity buildEntity(UUID senderId, PackageRequestStatus status) {
        PackageRequestEntity entity = new PackageRequestEntity();
        setId(entity, UUID.randomUUID());
        entity.setSenderId(senderId);
        entity.setDepartureCity("Paris");
        entity.setArrivalCity("Dakar");
        entity.setDesiredDate(LocalDate.now().plusDays(7));
        entity.setDateToleranceDays((short) 2);
        entity.setWeightKg(new BigDecimal("5"));
        entity.setParcelSize(ParcelSize.SMALL);
        entity.setTransportMode(com.yadony.api.matching.TransportMode.PLANE);
        entity.setContentCategory("vetements");
        entity.setStatus(status);
        return entity;
    }

    private PackageRequestCreateRequest validRequest() {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau pour ma mère", new BigDecimal("28.00"), null,
            "10e arr", "Plateau",
            true, EnumSet.of(PaymentMethod.STRIPE)
        , List.of(), null);
    }

    /** Demande valide avec le mode de transport brut donné (null = champ absent, « ANY » = peu importe). */
    private PackageRequestCreateRequest requestWithMode(String transportMode) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau pour ma mère", new BigDecimal("28.00"), null,
            "10e arr", "Plateau",
            true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, null, transportMode);
    }

    private PackageRequestCreateRequest requestWithCurrency(String currency) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau pour ma mère", new BigDecimal("28.00"), null,
            "10e arr", "Plateau",
            true, EnumSet.of(PaymentMethod.STRIPE), List.of(), null, null, currency);
    }

    /** Demande ferme (non négociable) au budget et à la devise donnés, carte + espèces. */
    private PackageRequestCreateRequest requestWithBudget(String budget, String currency) {
        return new PackageRequestCreateRequest(
            "Paris", "Dakar",
            LocalDate.now().plusDays(7), 2,
            new BigDecimal("5"), "vetements",
            "Cadeau pour ma mère", new BigDecimal(budget), null,
            "10e arr", "Plateau",
            false, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(), null, null, currency);
    }

    // ========== AvatarUrl in SenderPublicProfile ==========

    @Nested @DisplayName("search() — SenderPublicProfile.avatarUrl")
    class SenderPublicProfileAvatarTests {

        private PackageRequestEntity buildEntity() {
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, UUID.randomUUID());
            e.setSenderId(SENDER_ID);
            e.setDepartureCity("Paris");
            e.setArrivalCity("Dakar");
            e.setDesiredDate(LocalDate.now().plusDays(5));
            e.setWeightKg(new BigDecimal("5"));
            e.setStatus(PackageRequestStatus.OPEN);
            e.setNegotiable(true);
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            return e;
        }

        @Test @DisplayName("sender avec avatarUrl → SenderPublicProfile.avatarUrl propagé")
        void search_senderAvatarUrl_isMapped() {
            sender.setAvatarUrl("https://cdn.example.com/sender.jpg");
            PackageRequestEntity entity = buildEntity();

            when(repository.findAll(
                    org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>>any(),
                    org.mockito.ArgumentMatchers.<org.springframework.data.domain.Pageable>any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var page = service.search(null, org.springframework.data.domain.PageRequest.of(0, 10), SENDER_ID);

            var result = page.getContent().get(0);
            assertThat(result.sender().avatarUrl()).isEqualTo("https://cdn.example.com/sender.jpg");
        }

        @Test @DisplayName("la fiabilité de l'expéditeur n'est plus exposée dans SenderPublicProfile")
        void search_senderIncidentCount_notExposed() throws Exception {
            sender.setSenderCancellationCount(2);
            sender.setSenderHandoverIncidentCount(1);
            PackageRequestEntity entity = buildEntity();

            when(repository.findAll(
                    org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>>any(),
                    org.mockito.ArgumentMatchers.<org.springframework.data.domain.Pageable>any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var page = service.search(null, org.springframework.data.domain.PageRequest.of(0, 10), SENDER_ID);

            var senderJson = com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build().valueToTree(page.getContent().get(0).sender());
            assertThat(senderJson.has("incidentCount")).isFalse();
            assertThat(senderJson.has("senderIncidentCount")).isFalse();
            assertThat((sender.getSenderCancellationCount() + sender.getSenderHandoverIncidentCount())).isEqualTo(3);
        }

        @Test @DisplayName("sender sans avatarUrl → SenderPublicProfile.avatarUrl null")
        void search_senderNoAvatarUrl_null() {
            // sender.avatarUrl is null by default
            PackageRequestEntity entity = buildEntity();

            when(repository.findAll(
                    org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>>any(),
                    org.mockito.ArgumentMatchers.<org.springframework.data.domain.Pageable>any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            when(userRepository.findAllById(any())).thenReturn(List.of(sender));
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var page = service.search(null, org.springframework.data.domain.PageRequest.of(0, 10), SENDER_ID);

            var result = page.getContent().get(0);
            assertThat(result.sender().avatarUrl()).isNull();
        }

        @Test @DisplayName("sender introuvable → SenderPublicProfile.avatarUrl null")
        void search_senderNotFound_avatarUrlNull() {
            PackageRequestEntity entity = buildEntity();

            when(repository.findAll(
                    org.mockito.ArgumentMatchers.<org.springframework.data.jpa.domain.Specification<PackageRequestEntity>>any(),
                    org.mockito.ArgumentMatchers.<org.springframework.data.domain.Pageable>any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(entity)));
            // Batch returns empty — sender not found
            when(userRepository.findAllById(any())).thenReturn(List.of());
            when(favoriteRepository.findTargetIds(any(), any())).thenReturn(List.of());

            var page = service.search(null, org.springframework.data.domain.PageRequest.of(0, 10), SENDER_ID);

            var result = page.getContent().get(0);
            assertThat(result.sender().avatarUrl()).isNull();
        }
    }

    // ========== Brouillons ==========

    /** Construit une requête de création valide ; saveAsDraft piloté par l'appelant. */
    private PackageRequestCreateRequest draftRequest(Boolean saveAsDraft) {
        return new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(10), 2,
                new BigDecimal("3.0"), "Documents", null, new BigDecimal("30.00"), null, null, null,
                true, EnumSet.of(PaymentMethod.STRIPE), null, saveAsDraft);
    }

    @Nested @DisplayName("create() — brouillon")
    class CreateDraft {

        @BeforeEach
        void stubSave() {
            // lenient : create_asDraft_overLimit_throws403 lève 403 avant d'atteindre
            // repository.save(), ce qui rendrait ce stub "inutile" en strict-stubs.
            lenient().when(repository.save(any(PackageRequestEntity.class))).thenAnswer(inv -> {
                PackageRequestEntity e = inv.getArgument(0);
                setId(e, UUID.randomUUID());
                return e;
            });
        }

        @Test @DisplayName("saveAsDraft=true → statut DRAFT, aucun event, aucun disclaimer")
        void create_asDraft_doesNotPublish() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                    .thenReturn(0L);

            service.create(SENDER_ID, draftRequest(true));

            ArgumentCaptor<PackageRequestEntity> captor =
                    ArgumentCaptor.forClass(PackageRequestEntity.class);
            verify(repository).save(captor.capture());
            PackageRequestEntity saved = captor.getValue();

            assertThat(saved.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            // Le disclaimer douanier se signe à la publication, pas à la rédaction.
            assertThat(saved.getDisclaimerSignedAt()).isNull();
            // L'event déclenche les alertes corridor : le publier notifierait une
            // demande que personne ne peut voir.
            verify(eventPublisher, never()).publishEvent(any(PackageRequestCreatedEvent.class));
            verify(auditService).log(eq("PACKAGE_REQUEST"), any(), eq("DRAFT_CREATED"),
                    eq(SENDER_ID), any());
        }

        @Test @DisplayName("brouillon : KYC non vérifié accepté")
        void create_asDraft_doesNotRequireKyc() {
            sender.setKycStatus(KycStatus.PENDING);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                    .thenReturn(0L);

            assertThatCode(() -> service.create(SENDER_ID, draftRequest(true)))
                    .doesNotThrowAnyException();
        }

        @Test @DisplayName("brouillon : ne compte pas dans maxOpenRequestsPerSender")
        void create_asDraft_ignoresOpenQuota() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                    .thenReturn(0L);

            service.create(SENDER_ID, draftRequest(true));

            verify(repository, never()).countBySenderIdAndStatusIn(any(), any());
        }

        @Test @DisplayName("limite de brouillons atteinte → 403 draft-limit-reached")
        void create_asDraft_overLimit_throws403() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            // maxDrafts() vaut 1 par défaut quand yadony.limits.drafts n'est pas configuré.
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                    .thenReturn(1L);

            assertThatThrownBy(() -> service.create(SENDER_ID, draftRequest(true)))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("draft-limit-reached");
        }

        @Test @DisplayName("offre PRO fermee : le compte standard beneficie du quota PRO de brouillons")
        void create_asDraft_overStandardLimit_proDisabled_usesProQuota() {
            // Un quota dont le depassement ne peut pas s'acheter n'est qu'un mur : quand
            // l'offre PRO est fermee, le plafond PRO (10) s'applique a tout le monde.
            PackageRequestService proClosed = serviceWithProEnabled(
                    new PackageRequestSearchMapper(userRepository, cityRepository, storageService, photoService,
                            com.yadony.api.config.PlatformSettingsTestFactory.withProEnabled(false),
                            commissionGridService),
                    false);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                    .thenReturn(1L);

            assertThatCode(() -> proClosed.create(SENDER_ID, draftRequest(true)))
                    .doesNotThrowAnyException();
        }

        @Test @DisplayName("saveAsDraft=null → publication directe (comportement historique)")
        void create_nullFlag_publishesDirectly() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);

            service.create(SENDER_ID, draftRequest(null));

            ArgumentCaptor<PackageRequestEntity> captor =
                    ArgumentCaptor.forClass(PackageRequestEntity.class);
            verify(repository).save(captor.capture());
            assertThat(captor.getValue().getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            verify(eventPublisher).publishEvent(any(PackageRequestCreatedEvent.class));
        }
    }

    @Nested @DisplayName("publish()")
    class Publish {

        private PackageRequestEntity draft(UUID id) {
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, id);
            e.setSenderId(SENDER_ID);
            e.setDepartureCity("Paris");
            e.setArrivalCity("Dakar");
            e.setDesiredDate(LocalDate.now().plusDays(10));
            e.setDateToleranceDays((short) 2);
            e.setWeightKg(new BigDecimal("3.0"));
            e.setContentCategory("Documents");
            e.setTargetPriceEur(new BigDecimal("30.00"));
            e.setNegotiable(true);
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            e.setStatus(PackageRequestStatus.DRAFT);
            return e;
        }

        @Test @DisplayName("DRAFT → OPEN + event + disclaimer signé + audit PUBLISHED")
        void publish_draft_becomesOpen() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.publish(SENDER_ID, id);

            verify(transportModeGuard).assertRequestModeAllowed(e.getTransportMode());
            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(e.getDisclaimerSignedAt()).isNotNull();
            verify(eventPublisher).publishEvent(any(PackageRequestCreatedEvent.class));
            verify(eventPublisher).publishEvent(any(
                    com.yadony.api.requests.event.PackageRequestDescriptionSubmittedEvent.class));
            verify(auditService).log(eq("PACKAGE_REQUEST"), eq(id), eq("PUBLISHED"),
                    eq(SENDER_ID), any());
        }

        @Test @DisplayName("brouillon BOAT, bateau éteint → le garde lève 422, le brouillon reste DRAFT")
        void publish_boatDraft_whenGuardRefuses_throws422_andStaysDraft() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setTransportMode(TransportMode.BOAT);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            doThrow(new com.yadony.api.common.YadonyBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "transport-mode-disabled", "Mode de transport indisponible", "bateau"))
                .when(transportModeGuard).assertRequestModeAllowed(TransportMode.BOAT);

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled"));

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            verify(repository, never()).save(any());
            verifyNoInteractions(eventPublisher);
        }

        @Test @DisplayName("brouillon sans date → publié tel quel (« Date flexible »)")
        void publish_draftWithoutDate_becomesOpen() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setDesiredDate(null);
            e.setDateToleranceDays(null);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            var resp = service.publish(SENDER_ID, id);

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(resp.desiredDate()).isNull();
            verify(eventPublisher).publishEvent(any(PackageRequestCreatedEvent.class));
        }

        @Test @DisplayName("non-propriétaire → 404 (ne révèle pas l'existence)")
        void publish_notOwner_throws404() {
            UUID id = UUID.randomUUID();
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(draft(id)));

            assertThatThrownBy(() -> service.publish(UUID.randomUUID(), id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/not-found");
        }

        @Test @DisplayName("déjà publiée → 409 request/not-draft")
        void publish_alreadyOpen_throws409() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setStatus(PackageRequestStatus.OPEN);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/not-draft");
        }

        @Test @DisplayName("KYC non vérifié → 403 kyc/not-verified")
        void publish_kycNotVerified_throws403() {
            UUID id = UUID.randomUUID();
            sender.setKycStatus(KycStatus.PENDING);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(draft(id)));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("kyc/not-verified");
        }

        @Test @DisplayName("date devenue trop lointaine → 422 request/date-too-far")
        void publish_dateTooFar_throws422() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setDesiredDate(LocalDate.now().plusDays(120));
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/date-too-far");
        }

        @Test @DisplayName("quota de demandes ouvertes atteint → 409 max-open-reached")
        void publish_overOpenQuota_throws409() {
            UUID id = UUID.randomUUID();
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(draft(id)));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(1);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(1L);

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/max-open-reached");
        }

        @Test @DisplayName("date déjà passée → 422 request/desired-date-in-past")
        void publish_desiredDateInPast_throws422() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setDesiredDate(LocalDate.now().minusDays(5));  // Passée de 5 jours
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/desired-date-in-past");
        }

        @Test @DisplayName("budget absent → 422 request/target-price-required")
        void publish_withoutBudget_throws422() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = draft(id);
            e.setTargetPriceEur(null);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> service.publish(SENDER_ID, id))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("request/target-price-required");
        }
    }

    @Nested @DisplayName("unpublish()")
    class Unpublish {

        private PackageRequestEntity openRequest(UUID id) {
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, id);
            e.setSenderId(SENDER_ID);
            e.setDepartureCity("Paris");
            e.setArrivalCity("Dakar");
            e.setDesiredDate(LocalDate.now().plusDays(10));
            e.setDateToleranceDays((short) 2);
            e.setWeightKg(new BigDecimal("3.0"));
            e.setContentCategory("Documents");
            e.setNegotiable(true);
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
            e.setStatus(PackageRequestStatus.OPEN);
            return e;
        }

        @Test @DisplayName("OPEN sans offre → DRAFT + audit UNPUBLISHED")
        void unpublish_openWithoutOffers_becomesDraft() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = openRequest(id);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(threadRepository.findByPackageRequestId(id)).thenReturn(List.of());
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                .thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.unpublish(SENDER_ID, id);

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            verify(auditService).log(eq("PACKAGE_REQUEST"), eq(id), eq("UNPUBLISHED"),
                eq(SENDER_ID), any());
        }

        @Test @DisplayName("au moins une offre → 409 request/has-offers")
        void unpublish_withOffers_throws409() {
            UUID id = UUID.randomUUID();
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(openRequest(id)));
            when(threadRepository.findByPackageRequestId(id))
                .thenReturn(List.of(new NegotiationThreadEntity()));

            assertThatThrownBy(() -> service.unpublish(SENDER_ID, id))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/has-offers");
        }

        @Test @DisplayName("statut non OPEN → 409 request/not-unpublishable")
        void unpublish_notOpen_throws409() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = openRequest(id);
            e.setStatus(PackageRequestStatus.ACCEPTED);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));

            assertThatThrownBy(() -> service.unpublish(SENDER_ID, id))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/not-unpublishable");
        }

        @Test @DisplayName("non-propriétaire → 403 request/forbidden")
        void unpublish_notOwner_throws403() {
            UUID id = UUID.randomUUID();
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(openRequest(id)));

            assertThatThrownBy(() -> service.unpublish(UUID.randomUUID(), id))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("request/forbidden");
        }

        @Test @DisplayName("quota de brouillons atteint → 403 draft-limit-reached")
        void unpublish_overDraftQuota_throws403() {
            UUID id = UUID.randomUUID();
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(openRequest(id)));
            when(threadRepository.findByPackageRequestId(id)).thenReturn(List.of());
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatus(SENDER_ID, PackageRequestStatus.DRAFT))
                .thenReturn(1L);

            assertThatThrownBy(() -> service.unpublish(SENDER_ID, id))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("draft-limit-reached");
        }
    }

    @Nested @DisplayName("update() — brouillon")
    class UpdateDraft {

        @Test @DisplayName("éditer un brouillon le laisse DRAFT")
        void update_draft_staysDraft() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, id);
            e.setSenderId(SENDER_ID);
            e.setStatus(PackageRequestStatus.DRAFT);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(threadRepository.findByPackageRequestId(id)).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.update(SENDER_ID, id, draftRequest(null));

            // Sans garde, update() posait OPEN en dur et publiait le brouillon en
            // silence — la demande devenait visible de tous à la première édition.
            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            // Brouillon invisible des tiers : pas de détection automatique tant qu'il n'est pas publié.
            verify(eventPublisher, never()).publishEvent(any(
                com.yadony.api.requests.event.PackageRequestDescriptionSubmittedEvent.class));
        }

        @Test @DisplayName("éditer une demande en négociation la repasse OPEN")
        void update_negotiating_returnsToOpen() {
            UUID id = UUID.randomUUID();
            PackageRequestEntity e = new PackageRequestEntity();
            setId(e, id);
            e.setSenderId(SENDER_ID);
            e.setStatus(PackageRequestStatus.NEGOTIATING);
            when(repository.findByIdForUpdate(id)).thenReturn(Optional.of(e));
            when(threadRepository.findByPackageRequestId(id)).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.update(SENDER_ID, id, draftRequest(null));

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
        }
    }

    // ─── Valeur estimée du colis (signature du risque de saisie douanière) ──────

    @Nested @DisplayName("valeur du colis et signature douane (création, brouillon, édition, publication)")
    class ParcelValueTests {

        /** Contrôles d'une création publiée qui précèdent la règle douane (KYC, quota de demandes ouvertes). */
        private void stubPublishedCreateChecks() {
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
        }

        private void stubPublishedCreateSaves() {
            stubPublishedCreateChecks();
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));
        }

        /** Demande portant une valeur ; devise de la demande et devise de la valeur facultatives (null = absentes). */
        private PackageRequestCreateRequest withParcelValue(Boolean saveAsDraft, String currency, String value,
                                                            String valueCurrency, Boolean acknowledged) {
            return new PackageRequestCreateRequest(
                "Paris", "Dakar", LocalDate.now().plusDays(7), 2,
                new BigDecimal("5"), "vetements", "Cadeau pour ma mère", new BigDecimal("28.00"), null,
                "10e arr", "Plateau", true, EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), List.of(),
                saveAsDraft, null, currency, null, null, null, null, null,
                value == null ? null : new BigDecimal(value), valueCurrency, acknowledged);
        }

        /** Demande déjà enregistrée, au statut donné, qui porte une valeur et, ou non, une signature douane. */
        private PackageRequestEntity storedWithValue(PackageRequestStatus status, String amount, String currency,
                                                     String eur, LocalDateTime signedAt) {
            PackageRequestEntity e = buildEntity(SENDER_ID, status);
            e.setCurrency(currency);
            e.setTargetPriceEur(new BigDecimal("25.00"));
            e.setNegotiable(true);
            e.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.CASH));
            e.setParcelValueAmount(new BigDecimal(amount));
            e.setParcelValueCurrency(currency);
            e.setParcelValueEur(new BigDecimal(eur));
            e.setCustomsRiskAcknowledgedAt(signedAt);
            return e;
        }

        private void stubEditable(PackageRequestEntity e) {
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(threadRepository.findByPackageRequestId(e.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));
        }

        /** Charge de l'unique ligne d'audit {@code action} écrite pour la demande. */
        @SuppressWarnings("unchecked")
        private java.util.Map<String, Object> audit(String action) {
            ArgumentCaptor<java.util.Map<String, Object>> payload = ArgumentCaptor.forClass(java.util.Map.class);
            verify(auditService).log(eq("PACKAGE_REQUEST"), any(), eq(action), eq(SENDER_ID), payload.capture());
            return payload.getValue();
        }

        private void assertCustomsRefusal(ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call).isInstanceOfSatisfying(
                com.yadony.api.common.YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                });
        }

        // --- création ---

        @Test @DisplayName("publication directe, valeur > 500 € sans case cochée → 422 customs-risk-not-acknowledged, rien d'écrit")
        void create_publish_highValueWithoutAck_throws422() {
            stubPublishedCreateChecks();

            for (Boolean acknowledged : java.util.Arrays.asList(null, Boolean.FALSE)) {
                assertCustomsRefusal(() -> service.createAndReturnEntity(SENDER_ID,
                    withParcelValue(null, null, "500.01", null, acknowledged)));
            }
            verify(repository, never()).save(any());
            verifyNoInteractions(eventPublisher, auditService);
        }

        @Test @DisplayName("publication directe, 750 € cochés → montant, devise, équivalent euros, signature à l'heure du disclaimer")
        void create_publish_highValueWithAck_storesValueAndAckTimestamp() {
            stubPublishedCreateSaves();
            LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, null, "750", null, true));

            assertThat(saved.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(saved.getParcelValueAmount()).isEqualByComparingTo("750");
            assertThat(saved.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(saved.getParcelValueEur()).isEqualByComparingTo("750.0000");
            assertThat(saved.getCustomsRiskAcknowledgedAt())
                .isBetween(before, LocalDateTime.now(ZoneOffset.UTC))
                .isEqualTo(saved.getDisclaimerSignedAt());
            assertThat(audit("CREATED"))
                .containsEntry("corridor", "Paris->Dakar")
                .containsEntry("parcelValue", "750 EUR")
                .containsEntry("customsRiskAcknowledgedAt", saved.getCustomsRiskAcknowledgedAt().toString());
        }

        @Test @DisplayName("500 € exactement : case cochée enregistrée, sans case accepté (seuil strict) sans signature")
        void create_publish_valueAtThreshold_ackRecordedWhenTicked() {
            stubPublishedCreateSaves();

            PackageRequestEntity acked = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, null, "500.00", null, true));
            PackageRequestEntity notAcked = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, null, "500", null, null));

            assertThat(acked.getParcelValueEur()).isEqualByComparingTo("500.0000");
            assertThat(acked.getCustomsRiskAcknowledgedAt()).isNotNull();
            assertThat(notAcked.getParcelValueAmount()).isEqualByComparingTo("500");
            assertThat(notAcked.getCustomsRiskAcknowledgedAt()).isNull();
        }

        @Test @DisplayName("brouillon, valeur > 500 € sans case cochée → enregistré, sans signature")
        void create_draft_highValueWithoutAck_savesWithoutAckTimestamp() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(true, null, "750", null, null));

            assertThat(saved.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            assertThat(saved.getParcelValueAmount()).isEqualByComparingTo("750");
            assertThat(saved.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(saved.getParcelValueEur()).isEqualByComparingTo("750.0000");
            assertThat(saved.getCustomsRiskAcknowledgedAt()).isNull();
            assertThat(saved.getDisclaimerSignedAt()).isNull();
            assertThat(audit("DRAFT_CREATED"))
                .containsEntry("parcelValue", "750 EUR")
                .containsEntry("customsRiskAcknowledgedAt", "null");
        }

        @Test @DisplayName("brouillon, valeur > 500 € cochée → signature enregistrée (elle vaudra à la publication)")
        void create_draft_highValueWithAck_storesAckTimestamp() {
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(true, null, "750", null, true));

            assertThat(saved.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            assertThat(saved.getCustomsRiskAcknowledgedAt()).isNotNull();
            assertThat(saved.getDisclaimerSignedAt()).isNull();
        }

        @Test @DisplayName("devise de la valeur absente → celle de la demande (400 000 F CFA = 609,7961 €)")
        void create_parcelValueCurrencyDefaultsToRequestCurrency() {
            stubPublishedCreateSaves();
            when(exchangeRateLookup.unitsPerEur("XOF")).thenReturn(new BigDecimal("655.957"));

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, "XOF", "400000", null, true));

            assertThat(saved.getCurrency()).isEqualTo("XOF");
            assertThat(saved.getParcelValueAmount()).isEqualByComparingTo("400000");
            assertThat(saved.getParcelValueCurrency()).isEqualTo("XOF");
            assertThat(saved.getParcelValueEur()).isEqualByComparingTo("609.7961");
            assertThat(saved.getCustomsRiskAcknowledgedAt()).isNotNull();
        }

        @Test @DisplayName("devise de la valeur fournie → gardée (normalisée) ; hors catalogue → 422 currency-unsupported")
        void create_parcelValueCurrencyGiven_isValidatedAndKept() {
            stubPublishedCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, "XOF", "300", "eur", null));

            assertThat(saved.getCurrency()).isEqualTo("XOF");
            assertThat(saved.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(saved.getParcelValueEur()).isEqualByComparingTo("300.0000");

            assertThatThrownBy(() -> service.createAndReturnEntity(SENDER_ID,
                withParcelValue(null, "XOF", "300", "JPY", null)))
                .isInstanceOfSatisfying(com.yadony.api.common.YadonyBusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("currency-unsupported");
                });
            verify(repository, times(1)).save(any());
            verifyNoInteractions(exchangeRateLookup);
        }

        @Test @DisplayName("ancienne app sans valeur → demande créée, quatre champs nuls, aucun taux lu")
        void create_noParcelValue_legacyAccepted() {
            stubPublishedCreateSaves();

            PackageRequestEntity saved = service.createAndReturnEntity(SENDER_ID, validRequest());

            assertThat(saved.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(saved.getParcelValueAmount()).isNull();
            assertThat(saved.getParcelValueCurrency()).isNull();
            assertThat(saved.getParcelValueEur()).isNull();
            assertThat(saved.getCustomsRiskAcknowledgedAt()).isNull();
            var response = service.toResponse(saved);
            assertThat(response.parcelValue()).isNull();
            assertThat(response.parcelValueCurrency()).isNull();
            assertThat(response.highValueParcel()).isFalse();
            assertThat(audit("CREATED"))
                .containsEntry("parcelValue", "null")
                .containsEntry("customsRiskAcknowledgedAt", "null");
            verifyNoInteractions(exchangeRateLookup);
        }

        // --- publication d'un brouillon ---

        @Test @DisplayName("publication d'un brouillon > 500 € sans signature enregistrée → 422, il reste brouillon")
        void publish_highValueWithoutStoredAck_throws422CustomsRiskNotAcknowledged() {
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.DRAFT, "750", "EUR", "750.0000", null);
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

            assertCustomsRefusal(() -> service.publish(SENDER_ID, e.getId()));

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            assertThat(e.getDisclaimerSignedAt()).isNull();
            verify(repository, never()).save(any());
            verifyNoInteractions(eventPublisher, exchangeRateLookup);
        }

        @Test @DisplayName("publication d'un brouillon > 500 € signé → OPEN, signature d'origine gardée, pastille dans la réponse")
        void publish_highValueWithStoredAck_succeeds() {
            LocalDateTime signedAt = LocalDateTime.of(2026, 11, 30, 18, 5);
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.DRAFT, "400000", "XOF", "609.7961", signedAt);
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            var response = service.publish(SENDER_ID, e.getId());

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(e.getCustomsRiskAcknowledgedAt()).isEqualTo(signedAt);
            assertThat(response.parcelValue()).isEqualByComparingTo("400000");
            assertThat(response.parcelValueCurrency()).isEqualTo("XOF");
            assertThat(response.highValueParcel()).isTrue();
            assertThat(audit("PUBLISHED"))
                .containsEntry("parcelValue", "400000 XOF")
                .containsEntry("customsRiskAcknowledgedAt", signedAt.toString());
            // Verdict relu tel qu'enregistré : aucun taux du jour n'est lu à la publication.
            verifyNoInteractions(exchangeRateLookup);
        }

        @Test @DisplayName("publication : l'équivalent euros enregistré fait foi, sans reconversion au taux du jour")
        void publish_storedEurAtOrBelowThreshold_publishesWithoutAck_noReconversion() {
            // 327 000 F CFA enregistrés à 499,90 € : sous le seuil au taux de la saisie. Si le taux avait bougé
            // depuis, une reconversion pourrait franchir 500 € ; la publication ne reconvertit pas.
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.DRAFT, "327000", "XOF", "499.9000", null);
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(config.maxOpenRequestsPerSender()).thenReturn(10);
            when(repository.countBySenderIdAndStatusIn(eq(SENDER_ID), any())).thenReturn(0L);
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));

            service.publish(SENDER_ID, e.getId());

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.OPEN);
            assertThat(e.getCustomsRiskAcknowledgedAt()).isNull();
            verifyNoInteractions(exchangeRateLookup);
        }

        // --- édition ---

        @Test @DisplayName("édition : valeur ramenée à 500 €, case cochée → signature gardée, pastille retirée")
        void update_valueLoweredToThresholdWithAck_keepsAckTimestamp() {
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "800", "EUR", "800.0000",
                LocalDateTime.of(2026, 11, 30, 18, 5));
            stubEditable(e);

            var response = service.update(SENDER_ID, e.getId(), withParcelValue(null, null, "500", null, true));

            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("500");
            assertThat(e.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("500.0000");
            assertThat(e.getCustomsRiskAcknowledgedAt()).isNotNull();
            assertThat(response.highValueParcel()).isFalse();
            assertThat(audit("UPDATED"))
                .containsEntry("parcelValue", "500 EUR")
                .containsEntry("customsRiskAcknowledgedAt", String.valueOf(e.getCustomsRiskAcknowledgedAt()));
        }

        @Test @DisplayName("édition d'une demande publiée : valeur portée au-delà de 500 € → case exigée (422), puis acceptée signée")
        void update_valueRaisedAboveThreshold_requiresAck() {
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "300", "EUR", "300.0000", null);
            when(repository.findByIdForUpdate(e.getId())).thenReturn(Optional.of(e));

            assertCustomsRefusal(() -> service.update(SENDER_ID, e.getId(),
                withParcelValue(null, null, "650", null, null)));
            // Refus avant toute écriture : ancienne valeur intacte, offres en cours non rejetées.
            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("300");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("300.0000");
            verify(repository, never()).save(any());
            verify(threadRepository, never()).save(any());

            when(threadRepository.findByPackageRequestId(e.getId())).thenReturn(List.of());
            when(repository.save(any(PackageRequestEntity.class))).thenAnswer(i -> i.getArgument(0));
            LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);

            var response = service.update(SENDER_ID, e.getId(), withParcelValue(null, null, "650", null, true));

            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("650");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("650.0000");
            assertThat(e.getCustomsRiskAcknowledgedAt()).isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
            assertThat(response.highValueParcel()).isTrue();
        }

        @Test @DisplayName("édition d'un brouillon : valeur > 500 € sans case → enregistrée sans signature (exigée à la publication)")
        void update_draft_highValueWithoutAck_savedWithoutAckTimestamp() {
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.DRAFT, "300", "EUR", "300.0000", null);
            stubEditable(e);

            service.update(SENDER_ID, e.getId(), withParcelValue(null, null, "900", null, null));

            assertThat(e.getStatus()).isEqualTo(PackageRequestStatus.DRAFT);
            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("900");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("900.0000");
            assertThat(e.getCustomsRiskAcknowledgedAt()).isNull();
        }

        @Test @DisplayName("édition par une ancienne app (sans valeur) → valeur et signature enregistrées conservées")
        void update_withoutParcelValue_keepsStoredValueAndAck() {
            LocalDateTime signedAt = LocalDateTime.of(2026, 11, 30, 18, 5);
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "800", "EUR", "800.0000", signedAt);
            stubEditable(e);

            service.update(SENDER_ID, e.getId(), validRequest());

            assertThat(e.getParcelValueAmount()).isEqualByComparingTo("800");
            assertThat(e.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(e.getParcelValueEur()).isEqualByComparingTo("800.0000");
            assertThat(e.getCustomsRiskAcknowledgedAt()).isEqualTo(signedAt);
            verifyNoInteractions(exchangeRateLookup);
        }

        // --- réponses ---

        @Test @DisplayName("détail et recherche : valeur, devise et pastille « > 500 € » lues sur l'équivalent euros enregistré")
        void toResponse_and_searchMapper_exposeParcelValueAndHighFlag() {
            PackageRequestSearchMapper mapper = new PackageRequestSearchMapper(
                userRepository, cityRepository, storageService, photoService,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                commissionGridService);
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "400000", "XOF", "609.7961",
                LocalDateTime.of(2026, 11, 30, 18, 5));

            var detail = service.toResponse(e);
            PackageRequestSearchResponse card = mapper.toSearchResponse(e, false, ViewerPaymentCapabilities.NONE,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of());

            assertThat(detail.parcelValue()).isEqualByComparingTo("400000");
            assertThat(detail.parcelValueCurrency()).isEqualTo("XOF");
            assertThat(detail.highValueParcel()).isTrue();
            // La copie convertie (détail lu par getById) garde la valeur et la pastille.
            var converted = detail.withConvertedPrice(new BigDecimal("42.69"), "EUR");
            assertThat(converted.parcelValue()).isEqualByComparingTo("400000");
            assertThat(converted.parcelValueCurrency()).isEqualTo("XOF");
            assertThat(converted.highValueParcel()).isTrue();
            assertThat(card.parcelValue()).isEqualByComparingTo("400000");
            assertThat(card.parcelValueCurrency()).isEqualTo("XOF");
            assertThat(card.highValueParcel()).isTrue();

            // 500 € pile : seuil strict, pas de pastille.
            e.setParcelValueEur(new BigDecimal("500.0000"));
            assertThat(service.toResponse(e).highValueParcel()).isFalse();
            assertThat(mapper.toSearchResponse(e, false, ViewerPaymentCapabilities.NONE,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of()).highValueParcel()).isFalse();

            // Sans valeur (ancienne demande) : champs nuls, pas de pastille.
            e.setParcelValueAmount(null);
            e.setParcelValueCurrency(null);
            e.setParcelValueEur(null);
            var legacyDetail = service.toResponse(e);
            var legacyCard = mapper.toSearchResponse(e, false, ViewerPaymentCapabilities.NONE,
                java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
            assertThat(legacyDetail.parcelValue()).isNull();
            assertThat(legacyDetail.parcelValueCurrency()).isNull();
            assertThat(legacyDetail.highValueParcel()).isFalse();
            assertThat(legacyCard.parcelValue()).isNull();
            assertThat(legacyCard.parcelValueCurrency()).isNull();
            assertThat(legacyCard.highValueParcel()).isFalse();
            verifyNoInteractions(exchangeRateLookup);
        }

        @Test @DisplayName("invité (session anonyme) : détail et carte de recherche servent valeur et devise nulles, sans pastille")
        void toResponse_and_searchMapper_hideParcelValueFromGuest() {
            PackageRequestSearchMapper mapper = new PackageRequestSearchMapper(
                userRepository, cityRepository, storageService, photoService,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                commissionGridService);
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "750", "EUR", "750.0000",
                LocalDateTime.of(2026, 11, 30, 18, 5));
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("uid-invite", null,
                    List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority(
                        com.yadony.api.common.GuestSession.ROLE_GUEST))));
            try {
                var detail = service.toResponse(e);
                PackageRequestSearchResponse card = mapper.toSearchResponse(e, false, ViewerPaymentCapabilities.NONE,
                    java.util.Map.of(), java.util.Map.of(), java.util.Map.of());

                assertThat(detail.parcelValue()).isNull();
                assertThat(detail.parcelValueCurrency()).isNull();
                assertThat(detail.highValueParcel()).isFalse();
                assertThat(card.parcelValue()).isNull();
                assertThat(card.parcelValueCurrency()).isNull();
                assertThat(card.highValueParcel()).isFalse();
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
            // Même demande lue hors session anonyme : la valeur revient.
            assertThat(service.toResponse(e).parcelValue()).isEqualByComparingTo("750");
            assertThat(service.toResponse(e).highValueParcel()).isTrue();
        }

        @Test @DisplayName("recherche voyageur : la carte servie par search() porte la valeur et la pastille")
        void search_cardCarriesParcelValue() {
            PackageRequestEntity e = storedWithValue(PackageRequestStatus.OPEN, "750", "EUR", "750.0000",
                LocalDateTime.of(2026, 11, 30, 18, 5));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                                    any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(e)));

            // Lecteur : un voyageur, pas l'expéditeur.
            var page = service.search(
                org.springframework.data.jpa.domain.Specification.where(null),
                org.springframework.data.domain.PageRequest.of(0, 20),
                UUID.randomUUID());

            assertThat(page.getContent()).singleElement().satisfies(card -> {
                assertThat(card.parcelValue()).isEqualByComparingTo("750");
                assertThat(card.parcelValueCurrency()).isEqualTo("EUR");
                assertThat(card.highValueParcel()).isTrue();
            });
        }
    }
}
