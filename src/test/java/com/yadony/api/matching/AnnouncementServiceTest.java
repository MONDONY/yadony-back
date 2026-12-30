package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.config.YadonyConfigProperties;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.favorites.FavoriteTargetType;
import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.AnnouncementDetailResponse;
import com.yadony.api.matching.dto.AnnouncementRequest;
import com.yadony.api.matching.dto.AnnouncementResponse;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.events.AnnouncementDeletedEvent;
import com.yadony.api.matching.events.TripArrivedEvent;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.settings.UserBusinessPrefsEntity;
import com.yadony.api.payments.currency.ActiveCurrencyResolver;
import com.yadony.api.payments.currency.ExchangeRateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.assertj.core.api.ThrowableAssert;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.mockito.ArgumentMatchers;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementService — tests unitaires")
class AnnouncementServiceTest {

    @Mock private AnnouncementRepository announcementRepository;
    @Mock private BidRepository bidRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private PriceGridService priceGridService;
    @Mock private com.yadony.api.country.FlagService flagService;
    @Mock private com.yadony.api.common.StorageService storageService;
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private ActiveCurrencyResolver activeCurrencyResolver;
    @Mock private ExchangeRateService exchangeRateService;

    @org.junit.jupiter.api.BeforeEach
    void stubDefaultActiveCurrency() {
        org.mockito.Mockito.lenient()
                .when(activeCurrencyResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn("EUR");
        org.mockito.Mockito.lenient()
                .when(activeCurrencyResolver.resolveDisplay(org.mockito.ArgumentMatchers.any()))
                .thenReturn("EUR");
        // Repli neutre : conversion identité tant qu'un test ne stub pas explicitement un
        // taux différent de EUR (le fil devenu multidevise, Tâche 10, convertit toujours).
        org.mockito.Mockito.lenient()
                .when(exchangeRateService.convert(org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(0));
    }
    @Mock private com.yadony.api.requests.repository.PackageRequestRepository packageRequestRepository;
    @Mock private com.yadony.api.requests.repository.NegotiationThreadRepository negotiationThreadRepository;
    @Mock private com.yadony.api.notifications.NotificationDispatcher notificationDispatcher;
    @Mock private com.yadony.api.common.BlockVisibility blockVisibility;
    @Mock private AnnouncementViewService announcementViewService;
    @Mock private TripStorePort tripStorePort;
    @Mock private TravelerPayoutNetworksPort travelerPayoutNetworksPort;

    private AnnouncementService announcementService;

    /** Garde réelle sur des interrupteurs simulés : route et bateau ouverts par défaut. */
    private com.yadony.api.config.PlatformSettingsService transportSettings;
    private TransportModeGuard transportModeGuard;

    @org.junit.jupiter.api.BeforeEach
    void initService() {
        transportSettings = org.mockito.Mockito.mock(com.yadony.api.config.PlatformSettingsService.class);
        org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(true);
        org.mockito.Mockito.lenient().when(transportSettings.transportRoadEnabled()).thenReturn(true);
        transportModeGuard = new TransportModeGuard(transportSettings, new BoatCarrierPolicy());
        YadonyConfigProperties config = new YadonyConfigProperties(null, null,
                new YadonyConfigProperties.Urgency(3), null);
        // Pass-through: return the key/URL as-is so avatar URL assertions remain valid
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));
        // Real mapper wired to the same mocks so SearchTests assertions remain valid
        AnnouncementSearchMapper realMapper = new AnnouncementSearchMapper(
                userRepository, bidRepository, priceGridService, storageService,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3));
        announcementService = new AnnouncementService(
                announcementRepository, bidRepository, userRepository,
                auditService, eventPublisher, config,
                com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                priceGridService, flagService,
                storageService, favoriteRepository, activeCurrencyResolver, exchangeRateService, realMapper, packageRequestRepository,
                negotiationThreadRepository, notificationDispatcher, blockVisibility, announcementViewService, travelerPayoutNetworksPort,
                new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0),
                new com.yadony.api.matching.ranking.TripScoreCalculator(
                        new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0)),
                org.mockito.Mockito.mock(TravelerParcelsNetPort.class),
                transportModeGuard,
                org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class), tripStorePort);
    }

    private static final String FIREBASE_UID = "uid-traveler-001";
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();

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

    private UserEntity buildTraveler() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(FIREBASE_UID);
        u.getRoles().add(Role.TRAVELER);
        setId(u, USER_ID);
        return u;
    }

    private AnnouncementEntity buildAnnouncement(UserEntity traveler) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setAvailableKg(BigDecimal.valueOf(20));
        a.setTotalKg(BigDecimal.valueOf(20));
        a.setPricePerKg(BigDecimal.valueOf(5));
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("CDG Terminal 2E");
        a.setPickupLat(BigDecimal.valueOf(49.009));
        a.setPickupLng(BigDecimal.valueOf(2.547));
        a.setDeliveryAddressLabel("Aéroport LSS");
        a.setDeliveryLat(BigDecimal.valueOf(14.739));
        a.setDeliveryLng(BigDecimal.valueOf(-17.490));
        setId(a, ANNOUNCEMENT_ID);
        return a;
    }

    private AnnouncementRequest buildRequest() {
        return buildRequest(TransportMode.PLANE);
    }

    private AnnouncementRequest buildRequest(TransportMode mode) {
        LocalDate departure = LocalDate.now().plusDays(10);
        return new AnnouncementRequest(
                "Paris", "Dakar",
                departure,
                LocalTime.of(10, 0), LocalTime.of(22, 0),
                new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                new AddressDto("Aéroport LSS", 14.739, -17.490),
                BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                mode,
                null, null, null, null, null, null,
                null, null,
                departure.atTime(9, 0),
                null,
                null,
                null);
    }

    private AnnouncementRequest requestWithCurrency(String currency) {
        LocalDate departure = LocalDate.now().plusDays(10);
        return new AnnouncementRequest(
                "Paris", "Dakar",
                departure,
                LocalTime.of(10, 0), LocalTime.of(22, 0),
                new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                new AddressDto("Aéroport LSS", 14.739, -17.490),
                BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                TransportMode.PLANE,
                null, null, null, null, null, null,
                null, null,
                departure.atTime(9, 0),
                null,
                null,
                currency);
    }

    private AnnouncementRequest draftRequest() {
        LocalDate departure = LocalDate.now().plusDays(10);
        return new AnnouncementRequest(
                "Paris", "Dakar",
                departure,
                LocalTime.of(10, 0), LocalTime.of(22, 0),
                new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                new AddressDto("Aéroport LSS", 14.739, -17.490),
                BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                TransportMode.PLANE,
                null, null, null, null, null, null,
                null, null,
                departure.atTime(9, 0),
                true,
                null,
                null);
    }

    /**
     * Variante de {@link #buildRequest()} paramétrée sur les modes de paiement déclarés
     * (Task 2 — gate Stripe conditionnel). {@code methods == null} exerce le défaut de
     * {@code resolvePaymentMethods}.
     */
    private AnnouncementRequest requestWithPaymentMethods(java.util.Set<PaymentMethod> methods) {
        LocalDate departure = LocalDate.now().plusDays(10);
        return new AnnouncementRequest(
                "Paris", "Dakar",
                departure,
                LocalTime.of(10, 0), LocalTime.of(22, 0),
                new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                new AddressDto("Aéroport LSS", 14.739, -17.490),
                BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                TransportMode.PLANE,
                null, null, null, methods, null, null,
                null, null,
                departure.atTime(9, 0),
                null,
                null,
                null);
    }

    /** Prix réaliste dans la devise : 5 F CFA/kg passerait sous le plancher de 656 (FLUTTER-GK). */
    private static boolean isCfa(String currency) {
        return "XOF".equalsIgnoreCase(currency) || "XAF".equalsIgnoreCase(currency);
    }

    private AnnouncementRequest requestWithPaymentMethodsAndCurrency(java.util.Set<PaymentMethod> methods,
                                                                     String currency) {
        LocalDate departure = LocalDate.now().plusDays(10);
        return new AnnouncementRequest(
                "Paris", "Dakar",
                departure,
                LocalTime.of(10, 0), LocalTime.of(22, 0),
                new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                new AddressDto("Aéroport LSS", 14.739, -17.490),
                BigDecimal.valueOf(20), BigDecimal.valueOf(isCfa(currency) ? 5000 : 5),
                TransportMode.PLANE,
                null, null, null, methods, null, null,
                null, null,
                departure.atTime(9, 0),
                null,
                null,
                currency);
    }

    private UserEntity buildTravelerWithCommissionMethod() {
        UserEntity u = buildTraveler();
        u.setCommissionPaymentMethodId("pm_test");
        return u;
    }

    private UserEntity proUser() {
        UserEntity u = buildTraveler();
        u.setProAccount(true);
        return u;
    }

    private UserEntity standardUser() {
        UserEntity u = buildTraveler();
        u.setProAccount(false);
        return u;
    }

    private UserEntity verifiedProUser() {
        UserEntity u = proUser();
        u.setKycStatus(KycStatus.VERIFIED);
        return u;
    }

    private AnnouncementEntity draftEntityOwnedBy(UserEntity traveler) {
        AnnouncementEntity a = buildAnnouncement(traveler);
        a.setStatus(AnnouncementStatus.DRAFT);
        return a;
    }

    private static void assertYadonyError(ThrowableAssert.ThrowingCallable callable, String expectedErrorCode) {
        Throwable thrown = catchThrowable(callable);
        assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
        assertThat(((YadonyBusinessException) thrown).getErrorCode()).isEqualTo(expectedErrorCode);
    }

    private BidEntity buildBid(BidStatus status, UUID announcementId) {
        BidEntity b = new BidEntity();
        setId(b, UUID.randomUUID());
        b.setAnnouncementId(announcementId);
        b.setSenderId(UUID.randomUUID());
        b.setStatus(status);
        return b;
    }

    // ─── createAnnouncement ────────────────────────────────────────────────────

    @Nested
    @DisplayName("createAnnouncement()")
    class CreateTests {

        @Test
        @DisplayName("données valides → annonce créée + audit enregistré")
        void create_validRequest_createsAndAudits() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolve(traveler.getId())).thenReturn("EUR");
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            when(bidRepository.sumReservedNetByAnnouncementId(any(), any())).thenReturn(new java.math.BigDecimal("79.00"));

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, buildRequest());
            assertThat(result.reservedNetAmount()).isEqualByComparingTo("79.00");

            assertThat(result.departureCity()).isEqualTo("Paris");
            assertThat(result.arrivalCity()).isEqualTo("Dakar");
            assertThat(result.status()).isEqualTo("ACTIVE");
            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(saved.capture());
            assertThat(saved.getValue().getSourceRecurrenceId()).isNull();
            verify(auditService).log(eq("USER"), any(), eq("ANNOUNCEMENT_CREATED"), any(), any());
        }

        @Test
        @DisplayName("newAnnouncementCopiesGpPro : le badge GP Pro du voyageur est copié sur l'annonce")
        void newAnnouncementCopiesGpPro() {
            UserEntity traveler = buildTraveler();
            traveler.setGpPro(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolve(traveler.getId())).thenReturn("EUR");
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
            when(bidRepository.sumReservedNetByAnnouncementId(any(), any())).thenReturn(java.math.BigDecimal.ZERO);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(saved.capture());
            assertThat(saved.getValue().isTravelerIsGpPro()).isTrue();
        }

        @Test
        @DisplayName("création récurrente → identifiant de programmation persisté")
        void createRecurringAnnouncement_linksSourceRecurrence() {
            UserEntity traveler = buildTraveler();
            UUID recurrenceId = UUID.randomUUID();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity announcement = inv.getArgument(0);
                setId(announcement, ANNOUNCEMENT_ID);
                return announcement;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createRecurringAnnouncement(FIREBASE_UID, buildRequest(), recurrenceId);

            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(saved.capture());
            assertThat(saved.getValue().getSourceRecurrenceId()).isEqualTo(recurrenceId);
        }

        @Test
        @DisplayName("création récurrente → reprend le dernier réglage « Je reçois des achats en ligne »")
        void createRecurringAnnouncement_keepsTheShoppingOption() {
            UserEntity traveler = buildTraveler();
            UUID recurrenceId = UUID.randomUUID();
            UUID addressId = UUID.randomUUID();
            AnnouncementEntity previous = new AnnouncementEntity();
            previous.setTransportMode(TransportMode.PLANE);
            previous.setShoppingOption(new BigDecimal("5"), addressId, "Awa Diallo", "+33612345678",
                    java.time.LocalDateTime.of(2026, 12, 20, 9, 0));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository
                    .findFirstBySourceRecurrenceIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(recurrenceId))
                    .thenReturn(Optional.of(previous));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity announcement = inv.getArgument(0);
                setId(announcement, ANNOUNCEMENT_ID);
                return announcement;
            });

            announcementService.createRecurringAnnouncement(FIREBASE_UID, buildRequest(TransportMode.PLANE),
                    recurrenceId);
            announcementService.createRecurringAnnouncement(FIREBASE_UID, buildRequest(TransportMode.BUS),
                    recurrenceId);

            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository, times(2)).save(saved.capture());
            AnnouncementEntity plane = saved.getAllValues().get(0);
            assertThat(plane.isShoppingEnabled()).isTrue();
            assertThat(plane.getShoppingPickupAddressId()).isEqualTo(addressId);
            assertThat(plane.getShoppingRecipientName()).isEqualTo("Awa Diallo");
            assertThat(plane.getShoppingPhone()).isEqualTo("+33612345678");
            // Pas en avion : réglage gardé, option éteinte.
            assertThat(saved.getAllValues().get(1).isShoppingEnabled()).isFalse();
        }

        @Test
        @DisplayName("devise business du créateur = CAD → persistée sur l'annonce")
        void createAnnouncement_assignsCurrencyFromCreatorBusinessPrefs() {
            UserEntity traveler = buildTraveler();
            UserBusinessPrefsEntity prefs = new UserBusinessPrefsEntity();
            prefs.setUserId(traveler.getId());
            prefs.setCurrencyCode("CAD");
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolve(traveler.getId())).thenReturn(prefs.getCurrencyCode());
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("CAD");
        }

        @Test
        @DisplayName("sans business prefs → fallback EUR à la création")
        void createAnnouncement_defaultsToEurWhenNoBusinessPrefs() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolve(traveler.getId())).thenReturn("EUR");
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("EUR");
        }

        @Test
        @DisplayName("devise choisie explicitement (USD) → prévaut sur celle du portefeuille")
        void createAnnouncement_explicitCurrency_overridesResolvedCurrency() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            // La requête impose USD : le resolver ne doit même pas être appelé.
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, requestWithCurrency("USD"));

            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("USD");
            verify(activeCurrencyResolver, never()).resolve(any());
        }

        @Test
        @DisplayName("devise absente de la requête → repli sur ActiveCurrencyResolver (comportement historique)")
        void createAnnouncement_noCurrencyInRequest_fallsBackToResolver() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolve(traveler.getId())).thenReturn("CAD");
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, requestWithCurrency(null));

            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo("CAD");
            verify(activeCurrencyResolver).resolve(traveler.getId());
        }

        @Test
        @DisplayName("devise hors catalogue → 422 currency-unsupported")
        void createAnnouncement_unsupportedCurrency_throws422() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertYadonyError(
                    () -> announcementService.createAnnouncement(FIREBASE_UID, requestWithCurrency("JPY")),
                    "currency-unsupported"
            );

            verify(announcementRepository, never()).save(any());
        }

        // C2 : normalisation à l'écriture — un client pas à jour envoie un libellé/code
        // legacy dans acceptedContentTypes/refusedTypes, doivent être persistés canoniques.
        @Test
        @DisplayName("acceptedContentTypes/refusedTypes legacy → persistés normalisés")
        void create_legacyContentTypes_areNormalizedOnWrite() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            LocalDate departure = LocalDate.now().plusDays(10);
            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", departure,
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null,
                    List.of("Hi-fi", "Téléphone"),
                    List.of("Nourriture"),
                    null, null, null, null, null,
                    departure.atTime(9, 0),
                    null,
                    null,
                null);

            announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(captor.getValue().getAcceptedContentTypes())
                    .containsExactly("Téléphone & électronique");
            assertThat(captor.getValue().getRefusedTypes())
                    .containsExactly("Alimentation sèche");
        }

        @Test
        @DisplayName("codes pays dans la requête → persistés sur l'entité + drapeaux résolus dans la réponse")
        void create_withCountryCodes_storesCodesAndResolvesFlags() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
            when(flagService.getFlag("US")).thenReturn("🇺🇸"); // 🇺🇸
            when(flagService.getFlag("SN")).thenReturn("🇸🇳"); // 🇸🇳

            AnnouncementRequest req = new AnnouncementRequest(
                    "New York", "Dakar",
                    LocalDate.now().plusDays(10),
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("JFK", 40.641, -73.778),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    "US", "SN",
                    LocalDate.now().plusDays(10).atTime(9, 0),
                    null,
                    null,
                null);

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, req);

            // Codes persistés sur l'entité
            assertThat(captor.getValue().getDepartureCountryCode()).isEqualTo("US");
            assertThat(captor.getValue().getArrivalCountryCode()).isEqualTo("SN");
            // Codes + drapeaux dans la réponse
            assertThat(result.departureCountryCode()).isEqualTo("US");
            assertThat(result.arrivalCountryCode()).isEqualTo("SN");
            assertThat(result.departureFlag()).isEqualTo("🇺🇸");
            assertThat(result.arrivalFlag()).isEqualTo("🇸🇳");
        }

        @Test
        @DisplayName("codes pays absents → codes et drapeaux null dans la réponse")
        void create_withoutCountryCodes_nullCodesAndFlags() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
            when(flagService.getFlag(null)).thenReturn(null);

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(result.departureCountryCode()).isNull();
            assertThat(result.arrivalCountryCode()).isNull();
            assertThat(result.departureFlag()).isNull();
            assertThat(result.arrivalFlag()).isNull();
        }

        @Test
        @DisplayName("FLUTTER-EH — codes pays absents → déduits du référentiel des villes")
        void create_withoutCountryCodes_derivesCodesFromCities() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(announcementRepository.findCountryCodeByCityName("Paris")).thenReturn(Optional.of("FR"));
            when(announcementRepository.findCountryCodeByCityName("Dakar")).thenReturn(Optional.of("SN"));

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(captor.getValue().getDepartureCountryCode()).isEqualTo("FR");
            assertThat(captor.getValue().getArrivalCountryCode()).isEqualTo("SN");
            assertThat(result.departureCountryCode()).isEqualTo("FR");
            assertThat(result.arrivalCountryCode()).isEqualTo("SN");
        }

        private AnnouncementRequest requestFrom(String dep, String arr, LocalTime departureTime) {
            LocalDate departure = LocalDate.now().plusDays(10);
            return new AnnouncementRequest(
                    dep, arr,
                    departure,
                    departureTime, null,
                    new AddressDto("Départ", 5.261, -3.927),
                    new AddressDto("Arrivée", 49.009, 2.547),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    departure.atTime(6, 0),
                    null,
                    null,
                    null);
        }

        private ArgumentCaptor<AnnouncementEntity> stubCreatable() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            return captor;
        }

        @Test
        @DisplayName("fuseau — départ d'Abidjan → Africa/Abidjan, departureAt à l'heure d'Abidjan (et non de Paris)")
        void create_abidjanDeparture_usesAbidjanTimezone() {
            ArgumentCaptor<AnnouncementEntity> captor = stubCreatable();
            when(announcementRepository.findCountryCodeByCityName("Abidjan")).thenReturn(Optional.of("CI"));
            when(announcementRepository.findTimezoneByCityName("Abidjan", "CI"))
                    .thenReturn(Optional.of("Africa/Abidjan"));
            AnnouncementRequest request = requestFrom("Abidjan", "Paris", LocalTime.of(10, 0));

            announcementService.createAnnouncement(FIREBASE_UID, request);

            AnnouncementEntity saved = captor.getValue();
            assertThat(saved.getTimezone()).isEqualTo("Africa/Abidjan");
            assertThat(saved.getDepartureAt().toInstant()).isEqualTo(
                    request.departureDate().atTime(10, 0).toInstant(java.time.ZoneOffset.UTC));
        }

        @Test
        @DisplayName("fuseau — ville absente du référentiel mais pays connu → fuseau principal du pays")
        void create_unknownCity_knownCountry_usesCountryMainTimezone() {
            ArgumentCaptor<AnnouncementEntity> captor = stubCreatable();
            when(announcementRepository.findMainTimezoneByCountryCode("BJ"))
                    .thenReturn(Optional.of("Africa/Porto-Novo"));
            AnnouncementRequest base = requestFrom("Akpakpa", "Paris", LocalTime.of(10, 0));
            AnnouncementRequest request = new AnnouncementRequest(
                    base.departureCity(), base.arrivalCity(), base.departureDate(),
                    base.departureTime(), base.arrivalTime(), base.pickupAddress(),
                    base.deliveryAddress(), base.availableKg(), base.pricePerKg(),
                    base.transportMode(), null, null, null, null, null, null,
                    "BJ", "FR", base.handoverDeadline(), null, null, null);

            announcementService.createAnnouncement(FIREBASE_UID, request);

            assertThat(captor.getValue().getTimezone()).isEqualTo("Africa/Porto-Novo");
            assertThat(captor.getValue().getDepartureAt().toInstant()).isEqualTo(
                    request.departureDate().atTime(9, 0).toInstant(java.time.ZoneOffset.UTC));
        }

        @Test
        @DisplayName("fuseau — ville et pays inconnus → repli Europe/Paris")
        void create_unknownCity_fallsBackToParis() {
            ArgumentCaptor<AnnouncementEntity> captor = stubCreatable();
            AnnouncementRequest request = requestFrom("Atlantide", "Paris", LocalTime.of(10, 0));

            announcementService.createAnnouncement(FIREBASE_UID, request);

            assertThat(captor.getValue().getTimezone()).isEqualTo("Europe/Paris");
            assertThat(captor.getValue().getDepartureAt()).isEqualTo(request.departureDate()
                    .atTime(10, 0).atZone(java.time.ZoneId.of("Europe/Paris")).toOffsetDateTime());
        }

        @Test
        @DisplayName("utilisateur sans rôle TRAVELER → rôle ajouté automatiquement")
        void create_userWithoutTravelerRole_addsTravelerRole() {
            UserEntity user = new UserEntity();
            user.setFirebaseUid(FIREBASE_UID);
            setId(user, USER_ID);
            // No TRAVELER role initially
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(userRepository.save(any(UserEntity.class))).thenReturn(user);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(user.getRoles()).contains(Role.TRAVELER);
            verify(userRepository, atLeastOnce()).save(user);
        }

        @Test
        @DisplayName("STRIPE déclaré explicitement + compte Stripe non configuré → 403 stripe-onboarding-incomplete")
        void create_stripeNotOnboarded_throwsForbidden() throws Exception {
            UserEntity traveler = buildTraveler();
            traveler.setKycStatus(KycStatus.VERIFIED);
            // stripeAccountStatus defaults to NOT_CREATED — Stripe not set up
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            Field enforceField = AnnouncementService.class.getDeclaredField("enforceStripeOnboarding");
            enforceField.setAccessible(true);
            enforceField.set(announcementService, true);

            // Task 2 : le défaut de resolvePaymentMethods n'inclut plus STRIPE pour un compte
            // non onboardé — il faut le déclarer explicitement pour exercer le gate.
            AnnouncementRequest req = requestWithPaymentMethods(
                    java.util.Set.of(PaymentMethod.STRIPE, PaymentMethod.CASH));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("stripe-onboarding-incomplete");
                    });
        }

        @Test
        @DisplayName("Task 2 — cash-only sans Stripe → succès (D3/D4, voyageur universel)")
        void createAnnouncement_cashOnly_withoutStripe_succeeds() throws Exception {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            Field enforceField = AnnouncementService.class.getDeclaredField("enforceStripeOnboarding");
            enforceField.setAccessible(true);
            enforceField.set(announcementService, true);

            AnnouncementRequest req = requestWithPaymentMethods(java.util.Set.of(PaymentMethod.CASH));

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(resp.acceptedPaymentMethods()).containsExactly("CASH");
        }

        @Test
        @DisplayName("Task 2 — STRIPE déclaré sans compte Stripe → 403 stripe-onboarding-incomplete")
        void createAnnouncement_declaringStripe_withoutStripeAccount_throws403() throws Exception {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            Field enforceField = AnnouncementService.class.getDeclaredField("enforceStripeOnboarding");
            enforceField.setAccessible(true);
            enforceField.set(announcementService, true);

            AnnouncementRequest req = requestWithPaymentMethods(
                    java.util.Set.of(PaymentMethod.STRIPE, PaymentMethod.CASH));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "stripe-onboarding-incomplete");
        }

        @Test
        @DisplayName("Task 2 — défaut sans méthode déclarée + Stripe non onboardé → CASH seul")
        void resolvePaymentMethods_defaultsToCash_whenStripeNotOnboarded() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = requestWithPaymentMethods(null);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(resp.acceptedPaymentMethods()).containsExactly("CASH");
        }

        @Test
        @DisplayName("Task 2 — défaut sans méthode déclarée + Stripe onboardé → STRIPE + CASH")
        void resolvePaymentMethods_defaultsToStripeAndCash_whenOnboarded() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = requestWithPaymentMethods(null);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(resp.acceptedPaymentMethods()).containsExactlyInAnyOrder("STRIPE", "CASH");
        }

        // Recette du 2026-09-09 : une annonce XOF enregistrait la carte parmi ses moyens de
        // paiement, l'app la proposait, et le séquestre Stripe partait en euros.
        @Test
        @DisplayName("annonce XOF déclarée avec la carte → STRIPE retiré, CASH et MOBILE_MONEY gardés")
        void resolvePaymentMethods_cfaCurrency_dropsTheCard() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = requestWithPaymentMethodsAndCurrency(
                    java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY),
                    "XOF");

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(resp.currency()).isEqualTo("XOF");
            assertThat(resp.acceptedPaymentMethods()).containsExactlyInAnyOrder("CASH", "MOBILE_MONEY");
        }

        @Test
        @DisplayName("FLUTTER-FT : carte décochée avec Stripe Connect actif → espèces seules, refus mémorisé")
        void createAnnouncement_cardUnchecked_isAcceptedAndRemembered() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            org.mockito.ArgumentCaptor<AnnouncementEntity> saved =
                    org.mockito.ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(saved.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID,
                    requestWithPaymentMethodsAndCurrency(java.util.EnumSet.of(PaymentMethod.CASH), "EUR"));

            assertThat(resp.acceptedPaymentMethods()).containsExactly("CASH");
            assertThat(resp.availablePaymentMethods()).containsExactly(PaymentMethod.CASH);
            assertThat(saved.getValue().isCardDeclined()).isTrue();
        }

        @Test
        @DisplayName("FLUTTER-FT : liste de moyens explicitement vide → 422 payment-method-required")
        void createAnnouncement_emptyPaymentMethods_isRefused() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID,
                    requestWithPaymentMethods(java.util.EnumSet.noneOf(PaymentMethod.class))))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "payment-method-required");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("FLUTTER-FT : refus de carte seulement si le voyageur pouvait l'offrir")
        void declinesCard_onlyWhenCardWasPossible() {
            UserEntity connect = buildTraveler();
            connect.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            UserEntity noConnect = buildTraveler();
            noConnect.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            var cash = java.util.EnumSet.of(PaymentMethod.CASH);

            assertThat(AnnouncementService.declinesCard(cash, connect, "EUR")).isTrue();
            assertThat(AnnouncementService.declinesCard(
                    java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH), connect, "EUR")).isFalse();
            assertThat(AnnouncementService.declinesCard(null, connect, "EUR")).isFalse();
            assertThat(AnnouncementService.declinesCard(cash, noConnect, "EUR")).isFalse();
            assertThat(AnnouncementService.declinesCard(cash, connect, "XOF")).isFalse();
        }

        @Test
        @DisplayName("annonce déclarée avec Wave → 422 mobile-money-payment-retired, rien n'est enregistré")
        void resolvePaymentMethods_retiredRail_isRefusedExplicitly() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID,
                    requestWithPaymentMethods(java.util.EnumSet.of(PaymentMethod.WAVE, PaymentMethod.CASH))))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "mobile-money-payment-retired");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("annonce EUR déclarée avec le mobile money → MOBILE_MONEY retiré, STRIPE et CASH gardés")
        void resolvePaymentMethods_euroCurrency_dropsMobileMoney() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            traveler.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = requestWithPaymentMethodsAndCurrency(
                    java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY),
                    "EUR");

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(resp.acceptedPaymentMethods()).containsExactlyInAnyOrder("STRIPE", "CASH");
        }

        @Test
        @DisplayName("utilisateur introuvable → 404 NOT_FOUND")
        void create_unknownUser_throwsNotFound() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("voyageur suspendu de publication → 403 publishing-suspended (D4)")
        void create_publishingSuspended_throwsForbidden() {
            UserEntity traveler = buildTraveler();
            traveler.setPublishingSuspended(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("publishing-suspended");
                    });
        }

        @Test
        @DisplayName("création → totalKg = availableKg")
        void create_setsTotalKgEqualToAvailableKg() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            AnnouncementEntity saved = captor.getValue();
            assertThat(saved.getTotalKg()).isEqualByComparingTo(saved.getAvailableKg());
            assertThat(result.totalKg()).isEqualByComparingTo(result.availableKg());
        }

        @Test
        @DisplayName("audit payload contient le transportMode")
        @SuppressWarnings({"unchecked", "rawtypes"})
        void create_writesTransportModeToAuditPayload() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest(TransportMode.TRAIN));

            ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
            verify(auditService).log(eq("USER"), any(), eq("ANNOUNCEMENT_CREATED"), any(), captor.capture());
            assertThat(captor.getValue()).containsEntry("transportMode", "TRAIN");
        }

        @Test
        @DisplayName("bateau + interrupteur éteint → 422 transport-mode-disabled, rien n'est écrit")
        void create_boat_whenBoatDisabled_throws422() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest(TransportMode.BOAT)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled");
                    });

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("étape de voyage bateau + interrupteur éteint → 422 transport-mode-disabled, rien n'est écrit")
        void createTripLeg_boat_whenBoatDisabled_throws422() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));

            assertThatThrownBy(() -> announcementService.createTripLeg(
                    FIREBASE_UID, buildRequest(TransportMode.BOAT), UUID.randomUUID(), 1))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled");
                    });

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("copie de série bateau + interrupteur éteint → 422 transport-mode-disabled, rien n'est écrit")
        void createSeriesCopy_boat_whenBoatDisabled_throws422() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));

            assertThatThrownBy(() -> announcementService.createSeriesCopy(
                    FIREBASE_UID, buildRequest(TransportMode.BOAT), UUID.randomUUID()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled"));

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("bateau + voyageur non vérifié (ni GP Pro ni PRO) → 403 boat-carrier-not-verified, rien d'écrit")
        void create_boat_unverifiedCarrier_throws403() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest(TransportMode.BOAT)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("boat-carrier-not-verified");
                    });

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("bateau + interrupteur éteint + voyageur non vérifié → 422 transport-mode-disabled (l'interrupteur d'abord)")
        void create_boat_switchOffAndUnverified_switchWins() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest(TransportMode.BOAT)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled"));
        }

        @Test
        @DisplayName("occurrence d'une récurrence bateau déjà enregistrée + interrupteur éteint → générée quand même")
        void createRecurringAnnouncement_boat_whenBoatDisabled_isAccepted() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            UUID recurrenceId = UUID.randomUUID();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse result = announcementService.createRecurringAnnouncement(
                    FIREBASE_UID, buildRequest(TransportMode.BOAT), recurrenceId);

            assertThat(result.transportMode()).isEqualTo(TransportMode.BOAT);
        }

        @Test
        @DisplayName("voiture + interrupteur bateau éteint → création acceptée (seul le bateau est fermé)")
        void create_car_whenBoatDisabled_isAccepted() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            org.mockito.Mockito.lenient().when(transportSettings.transportRoadEnabled()).thenReturn(false);
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, buildRequest(TransportMode.CAR));

            assertThat(result.transportMode()).isEqualTo(TransportMode.CAR);
        }

        @Test
        @DisplayName("CASH sans carte commission → autorisé (vérification reportée à l'acceptation du bid)")
        void create_cashWithoutCommissionMethod_isAllowed() {
            // Règle métier : la carte de commission n'est plus requise à la création d'annonce.
            // La capacité de paiement (wallet ou carte) est vérifiée à l'acceptation du bid.
            UserEntity traveler = buildTraveler();
            traveler.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(10),
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE, com.yadony.api.payments.cash.PaymentMethod.CASH), null, null,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(18, 0),
                    null,
                    null,
                null);

            // Ne doit PAS lever CommissionMethodMissingException
            org.assertj.core.api.Assertions.assertThatNoException()
                    .isThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req));
        }

        @Test
        @DisplayName("CASH avec carte commission enregistrée → acceptedPaymentMethods inclut CASH")
        void create_cashWithCommissionMethod_setsPaymentMethods() {
            UserEntity traveler = buildTravelerWithCommissionMethod();
            traveler.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(10),
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE, com.yadony.api.payments.cash.PaymentMethod.CASH), null, null,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(18, 0),
                    null,
                    null,
                null);

            announcementService.createAnnouncement(FIREBASE_UID, req);

            org.mockito.ArgumentCaptor<AnnouncementEntity> captor =
                    org.mockito.ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(captor.capture());
            assertThat(captor.getValue().getAcceptedPaymentMethods())
                    .contains(com.yadony.api.payments.cash.PaymentMethod.CASH);
        }

        @Test
        @DisplayName("pricingMode MIXED → snapshotToAnnouncement appelé + pricingMode MIXED dans l'entité")
        void createAnnouncement_MIXED_calls_snapshotToAnnouncement() {
            UserEntity traveler = buildTraveler();
            traveler.setKycStatus(KycStatus.VERIFIED);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(10),
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, PricingMode.MIXED,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(9, 0),
                    null,
                    null,
                null);

            AnnouncementResponse result = announcementService.createAnnouncement(FIREBASE_UID, req);

            verify(priceGridService).snapshotToAnnouncement(USER_ID, ANNOUNCEMENT_ID, "EUR");
            assertThat(captor.getValue().getPricingMode()).isEqualTo(PricingMode.MIXED);
            assertThat(result.pricingMode()).isEqualTo(PricingMode.MIXED);
        }

        @Test
        @DisplayName("FLUTTER-ER : MIXED publié en XOF → la grille est figée dans la devise de l'annonce")
        void createAnnouncement_MIXED_passes_announcement_currency_to_snapshot() {
            UserEntity traveler = buildTraveler();
            traveler.setKycStatus(KycStatus.VERIFIED);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(10),
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5000),
                    TransportMode.PLANE,
                    null, null, null,
                    java.util.Set.of(com.yadony.api.payments.cash.PaymentMethod.CASH),
                    null, PricingMode.MIXED,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(9, 0),
                    null,
                    null,
                    "xof");

            announcementService.createAnnouncement(FIREBASE_UID, req);

            verify(priceGridService).snapshotToAnnouncement(USER_ID, ANNOUNCEMENT_ID, "XOF");
        }

        @Test
        @DisplayName("pricingMode MIXED + grille vide → 422 propagé")
        void createAnnouncement_MIXED_propagates_422_when_grid_empty() {
            UserEntity traveler = buildTraveler();
            traveler.setKycStatus(KycStatus.VERIFIED);
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            doThrow(new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY,
                    "price-grid-empty: au moins 1 article requis pour le mode MIXED"))
                    .when(priceGridService).snapshotToAnnouncement(any(), any(), any());

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(10),
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, PricingMode.MIXED,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(9, 0),
                    null,
                    null,
                null);

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .satisfies(e -> assertThat(((org.springframework.web.server.ResponseStatusException) e).getStatusCode())
                            .isEqualTo(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY));
        }
    }

    // ─── getMyAnnouncements ────────────────────────────────────────────────────

    @Nested
    @DisplayName("getMyAnnouncements()")
    class GetMyTests {

        @Test
        @DisplayName("voyageur avec annonces → page retournée, compteurs lus par lot")
        void getMyAnnouncements_withAnnouncements_returnsPage() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.countVisibleByAnnouncementIds(List.of(ANNOUNCEMENT_ID)))
                    .thenReturn(rows(new Object[]{ANNOUNCEMENT_ID, 2L}));
            when(bidRepository.countByAnnouncementIdsAndStatusIn(eq(List.of(ANNOUNCEMENT_ID)), any()))
                    .thenReturn(rows(new Object[]{ANNOUNCEMENT_ID, 1L}));
            // Requête native : l'identifiant peut revenir en texte selon le pilote.
            when(bidRepository.sumReservedNetByAnnouncementIds(eq(List.of(ANNOUNCEMENT_ID)), any()))
                    .thenReturn(rows(new Object[]{ANNOUNCEMENT_ID.toString(), new BigDecimal("42.50")}));
            when(announcementRepository.findByTravelerIdFiltered(
                    eq(USER_ID), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                    .thenReturn(new PageImpl<>(List.of(a)));

            Page<AnnouncementResponse> result = announcementService.getMyAnnouncements(
                    FIREBASE_UID, null, null, null, null, null, null, null, PageRequest.of(0, 10));

            assertThat(result.getContent()).hasSize(1);
            AnnouncementResponse r = result.getContent().get(0);
            assertThat(r.departureCity()).isEqualTo("Paris");
            assertThat(r.pendingBidCount()).isEqualTo(2L);
            assertThat(r.confirmedParcelCount()).isEqualTo(1L);
            assertThat(r.reservedNetAmount()).isEqualByComparingTo("42.50");
            // Aucune requête par carte : la page entière est servie par les variantes par lot.
            verify(bidRepository, never()).countVisibleByAnnouncementId(any());
            verify(bidRepository, never()).countByAnnouncementIdAndStatusIn(any(), any());
            verify(bidRepository, never()).sumReservedNetByAnnouncementId(any(), any());
            // La lecture ne bascule plus aucun trajet (le contrôleur le fait avant, borné).
            verify(announcementRepository, never()).findActiveOrFullDepartingOnOrBefore(any());
        }

        @Test
        @DisplayName("trackingActive : fenêtre ouverte et colis porté, lu par lot pour la page")
        void getMyAnnouncements_trackingActive_batchRead() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity open = buildAnnouncement(traveler);
            open.setDepartureDate(LocalDate.now().minusDays(1));
            AnnouncementEntity noParcel = buildAnnouncement(traveler);
            UUID otherId = UUID.randomUUID();
            setId(noParcel, otherId);
            noParcel.setDepartureDate(LocalDate.now().minusDays(1));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findAnnouncementIdsWithStatusIn(any(), any()))
                    .thenReturn(List.of(ANNOUNCEMENT_ID));
            when(announcementRepository.findByTravelerIdFiltered(
                    eq(USER_ID), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                    .thenReturn(new PageImpl<>(List.of(open, noParcel)));

            var content = announcementService.getMyAnnouncements(
                    FIREBASE_UID, null, null, null, null, null, null, null, PageRequest.of(0, 10)).getContent();

            assertThat(content.get(0).trackingActive()).isTrue();
            assertThat(content.get(1).trackingActive()).isFalse();
            verify(bidRepository, never()).existsByAnnouncementIdAndStatusIn(any(), any());
        }

        @Test
        @DisplayName("trajet d'un voyage à étapes → nombre d'étapes lu par lot ; sans bid → compteurs à zéro")
        void getMyAnnouncements_tripGroupLegCount_andZeroDefaults() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            UUID groupId = UUID.randomUUID();
            a.setTripGroupId(groupId);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.countByTripGroupIds(List.of(groupId)))
                    .thenReturn(rows(new Object[]{groupId, 3L}));
            when(announcementRepository.findByTravelerIdFiltered(
                    eq(USER_ID), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                    .thenReturn(new PageImpl<>(List.of(a)));

            AnnouncementResponse r = announcementService.getMyAnnouncements(
                    FIREBASE_UID, null, null, null, null, null, null, null, PageRequest.of(0, 10))
                    .getContent().get(0);

            assertThat(r.tripLegCount()).isEqualTo(3);
            assertThat(r.pendingBidCount()).isZero();
            assertThat(r.confirmedParcelCount()).isZero();
            assertThat(r.reservedNetAmount()).isEqualByComparingTo(BigDecimal.ZERO);
            verify(announcementRepository, never()).countByTripGroupId(any());
        }

        @Test
        @DisplayName("bascule « En cours » à l'ouverture → bornée aux trajets de l'appelant")
        void triggerInProgressTransitionsForTraveler_onlyReadsCallerTrips() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findActiveOrFullDepartingOnOrBeforeForTraveler(any(), eq(USER_ID)))
                    .thenReturn(List.of());

            announcementService.triggerInProgressTransitionsForTraveler(FIREBASE_UID);

            verify(announcementRepository).findActiveOrFullDepartingOnOrBeforeForTraveler(any(), eq(USER_ID));
            verify(announcementRepository, never()).findActiveOrFullDepartingOnOrBefore(any());
        }

        @Test
        @DisplayName("bascule « En cours » pour un uid inconnu → rien n'est lu")
        void triggerInProgressTransitionsForTraveler_unknownUser_noop() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.empty());

            announcementService.triggerInProgressTransitionsForTraveler(FIREBASE_UID);

            verify(announcementRepository, never()).findActiveOrFullDepartingOnOrBeforeForTraveler(any(), any());
        }

        @Test
        @DisplayName("réponse expose reservedKg / surplusEligible / surplusPublished")
        void getMyAnnouncements_exposesSurplusFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setReservedKg(BigDecimal.valueOf(5));
            a.setSurplusEligible(true);
            a.setSurplusPublished(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByTravelerIdFiltered(
                    eq(USER_ID), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), any()))
                    .thenReturn(new PageImpl<>(List.of(a)));

            Page<AnnouncementResponse> result = announcementService.getMyAnnouncements(
                    FIREBASE_UID, null, null, null, null, null, null, null, PageRequest.of(0, 10));

            AnnouncementResponse r = result.getContent().get(0);
            assertThat(r.reservedKg()).isEqualByComparingTo(BigDecimal.valueOf(5));
            assertThat(r.surplusEligible()).isTrue();
            assertThat(r.surplusPublished()).isTrue();
        }
    }

    // ─── getAnnouncementDetail ─────────────────────────────────────────────────

    @Nested
    @DisplayName("getAnnouncementDetail()")
    class DetailTests {

        @Test
        @DisplayName("annonce existante → retourne le détail")
        void getDetail_existingAnnouncement_returnsDetail() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(3L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.departureCity()).isEqualTo("Paris");
            assertThat(result.bidsCount()).isEqualTo(3L);
        }

        @Test
        @DisplayName("détail d'un trajet de professionnel → statut, raison sociale, numéro et pays ; particulier → statut seul")
        void getDetail_travelerStatus_exposedByState() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findById(a.getTravelerId())).thenReturn(Optional.of(traveler));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            assertThat(announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID)
                    .traveler().travelerStatus()).isNull();

            traveler.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.INDIVIDUAL);
            var individual = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID).traveler();
            assertThat(individual.travelerStatus()).isEqualTo("INDIVIDUAL");
            assertThat(individual.businessRegistrationNumber()).isNull();

            traveler.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            traveler.setBusinessName("Acme Express");
            traveler.setBusinessRegistrationNumber("SIREN 123 456 789");
            traveler.setBusinessCountry("FR");
            var pro = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID).traveler();
            assertThat(pro.travelerStatus()).isEqualTo("PROFESSIONAL");
            assertThat(pro.businessName()).isEqualTo("Acme Express");
            assertThat(pro.businessRegistrationNumber()).isEqualTo("SIREN 123 456 789");
            assertThat(pro.businessCountry()).isEqualTo("FR");
        }

        @Test
        @DisplayName("détail lu par un invité : statut et raison sociale servis, numéro et pays masqués")
        void getDetail_guest_hidesRegistrationNumberAndCountry() {
            UserEntity traveler = buildTraveler();
            traveler.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            traveler.setBusinessName("Acme Express");
            traveler.setBusinessRegistrationNumber("SIREN 123 456 789");
            traveler.setBusinessCountry("FR");
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);
            when(userRepository.findById(a.getTravelerId())).thenReturn(Optional.of(traveler));
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                            "uid-invite", null,
                            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_GUEST"))));
            try {
                var dto = announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, "uid-invite").traveler();

                assertThat(dto.travelerStatus()).isEqualTo("PROFESSIONAL");
                assertThat(dto.businessName()).isEqualTo("Acme Express");
                assertThat(dto.businessRegistrationNumber()).isNull();
                assertThat(dto.businessCountry()).isNull();
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
            }
        }

        @Test
        @DisplayName("lecteur EUR sur annonce XOF → prix affiché ET grille convertis « environ »")
        void getDetail_readerInEur_getsConvertedPricesAndGrid() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setCurrency("XOF");
            a.setPricePerKg(BigDecimal.valueOf(5000));
            a.setPricingMode(PricingMode.MIXED);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(priceGridService.getAnnouncementGridItems(any(), any())).thenReturn(List.of(
                    new com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse(
                            UUID.randomUUID(), "Valise 23 kg",
                            BigDecimal.valueOf(30000), BigDecimal.valueOf(33600))));
            when(activeCurrencyResolver.resolveDisplay(any())).thenReturn("EUR");
            // Le brut affiché (net × commission) alimente le converti : sans ce stub le
            // display serait null et l'équivalent aussi.
            when(priceGridService.displayPrice(any(), any()))
                .thenAnswer(inv -> ((BigDecimal) inv.getArgument(0))
                        .multiply(BigDecimal.valueOf(1.12)));
            when(exchangeRateService.convert(any(), org.mockito.ArgumentMatchers.eq("XOF"),
                    org.mockito.ArgumentMatchers.eq("EUR")))
                .thenAnswer(inv -> ((BigDecimal) inv.getArgument(0))
                        .divide(BigDecimal.valueOf(655.957), 2, java.math.RoundingMode.HALF_UP));

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            // Les montants d'origine restent en XOF, les équivalents sont un repère.
            assertThat(result.currency()).isEqualTo("XOF");
            assertThat(result.convertedCurrency()).isEqualTo("EUR");
            assertThat(result.pricePerKgDisplayConverted()).isNotNull();
            assertThat(result.priceGridItems().get(0).convertedUnitPriceDisplay())
                    .isEqualByComparingTo("51.22");   // 33600 / 655.957
            assertThat(result.priceGridItems().get(0).unitPriceDisplay())
                    .isEqualByComparingTo("33600");
        }

        @Test
        @DisplayName("lecteur dans la devise de l'annonce → aucun équivalent joint")
        void getDetail_sameCurrency_noConversion() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(activeCurrencyResolver.resolveDisplay(any())).thenReturn(a.getCurrency());

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.convertedCurrency()).isNull();
            assertThat(result.convertedPricePerKg()).isNull();
            assertThat(result.pricePerKgDisplayConverted()).isNull();
        }

        @Test
        @DisplayName("détail expose le nombre de colis acceptés (confirmedParcelCount)")
        void getDetail_exposesConfirmedParcelCount() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(5L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(2L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.confirmedParcelCount()).isEqualTo(2L);
            assertThat(result.bidsCount()).isEqualTo(5L);
        }

        @Test
        @DisplayName("détail expose reservedKg / surplusEligible / surplusPublished")
        void getDetail_exposesSurplusFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setReservedKg(BigDecimal.valueOf(5));
            a.setSurplusEligible(true);
            a.setSurplusPublished(true);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.reservedKg()).isEqualByComparingTo(BigDecimal.valueOf(5));
            assertThat(result.surplusEligible()).isTrue();
            assertThat(result.surplusPublished()).isTrue();
        }

        @Test
        @DisplayName("détail expose la devise de l'annonce, pas toujours EUR")
        void getDetail_exposesAnnouncementCurrency() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setCurrency("CAD");
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.currency()).isEqualTo("CAD");
        }

        @Test
        @DisplayName("détail expose les instructions d'arrivée au voyageur propriétaire")
        void getDetail_exposesArrivalInstructions() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setArrivalInstructions("Métro Châtelet, sortie 3");
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.arrivalInstructions()).isEqualTo("Métro Châtelet, sortie 3");
        }

        /** Régression I4 : les instructions décrivent un point de rendez-vous physique.
         *  GET /announcements/{id} étant ouvert à tout utilisateur authentifié, le champ
         *  fuitait à n'importe quel curieux. Seules les parties du trajet y ont droit. */
        @Test
        @DisplayName("régression I4 — instructions d'arrivée masquées pour un tiers authentifié")
        void getDetail_hidesArrivalInstructionsFromStranger() {
            UserEntity traveler = buildTraveler();
            UserEntity stranger = buildTraveler();
            setId(stranger, UUID.randomUUID());
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setArrivalInstructions("Métro Châtelet, sortie 3");
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(stranger));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);
            when(bidRepository.existsByAnnouncementIdAndSenderIdAndStatusNotIn(
                    eq(ANNOUNCEMENT_ID), any(UUID.class), anyCollection()))
                    .thenReturn(false);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.arrivalInstructions()).isNull();
        }

        /** Régression I4, versant positif : un expéditeur ayant un colis actif sur le
         *  trajet doit continuer à voir le point de retrait. */
        @Test
        @DisplayName("régression I4 — instructions d'arrivée visibles par un expéditeur avec colis actif")
        void getDetail_exposesArrivalInstructionsToActiveSender() {
            UserEntity traveler = buildTraveler();
            UserEntity sender = buildTraveler();
            UUID senderId = UUID.randomUUID();
            setId(sender, senderId);
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setArrivalInstructions("Métro Châtelet, sortie 3");
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(sender));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(1L);
            when(bidRepository.existsByAnnouncementIdAndSenderIdAndStatusNotIn(
                    eq(ANNOUNCEMENT_ID), eq(senderId), anyCollection()))
                    .thenReturn(true);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.arrivalInstructions()).isEqualTo("Métro Châtelet, sortie 3");
        }

        @Test
        @DisplayName("annonce KG_FREE → capacityUnit présent dans le détail (regression)")
        void getDetail_kgFreeAnnouncement_returnsCapacityUnit() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setCapacityUnit(CapacityUnit.KG_FREE);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.capacityUnit()).isEqualTo(CapacityUnit.KG_FREE);
        }

        @Test
        @DisplayName("annonce acceptant le CASH → cashAccepted=true dans le détail (regression)")
        void getDetail_cashAccepted_returnsCashAcceptedTrue() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setAcceptedPaymentMethods(java.util.EnumSet.of(
                    com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                    com.yadony.api.payments.cash.PaymentMethod.CASH));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.cashAccepted()).isTrue();
            assertThat(result.acceptedPaymentMethods()).contains("CASH");
        }

        @Test
        @DisplayName("annonce STRIPE seul → cashAccepted=false dans le détail")
        void getDetail_stripeOnly_returnsCashAcceptedFalse() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.cashAccepted()).isFalse();
        }

        @Test
        @DisplayName("annonce introuvable → 404 NOT_FOUND")
        void getDetail_unknownAnnouncement_throwsNotFound() {
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("brouillon → le propriétaire peut voir le détail")
        void getDetail_draftOwner_returnsDetail() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = draftEntityOwnedBy(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.status()).isEqualTo("DRAFT");
        }

        @Test
        @DisplayName("brouillon → un tiers reçoit 404 (pas de fuite d'existence)")
        void getDetail_draftNonOwner_throwsNotFoundWithoutLeaking() {
            UserEntity owner = buildTraveler();
            AnnouncementEntity a = draftEntityOwnedBy(owner);

            UserEntity other = new UserEntity();
            other.setFirebaseUid("uid-other-traveler");
            setId(other, UUID.randomUUID());

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid("uid-other-traveler")).thenReturn(Optional.of(other));

            assertThatThrownBy(() -> announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, "uid-other-traveler"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement-not-found");
                    });
        }

        @Test
        @DisplayName("annonce ACTIVE → un tiers peut voir le détail")
        void getDetail_activeNonOwner_returnsDetail() {
            UserEntity owner = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(owner);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.getAnnouncementDetail(
                    ANNOUNCEMENT_ID, "uid-other-traveler-2");

            assertThat(result.status()).isEqualTo("ACTIVE");
            // Le viewer est résolu à chaque lecture, et plus seulement pour un brouillon :
            // la garde de blocage a besoin de son id pour interroger BlockVisibility, et le
            // lot 5 multidevise s'en sert pour la devise d'affichage. L'ancien never()
            // protégeait un contrat qui n'existe plus. Les deux besoins partagent la même
            // résolution : on vérifie qu'elle a lieu, et qu'elle reste UNIQUE (pas de N+1).
            verify(userRepository, org.mockito.Mockito.times(1))
                    .findByFirebaseUid("uid-other-traveler-2");
        }
    }

    // ─── Capacité par mode (V380, WeightLimits) ─────────────────────────────────

    @Nested
    @DisplayName("capacité d'un trajet par mode — WeightLimits")
    class TripCapacityByMode {

        private AnnouncementRequest tripRequest(TransportMode mode, String kg) {
            LocalDate departure = LocalDate.now().plusDays(10);
            return new AnnouncementRequest(
                    "Paris", "Dakar",
                    departure,
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    new BigDecimal(kg), BigDecimal.valueOf(5),
                    mode,
                    null, null, null, null, null, null,
                    null, null,
                    departure.atTime(9, 0),
                    null,
                    null,
                    null);
        }

        private void stubCreate() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));
            org.mockito.Mockito.lenient().when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            org.mockito.Mockito.lenient().when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            org.mockito.Mockito.lenient().when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
        }

        private void assertCapacityTooHigh(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String max) {
            assertThatThrownBy(call).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                assertThat(ex.getErrorCode()).isEqualTo("trip-capacity-too-high");
                assertThat(ex.getMessage()).contains(max + " kg");
            });
        }

        @Test
        @DisplayName("trajet route de 2 500 kg → créé, kilos et total à 2 500")
        void create_roadTrip_2500kg_accepted() {
            stubCreate();

            AnnouncementResponse result = announcementService.createAnnouncement(
                    FIREBASE_UID, tripRequest(TransportMode.CAR, "2500"));

            assertThat(result.availableKg()).isEqualByComparingTo("2500");
            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
            assertThat(saved.getValue().getTotalKg()).isEqualByComparingTo("2500");
        }

        @Test
        @DisplayName("trajet route de 999 999,99 kg → créé ; 1 000 000 → 422 trip-capacity-too-high")
        void create_roadTrip_999999_99_accepted_1000000_refused422() {
            stubCreate();

            assertThat(announcementService.createAnnouncement(
                    FIREBASE_UID, tripRequest(TransportMode.BUS, "999999.99")).availableKg())
                    .isEqualByComparingTo("999999.99");
            assertCapacityTooHigh(() -> announcementService.createAnnouncement(
                    FIREBASE_UID, tripRequest(TransportMode.CAR, "1000000")), "999999.99");
        }

        @Test
        @DisplayName("trajet avion de 999,99 kg → créé (borne effective d'avant V380)")
        void create_planeTrip_999_99_accepted() {
            stubCreate();

            assertThat(announcementService.createAnnouncement(
                    FIREBASE_UID, tripRequest(TransportMode.PLANE, "999.99")).availableKg())
                    .isEqualByComparingTo("999.99");
        }

        @Test
        @DisplayName("trajet avion de 1 000 kg → 422 trip-capacity-too-high (avant : 500 SQL), rien n'est écrit")
        void create_planeTrip_1000kg_refused422_tripCapacityTooHigh() {
            stubCreate();

            assertCapacityTooHigh(() -> announcementService.createAnnouncement(
                    FIREBASE_UID, tripRequest(TransportMode.PLANE, "1000")), "999.99");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("occurrence de série avion de 1 000 kg → 422 (même chemin de création)")
        void createSeriesCopy_plane1000kg_refused422() {
            stubCreate();

            assertCapacityTooHigh(() -> announcementService.createSeriesCopy(
                    FIREBASE_UID, tripRequest(TransportMode.TRAIN, "1000"), UUID.randomUUID()), "999.99");
        }

        @Test
        @DisplayName("modification route → avion avec 1 200 kg → 422, rien n'est écrit")
        void update_roadToPlane_1200kg_refused422() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setTransportMode(TransportMode.CAR);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertCapacityTooHigh(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, tripRequest(TransportMode.PLANE, "1200")), "999.99");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("modification d'un trajet route à 1 200 kg → acceptée")
        void update_roadTrip_1200kg_accepted() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setTransportMode(TransportMode.CAR);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, tripRequest(TransportMode.CAR, "1200"));

            assertThat(a.getAvailableKg()).isEqualByComparingTo("1200");
            assertThat(a.getTotalKg()).isEqualByComparingTo("1200");
        }

        @Test
        @DisplayName("modification de la date de départ → les rappels de porteur repartent ; sans changement de date, non")
        void update_departureMoved_restartsCarrierReminders() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setTransportMode(TransportMode.CAR);
            a.setCarrierReminderStage((short) 2);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            a.setDepartureDate(java.time.LocalDate.of(2000, 1, 1));
            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, tripRequest(TransportMode.CAR, "100"));
            assertThat(a.getCarrierReminderStage()).isZero();

            a.setCarrierReminderStage((short) 2);
            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, tripRequest(TransportMode.CAR, "100"));
            assertThat(a.getCarrierReminderStage()).isEqualTo((short) 2);
        }
    }

    // ─── Taille max et poids max par colis, défaut de capacité (V381, ParcelFitRules) ───

    @Nested
    @DisplayName("limites par colis d'un trajet — ParcelFitRules")
    class ParcelLimitsByMode {

        private AnnouncementRequest request(TransportMode mode, CapacityUnit unit, String maxSize, String maxKg,
                                            int arrivalDaysAfterDeparture) {
            LocalDate departure = LocalDate.now().plusDays(10);
            return new AnnouncementRequest(
                    "Paris", "Dakar",
                    departure,
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    new BigDecimal("500"), BigDecimal.valueOf(5),
                    mode,
                    null, null, null, null, unit, null,
                    null, null,
                    departure.atTime(9, 0),
                    null, null, null,
                    arrivalDaysAfterDeparture == 0 ? null : departure.plusDays(arrivalDaysAfterDeparture),
                    null,
                    maxSize,
                    maxKg == null ? null : new BigDecimal(maxKg));
        }

        private AnnouncementRequest request(TransportMode mode, String maxSize, String maxKg) {
            return request(mode, null, maxSize, maxKg, 0);
        }

        private void stubCreate() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(buildTraveler()));
            org.mockito.Mockito.lenient().when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            org.mockito.Mockito.lenient().when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            org.mockito.Mockito.lenient().when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
        }

        private AnnouncementEntity savedAfterCreate() {
            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
            return saved.getValue();
        }

        private AnnouncementEntity created(AnnouncementRequest request) {
            stubCreate();
            announcementService.createAnnouncement(FIREBASE_UID, request);
            return savedAfterCreate();
        }

        @Test
        @DisplayName("trajet voiture avec taille L et 20 kg max → les deux sont enregistrés et rendus")
        void create_roadTrip_keepsSizeAndMaxWeight() {
            stubCreate();

            AnnouncementResponse response = announcementService.createAnnouncement(
                    FIREBASE_UID, request(TransportMode.CAR, "L", "20"));

            assertThat(response.maxItemSize()).isEqualTo("L");
            assertThat(response.maxParcelWeightKg()).isEqualByComparingTo("20");
            AnnouncementEntity saved = savedAfterCreate();
            assertThat(saved.getMaxItemSize()).isEqualTo(ItemSize.L);
            assertThat(saved.getMaxParcelWeightKg()).isEqualByComparingTo("20");
        }

        @Test
        @DisplayName("création avec NONE et 0 (sentinelles d'effacement) → aucune limite enregistrée")
        void create_roadTripWithNoneAndZero_storesNoLimit() {
            AnnouncementEntity saved = created(request(TransportMode.CAR, "NONE", "0"));

            assertThat(saved.getMaxItemSize()).isNull();
            assertThat(saved.getMaxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("trajet bus : taille lue sans tenir compte de la casse, poids gardé")
        void create_busTrip_lowercaseSizeIsParsed() {
            AnnouncementEntity saved = created(request(TransportMode.BUS, "xl", "1500.5"));

            assertThat(saved.getMaxItemSize()).isEqualTo(ItemSize.XL);
            assertThat(saved.getMaxParcelWeightKg()).isEqualByComparingTo("1500.5");
        }

        @Test
        @DisplayName("trajet avion avec taille et poids max → les deux sont ignorés (null), réponse comprise")
        void create_planeTrip_dropsSizeAndMaxWeight() {
            AnnouncementEntity saved = created(request(TransportMode.PLANE, "L", "20"));

            assertThat(saved.getMaxItemSize()).isNull();
            assertThat(saved.getMaxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("trajet route sans taille → accepté, taille absente (jamais exigée, C24)")
        void create_roadTripWithoutSize_accepted() {
            AnnouncementEntity saved = created(request(TransportMode.CAR, null, "20"));

            assertThat(saved.getMaxItemSize()).isNull();
            assertThat(saved.getMaxParcelWeightKg()).isEqualByComparingTo("20");
        }

        @Test
        @DisplayName("trajet route sans aucune limite → accepté, comme avant")
        void create_roadTripWithoutAnyLimit_accepted() {
            AnnouncementEntity saved = created(request(TransportMode.CAR, null, null));

            assertThat(saved.getMaxItemSize()).isNull();
            assertThat(saved.getMaxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("unité de capacité absente sur un trajet voiture → kilo exact")
        void create_roadWithoutCapacityUnit_defaultsToKgExact() {
            assertThat(created(request(TransportMode.CAR, null, null)).getCapacityUnit())
                    .isEqualTo(CapacityUnit.KG_EXACT);
        }

        @Test
        @DisplayName("unité absente sur un trajet avion → valise 23 kg (non-régression)")
        void create_planeWithoutCapacityUnit_staysSuitcase23() {
            assertThat(created(request(TransportMode.PLANE, null, null)).getCapacityUnit())
                    .isEqualTo(CapacityUnit.SUITCASE_23KG);
        }

        @Test
        @DisplayName("valise 32 kg choisie sur un trajet voiture → acceptée telle quelle")
        void create_roadTripWithSuitcaseUnit_accepted() {
            assertThat(created(request(TransportMode.CAR, CapacityUnit.SUITCASE_32KG, null, null, 0)).getCapacityUnit())
                    .isEqualTo(CapacityUnit.SUITCASE_32KG);
        }

        @Test
        @DisplayName("route : arrivée à 14 jours acceptée, à 15 jours → 422 arrival-too-far (garde-fou, déjà vert)")
        void create_roadTrip_14DaysArrival_accepted_15Refused() {
            assertThat(created(request(TransportMode.CAR, null, null, null, 14)).getArrivalDate())
                    .isEqualTo(LocalDate.now().plusDays(24));

            assertThatThrownBy(() -> announcementService.createAnnouncement(
                    FIREBASE_UID, request(TransportMode.CAR, null, null, null, 15)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("arrival-too-far");
                    });
        }

        private AnnouncementEntity stubUpdate(TransportMode currentMode) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setTransportMode(currentMode);
            a.setMaxItemSize(ItemSize.M);
            a.setMaxParcelWeightKg(new BigDecimal("30"));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            return a;
        }

        /** Copie de {@code r} qui choisit ce magasin de départ. */
        private AnnouncementRequest withDepartureStore(AnnouncementRequest r, UUID storeId) {
            return new AnnouncementRequest(r.departureCity(), r.arrivalCity(), r.departureDate(), r.departureTime(),
                    r.arrivalTime(), r.pickupAddress(), r.deliveryAddress(), r.availableKg(), r.pricePerKg(),
                    r.transportMode(), r.description(), r.acceptedContentTypes(), r.refusedTypes(),
                    r.acceptedPaymentMethods(), r.capacityUnit(), r.pricingMode(), r.departureCountryCode(),
                    r.arrivalCountryCode(), r.handoverDeadline(), r.saveAsDraft(), r.negotiable(), r.currency(),
                    r.arrivalDate(), r.stopsCount(), r.maxItemSize(), r.maxParcelWeightKg(), r.arrivalDateMax(),
                    r.volumeCapacityM3(), r.pricePerM3(), r.carrierId(), storeId, null, null, null);
        }

        @Test
        @DisplayName("modification qui choisit un magasin : ligne société verrouillée AVANT la ligne trajet")
        void update_withStore_locksCompanyRowBeforeTripRow() {
            // Revue finale, point 12 : même ordre que CarrierAssignmentService (société, puis trajet), sinon un
            // archivage de magasin concurrent (société puis trajet) et cette modification (trajet puis société)
            // s'interbloquent.
            AnnouncementEntity a = stubUpdate(TransportMode.PLANE);
            UUID storeId = UUID.randomUUID();
            TripStorePort port = tripStorePort;
            when(port.enabled()).thenReturn(true);
            when(port.claim(a.getTravelerId(), storeId)).thenReturn(new TripStorePort.StoreAddress(storeId,
                    "12 rue Marcadet", new BigDecimal("48.891200"), new BigDecimal("2.345600")));

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withDepartureStore(request(TransportMode.PLANE, null, null), storeId));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(userRepository, announcementRepository, port);
            order.verify(userRepository).lockForUpdate(a.getTravelerId());
            order.verify(announcementRepository).lockForUpdate(ANNOUNCEMENT_ID);
            order.verify(port).claim(a.getTravelerId(), storeId);
            assertThat(a.getDepartureStoreId()).isEqualTo(storeId);
        }

        @Test
        @DisplayName("modification sans magasin demandé : aucun verrou de la ligne société (inchangé)")
        void update_withoutStore_doesNotLockCompanyRow() {
            stubUpdate(TransportMode.PLANE);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    request(TransportMode.PLANE, null, null));

            verify(userRepository, never()).lockForUpdate(any());
            verify(announcementRepository).lockForUpdate(ANNOUNCEMENT_ID);
        }

        @Test
        @DisplayName("modification route → avion : taille et poids max sont effacés")
        void update_roadToPlane_clearsSizeAndMaxWeight() {
            AnnouncementEntity a = stubUpdate(TransportMode.CAR);

            AnnouncementDetailResponse response = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, request(TransportMode.PLANE, "L", "20"));

            assertThat(a.getMaxItemSize()).isNull();
            assertThat(a.getMaxParcelWeightKg()).isNull();
            assertThat(response.maxItemSize()).isNull();
            assertThat(response.maxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("modification d'un trajet route SANS les champs → taille et poids max conservés")
        void update_roadWithoutLimitFields_keepsExistingLimits() {
            AnnouncementEntity a = stubUpdate(TransportMode.CAR);

            AnnouncementDetailResponse response = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, request(TransportMode.CAR, null, null));

            assertThat(a.getMaxItemSize()).isEqualTo(ItemSize.M);
            assertThat(a.getMaxParcelWeightKg()).isEqualByComparingTo("30");
            assertThat(response.maxItemSize()).isEqualTo("M");
            assertThat(response.maxParcelWeightKg()).isEqualByComparingTo("30");
        }

        @Test
        @DisplayName("modification avec « NONE » et 0 → taille et poids max effacés")
        void update_roadWithNoneAndZero_clearsLimits() {
            AnnouncementEntity a = stubUpdate(TransportMode.CAR);

            AnnouncementDetailResponse response = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, request(TransportMode.CAR, "NONE", "0"));

            assertThat(a.getMaxItemSize()).isNull();
            assertThat(a.getMaxParcelWeightKg()).isNull();
            assertThat(response.maxItemSize()).isNull();
            assertThat(response.maxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("modification route → avion sans les champs → effacés quand même")
        void update_roadToPlaneWithoutLimitFields_clearsLimits() {
            AnnouncementEntity a = stubUpdate(TransportMode.CAR);

            announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, request(TransportMode.PLANE, null, null));

            assertThat(a.getMaxItemSize()).isNull();
            assertThat(a.getMaxParcelWeightKg()).isNull();
        }

        @Test
        @DisplayName("modification d'un trajet route : nouvelles limites enregistrées et rendues")
        void update_roadTrip_changesSizeAndMaxWeight() {
            AnnouncementEntity a = stubUpdate(TransportMode.CAR);

            AnnouncementDetailResponse response = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, request(TransportMode.BUS, "XL", "45.25"));

            assertThat(a.getMaxItemSize()).isEqualTo(ItemSize.XL);
            assertThat(a.getMaxParcelWeightKg()).isEqualByComparingTo("45.25");
            assertThat(response.maxItemSize()).isEqualTo("XL");
            assertThat(response.maxParcelWeightKg()).isEqualByComparingTo("45.25");
        }

        @Test
        @DisplayName("copie d'une série : la taille et le poids max du trajet d'origine sont recopiés")
        void startSeries_copiesSizeAndMaxWeight() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity source = buildAnnouncement(traveler);
            source.setTransportMode(TransportMode.CAR);
            source.setMaxItemSize(ItemSize.L);
            source.setMaxParcelWeightKg(new BigDecimal("20"));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(source));

            AnnouncementRequest base = announcementService.startSeries(FIREBASE_UID, ANNOUNCEMENT_ID).base();

            assertThat(base.maxItemSize()).isEqualTo("L");
            assertThat(base.maxParcelWeightKg()).isEqualByComparingTo("20");
        }
    }

    // ─── updateAnnouncement ────────────────────────────────────────────────────

    @Nested
    @DisplayName("updateAnnouncement()")
    class UpdateTests {

        @Test
        @DisplayName("propriétaire + pas de bids acceptés → mise à jour réussie")
        void update_ownerNoBids_updatesAndAudits() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(announcementRepository.save(any())).thenReturn(a);
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Lyon", "Abidjan", LocalDate.now().plusDays(15),
                    null, null,
                    new AddressDto("Gare Part-Dieu, Lyon", 45.760, 4.860),
                    new AddressDto("Aéroport FHB, Abidjan", 5.261, -3.927),
                    BigDecimal.valueOf(25), BigDecimal.valueOf(6),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    LocalDate.now().plusDays(15).atTime(18, 0),
                    null,
                    null,
                null);

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, req);

            assertThat(result.departureCity()).isEqualTo("Lyon");
            assertThat(result.arrivalCity()).isEqualTo("Abidjan");
            verify(auditService).log(eq("USER"), any(), eq("ANNOUNCEMENT_UPDATED"), any(), any());
        }

        @Test
        @DisplayName("trajet bateau déjà en base + interrupteur éteint → reste modifiable")
        void update_existingBoatTrip_whenBoatDisabled_keepsWorking() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setTransportMode(TransportMode.BOAT);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithMode(TransportMode.BOAT));

            assertThat(result.transportMode()).isEqualTo(TransportMode.BOAT);
            verify(auditService).log(eq("USER"), any(), eq("ANNOUNCEMENT_UPDATED"), any(), any());
        }

        @Test
        @DisplayName("passer un trajet existant au bateau + voyageur non vérifié → 403 boat-carrier-not-verified")
        void update_switchToBoat_unverifiedCarrier_throws403() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithMode(TransportMode.BOAT)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("boat-carrier-not-verified");
                    });

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("passer un trajet existant au bateau + interrupteur éteint → 422 transport-mode-disabled")
        void update_switchToBoat_whenBoatDisabled_throws422() {
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithMode(TransportMode.BOAT)))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled");
                    });

            verify(announcementRepository, never()).save(any());
        }

        private AnnouncementRequest updateRequestWithMode(TransportMode mode) {
            AnnouncementRequest base = updateRequest("Lyon", "Abidjan", null, null);
            return new AnnouncementRequest(
                    base.departureCity(), base.arrivalCity(), base.departureDate(),
                    base.departureTime(), base.arrivalTime(),
                    base.pickupAddress(), base.deliveryAddress(),
                    base.availableKg(), base.pricePerKg(), mode,
                    null, null, null, null, null, null,
                    null, null,
                    base.handoverDeadline(),
                    null,
                    null,
                null);
        }

        @Test
        @DisplayName("mise à jour d'un trajet par un professionnel → le profil renvoyé porte le statut")
        void update_professionalOwner_responseCarriesStatus() {
            UserEntity traveler = buildTraveler();
            traveler.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            traveler.setBusinessName("Acme Express");
            traveler.setBusinessRegistrationNumber("SIREN 123 456 789");
            traveler.setBusinessCountry("FR");
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequest("Lyon", "Abidjan", null, null));

            assertThat(result.traveler().travelerStatus()).isEqualTo("PROFESSIONAL");
            assertThat(result.traveler().businessName()).isEqualTo("Acme Express");
            assertThat(result.traveler().businessRegistrationNumber()).isEqualTo("SIREN 123 456 789");
            assertThat(result.traveler().businessCountry()).isEqualTo("FR");
        }

        @Test
        @DisplayName("trajet dédié, voyageur coupé de messagerie : nouvelle note → 403 messaging-muted, rien n'est écrit")
        void update_dedicatedTrip_mutedOwner_newNote_throws403() {
            AnnouncementEntity a = stubOwnedBy(mutedTraveler());
            a.setLinkedPackageRequestId(UUID.randomUUID());

            assertThatThrownBy(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithNote("Écrivez-moi ailleurs.")))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("messaging-muted");
                    });

            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet dédié, voyageur coupé : note inchangée ou retirée → le reste du trajet se modifie")
        void update_dedicatedTrip_mutedOwner_sameOrNoNote_updates() {
            AnnouncementEntity a = stubOwnedBy(mutedTraveler());
            a.setLinkedPackageRequestId(UUID.randomUUID());
            a.setDescription("Je pars le matin.");
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithNote("Je pars le matin."));
            assertThat(a.getDescription()).isEqualTo("Je pars le matin.");

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithNote(null));
            assertThat(a.getDescription()).isNull();
        }

        @Test
        @DisplayName("trajet public, voyageur coupé : la note reste modifiable, elle ne s'adresse à personne")
        void update_publicTrip_mutedOwner_newNote_updates() {
            AnnouncementEntity a = stubOwnedBy(mutedTraveler());
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequestWithNote("Je pars le matin."));

            assertThat(a.getDescription()).isEqualTo("Je pars le matin.");
        }

        private UserEntity mutedTraveler() {
            UserEntity traveler = buildTraveler();
            traveler.setMessagingMutedUntil(java.time.Instant.now().plus(java.time.Duration.ofDays(2)));
            return traveler;
        }

        private AnnouncementEntity stubOwnedBy(UserEntity traveler) {
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            return a;
        }

        private AnnouncementRequest updateRequestWithNote(String note) {
            AnnouncementRequest base = updateRequest("Lyon", "Abidjan", null, null);
            return new AnnouncementRequest(
                    base.departureCity(), base.arrivalCity(), base.departureDate(),
                    base.departureTime(), base.arrivalTime(),
                    base.pickupAddress(), base.deliveryAddress(),
                    base.availableKg(), base.pricePerKg(), base.transportMode(),
                    note, null, null, null, null, null,
                    null, null,
                    base.handoverDeadline(),
                    null,
                    null,
                    null);
        }

        private AnnouncementRequest updateRequest(String dep, String arr, String depCode, String arrCode) {
            return new AnnouncementRequest(
                    dep, arr, LocalDate.now().plusDays(15),
                    null, null,
                    new AddressDto("Départ", 45.760, 4.860),
                    new AddressDto("Arrivée", 5.261, -3.927),
                    BigDecimal.valueOf(25), BigDecimal.valueOf(6),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    depCode, arrCode,
                    LocalDate.now().plusDays(15).atTime(18, 0),
                    null,
                    null,
                null);
        }

        private AnnouncementEntity stubUpdatable(String depCode, String arrCode) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setDepartureCountryCode(depCode);
            a.setArrivalCountryCode(arrCode);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return a;
        }

        @Test
        @DisplayName("FLUTTER-GK — prix au kilo au-dessus du plafond de la devise → 422 price-out-of-bounds")
        void update_priceAboveCurrencyCeiling_isRefused() {
            UserEntity traveler = buildTraveler();
            when(announcementRepository.findById(ANNOUNCEMENT_ID))
                    .thenReturn(Optional.of(buildAnnouncement(traveler)));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            AnnouncementRequest base = updateRequest("Paris", "Dakar", null, null);
            AnnouncementRequest req = new AnnouncementRequest(
                    base.departureCity(), base.arrivalCity(), base.departureDate(),
                    null, null, base.pickupAddress(), base.deliveryAddress(),
                    base.availableKg(), BigDecimal.valueOf(501),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    base.handoverDeadline(),
                    null,
                    null,
                null);

            assertYadonyError(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, req), "price-out-of-bounds");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("FLUTTER-EH — modification sans code pays, villes inchangées → codes conservés et servis au détail")
        void update_withoutCodes_sameCities_keepsExistingCodes() {
            stubUpdatable("FR", "SN");

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequest("Paris", "Dakar", null, null));

            assertThat(result.departureCountryCode()).isEqualTo("FR");
            assertThat(result.arrivalCountryCode()).isEqualTo("SN");
            verify(announcementRepository, never()).findCountryCodeByCityName(any());
        }

        @Test
        @DisplayName("FLUTTER-EH — modification sans code pays, ville changée → code déduit de la nouvelle ville")
        void update_withoutCodes_changedCity_derivesFromNewCity() {
            stubUpdatable("FR", "SN");
            when(announcementRepository.findCountryCodeByCityName("Abidjan")).thenReturn(Optional.of("CI"));

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequest("Paris", "Abidjan", null, null));

            assertThat(result.departureCountryCode()).isEqualTo("FR");
            assertThat(result.arrivalCountryCode()).isEqualTo("CI");
        }

        @Test
        @DisplayName("FLUTTER-EH — modification avec codes fournis → codes du client retenus (normalisés)")
        void update_withCodes_usesProvidedCodes() {
            stubUpdatable(null, null);

            AnnouncementDetailResponse result = announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, updateRequest("Cotonou", "Abidjan", "bj", "CI"));

            assertThat(result.departureCountryCode()).isEqualTo("BJ");
            assertThat(result.arrivalCountryCode()).isEqualTo("CI");
        }

        private AnnouncementRequest updateRequestAt(String dep, String arr, LocalTime departureTime) {
            AnnouncementRequest base = updateRequest(dep, arr, null, null);
            return new AnnouncementRequest(
                    base.departureCity(), base.arrivalCity(), base.departureDate(),
                    departureTime, null, base.pickupAddress(), base.deliveryAddress(),
                    base.availableKg(), base.pricePerKg(), base.transportMode(),
                    null, null, null, null, null, null,
                    null, null, base.handoverDeadline(), null, null, null);
        }

        @Test
        @DisplayName("fuseau — ville de départ changée → fuseau de la nouvelle ville, departureAt recalculé")
        void update_changedDepartureCity_recomputesTimezoneAndDepartureAt() {
            AnnouncementEntity a = stubUpdatable("FR", "SN");
            when(announcementRepository.findCountryCodeByCityName("Toronto")).thenReturn(Optional.of("CA"));
            when(announcementRepository.findTimezoneByCityName("Toronto", "CA"))
                    .thenReturn(Optional.of("America/Toronto"));
            AnnouncementRequest request = updateRequestAt("Toronto", "Dakar", LocalTime.of(20, 0));

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, request);

            assertThat(a.getTimezone()).isEqualTo("America/Toronto");
            assertThat(a.getDepartureAt()).isEqualTo(request.departureDate().atTime(20, 0)
                    .atZone(java.time.ZoneId.of("America/Toronto")).toOffsetDateTime());
        }

        @Test
        @DisplayName("fuseau — ville de départ inchangée → fuseau conservé, sans nouvelle recherche")
        void update_sameDepartureCity_keepsTimezone() {
            AnnouncementEntity a = stubUpdatable("CI", "FR");
            a.setDepartureCity("Abidjan");
            a.setArrivalCity("Paris");
            a.setTimezone("Africa/Abidjan");
            AnnouncementRequest request = updateRequestAt("Abidjan", "Paris", LocalTime.of(20, 0));

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, request);

            assertThat(a.getTimezone()).isEqualTo("Africa/Abidjan");
            assertThat(a.getDepartureAt().toInstant()).isEqualTo(
                    request.departureDate().atTime(20, 0).toInstant(java.time.ZoneOffset.UTC));
            verify(announcementRepository, never()).findTimezoneByCityName(any(), any());
        }

        /** Régression I3 : même trou côté modification — un trajet dont un colis est
         *  ARRIVED ne doit plus pouvoir être réécrit (villes, dates, tarifs). */
        @Test
        @DisplayName("régression I3 — modification refusée si un colis est ARRIVED")
        void update_withArrivedBid_isRefused() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat(statuses -> statuses != null && statuses.contains(BidStatus.ARRIVED))))
                    .thenReturn(true);

            LocalDate departure = LocalDate.now().plusDays(15);
            AnnouncementRequest req = new AnnouncementRequest(
                    "Lyon", "Abidjan", departure,
                    null, null,
                    new AddressDto("Gare Part-Dieu, Lyon", 45.760, 4.860),
                    new AddressDto("Aéroport FHB, Abidjan", 5.261, -3.927),
                    BigDecimal.valueOf(25), BigDecimal.valueOf(6),
                    TransportMode.PLANE,
                    null, null, null,
                    null, null, null, null, null,
                    departure.atTime(18, 0),
                    null,
                    null,
                null);

            assertYadonyError(
                    () -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, req),
                    "modification-impossible");
            verify(announcementRepository, never()).save(any());
        }

        // C2 : normalisation à l'écriture — s'applique aussi à updateAnnouncement().
        @Test
        @DisplayName("acceptedContentTypes/refusedTypes legacy → persistés normalisés")
        void update_legacyContentTypes_areNormalizedOnWrite() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(announcementRepository.save(any())).thenReturn(a);
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            LocalDate departure = LocalDate.now().plusDays(15);
            AnnouncementRequest req = new AnnouncementRequest(
                    "Lyon", "Abidjan", departure,
                    null, null,
                    new AddressDto("Gare Part-Dieu, Lyon", 45.760, 4.860),
                    new AddressDto("Aéroport FHB, Abidjan", 5.261, -3.927),
                    BigDecimal.valueOf(25), BigDecimal.valueOf(6),
                    TransportMode.PLANE,
                    null,
                    List.of("Hi-fi"),
                    List.of("Nourriture", "Nourriture"),
                    null, null, null, null, null,
                    departure.atTime(18, 0),
                    null,
                    null,
                null);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, req);

            assertThat(a.getAcceptedContentTypes()).containsExactly("Téléphone & électronique");
            assertThat(a.getRefusedTypes()).containsExactly("Alimentation sèche");
        }

        @Test
        @DisplayName("bids acceptés existants → 409 CONFLICT")
        void update_withAcceptedBids_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(true);

            assertThatThrownBy(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("modification-impossible");
                    });
        }

        @Test
        @DisplayName("update sans bids acceptés → totalKg synchronisé avec availableKg")
        void update_setsTotalKgEqualToAvailableKg() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            // Existing announcement starts at 20 kg total
            assertThat(a.getTotalKg()).isEqualByComparingTo("20");

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", LocalDate.now().plusDays(15),
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(35), BigDecimal.valueOf(6),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    LocalDate.now().plusDays(15).atTime(18, 0),
                    null,
                    null,
                null);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, req);

            assertThat(a.getAvailableKg()).isEqualByComparingTo("35");
            assertThat(a.getTotalKg()).isEqualByComparingTo("35");
        }

        @Test
        @DisplayName("pas propriétaire → 403 FORBIDDEN")
        void update_notOwner_throwsForbidden() {
            UserEntity otherUser = new UserEntity();
            otherUser.setFirebaseUid(FIREBASE_UID);
            setId(otherUser, UUID.randomUUID()); // Different ID

            AnnouncementEntity a = new AnnouncementEntity();
            a.setTravelerId(UUID.randomUUID()); // Different traveler
            setId(a, ANNOUNCEMENT_ID);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(otherUser));

            assertThatThrownBy(() -> announcementService.updateAnnouncement(
                    ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    // ─── YADONY-BACK-STAGING-1D : mode de prix enregistré à la modification ─────

    @Nested
    @DisplayName("updateAnnouncement() — mode de prix (YADONY-BACK-STAGING-1D)")
    class PricingModeUpdateTests {

        private AnnouncementRequest withMode(PricingMode mode, BigDecimal pricePerKg) {
            LocalDate departure = LocalDate.now().plusDays(15);
            return new AnnouncementRequest(
                    "Paris", "Dakar", departure,
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(10), pricePerKg,
                    TransportMode.PLANE,
                    null, null, null, null, null, mode,
                    null, null,
                    departure.atTime(18, 0),
                    null, null, null, null);
        }

        private AnnouncementEntity stubDraft(PricingMode current, BigDecimal currentPrice) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setStatus(AnnouncementStatus.DRAFT);
            a.setPricingMode(current);
            a.setPricePerKg(currentPrice);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return a;
        }

        @Test
        @DisplayName("brouillon KG → grille avec prix 0 : le mode est enregistré (la base n'a plus un KG à 0) et la grille du profil est copiée")
        void kgToMixed_persistsModeAndSnapshotsGrid() {
            AnnouncementEntity a = stubDraft(PricingMode.KG, BigDecimal.valueOf(5));

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(PricingMode.MIXED, BigDecimal.ZERO));

            assertThat(a.getPricingMode()).isEqualTo(PricingMode.MIXED);
            assertThat(a.getPricePerKg()).isEqualByComparingTo("0");
            verify(priceGridService).snapshotToAnnouncement(eq(a.getTravelerId()), eq(a.getId()), any());
        }

        @Test
        @DisplayName("KG → grille sans grille dans le profil : 422 price-grid-empty propagé, jamais un 500")
        void kgToMixed_emptyProfileGrid_propagates422() {
            stubDraft(PricingMode.KG, BigDecimal.valueOf(5));
            doThrow(new org.springframework.web.server.ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "price-grid-empty: au moins 1 article requis pour le mode MIXED"))
                    .when(priceGridService).snapshotToAnnouncement(any(), any(), any());

            assertThatThrownBy(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(PricingMode.MIXED, BigDecimal.ZERO)))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .hasMessageContaining("price-grid-empty");
        }

        @Test
        @DisplayName("grille → KG avec un prix : le mode repasse en KG, aucune copie de grille")
        void mixedToKg_persistsMode() {
            AnnouncementEntity a = stubDraft(PricingMode.MIXED, BigDecimal.ZERO);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(PricingMode.KG, BigDecimal.valueOf(6)));

            assertThat(a.getPricingMode()).isEqualTo(PricingMode.KG);
            assertThat(a.getPricePerKg()).isEqualByComparingTo("6");
            verify(priceGridService, never()).snapshotToAnnouncement(any(), any(), any());
        }

        @Test
        @DisplayName("grille → bateau sans mode de prix (conservé) : 422 boat-price-required, pas de grille en bateau")
        void mixedToBoat_withoutPricingMode_refused() {
            AnnouncementEntity a = stubDraft(PricingMode.MIXED, BigDecimal.ZERO);
            // Transporteur vérifié : seul le mode de prix doit faire refuser.
            UserEntity carrier = buildTraveler();
            carrier.setGpPro(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(carrier));
            LocalDate departure = LocalDate.now().plusDays(15);
            AnnouncementRequest boat = new AnnouncementRequest(
                    "Paris", "Dakar", departure, null, null,
                    new AddressDto("CDG", 49.009, 2.547), new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(10), BigDecimal.valueOf(5), TransportMode.BOAT,
                    null, null, null, null, null, null, null, null, departure.atTime(18, 0),
                    null, null, null, departure.plusDays(20), null, null, null,
                    departure.plusDays(30), null, null);

            assertThatThrownBy(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, boat))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("boat-price-required"));
            assertThat(a.getTransportMode()).isNotEqualTo(TransportMode.BOAT);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("grille → grille : mode inchangé, la grille figée n'est pas recopiée")
        void mixedToMixed_keepsGridUntouched() {
            AnnouncementEntity a = stubDraft(PricingMode.MIXED, BigDecimal.ZERO);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(PricingMode.MIXED, BigDecimal.ZERO));

            assertThat(a.getPricingMode()).isEqualTo(PricingMode.MIXED);
            verify(priceGridService, never()).snapshotToAnnouncement(any(), any(), any());
        }

        @Test
        @DisplayName("mode absent de la demande : le mode du trajet est conservé")
        void absentMode_keepsCurrentMode() {
            AnnouncementEntity a = stubDraft(PricingMode.MIXED, BigDecimal.ZERO);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(null, BigDecimal.ZERO));

            assertThat(a.getPricingMode()).isEqualTo(PricingMode.MIXED);
        }

        @Test
        @DisplayName("mode KG avec un prix à 0 : 422 invalid-price, rien n'est enregistré")
        void kgWithZeroPrice_is422() {
            stubDraft(PricingMode.KG, BigDecimal.valueOf(5));

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(PricingMode.KG, BigDecimal.ZERO)), "invalid-price");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("changement de devise en grille → grille : la grille figée est reconvertie")
        void mixedToMixed_withCurrencyChange_convertsGrid() {
            AnnouncementEntity a = stubDraft(PricingMode.MIXED, BigDecimal.ZERO);
            a.setCurrency("EUR");
            LocalDate departure = LocalDate.now().plusDays(15);
            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar", departure, null, null,
                    new AddressDto("CDG", 49.009, 2.547), new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(10), BigDecimal.ZERO, TransportMode.PLANE,
                    null, null, null, null, null, PricingMode.MIXED, null, null,
                    departure.atTime(18, 0), null, null, "XOF", null);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, req);

            verify(priceGridService).convertAnnouncementGridCurrency(eq(ANNOUNCEMENT_ID), any(), eq("EUR"), eq("XOF"));
        }
    }

    // ─── FLUTTER-KV : devise d'un trajet modifiable ─────────────────────────────

    @Nested
    @DisplayName("updateAnnouncement() — devise (FLUTTER-KV)")
    class CurrencyUpdateTests {

        private AnnouncementRequest withCurrency(String currency, BigDecimal pricePerKg,
                                                 java.util.Set<PaymentMethod> methods) {
            LocalDate departure = LocalDate.now().plusDays(15);
            return new AnnouncementRequest(
                    "Paris", "Dakar", departure,
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(10), pricePerKg,
                    TransportMode.PLANE,
                    null, null, null, methods, null, null,
                    null, null,
                    departure.atTime(18, 0),
                    null, null, currency, null);
        }

        private AnnouncementEntity stubOwnerUpdate() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setCurrency("EUR");
            a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return a;
        }

        private void lockedBy(boolean bids, boolean threads) {
            lenient().when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat(st -> st != null && st.contains(BidStatus.PENDING))))
                    .thenReturn(bids);
            lenient().when(negotiationThreadRepository.existsActiveByTravelerAnnouncementId(ANNOUNCEMENT_ID))
                    .thenReturn(threads);
        }

        @Test
        @DisplayName("EUR → XOF sans demande : devise, pivot EUR, rails et audit mis à jour")
        void currencyChange_withoutBids_updatesCurrencyRailsAndAudits() {
            AnnouncementEntity a = stubOwnerUpdate();
            lockedBy(false, false);
            when(exchangeRateService.toEurPivot(BigDecimal.valueOf(5000), "XOF")).thenReturn(new BigDecimal("7.62"));

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("xof", BigDecimal.valueOf(5000), null));

            assertThat(a.getCurrency()).isEqualTo("XOF");
            assertThat(a.getPricePerKg()).isEqualByComparingTo("5000");
            assertThat(a.getPricePerKgEur()).isEqualByComparingTo("7.62");
            // Pas de carte en zone CFA : retirée des moyens acceptés.
            assertThat(a.getAcceptedPaymentMethods()).containsExactly(PaymentMethod.CASH);
            assertThat(a.isCardDeclined()).isFalse();
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(ANNOUNCEMENT_ID), eq("ANNOUNCEMENT_CURRENCY_CHANGED"),
                    eq(USER_ID), argThat(payload -> "EUR".equals(payload.get("currency_old"))
                            && "XOF".equals(payload.get("currency_new"))));
            verify(priceGridService, never()).convertAnnouncementGridCurrency(any(), any(), any(), any());
        }

        @Test
        @DisplayName("TOCTOU : ligne du trajet verrouillée AVANT sa lecture et le contrôle des bids et des fils")
        void currencyChange_locksAnnouncementBeforeCheckingBidsAndThreads() {
            stubOwnerUpdate();
            lockedBy(false, false);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("XOF", BigDecimal.valueOf(5000), null));

            InOrder order = inOrder(announcementRepository, bidRepository, negotiationThreadRepository);
            order.verify(announcementRepository).lockForUpdate(ANNOUNCEMENT_ID);
            order.verify(announcementRepository).findById(ANNOUNCEMENT_ID);
            order.verify(bidRepository).existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat(st -> st != null && st.contains(BidStatus.PENDING)));
            order.verify(negotiationThreadRepository).existsActiveByTravelerAnnouncementId(ANNOUNCEMENT_ID);
            order.verify(announcementRepository).save(any());
        }

        @Test
        @DisplayName("moyens renvoyés avec la nouvelle devise → filtrés par les rails de cette devise")
        void currencyChange_withMethods_restrictsToNewCurrencyRails() {
            AnnouncementEntity a = stubOwnerUpdate();
            lockedBy(false, false);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("XOF", BigDecimal.valueOf(5000),
                            EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY)));

            assertThat(a.getAcceptedPaymentMethods())
                    .containsExactlyInAnyOrder(PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY);
        }

        @Test
        @DisplayName("prix au kilo valide en EUR mais sous le plancher XOF → 422 price-out-of-bounds")
        void currencyChange_priceOutOfNewCurrencyBounds_isRefused() {
            stubOwnerUpdate();
            lockedBy(false, false);

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("XOF", BigDecimal.valueOf(6), null)), "price-out-of-bounds");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("demande ou offre vivante sur le trajet → 409 currency-locked")
        void currencyChange_withLiveBid_isLocked() {
            stubOwnerUpdate();
            lockedBy(true, false);

            Throwable thrown = catchThrowable(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID,
                    FIREBASE_UID, withCurrency("XOF", BigDecimal.valueOf(5000), null)));

            assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
            assertThat(((YadonyBusinessException) thrown).getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(((YadonyBusinessException) thrown).getErrorCode()).isEqualTo("currency-locked");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("négociation d'une demande d'envoi liée au trajet → 409 currency-locked")
        void currencyChange_withActivePackageRequestThread_isLocked() {
            stubOwnerUpdate();
            lockedBy(false, true);

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("XOF", BigDecimal.valueOf(5000), null)), "currency-locked");
        }

        @Test
        @DisplayName("devise absente → inchangée, aucun contrôle de verrou")
        void absentCurrency_keepsCurrency_withoutLockQuery() {
            AnnouncementEntity a = stubOwnerUpdate();

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency(null, BigDecimal.valueOf(8), null));

            assertThat(a.getCurrency()).isEqualTo("EUR");
            verify(negotiationThreadRepository, never()).existsActiveByTravelerAnnouncementId(any());
            verify(auditService, never()).log(any(), any(), eq("ANNOUNCEMENT_CURRENCY_CHANGED"), any(), any());
        }

        @Test
        @DisplayName("même devise renvoyée → inchangée, aucun contrôle de verrou")
        void sameCurrency_isNoChange() {
            AnnouncementEntity a = stubOwnerUpdate();

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("eur", BigDecimal.valueOf(8), null));

            assertThat(a.getCurrency()).isEqualTo("EUR");
            verify(negotiationThreadRepository, never()).existsActiveByTravelerAnnouncementId(any());
        }

        @Test
        @DisplayName("devise inconnue → 422 currency-unsupported")
        void unsupportedCurrency_isRefused() {
            stubOwnerUpdate();

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("JPY", BigDecimal.valueOf(8), null)), "currency-unsupported");
        }

        @Test
        @DisplayName("tarification par grille → grille figée de l'annonce reconvertie")
        void currencyChange_mixedPricing_convertsAnnouncementGrid() {
            AnnouncementEntity a = stubOwnerUpdate();
            a.setPricingMode(PricingMode.MIXED);
            lockedBy(false, false);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withCurrency("XOF", BigDecimal.valueOf(5000), null));

            verify(priceGridService).convertAnnouncementGridCurrency(ANNOUNCEMENT_ID, USER_ID, "EUR", "XOF");
        }

        @Test
        @DisplayName("détail : currencyEditable servi au propriétaire (vrai sans demande, faux sinon)")
        void detail_currencyEditable_forOwnerOnly() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            lenient().when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));
            lockedBy(false, false);

            assertThat(announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID).currencyEditable())
                    .isTrue();

            lenient().when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat(st -> st != null && st.contains(BidStatus.PENDING))))
                    .thenReturn(true);
            assertThat(announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID).currencyEditable())
                    .isFalse();
        }

        @Test
        @DisplayName("détail : currencyEditable absent pour un autre lecteur")
        void detail_currencyEditable_nullForOtherReader() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));

            assertThat(announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID).currencyEditable())
                    .isNull();
            verify(negotiationThreadRepository, never()).existsActiveByTravelerAnnouncementId(any());
        }

        // ─── Villes figées : l'expéditeur a négocié ou réservé pour ces villes-là ───

        private AnnouncementRequest withRoute(String departureCity, String arrivalCity,
                                              String departureCountry, String arrivalCountry, BigDecimal availableKg) {
            LocalDate departure = LocalDate.now().plusDays(15);
            return new AnnouncementRequest(
                    departureCity, arrivalCity, departure,
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    availableKg, BigDecimal.valueOf(8),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    departureCountry, arrivalCountry,
                    departure.atTime(18, 0),
                    null, null, null, null);
        }

        private AnnouncementRequest withRoute(String departureCity, String arrivalCity) {
            return withRoute(departureCity, arrivalCity, null, null, BigDecimal.valueOf(10));
        }

        private void assertCitiesLocked(AnnouncementRequest request) {
            Throwable thrown = catchThrowable(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID,
                    FIREBASE_UID, request));
            assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
            assertThat(((YadonyBusinessException) thrown).getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(((YadonyBusinessException) thrown).getErrorCode()).isEqualTo("trip-cities-locked");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("ville de départ ou d'arrivée changée, négociation d'une demande liée → 409 trip-cities-locked")
        void cityChange_withActiveThread_isLocked() {
            AnnouncementEntity a = stubOwnerUpdate();
            lockedBy(false, true);

            assertCitiesLocked(withRoute("Lyon", "Dakar"));
            assertCitiesLocked(withRoute("Paris", "Abidjan"));
            assertThat(a.getDepartureCity()).isEqualTo("Paris");
            assertThat(a.getArrivalCity()).isEqualTo("Dakar");
        }

        @Test
        @DisplayName("ville changée avec une demande ou une offre vivante → 409 trip-cities-locked")
        void cityChange_withLiveBid_isLocked() {
            stubOwnerUpdate();
            lockedBy(true, false);

            assertCitiesLocked(withRoute("Paris", "Thiès"));
        }

        @Test
        @DisplayName("même nom de ville dans un autre pays → c'est une autre ville, 409")
        void countryChange_withActiveThread_isLocked() {
            AnnouncementEntity a = stubOwnerUpdate();
            a.setDepartureCountryCode("FR");
            lockedBy(false, true);

            assertCitiesLocked(withRoute("Paris", "Dakar", "US", null, BigDecimal.valueOf(10)));
        }

        @Test
        @DisplayName("ville changée sans demande ni négociation → acceptée")
        void cityChange_withoutBidNorThread_isApplied() {
            AnnouncementEntity a = stubOwnerUpdate();
            lockedBy(false, false);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, withRoute("Lyon", "Dakar"));

            assertThat(a.getDepartureCity()).isEqualTo("Lyon");
        }

        @Test
        @DisplayName("mêmes villes (casse, espaces, pays complété) → le reste se modifie malgré la négociation")
        void sameCities_withActiveThread_otherFieldsStillChange() {
            AnnouncementEntity a = stubOwnerUpdate();
            a.setDepartureCountryCode(null);
            lockedBy(false, true);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withRoute(" paris", "Dakar", "FR", null, BigDecimal.valueOf(12)));

            assertThat(a.getAvailableKg()).isEqualByComparingTo("12");
        }

        // ─── Mode figé vers ou depuis le bateau (règle de versement, revue BB1 I1) ───

        private AnnouncementRequest withMode(TransportMode mode) {
            LocalDate departure = LocalDate.now().plusDays(15);
            return new AnnouncementRequest(
                    "Paris", "Dakar", departure,
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(10), BigDecimal.valueOf(8),
                    mode,
                    null, null, null, null, null, null,
                    null, null,
                    departure.atTime(18, 0),
                    null, null, null, null);
        }

        /** Transporteur vérifié (GP Pro) : seul le verrou peut refuser le passage au bateau. */
        private AnnouncementEntity stubVerifiedOwnerUpdate(TransportMode currentMode) {
            AnnouncementEntity a = stubOwnerUpdate();
            a.setTransportMode(currentMode);
            userRepository.findByFirebaseUid(FIREBASE_UID).orElseThrow().setGpPro(true);
            return a;
        }

        @Test
        @DisplayName("avion → bateau avec un colis ou une offre vivante → 409 transport-mode-locked, rien d'écrit")
        void planeToBoat_withLiveBid_isLocked() {
            AnnouncementEntity a = stubVerifiedOwnerUpdate(TransportMode.PLANE);
            lockedBy(true, false);

            Throwable thrown = catchThrowable(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID,
                    FIREBASE_UID, withMode(TransportMode.BOAT)));

            assertThat(thrown).isInstanceOf(YadonyBusinessException.class);
            assertThat(((YadonyBusinessException) thrown).getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(((YadonyBusinessException) thrown).getErrorCode()).isEqualTo("transport-mode-locked");
            assertThat(a.getTransportMode()).isEqualTo(TransportMode.PLANE);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("avion → bateau avec un fil de négociation vivant → 409 transport-mode-locked")
        void planeToBoat_withLiveThread_isLocked() {
            stubVerifiedOwnerUpdate(TransportMode.PLANE);
            lockedBy(false, true);

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(TransportMode.BOAT)), "transport-mode-locked");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("bateau → avion avec un colis vivant → 409 transport-mode-locked")
        void boatToPlane_withLiveBid_isLocked() {
            stubVerifiedOwnerUpdate(TransportMode.BOAT);
            lockedBy(true, false);

            assertYadonyError(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID,
                    withMode(TransportMode.PLANE)), "transport-mode-locked");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("avion → voiture avec un colis vivant : le bateau n'est pas en jeu, aucun verrou de mode")
        void planeToCar_withLiveBid_isNotModeLocked() {
            AnnouncementEntity a = stubVerifiedOwnerUpdate(TransportMode.PLANE);
            lockedBy(true, false);

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, withMode(TransportMode.CAR));

            assertThat(a.getTransportMode()).isEqualTo(TransportMode.CAR);
        }
    }

    // ─── deleteAnnouncement ────────────────────────────────────────────────────

    @Nested
    @DisplayName("deleteAnnouncement()")
    class DeleteTests {

        /** Statuts liquidés par deleteAnnouncement (round 4 : alignée sur removeByAdmin,
         *  + AWAITING_PAYMENT/NEGOTIATING). */
        private final List<BidStatus> LIQUIDATABLE_STATUSES = List.of(
                BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                BidStatus.AWAITING_PAYMENT, BidStatus.NEGOTIATING);

        /** Régression I3 : un colis ARRIVED (arrivé, pas encore retiré) est un engagement
         *  encore ouvert. La garde ne listait que ACCEPTED/HANDED_OVER/IN_TRANSIT, donc le
         *  voyageur pouvait supprimer le trajet sous les pieds d'expéditeurs non servis. */
        @Test
        @DisplayName("régression I3 — suppression refusée si un colis est ARRIVED")
        void delete_withArrivedBid_isRefused() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat(statuses -> statuses != null && statuses.contains(BidStatus.ARRIVED))))
                    .thenReturn(true);

            assertYadonyError(
                    () -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID),
                    "deletion-impossible");
            assertThat(a.getDeletedAt()).isNull();
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("annonce active sans bids → soft-delete + audit")
        void delete_activeNoBids_softDeletes() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(bidRepository.findByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID, LIQUIDATABLE_STATUSES))
                    .thenReturn(List.of());

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(a.getDeletedAt()).isNotNull();
            verify(announcementRepository).save(a);
            verify(auditService).log(eq("ANNOUNCEMENT"), any(), eq("ANNOUNCEMENT_DELETED"), any(), any());
            // FLUTTER-FC : vide le cache trips-summary (« Trajets actifs »).
            verify(eventPublisher).publishEvent(
                    new com.yadony.api.matching.events.AnnouncementDeletedEvent(ANNOUNCEMENT_ID, traveler.getId()));
        }

        @Test
        @DisplayName("FLUTTER-F9 — offre acceptée en attente de paiement sur ce trajet → 409, rien supprimé")
        void delete_activeWithOfferAwaitingPayment_throws409() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(negotiationThreadRepository.existsAwaitingPaymentByTravelerAnnouncementId(ANNOUNCEMENT_ID))
                    .thenReturn(true);

            assertYadonyError(() -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID),
                    "offer-accepted-awaiting-payment");

            assertThat(a.getDeletedAt()).isNull();
            verify(announcementRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("annonce active avec bids PENDING/PAYMENT_ESCROWED → bids rejetés + soft-delete")
        void delete_activeWithPendingBids_rejectsBidsAndDeletes() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);

            BidEntity bid = new BidEntity();
            bid.setAnnouncementId(ANNOUNCEMENT_ID);
            bid.setSenderId(UUID.randomUUID());
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);
            setId(bid, UUID.randomUUID());

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(bidRepository.findByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID, LIQUIDATABLE_STATUSES))
                    .thenReturn(List.of(bid));

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
            // Rejet marqué « technique » → exclu du taux d'acceptation du voyageur.
            assertThat(bid.getRejectionReason()).isEqualTo(BidEntity.REJECTION_ANNOUNCEMENT_DELETED);
            verify(bidRepository).save(bid);
            assertThat(a.getDeletedAt()).isNotNull();
        }

        @Test
        @DisplayName("round 4 (revue) : liquide aussi AWAITING_PAYMENT (sans quoi confirmer le " +
                "paiement dans la fenêtre lève IllegalStateException sur l'annonce soft-deleted) " +
                "et NEGOTIATING (fermé en NEGOTIATION_CLOSED, jamais REJECTED)")
        void delete_activeWithAwaitingPaymentAndNegotiatingBids_liquidatesBoth() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);

            UUID awaitingPaymentBidId = UUID.randomUUID();
            UUID awaitingPaymentSenderId = UUID.randomUUID();
            BidEntity awaitingPaymentBid = new BidEntity();
            awaitingPaymentBid.setAnnouncementId(ANNOUNCEMENT_ID);
            awaitingPaymentBid.setSenderId(awaitingPaymentSenderId);
            awaitingPaymentBid.setStatus(BidStatus.AWAITING_PAYMENT);
            setId(awaitingPaymentBid, awaitingPaymentBidId);

            UUID negotiatingBidId = UUID.randomUUID();
            UUID negotiatingSenderId = UUID.randomUUID();
            BidEntity negotiatingBid = new BidEntity();
            negotiatingBid.setAnnouncementId(ANNOUNCEMENT_ID);
            negotiatingBid.setSenderId(negotiatingSenderId);
            negotiatingBid.setStatus(BidStatus.NEGOTIATING);
            setId(negotiatingBid, negotiatingBidId);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(bidRepository.findByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID, LIQUIDATABLE_STATUSES))
                    .thenReturn(List.of(awaitingPaymentBid, negotiatingBid));

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(awaitingPaymentBid.getStatus()).isEqualTo(BidStatus.REJECTED);
            assertThat(awaitingPaymentBid.getRejectionReason()).isEqualTo(BidEntity.REJECTION_ANNOUNCEMENT_DELETED);

            assertThat(negotiatingBid.getStatus()).isEqualTo(BidStatus.NEGOTIATION_CLOSED);
            assertThat(negotiatingBid.getRejectionReason()).isNull();

            verify(bidRepository).save(awaitingPaymentBid);
            verify(bidRepository).save(negotiatingBid);
            assertThat(a.getDeletedAt()).isNotNull();

            // 2 BidRejectedEvent + 1 AnnouncementDeletedEvent (FLUTTER-FC, éviction du cache).
            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, times(3)).publishEvent(captor.capture());
            List<com.yadony.api.matching.events.BidRejectedEvent> rejected = captor.getAllValues().stream()
                    .filter(com.yadony.api.matching.events.BidRejectedEvent.class::isInstance)
                    .map(com.yadony.api.matching.events.BidRejectedEvent.class::cast)
                    .toList();
            assertThat(rejected)
                    .extracting(com.yadony.api.matching.events.BidRejectedEvent::getBidId)
                    .containsExactlyInAnyOrder(awaitingPaymentBidId, negotiatingBidId);
            // rematchEligible=true ici (voyageur qui supprime son propre trajet), contrairement
            // à removeByAdmin (décision de modération).
            assertThat(rejected)
                    .allSatisfy(e -> assertThat(e.isRematchEligible()).isTrue());
        }

        @Test
        @DisplayName("round 2 (arbitrage utilisateur) : bid escrowé liquidé → BidRejectedEvent " +
                "publié, motif ANNOUNCEMENT_DELETED, rematchEligible=true (le voyageur supprime " +
                "lui-même son trajet — pas une décision de modération)")
        void delete_activeWithEscrowedBid_publishesBidRejectedEventWithRematchEligible() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);

            UUID senderId = UUID.randomUUID();
            UUID bidId = UUID.randomUUID();
            BidEntity bid = new BidEntity();
            bid.setAnnouncementId(ANNOUNCEMENT_ID);
            bid.setSenderId(senderId);
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);
            setId(bid, bidId);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(false);
            when(bidRepository.findByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID, LIQUIDATABLE_STATUSES))
                    .thenReturn(List.of(bid));

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            ArgumentCaptor<com.yadony.api.matching.events.BidRejectedEvent> captor =
                    ArgumentCaptor.forClass(com.yadony.api.matching.events.BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            var published = captor.getValue();
            assertThat(published.getBidId()).isEqualTo(bidId);
            assertThat(published.getSenderId()).isEqualTo(senderId);
            assertThat(published.getReason()).isEqualTo(BidEntity.REJECTION_ANNOUNCEMENT_DELETED);
            assertThat(published.getAnnouncementId()).isEqualTo(ANNOUNCEMENT_ID);
            assertThat(published.isRematchEligible()).isTrue();
        }

        @Test
        @DisplayName("annonce active avec bids ACCEPTED → 409 CONFLICT")
        void delete_activeWithAcceptedBids_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                    .thenReturn(true);

            assertThatThrownBy(() -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("annonce CANCELLED → soft-delete des bids + event publié")
        void delete_cancelledAnnouncement_deletesWithBidsAndPublishesEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setStatus(AnnouncementStatus.CANCELLED);

            BidEntity bid = new BidEntity();
            setId(bid, UUID.randomUUID());
            bid.setStatus(BidStatus.CANCELLED);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(List.of(bid));

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(bid.getDeletedAt()).isNotNull();
            assertThat(a.getDeletedAt()).isNotNull();
            ArgumentCaptor<AnnouncementDeletedEvent> captor =
                    ArgumentCaptor.forClass(AnnouncementDeletedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().announcementId()).isEqualTo(ANNOUNCEMENT_ID);
        }

        @Test
        @DisplayName("pas propriétaire → 403 FORBIDDEN")
        void delete_notOwner_throwsForbidden() {
            UserEntity otherUser = new UserEntity();
            setId(otherUser, UUID.randomUUID());
            otherUser.setFirebaseUid(FIREBASE_UID);

            AnnouncementEntity a = new AnnouncementEntity();
            a.setTravelerId(UUID.randomUUID());
            a.setStatus(AnnouncementStatus.ACTIVE);
            setId(a, ANNOUNCEMENT_ID);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(otherUser));

            assertThatThrownBy(() -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }

        @Test
        @DisplayName("annonce COMPLETED (pas ACTIVE ni CANCELLED) → 409 CONFLICT")
        void delete_completedStatus_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setStatus(AnnouncementStatus.COMPLETED);

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("brouillon sans colis vivant → soft-delete direct + audit, aucun bid touché")
        void delete_draftAnnouncement_softDeletesWithoutBidHandling() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = draftEntityOwnedBy(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(a.getDeletedAt()).isNotNull();
            verify(announcementRepository).save(a);
            verify(auditService).log(eq("ANNOUNCEMENT"), any(), eq("DRAFT_ANNOUNCEMENT_DELETED"), any(), any());
            verify(bidRepository).existsByAnnouncementIdAndStatusIn(ANNOUNCEMENT_ID,
                    AnnouncementService.DRAFT_BLOCKING_BID_STATUSES);
            verify(bidRepository, never()).save(any());
            verify(bidRepository, never()).findByAnnouncementIdAndStatusIn(any(), any());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.EnumSource(value = BidStatus.class,
                names = {"PENDING", "PAYMENT_ESCROWED", "AWAITING_PAYMENT", "ACCEPTED", "HANDED_OVER",
                        "IN_TRANSIT", "ARRIVED"})
        @DisplayName("brouillon avec un colis vivant (engagé ou demande en cours) → 409 deletion-impossible, rien n'est écrit")
        void delete_draftWithLiveParcel_conflictWithoutSideEffects(BidStatus status) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = draftEntityOwnedBy(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                    argThat((List<BidStatus> l) -> l.contains(status)))).thenReturn(true);

            assertThatThrownBy(() -> announcementService.deleteAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("deletion-impossible");
                    });

            assertThat(a.getDeletedAt()).isNull();
            verify(announcementRepository, never()).save(any());
            verifyNoInteractions(auditService, eventPublisher);
        }

        @Test
        @DisplayName("la liste des colis qui bloquent un brouillon couvre tous les statuts engagés")
        void draftBlockingStatuses_coverInFlight() {
            assertThat(AnnouncementService.DRAFT_BLOCKING_BID_STATUSES)
                    .containsAll(BidStatus.IN_FLIGHT)
                    .contains(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.AWAITING_PAYMENT)
                    .doesNotContain(BidStatus.CANCELLED, BidStatus.REJECTED, BidStatus.COMPLETED);
        }
    }

    // ── searchAnnouncements ────────────────────────────────────────────────────

    @Nested
    @DisplayName("searchAnnouncements()")
    class SearchTests {

        /** Helper: stub the batch queries used by searchAnnouncements for a single page. */
        private void stubBatchSearch(UserEntity traveler, long bidCount) {
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of(traveler));
            java.util.List<Object[]> bidCounts = new java.util.ArrayList<>();
            bidCounts.add(new Object[]{ANNOUNCEMENT_ID, bidCount});
            when(bidRepository.countVisibleByAnnouncementIds(anyCollection())).thenReturn(bidCounts);
        }

        @Test
        @DisplayName("sans filtre + tri par date ASC → retourne la page")
        void search_noFilters_sortByDate_returnsPage() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Amara");
            traveler.setLastName("Diallo");
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 3L);

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("avec tous les filtres + tri par prix DESC")
        void search_allFilters_sortByPriceDesc_returnsPage() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Fatou");
            traveler.setLastName(null);
            AnnouncementEntity ann = buildAnnouncement(traveler);

            // Tri par prix : en SQL sur le pivot EUR (price_per_kg_eur) depuis V235,
            // même chemin paginé que les autres tris.
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(ann)));
            stubBatchSearch(traveler, 1L);

            Page<?> result = announcementService.searchAnnouncements(
                    "Paris", "Dakar",
                    LocalDate.now(), LocalDate.now().plusDays(30),
                    BigDecimal.valueOf(5), null, null, null, null, null, null, null, null, null, null, null, "price", "desc", PageRequest.of(0, 10), null, null);

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("voyageur sans prénom → displayName = nom de famille")
        void search_travelerLastNameOnly_displayName() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName(null);
            traveler.setLastName("Keita");
            AnnouncementEntity ann = buildAnnouncement(traveler);
            // Tri par défaut (score) : candidats en lignes légères, puis entité de la page.
            when(announcementRepository.findRankingRows(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(List.of(RankingRow.of(ann)));
            when(announcementRepository.findAllById(any())).thenReturn(List.of(ann));
            stubBatchSearch(traveler, 0L);

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "asc", PageRequest.of(0, 10), null, null);

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("voyageur introuvable → profil null")
        void search_travelerNotFound_profileIsNull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            // Empty result from findAllById simulates missing traveler
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of());
            when(bidRepository.countVisibleByAnnouncementIds(anyCollection())).thenReturn(List.of());

            Page<?> result = announcementService.searchAnnouncements(
                    "Paris", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "desc", PageRequest.of(0, 10), null, null);

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("voyageur sans prénom ni nom → displayName null")
        void search_travelerNeitherFirstNorLastName_displayNameNull() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName(null);
            traveler.setLastName(null);
            AnnouncementEntity ann = buildAnnouncement(traveler);

            // Tri par prix : en SQL sur le pivot EUR, même chemin paginé que les autres tris.
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(ann)));
            stubBatchSearch(traveler, 0L);

            assertThatNoException().isThrownBy(() -> announcementService.searchAnnouncements(
                    null, "Dakar", LocalDate.now(), null, null, null, null, null, null, null, null, null, null, null, null, null, "price", "asc", PageRequest.of(0, 10), null, null));
        }

        @Test
        @DisplayName("voyageur avec avatarUrl → TravelerProfileDto.avatarUrl propagé")
        void search_travelerAvatarUrl_isMappedInProfile() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Amara");
            traveler.setAvatarUrl("https://cdn.example.com/avatar.jpg");
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 0L);

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.traveler()).isNotNull();
            assertThat(response.traveler().avatarUrl()).isEqualTo("https://cdn.example.com/avatar.jpg");
        }

        @Test
        @DisplayName("voyageur professionnel → statut, raison sociale, numéro et pays dans le profil de la liste")
        void search_professionalTraveler_exposesBusinessFields() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Amara");
            traveler.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
            traveler.setBusinessName("Acme Express");
            traveler.setBusinessRegistrationNumber("SIREN 123 456 789");
            traveler.setBusinessCountry("FR");
            AnnouncementEntity ann = buildAnnouncement(traveler);
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(ann)));
            stubBatchSearch(traveler, 0L);

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.traveler().travelerStatus()).isEqualTo("PROFESSIONAL");
            assertThat(response.traveler().businessName()).isEqualTo("Acme Express");
            assertThat(response.traveler().businessRegistrationNumber()).isEqualTo("SIREN 123 456 789");
            assertThat(response.traveler().businessCountry()).isEqualTo("FR");
        }

        @Test
        @DisplayName("voyageur sans avatarUrl → TravelerProfileDto.avatarUrl null")
        void search_travelerNoAvatarUrl_profileAvatarUrlNull() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Amara");
            // avatarUrl not set → null
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 0L);

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.traveler()).isNotNull();
            assertThat(response.traveler().avatarUrl()).isNull();
        }

        // ─── isFavorite flag ──────────────────────────────────────────────────────

        @Test
        @DisplayName("trajet en favori du caller → isFavorite=true")
        void search_favoritedTrip_isFavoriteTrue() {
            UserEntity viewer = buildTraveler();
            UUID viewerId = UUID.randomUUID();
            setId(viewer, viewerId);

            UserEntity tripOwner = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(tripOwner);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(userRepository.findByFirebaseUid("viewer-uid")).thenReturn(Optional.of(viewer));
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(tripOwner, 0L);
            when(favoriteRepository.findTargetIds(viewerId, FavoriteTargetType.TRIP))
                    .thenReturn(List.of(ANNOUNCEMENT_ID));

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), "viewer-uid", null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.isFavorite()).isTrue();
        }

        @Test
        @DisplayName("trajet non en favori du caller → isFavorite=false")
        void search_nonFavoritedTrip_isFavoriteFalse() {
            UserEntity viewer = buildTraveler();
            UUID viewerId = UUID.randomUUID();
            setId(viewer, viewerId);

            UserEntity tripOwner = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(tripOwner);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(userRepository.findByFirebaseUid("viewer-uid")).thenReturn(Optional.of(viewer));
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(tripOwner, 0L);
            when(favoriteRepository.findTargetIds(viewerId, FavoriteTargetType.TRIP))
                    .thenReturn(List.of()); // no favorites

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), "viewer-uid", null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.isFavorite()).isFalse();
        }

        @Test
        @DisplayName("caller anonyme (viewerFirebaseUid null) → isFavorite=false, pas d'appel FavoriteRepository")
        void search_anonymousCaller_isFavoriteFalse() {
            UserEntity tripOwner = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(tripOwner);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(tripOwner, 0L);
            // viewerFirebaseUid = null → anonymous caller

            Page<?> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            var response = (com.yadony.api.matching.dto.AnnouncementSearchResponse) result.getContent().get(0);
            assertThat(response.isFavorite()).isFalse();
            verify(favoriteRepository, never()).findTargetIds(any(), any());
        }

        // ─── N+1 batch verification ────────────────────────────────────────────────

        @Test
        @DisplayName("recherche N résultats → userRepository.findAllById appelé 1 fois (pas N), findById jamais")
        void search_nResults_onlyOneUserBatchQuery() {
            UserEntity traveler = buildTraveler();
            traveler.setFirstName("Amara");
            // Build two announcements with the same traveler
            AnnouncementEntity ann1 = buildAnnouncement(traveler);
            AnnouncementEntity ann2 = buildAnnouncement(traveler);
            UUID id2 = UUID.randomUUID();
            setId(ann2, id2);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann1, ann2));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of(traveler));
            when(bidRepository.countVisibleByAnnouncementIds(anyCollection()))
                    .thenReturn(List.of(new Object[]{ANNOUNCEMENT_ID, 0L}, new Object[]{id2, 1L}));

            announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            // Batch call made once for both rows
            verify(userRepository, times(1)).findAllById(anyCollection());
            // Per-row call never used
            verify(userRepository, never()).findById(any());
        }

        @Test
        @DisplayName("recherche N résultats → bidRepository.countVisibleByAnnouncementIds appelé 1 fois, countVisibleByAnnouncementId jamais")
        void search_nResults_onlyOneBidCountBatchQuery() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann1 = buildAnnouncement(traveler);
            AnnouncementEntity ann2 = buildAnnouncement(traveler);
            setId(ann2, UUID.randomUUID());
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann1, ann2));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of(traveler));
            when(bidRepository.countVisibleByAnnouncementIds(anyCollection())).thenReturn(List.of());

            announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, "date", "asc", PageRequest.of(0, 10), null, null);

            verify(bidRepository, times(1)).countVisibleByAnnouncementIds(anyCollection());
            verify(bidRepository, never()).countVisibleByAnnouncementId(any());
        }

        // ─── urgent filter ────────────────────────────────────────────────────────

        @Test
        @DisplayName("urgent=true → restreint departureDate à [today, today+seuil]")
        void searchAnnouncements_urgentTrue_restrictsToNextThresholdDays() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 0L);

            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            LocalDate expectedTo = today.plusDays(3); // config.urgency().thresholdDays() == 3 (voir initService())

            try (org.mockito.MockedStatic<AnnouncementSpecification> specMock =
                    mockStatic(AnnouncementSpecification.class, CALLS_REAL_METHODS)) {
                announcementService.searchAnnouncements(
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                        "date", "asc", PageRequest.of(0, 10), null, true);

                specMock.verify(() -> AnnouncementSpecification.departureDateFrom(today));
                specMock.verify(() -> AnnouncementSpecification.departureDateTo(expectedTo));
            }
        }

        @Test
        @DisplayName("urgent=true + filtres de date explicites → intersection des bornes")
        void searchAnnouncements_urgentTrue_withExplicitDateFilters_appliesIntersection() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(traveler);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 0L);

            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            LocalDate explicitFrom = today.plusDays(1); // plus strict que today → conservé tel quel
            LocalDate explicitTo = today.plusDays(30);  // plus large que today+3 → ramené à today+3
            LocalDate expectedTo = today.plusDays(3);

            try (org.mockito.MockedStatic<AnnouncementSpecification> specMock =
                    mockStatic(AnnouncementSpecification.class, CALLS_REAL_METHODS)) {
                announcementService.searchAnnouncements(
                        null, null, explicitFrom, explicitTo, null, null, null, null, null, null, null, null, null, null, null, null,
                        "date", "asc", PageRequest.of(0, 10), null, true);

                specMock.verify(() -> AnnouncementSpecification.departureDateFrom(explicitFrom));
                specMock.verify(() -> AnnouncementSpecification.departureDateTo(expectedTo));
            }
        }

        /**
         * Tâche 10 : le fil n'est plus cloisonné par devise. Un lecteur en EUR reçoit
         * désormais des annonces publiées en XOF, sans qu'aucun filtre de devise
         * n'intervienne (la méthode {@code hasCurrency} a d'ailleurs été supprimée,
         * faute d'appelant, en même temps que ce filtre).
         */
        @Test
        @DisplayName("voyageur connecté → nombre de personnes sur SES trajets, null sur ceux des autres")
        void searchAnnouncements_ownerSeesUniqueViewersOnOwnTripsOnly() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity mine = buildAnnouncement(traveler);
            UserEntity otherTraveler = buildTraveler();
            setId(otherTraveler, UUID.randomUUID());
            otherTraveler.setFirebaseUid("uid-other-traveler");
            AnnouncementEntity theirs = buildAnnouncement(otherTraveler);
            UUID theirsId = UUID.randomUUID();
            setId(theirs, theirsId);

            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(activeCurrencyResolver.resolveDisplay(USER_ID)).thenReturn("EUR");
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(mine, theirs)));
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of(traveler, otherTraveler));
            when(bidRepository.countVisibleByAnnouncementIds(anyCollection())).thenReturn(List.of());
            when(announcementViewService.ownerViewCounts(eq(USER_ID), anyCollection()))
                    .thenReturn(Map.of(ANNOUNCEMENT_ID, 12L));

            Page<AnnouncementSearchResponse> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    "date", "asc", PageRequest.of(0, 10), FIREBASE_UID, null);

            assertThat(result.getContent())
                    .extracting(AnnouncementSearchResponse::id, AnnouncementSearchResponse::uniqueViewerCount)
                    .containsExactlyInAnyOrder(tuple(ANNOUNCEMENT_ID, 12L), tuple(theirsId, null));
        }

        @Test
        @DisplayName("lecteur en EUR → voit aussi les annonces publiées en XOF (plus de filtre devise)")
        void searchAnnouncements_readerInEur_seesAnnouncementsInXof() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity xofAnnouncement = buildAnnouncement(traveler);
            xofAnnouncement.setCurrency("XOF");
            xofAnnouncement.setPricePerKg(BigDecimal.valueOf(3500));
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(xofAnnouncement));

            when(activeCurrencyResolver.resolveDisplay(null)).thenReturn("EUR");
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(page);
            stubBatchSearch(traveler, 0L);

            Page<AnnouncementSearchResponse> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    "date", "asc", PageRequest.of(0, 10), null, null);

            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).currency()).isEqualTo("XOF");
        }

        /**
         * Le tri par prix est délégué au SQL sur le pivot EUR ({@code pricePerKgEur}) :
         * multiplier par le taux du lecteur (facteur strictement positif) préserve
         * l'ordre, donc trier sur le pivot équivaut à trier sur le prix converti. Le
         * contrat vérifié ici : le Pageable transmis au repository porte bien
         * le pivot (sans pro-d'abord depuis le classement par score), le départage
         * GP Pro, puis l'id — jamais le brut
         * {@code pricePerKg} multidevise. Depuis les trajets au m³, ce tri est porté par la
         * spécification : ce test mocké ne garde donc que « Pageable non trié » ; l'ordre réel est
         * asserté contre la base par {@code AnnouncementBoatSearchIT#priceSort_pivotLeads_gpProBreaksTies_thenId_perM3Last_inBothDirections}.
         */
        @Test
        @DisplayName("tri par prix → tri porté par la spécification (pivot EUR), Pageable transmis non trié")
        void searchAnnouncements_sortByPrice_sortCarriedBySpecification() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(traveler);

            when(activeCurrencyResolver.resolveDisplay(null)).thenReturn("EUR");
            ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
            when(announcementRepository.findAll(
                    ArgumentMatchers.<Specification<AnnouncementEntity>>any(), pageableCaptor.capture()))
                    .thenReturn(new PageImpl<>(List.of(ann)));
            stubBatchSearch(traveler, 0L);

            announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    "price", "asc", PageRequest.of(0, 10), null, null);

            // Le tri par prix (pivot EUR, trajets au m³ en fin) est porté par la spécification :
            // le Pageable n'est pas trié, sinon son tri écraserait celui de la spécification.
            // L'ordre réel est vérifié contre la base (AnnouncementBoatSearchIT).
            assertThat(pageableCaptor.getValue().getSort().isUnsorted()).isTrue();
        }

        /**
         * La réponse porte, pour chaque annonce, le prix d'origine (dans la devise de
         * l'annonce) ET l'équivalent converti dans la devise du lecteur.
         */
        @Test
        @DisplayName("réponse → porte le prix d'origine et l'équivalent converti dans la devise du lecteur")
        void searchAnnouncements_response_carriesOriginalAndConvertedPrice() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity xofAnnouncement = buildAnnouncement(traveler);
            xofAnnouncement.setCurrency("XOF");
            xofAnnouncement.setPricePerKg(BigDecimal.valueOf(1000));
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(xofAnnouncement));

            when(activeCurrencyResolver.resolveDisplay(null)).thenReturn("EUR");
            when(exchangeRateService.convert(BigDecimal.valueOf(1000), "XOF", "EUR"))
                    .thenReturn(BigDecimal.valueOf(1.52));
            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class)))
                    .thenReturn(page);
            stubBatchSearch(traveler, 0L);

            Page<AnnouncementSearchResponse> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    "date", "asc", PageRequest.of(0, 10), null, null);

            AnnouncementSearchResponse response = result.getContent().get(0);
            assertThat(response.currency()).isEqualTo("XOF");
            assertThat(response.pricePerKg()).isEqualByComparingTo(BigDecimal.valueOf(1000));
            assertThat(response.convertedCurrency()).isEqualTo("EUR");
            assertThat(response.convertedPricePerKg()).isEqualByComparingTo(BigDecimal.valueOf(1.52));
        }

        // ─── computeUrgent boundary (DTO field, seuil de test = 3) ─────────────────

        private com.yadony.api.matching.dto.AnnouncementSearchResponse searchSingle(LocalDate departureDate) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity ann = buildAnnouncement(traveler);
            ann.setDepartureDate(departureDate);
            Page<AnnouncementEntity> page = new PageImpl<>(List.of(ann));

            when(announcementRepository.findAll(ArgumentMatchers.<Specification<AnnouncementEntity>>any(), any(Pageable.class))).thenReturn(page);
            stubBatchSearch(traveler, 0L);

            Page<com.yadony.api.matching.dto.AnnouncementSearchResponse> result = announcementService.searchAnnouncements(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    "date", "asc", PageRequest.of(0, 10), null, null);

            return result.getContent().get(0);
        }

        @Test
        @DisplayName("departureDate = today (UTC) → urgent=true")
        void computeUrgent_departureDateToday_urgentTrue() {
            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            assertThat(searchSingle(today).urgent()).isTrue();
        }

        @Test
        @DisplayName("departureDate = today+3 (borne exacte du seuil) → urgent=true")
        void computeUrgent_departureDateAtThresholdBoundary_urgentTrue() {
            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            assertThat(searchSingle(today.plusDays(3)).urgent()).isTrue();
        }

        @Test
        @DisplayName("departureDate = today+4 (juste après le seuil) → urgent=false")
        void computeUrgent_departureDateJustBeyondThreshold_urgentFalse() {
            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            assertThat(searchSingle(today.plusDays(4)).urgent()).isFalse();
        }

        @Test
        @DisplayName("departureDate = today-1 (passé) → urgent=false")
        void computeUrgent_departureDateInPast_urgentFalse() {
            LocalDate today = LocalDate.now(java.time.ZoneOffset.UTC);
            assertThat(searchSingle(today.minusDays(1)).urgent()).isFalse();
        }

        @Test
        @DisplayName("departureDate = null → urgent=false")
        void computeUrgent_departureDateNull_urgentFalse() {
            assertThat(searchSingle(null).urgent()).isFalse();
        }
    }

    // ─── capacityUnit + date validation ───────────────────────────────────────

    @Nested
    @DisplayName("createAnnouncement — validation capacityUnit & date")
    class CapacityUnitCreationTest {

        @Test
        @DisplayName("capacityUnit SUITCASE_32KG → persisté sur l'entité sauvegardée")
        void create_withCapacityUnit_suitcase32kg_succeeds() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar",
                    LocalDate.now().plusDays(10),
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(32), BigDecimal.valueOf(8),
                    TransportMode.PLANE,
                    null, null, null, null, CapacityUnit.SUITCASE_32KG, null,
                    null, null,
                    LocalDate.now().plusDays(10).atTime(9, 0),
                    null,
                    null,
                null);

            announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(captor.getValue().getCapacityUnit()).isEqualTo(CapacityUnit.SUITCASE_32KG);
        }

        @Test
        @DisplayName("capacityUnit null → défaut SUITCASE_23KG")
        void create_withNullCapacityUnit_defaultsToSuitcase23Kg() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(captor.getValue().getCapacityUnit()).isEqualTo(CapacityUnit.SUITCASE_23KG);
        }

        @Test
        @DisplayName("date de départ dans le passé → 422 invalid-departure-date")
        void create_withPastDepartureDate_throwsUnprocessableEntity() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar",
                    LocalDate.now().minusDays(1),
                    null, null,
                    new AddressDto("CDG", 49.009, 2.547),
                    new AddressDto("DSS", 14.693, -17.447),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    LocalDate.now().minusDays(1).atTime(18, 0),
                    null,
                    null,
                null);

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("invalid-departure-date");
                        assertThat(ex.getMessage()).contains("passé");
                    });
        }

        // ─── saveAsDraft (statut DRAFT) ─────────────────────────────────────

        @Test
        @DisplayName("saveAsDraft=true → statut DRAFT, KYC et limite mensuelle ignorés")
        void createAnnouncement_saveAsDraft_setsDraftStatusAndSkipsKycAndMonthlyLimit() {
            UserEntity user = proUser();
            user.setKycStatus(KycStatus.PENDING); // KYC non vérifié : ne doit PAS bloquer un draft
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, draftRequest());

            assertThat(resp.status()).isEqualTo("DRAFT");
            verify(announcementRepository, never())
                    .countByTravelerIdAndCreatedAtBetween(any(), any(), any());
        }

        @Test
        @DisplayName("saveAsDraft=true, non-PRO au quota (1) → 403 draft-limit-reached")
        void createAnnouncement_saveAsDraft_nonProAtLimit_throws403DraftLimitReached() {
            UserEntity user = standardUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(1L); // déjà 1 brouillon

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, draftRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "draft-limit-reached");
        }

        @Test
        @DisplayName("saveAsDraft=true, PRO sous le quota (10) → succès")
        void createAnnouncement_saveAsDraft_proUnderProLimit_succeeds() {
            UserEntity user = proUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(9L); // 9 < 10
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, draftRequest());
            assertThat(resp.status()).isEqualTo("DRAFT");
        }

        @Test
        @DisplayName("saveAsDraft=true, voyageur suspendu de publication → 403 publishing-suspended")
        void createAnnouncement_saveAsDraft_publishingSuspended_throws403() {
            UserEntity user = standardUser();
            user.setPublishingSuspended(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, draftRequest()))
                    .isInstanceOf(YadonyBusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", "publishing-suspended");
        }

        @Test
        @DisplayName("saveAsDraft=false, limite mensuelle non-PRO → le compte ignore les brouillons")
        void createAnnouncement_publishDirect_monthlyLimitIgnoresDrafts() {
            UserEntity user = standardUser();
            YadonyConfigProperties.Limits limits = new YadonyConfigProperties.Limits(
                    new YadonyConfigProperties.Limits.NonPro(2), null);
            YadonyConfigProperties configWithLimits = new YadonyConfigProperties(null, limits,
                    new YadonyConfigProperties.Urgency(3), null);
            AnnouncementSearchMapper mapperWithLimits = new AnnouncementSearchMapper(
                    userRepository, bidRepository, priceGridService, storageService,
                    com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3));
            AnnouncementService serviceWithLimits = new AnnouncementService(
                    announcementRepository, bidRepository, userRepository,
                    auditService, eventPublisher, configWithLimits,
                    com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                    priceGridService, flagService,
                    storageService, favoriteRepository, activeCurrencyResolver, exchangeRateService, mapperWithLimits, packageRequestRepository,
                    negotiationThreadRepository, notificationDispatcher, blockVisibility, announcementViewService, travelerPayoutNetworksPort,
                new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0),
                new com.yadony.api.matching.ranking.TripScoreCalculator(
                        new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0)),
                org.mockito.Mockito.mock(TravelerParcelsNetPort.class),
                transportModeGuard,
                org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class), tripStorePort);

            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            // le nouveau count (hors DRAFT) renvoie 1 => sous la limite (2) => création OK
            when(announcementRepository.countByTravelerIdAndCreatedAtBetweenAndStatusNot(
                    eq(user.getId()), any(), any(), eq(AnnouncementStatus.DRAFT))).thenReturn(1L);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = serviceWithLimits.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(resp.status()).isEqualTo("ACTIVE");
        }

        @Test
        @DisplayName("saveAsDraft=true → aucun event de publication/matching émis (brouillon invisible)")
        void createAnnouncement_saveAsDraft_doesNotPublishMatchingEvents() {
            UserEntity user = proUser();
            user.setKycStatus(KycStatus.PENDING);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, draftRequest());

            verify(eventPublisher, never()).publishEvent(any(com.yadony.api.matching.events.AnnouncementCreatedEvent.class));
            verify(eventPublisher, never()).publishEvent(any(AnnouncementPublishedEvent.class));
        }

        @Test
        @DisplayName("saveAsDraft=false → events de publication/matching émis")
        void createAnnouncement_publishDirect_publishesMatchingEvents() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.AnnouncementCreatedEvent.class));
            verify(eventPublisher).publishEvent(any(AnnouncementPublishedEvent.class));
        }
    }

    // ─── Clé Idempotency-Key (création de trajet idempotente) ─────────────────

    @Nested
    @DisplayName("Idempotency-Key : clé gardée à la création, trajet relu au rejeu")
    class IdempotencyKeyTests {

        private static final String KEY = "6c1f0a52-1d7e-4b8e-a2f4-0b9c3e5d7f21";

        private void stubCreation(UserEntity traveler) {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            lenient().when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            lenient().when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
        }

        @Test
        @DisplayName("avec clé : la clé est gardée sur le trajet, insertion immédiate (saveAndFlush), audit et événements une fois")
        void createIdempotent_keepsTheKey_andFlushesBeforeAuditAndEvents() {
            stubCreation(buildTraveler());
            when(announcementRepository.saveAndFlush(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });

            AnnouncementResponse result = announcementService.createIdempotentAnnouncement(FIREBASE_UID, buildRequest(), KEY);

            assertThat(result.id()).isEqualTo(ANNOUNCEMENT_ID);
            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            InOrder order = inOrder(announcementRepository, auditService, eventPublisher);
            order.verify(announcementRepository).saveAndFlush(saved.capture());
            order.verify(auditService).log(eq("USER"), any(), eq("ANNOUNCEMENT_CREATED"), any(), any());
            order.verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.AnnouncementCreatedEvent.class));
            verify(announcementRepository, never()).save(any());
            assertThat(saved.getValue().getIdempotencyKey()).isEqualTo(KEY);
            assertThat(saved.getValue().getTripGroupId()).isNull();
        }

        @Test
        @DisplayName("sans clé : aucune clé sur le trajet, enregistrement historique (save, pas de flush)")
        void createWithoutKey_isUnchanged() {
            stubCreation(buildTraveler());
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });

            announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).save(saved.capture());
            verify(announcementRepository, never()).saveAndFlush(any());
            assertThat(saved.getValue().getIdempotencyKey()).isNull();
        }

        @Test
        @DisplayName("étape d'un voyage avec clé : la clé est portée par l'étape avec son voyage et son rang")
        void tripLegWithKey_carriesTheKey() {
            stubCreation(buildTraveler());
            when(announcementRepository.saveAndFlush(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            UUID group = UUID.randomUUID();

            announcementService.createTripLeg(FIREBASE_UID, buildRequest(), group, 1, KEY);

            ArgumentCaptor<AnnouncementEntity> saved = ArgumentCaptor.forClass(AnnouncementEntity.class);
            verify(announcementRepository).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getIdempotencyKey()).isEqualTo(KEY);
            assertThat(saved.getValue().getTripGroupId()).isEqualTo(group);
            assertThat(saved.getValue().getTripLegIndex()).isEqualTo(1);
        }

        @Test
        @DisplayName("rejeu : trajet direct relu sous la clé du voyageur, sans écriture, audit ni événement")
        void findIdempotent_rereadsWithoutSideEffects() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity existing = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByTravelerIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.of(existing));
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            Optional<AnnouncementResponse> replay = announcementService.findIdempotentAnnouncement(FIREBASE_UID, KEY);

            assertThat(replay).get().extracting(AnnouncementResponse::id).isEqualTo(ANNOUNCEMENT_ID);
            verify(announcementRepository, never()).save(any());
            verify(announcementRepository, never()).saveAndFlush(any());
            verifyNoInteractions(auditService, eventPublisher);
        }

        @Test
        @DisplayName("rejeu : clé inconnue ou voyageur inconnu → rien")
        void findIdempotent_unknownKeyOrUser_isEmpty() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByTravelerIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.empty());
            when(userRepository.findByFirebaseUid("uid-unknown")).thenReturn(Optional.empty());

            assertThat(announcementService.findIdempotentAnnouncement(FIREBASE_UID, KEY)).isEmpty();
            assertThat(announcementService.findIdempotentAnnouncement("uid-unknown", KEY)).isEmpty();
        }

        @Test
        @DisplayName("rejeu sur POST /announcements d'une clé de voyage à étapes → 409 idempotency-key-reused")
        void findIdempotent_keyOfAMultiLegTrip_conflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity leg = buildAnnouncement(traveler);
            leg.setTripGroupId(UUID.randomUUID());
            leg.setTripLegIndex(1);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByTravelerIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.of(leg));

            assertThatThrownBy(() -> announcementService.findIdempotentAnnouncement(FIREBASE_UID, KEY))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("idempotency-key-reused");
                    });
        }
    }

    // ─── HandoverDeadline validation ───────────────────────────────────────────

    @Nested
    @DisplayName("HandoverDeadline — validation createAnnouncement()")
    class HandoverDeadlineTests {

        private AnnouncementRequest buildRequestWithDeadline(LocalDate departure,
                                                             LocalDateTime deadline) {
            return new AnnouncementRequest(
                    "Paris", "Dakar",
                    departure,
                    LocalTime.of(20, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    deadline,
                    null,
                    null,
                null);
        }

        @Test
        @DisplayName("date limite de dépôt nulle → 422 handover-deadline-required")
        void createAnnouncement_handoverDeadlineNull_throws422() {
            LocalDate departure = LocalDate.now().plusDays(10);
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            AnnouncementRequest req = buildRequestWithDeadline(departure, null);

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("handover-deadline-required");
                    });
        }

        @Test
        @DisplayName("date limite avant le départ → acceptée (plus de borne basse)")
        void createAnnouncement_handoverDeadlineWellBeforeDeparture_ok() {
            LocalDate departure = LocalDate.now().plusDays(10);
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            // Une date limite très en amont du départ était impossible avec
            // l'ancienne fenêtre (début imposé) : elle est désormais valide.
            AnnouncementRequest req = buildRequestWithDeadline(departure, departure.atTime(6, 0));

            assertThatCode(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("date limite après le départ → 422 handover-after-departure")
        void createAnnouncement_handoverDeadlineAfterDeparture_throws422() {
            LocalDate departure = LocalDate.now().plusDays(10);
            LocalDateTime deadline = departure.plusDays(1).atTime(8, 0); // after departure
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));

            // departureTime=null → bound = departure.atTime(LocalTime.MAX)
            AnnouncementRequest req = new AnnouncementRequest(
                    "Paris", "Dakar",
                    departure,
                    null, null,
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    deadline,
                    null,
                    null,
                null);

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, req))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("handover-after-departure");
                    });
        }

        @Test
        @DisplayName("date limite valide → persistée sur l'entité")
        void createAnnouncement_validHandoverDeadline_persistsIt() {
            LocalDate departure = LocalDate.now().plusDays(10);
            LocalDateTime deadline = departure.atTime(18, 0);

            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementRequest req = buildRequestWithDeadline(departure, deadline);
            announcementService.createAnnouncement(FIREBASE_UID, req);

            assertThat(captor.getValue().getHandoverDeadline()).isEqualTo(deadline);
        }
    }

    // ─── publishAnnouncement (DRAFT → ACTIVE) ──────────────────────────────────

    @Nested
    @DisplayName("publishAnnouncement()")
    class PublishTests {

        @Test
        @DisplayName("brouillon du propriétaire → ACTIVE + audit ANNOUNCEMENT_PUBLISHED + events de matching émis")
        void publishAnnouncement_draft_becomesActive_andAuditsPublication() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(auditService).log(eq("USER"), eq(user.getId()),
                    eq("ANNOUNCEMENT_PUBLISHED"), eq(draft.getId()), anyMap());
            // Un brouillon devient réel à la publication : c'est ici, et seulement ici,
            // que les events de matching/notifications doivent partir.
            verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.AnnouncementCreatedEvent.class));
            verify(eventPublisher).publishEvent(any(AnnouncementPublishedEvent.class));
        }

        @Test
        @DisplayName("même trajet dépublié puis republié → personne n'est prévenu une seconde fois")
        void publishAnnouncement_sameTripRepublished_announcesOnce() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);
            draft.setStatus(AnnouncementStatus.DRAFT);
            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(eventPublisher, times(1)).publishEvent(any(com.yadony.api.matching.events.AnnouncementCreatedEvent.class));
            verify(eventPublisher, times(1)).publishEvent(any(AnnouncementPublishedEvent.class));
            // Le compteur « trajets actifs » du voyageur est quand même remis à jour.
            verify(eventPublisher, times(1)).publishEvent(
                    new com.yadony.api.matching.events.TripActivityChangedEvent(draft.getId(), user.getId()));
        }

        @Test
        @DisplayName("trajet republié à une autre date → c'est une nouvelle offre, elle est annoncée")
        void publishAnnouncement_republishedOnAnotherDate_announcesAgain() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);
            draft.setStatus(AnnouncementStatus.DRAFT);
            draft.setDepartureDate(draft.getDepartureDate().plusDays(10));
            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            verify(eventPublisher, times(2)).publishEvent(any(AnnouncementPublishedEvent.class));
        }

        @Test
        @DisplayName("brouillon bateau dont le badge a été retiré → 403 boat-carrier-not-verified à la publication")
        void publishAnnouncement_boatDraft_badgeRemoved_throws403() {
            UserEntity user = verifiedProUser();
            user.setProAccount(false);
            user.setGpPro(false);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setTransportMode(TransportMode.BOAT);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("boat-carrier-not-verified");
                    });

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("brouillon bateau, interrupteur éteint → 422 transport-mode-disabled, avant le contrôle du profil")
        void publishAnnouncement_boatDraft_switchOff_throws422BeforeTheProfileGuard() {
            UserEntity user = verifiedProUser();
            // Profil non vérifié : si le profil passait avant l'interrupteur, ce serait un 403.
            user.setProAccount(false);
            user.setGpPro(false);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setTransportMode(TransportMode.BOAT);
            org.mockito.Mockito.lenient().when(transportSettings.transportBoatEnabled()).thenReturn(false);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("transport-mode-disabled");
                    });

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("brouillon bateau d'un GP Pro → publié")
        void publishAnnouncement_boatDraft_gpPro_publishes() {
            UserEntity user = verifiedProUser();
            user.setProAccount(false);
            user.setGpPro(true);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setTransportMode(TransportMode.BOAT);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        }

        @Test
        @DisplayName("GP Pro retiré pendant le brouillon → travelerIsGpPro rafraîchi à false à la publication")
        void publishAnnouncement_refreshesGpProFlagDown() {
            UserEntity user = verifiedProUser();
            user.setGpPro(false);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setTravelerIsGpPro(true);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.isTravelerIsGpPro()).isFalse();
        }

        @Test
        @DisplayName("GP Pro attribué pendant le brouillon → travelerIsGpPro rafraîchi à true à la publication")
        void publishAnnouncement_refreshesGpProFlagUp() {
            UserEntity user = verifiedProUser();
            user.setGpPro(true);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setTravelerIsGpPro(false);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.isTravelerIsGpPro()).isTrue();
        }

        @Test
        @DisplayName("annonce déjà active → 422 not-a-draft")
        void publishAnnouncement_notADraft_throws422() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity active = buildAnnouncement(user); // status=ACTIVE par défaut
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(active.getId())).thenReturn(Optional.of(active));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("not-a-draft");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("pas propriétaire → même pattern que updateAnnouncement (403 FORBIDDEN / forbidden)")
        void publishAnnouncement_notOwner_throws() {
            UserEntity otherUser = new UserEntity();
            otherUser.setFirebaseUid(FIREBASE_UID);
            setId(otherUser, UUID.randomUUID());

            AnnouncementEntity draft = new AnnouncementEntity();
            draft.setTravelerId(UUID.randomUUID()); // différent du user courant
            draft.setStatus(AnnouncementStatus.DRAFT);
            setId(draft, ANNOUNCEMENT_ID);

            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(otherUser));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("forbidden");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("KYC non vérifié (enforceKyc=true) → 403 kyc-not-verified")
        void publishAnnouncement_kycNotVerified_throws403KycNotVerified() throws Exception {
            UserEntity user = proUser();
            user.setKycStatus(KycStatus.PENDING);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            Field enforceKycField = AnnouncementService.class.getDeclaredField("enforceKyc");
            enforceKycField.setAccessible(true);
            enforceKycField.set(announcementService, true);

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("kyc-not-verified");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("Task 2 — brouillon déclarant STRIPE, compte Stripe non configuré → 403 à la publication")
        void publishAnnouncement_draftDeclaringStripe_withoutStripeAccount_throws403() throws Exception {
            UserEntity user = verifiedProUser();
            user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            // Un brouillon peut déclarer STRIPE sans compte — le check tombe à la publication.
            draft.setAcceptedPaymentMethods(java.util.EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            Field enforceField = AnnouncementService.class.getDeclaredField("enforceStripeOnboarding");
            enforceField.setAccessible(true);
            enforceField.set(announcementService, true);

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("stripe-onboarding-incomplete");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("voyageur suspendu de publication → 403 publishing-suspended")
        void publishAnnouncement_publishingSuspended_throws403() {
            UserEntity user = verifiedProUser();
            user.setPublishingSuspended(true);
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("publishing-suspended");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("non-PRO, limite mensuelle atteinte → 403 pro-limit-reached")
        void publishAnnouncement_nonProMonthlyLimitReached_throws403ProLimitReached() {
            UserEntity user = standardUser();
            YadonyConfigProperties.Limits limits = new YadonyConfigProperties.Limits(
                    new YadonyConfigProperties.Limits.NonPro(2), null);
            YadonyConfigProperties configWithLimits = new YadonyConfigProperties(null, limits,
                    new YadonyConfigProperties.Urgency(3), null);
            AnnouncementSearchMapper mapperWithLimits = new AnnouncementSearchMapper(
                    userRepository, bidRepository, priceGridService, storageService,
                    com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3));
            AnnouncementService serviceWithLimits = new AnnouncementService(
                    announcementRepository, bidRepository, userRepository,
                    auditService, eventPublisher, configWithLimits,
                    com.yadony.api.config.PlatformSettingsTestFactory.withUrgencyThresholdDays(3),
                    priceGridService, flagService,
                    storageService, favoriteRepository, activeCurrencyResolver, exchangeRateService, mapperWithLimits, packageRequestRepository,
                    negotiationThreadRepository, notificationDispatcher, blockVisibility, announcementViewService, travelerPayoutNetworksPort,
                new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0),
                new com.yadony.api.matching.ranking.TripScoreCalculator(
                        new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0)),
                org.mockito.Mockito.mock(TravelerParcelsNetPort.class),
                transportModeGuard,
                org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class), tripStorePort);

            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.countByTravelerIdAndCreatedAtBetweenAndStatusNot(
                    eq(user.getId()), any(), any(), eq(AnnouncementStatus.DRAFT))).thenReturn(2L);

            assertThatThrownBy(() -> serviceWithLimits.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("pro-limit-reached");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("date de départ passée → 422 departure-date-passed, statut reste DRAFT")
        void publishAnnouncement_departureDatePassed_throws422() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setDepartureDate(LocalDate.now().minusDays(1));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("departure-date-passed");
                    });
            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            verify(announcementRepository, never()).save(any());
        }
    }

    // ─── unpublishAnnouncement (ACTIVE → DRAFT) ───────────────────────────────

    @Nested
    @DisplayName("unpublishAnnouncement()")
    class UnpublishAnnouncementTests {

        @Test
        @DisplayName("ACTIVE sans demande → DRAFT + audit UNPUBLISHED")
        void unpublish_activeWithoutBids_becomesDraft() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.findById(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(active.getId()), anyList())).thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            AnnouncementDetailResponse result = announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID);

            assertThat(active.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            assertThat(result.status()).isEqualTo("DRAFT");
            verify(announcementRepository).findByIdForUpdate(active.getId());
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(active.getId()),
                    eq("UNPUBLISHED"), eq(user.getId()), anyMap());
            // FLUTTER-FC : le trajet quitte « Trajets actifs » → cache trips-summary vidé.
            verify(eventPublisher).publishEvent(new com.yadony.api.matching.events.TripActivityChangedEvent(
                    active.getId(), active.getTravelerId()));
        }

        @Test
        @DisplayName("au moins une demande reçue → 409 announcement/has-bids")
        void unpublish_withBids_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(1L);

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement/has-bids");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet référencé par une négociation active sans bid → 409 announcement/has-negotiations")
        void unpublish_withActiveNegotiationThreadButNoBid_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(negotiationThreadRepository.existsActiveByTravelerAnnouncementId(active.getId())).thenReturn(true);

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement/has-negotiations");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet référencé par une négociation REJECTED (morte) → dépublication autorisée")
        void unpublish_withOnlyRejectedNegotiationThread_succeeds() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.findById(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(active.getId()), anyList())).thenReturn(0L);
            when(negotiationThreadRepository.existsActiveByTravelerAnnouncementId(active.getId())).thenReturn(false);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            AnnouncementDetailResponse result = announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID);

            assertThat(result.status()).isEqualTo("DRAFT");
            verify(announcementRepository).save(active);
        }

        @Test
        @DisplayName("statut non ACTIVE → 409 announcement/not-unpublishable")
        void unpublish_notActive_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity completed = buildAnnouncement(user);
            completed.setStatus(AnnouncementStatus.COMPLETED);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(completed.getId())).thenReturn(Optional.of(completed));

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(completed.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement/not-unpublishable");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("non-propriétaire → 403")
        void unpublish_notOwner_throws403() {
            UserEntity otherUser = standardUser();
            setId(otherUser, UUID.randomUUID());
            AnnouncementEntity active = buildAnnouncement(standardUser());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(otherUser));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("quota de brouillons atteint → 403 draft-limit-reached")
        void unpublish_overDraftQuota_throws403() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(1L);

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("draft-limit-reached");
                    });
            verify(announcementRepository, never()).save(any());
        }
    }

    // ─── dépublier : colis engagés (trou ACCEPTED fermé) ──────────────────────

    @Nested
    @DisplayName("unpublishAnnouncement() — colis engagés")
    class UnpublishEngagedParcelsTests {

        @Test
        @DisplayName("un colis engagé (ACCEPTED, AWAITING_PAYMENT, HANDED_OVER, IN_TRANSIT, ARRIVED) → 409 announcement/has-bids")
        void unpublish_withEngagedParcel_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(active.getId()), argThat(statuses ->
                    statuses.containsAll(List.of(BidStatus.AWAITING_PAYMENT, BidStatus.ACCEPTED,
                            BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED))))).thenReturn(true);

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement/has-bids");
                    });
            assertThat(active.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(announcementRepository, never()).save(any());
        }
    }

    // ─── dépublier : colis hors Yadony vivants ────────────────────────────────

    @Nested
    @DisplayName("unpublishAnnouncement() — colis hors Yadony")
    class UnpublishExternalParcelsTests {

        private final com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);

        @Test
        @DisplayName("un colis hors Yadony vivant → 409 announcement/has-external-parcels, trajet inchangé")
        void unpublish_withLiveExternalParcel_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(external.blocksTripRemoval(active.getId())).thenReturn(true);
            announcementService.setExternalParcelCounts(external);

            assertThatThrownBy(() -> announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement/has-external-parcels");
                    });
            assertThat(active.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("colis hors Yadony tous clos (livrés, rendus, annulés) → le trajet repasse en brouillon")
        void unpublish_withClosedExternalParcels_becomesDraft() {
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.findById(active.getId())).thenReturn(Optional.of(active));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(external.blocksTripRemoval(active.getId())).thenReturn(false);
            announcementService.setExternalParcelCounts(external);

            announcementService.unpublishAnnouncement(active.getId(), FIREBASE_UID);

            assertThat(active.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
        }
    }

    // ─── increaseCapacity ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("increaseCapacity()")
    class IncreaseCapacityTests {

        private AnnouncementEntity stubOwned(UserEntity user, AnnouncementStatus status) {
            AnnouncementEntity a = buildAnnouncement(user);
            a.setStatus(status);
            a.setCapacityUnit(CapacityUnit.KG_EXACT);
            a.setTransportMode(TransportMode.PLANE);
            a.setTotalKg(new BigDecimal("10"));
            a.setAvailableKg(new BigDecimal("0"));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(a.getId())).thenReturn(Optional.of(a));
            lenient().when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
            lenient().when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return a;
        }

        private YadonyBusinessException failure(UUID id, String total) {
            return org.junit.jupiter.api.Assertions.assertThrows(YadonyBusinessException.class,
                    () -> announcementService.increaseCapacity(id, FIREBASE_UID, new BigDecimal(total)));
        }

        @Test
        @DisplayName("trajet FULL (10 kg pris) passé à 15 kg → 5 kg restants, total 15, rouvert ACTIVE, audité")
        void increase_reopensFullTrip() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.FULL);

            announcementService.increaseCapacity(a.getId(), FIREBASE_UID, new BigDecimal("15"));

            assertThat(a.getTotalKg()).isEqualByComparingTo("15");
            assertThat(a.getAvailableKg()).isEqualByComparingTo("5");
            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(a.getId()), eq("ANNOUNCEMENT_CAPACITY_INCREASED"),
                    eq(user.getId()), anyMap());
        }

        @Test
        @DisplayName("trajet ACTIVE avec des kilos restants : les kilos restants montent du même écart")
        void increase_addsToRemainingKg() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.ACTIVE);
            a.setAvailableKg(new BigDecimal("4"));

            announcementService.increaseCapacity(a.getId(), FIREBASE_UID, new BigDecimal("12"));

            assertThat(a.getAvailableKg()).isEqualByComparingTo("6");
            assertThat(a.getTotalKg()).isEqualByComparingTo("12");
            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        }

        @Test
        @DisplayName("nouveau total ≤ total actuel → 422 capacity-not-increased, rien d'écrit")
        void increase_notAnIncrease_throws422() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.FULL);

            YadonyBusinessException ex = failure(a.getId(), "10");

            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(ex.getErrorCode()).isEqualTo("capacity-not-increased");
            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.FULL);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("au-delà du plafond du mode → 422 trip-capacity-too-high")
        void increase_aboveModeCeiling_throws422() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.FULL);

            YadonyBusinessException ex = failure(a.getId(), "5000");

            assertThat(ex.getErrorCode()).isEqualTo("trip-capacity-too-high");
        }

        @Test
        @DisplayName("kilo libre, trajet hors marché ou autre voyageur → refusé")
        void increase_notAllowed() {
            UserEntity user = standardUser();
            AnnouncementEntity free = stubOwned(user, AnnouncementStatus.ACTIVE);
            free.setCapacityUnit(CapacityUnit.KG_FREE);
            assertThat(failure(free.getId(), "20").getErrorCode()).isEqualTo("capacity-not-increasable");

            free.setCapacityUnit(CapacityUnit.KG_EXACT);
            free.setStatus(AnnouncementStatus.IN_PROGRESS);
            YadonyBusinessException ex = failure(free.getId(), "20");
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(ex.getErrorCode()).isEqualTo("capacity-not-increasable");

            free.setStatus(AnnouncementStatus.FULL);
            free.setTravelerId(UUID.randomUUID());
            YadonyBusinessException other = failure(free.getId(), "20");
            assertThat(other.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    // ─── hideAnnouncement / showAnnouncement ───────────────────────────────────

    @Nested
    @DisplayName("hideAnnouncement() / showAnnouncement()")
    class HideShowAnnouncementTests {

        private AnnouncementEntity stubOwned(UserEntity user, AnnouncementStatus status) {
            AnnouncementEntity a = buildAnnouncement(user);
            a.setStatus(status);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(a.getId())).thenReturn(Optional.of(a));
            return a;
        }

        private void stubDetail(UserEntity user, AnnouncementEntity a) {
            lenient().when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
            lenient().when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        }

        @Test
        @DisplayName("ACTIVE → caché, statut inchangé, audit ANNOUNCEMENT_HIDDEN, cache de résumé vidé, hidden=true")
        void hide_active_keepsStatus() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.ACTIVE);
            stubDetail(user, a);

            AnnouncementDetailResponse result = announcementService.hideAnnouncement(a.getId(), FIREBASE_UID);

            assertThat(a.isHidden()).isTrue();
            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            assertThat(result.hidden()).isTrue();
            assertThat(result.status()).isEqualTo("ACTIVE");
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(a.getId()), eq("ANNOUNCEMENT_HIDDEN"),
                    eq(user.getId()), anyMap());
            verify(eventPublisher).publishEvent(new com.yadony.api.matching.events.TripActivityChangedEvent(
                    a.getId(), a.getTravelerId()));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("FULL → caché, reste FULL")
        void hide_full_keepsStatus() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.FULL);
            stubDetail(user, a);

            AnnouncementDetailResponse result = announcementService.hideAnnouncement(a.getId(), FIREBASE_UID);

            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.FULL);
            assertThat(result.hidden()).isTrue();
        }

        @Test
        @DisplayName("déjà caché → 200 idempotent : ni sauvegarde, ni audit, ni événement")
        void hide_alreadyHidden_isIdempotent() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.ACTIVE);
            a.setHidden(true);
            stubDetail(user, a);

            AnnouncementDetailResponse result = announcementService.hideAnnouncement(a.getId(), FIREBASE_UID);

            assertThat(result.hidden()).isTrue();
            verify(announcementRepository, never()).save(any());
            verify(auditService, never()).log(eq("ANNOUNCEMENT"), any(), eq("ANNOUNCEMENT_HIDDEN"), any(), anyMap());
            verify(eventPublisher, never()).publishEvent(any(com.yadony.api.matching.events.TripActivityChangedEvent.class));
        }

        @Test
        @DisplayName("statut hors ACTIVE/FULL → 409 announcement/not-hideable (hide ET show)")
        void hideAndShow_wrongStatus_throws409() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.DRAFT);

            for (var call : List.<java.util.function.Supplier<AnnouncementDetailResponse>>of(
                    () -> announcementService.hideAnnouncement(a.getId(), FIREBASE_UID),
                    () -> announcementService.showAnnouncement(a.getId(), FIREBASE_UID))) {
                assertThatThrownBy(call::get)
                        .isInstanceOf(YadonyBusinessException.class)
                        .satisfies(e -> {
                            YadonyBusinessException ex = (YadonyBusinessException) e;
                            assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                            assertThat(ex.getErrorCode()).isEqualTo("announcement/not-hideable");
                        });
            }
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("non-propriétaire → 403 (hide ET show), rien n'est modifié")
        void hideAndShow_notOwner_throws403() {
            UserEntity other = standardUser();
            setId(other, UUID.randomUUID());
            AnnouncementEntity a = buildAnnouncement(standardUser());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(other));
            when(announcementRepository.findByIdForUpdate(a.getId())).thenReturn(Optional.of(a));

            assertThatThrownBy(() -> announcementService.hideAnnouncement(a.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
            assertThatThrownBy(() -> announcementService.showAnnouncement(a.getId(), FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
            assertThat(a.isHidden()).isFalse();
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet inexistant → 404")
        void hide_unknown_throws404() {
            UserEntity user = standardUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            UUID unknown = UUID.randomUUID();
            when(announcementRepository.findByIdForUpdate(unknown)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> announcementService.hideAnnouncement(unknown, FIREBASE_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("show : caché → réaffiché, statut inchangé, audit ANNOUNCEMENT_SHOWN")
        void show_hidden_restores() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.FULL);
            a.setHidden(true);
            stubDetail(user, a);

            AnnouncementDetailResponse result = announcementService.showAnnouncement(a.getId(), FIREBASE_UID);

            assertThat(a.isHidden()).isFalse();
            assertThat(a.getStatus()).isEqualTo(AnnouncementStatus.FULL);
            assertThat(result.hidden()).isFalse();
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(a.getId()), eq("ANNOUNCEMENT_SHOWN"),
                    eq(user.getId()), anyMap());
            verify(eventPublisher).publishEvent(new com.yadony.api.matching.events.TripActivityChangedEvent(
                    a.getId(), a.getTravelerId()));
        }

        @Test
        @DisplayName("show : pas caché → 200 idempotent, aucune écriture")
        void show_notHidden_isIdempotent() {
            UserEntity user = standardUser();
            AnnouncementEntity a = stubOwned(user, AnnouncementStatus.ACTIVE);
            stubDetail(user, a);

            AnnouncementDetailResponse result = announcementService.showAnnouncement(a.getId(), FIREBASE_UID);

            assertThat(result.hidden()).isFalse();
            verify(announcementRepository, never()).save(any());
            verify(auditService, never()).log(eq("ANNOUNCEMENT"), any(), eq("ANNOUNCEMENT_SHOWN"), any(), anyMap());
        }
    }

    // ─── Audit anti-fuite DRAFT (Task 5) ───────────────────────────────────────

    // ─── Feature flag PRO ferme : les quotas des comptes standard sont leves ────────

    @Nested
    @DisplayName("offre PRO fermee (pro_enabled=false) — quotas standard leves")
    class ProDisabledQuotaTests {

        /**
         * Le meme service que les autres tests, mais l'offre PRO fermee et une limite
         * mensuelle configuree a 2 : c'est exactement le montage du test « limite
         * mensuelle atteinte → 403 », pour prouver que SEUL le flag change l'issue.
         */
        private AnnouncementService serviceWithProClosed() {
            YadonyConfigProperties.Limits limits = new YadonyConfigProperties.Limits(
                    new YadonyConfigProperties.Limits.NonPro(2), null);
            YadonyConfigProperties configWithLimits = new YadonyConfigProperties(null, limits,
                    new YadonyConfigProperties.Urgency(3), null);
            AnnouncementSearchMapper mapper = new AnnouncementSearchMapper(
                    userRepository, bidRepository, priceGridService, storageService,
                    com.yadony.api.config.PlatformSettingsTestFactory.withProEnabled(false));
            return new AnnouncementService(
                    announcementRepository, bidRepository, userRepository,
                    auditService, eventPublisher, configWithLimits,
                    com.yadony.api.config.PlatformSettingsTestFactory.withProEnabled(false),
                    priceGridService, flagService,
                    storageService, favoriteRepository, activeCurrencyResolver, exchangeRateService, mapper,
                    packageRequestRepository, negotiationThreadRepository, notificationDispatcher, blockVisibility, announcementViewService, travelerPayoutNetworksPort,
                new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0),
                new com.yadony.api.matching.ranking.TripScoreCalculator(
                        new com.yadony.api.matching.ranking.TripRankingProperties(null, 0, 0, 0, 0)),
                org.mockito.Mockito.mock(TravelerParcelsNetPort.class),
                transportModeGuard,
                org.mockito.Mockito.mock(com.yadony.api.likes.TripLikeService.class), tripStorePort);
        }

        @Test
        @DisplayName("publication : la limite mensuelle n'est meme pas consultee pour un compte standard")
        void publishAnnouncement_nonPro_proDisabled_ignoresMonthlyLimit() {
            AnnouncementService proClosed = serviceWithProClosed();
            UserEntity user = standardUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            proClosed.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            // Pas seulement « pas de 403 » : le comptage mensuel ne part pas du tout.
            verify(announcementRepository, never())
                    .countByTravelerIdAndCreatedAtBetweenAndStatusNot(any(), any(), any(), any());
        }

        @Test
        @DisplayName("brouillon : le compte standard beneficie du quota PRO (10) au lieu de 1")
        void createAnnouncement_saveAsDraft_nonPro_proDisabled_usesProQuota() {
            AnnouncementService proClosed = serviceWithProClosed();
            UserEntity user = standardUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(1L); // au quota standard, sous le quota PRO
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = proClosed.createAnnouncement(FIREBASE_UID, draftRequest());

            assertThat(resp.status()).isEqualTo("DRAFT");
        }

        @Test
        @DisplayName("depublication : le compte standard beneficie du quota PRO de brouillons")
        void unpublish_nonPro_proDisabled_usesProQuota() {
            AnnouncementService proClosed = serviceWithProClosed();
            UserEntity user = standardUser();
            AnnouncementEntity active = buildAnnouncement(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findByIdForUpdate(active.getId())).thenReturn(Optional.of(active));
            // Relecture finale par getAnnouncementDetail, une fois le statut change.
            when(announcementRepository.findById(active.getId())).thenReturn(Optional.of(active));
            when(bidRepository.countVisibleByAnnouncementId(active.getId())).thenReturn(0L);
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(1L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            proClosed.unpublishAnnouncement(active.getId(), FIREBASE_UID);

            assertThat(active.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
        }
    }

    @Nested
    @DisplayName("getTravelerAnnouncements() — verrou anti-fuite DRAFT")
    class GetTravelerAnnouncementsTests {

        @Test
        @DisplayName("ne requête jamais le statut DRAFT — seulement ACTIVE et FULL")
        void getTravelerAnnouncements_neverQueriesDraftStatus() {
            UUID travelerId = UUID.randomUUID();
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of()));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            announcementService.getTravelerAnnouncements(null, travelerId);

            verify(announcementRepository, never())
                    .findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.DRAFT), any());
            verify(announcementRepository, never()).findByTravelerId(eq(travelerId), any());
        }

        @Test
        @DisplayName("un DRAFT en base ne peut pas apparaître dans le résultat (même en cas de mix ACTIVE/FULL)")
        void getTravelerAnnouncements_resultNeverContainsDraft() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity active = buildAnnouncement(traveler);
            active.setStatus(AnnouncementStatus.ACTIVE);

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(active)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result).hasSize(1);
            assertThat(result).allSatisfy(r -> assertThat(r.status()).isNotEqualTo("DRAFT"));
            assertThat(result.get(0).status()).isEqualTo("ACTIVE");
        }

        @Test
        @DisplayName("PROD-1R : un trajet au dépôt clos (UTC) n'apparaît plus sur la fiche voyageur")
        void getTravelerAnnouncements_hidesTripsWhoseHandoverDeadlinePassed() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity closed = buildAnnouncement(traveler);
            closed.setStatus(AnnouncementStatus.ACTIVE);
            closed.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
            AnnouncementEntity open = buildAnnouncement(traveler);
            open.setStatus(AnnouncementStatus.FULL);
            open.setTimezone("Europe/Paris");
            open.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1));

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(closed)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of(open)));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result).extracting(r -> r.status()).containsExactly("FULL");
        }

        @Test
        @DisplayName("un trajet dédié à une négociation privée n'apparaît pas sur la fiche voyageur publique")
        void getTravelerAnnouncements_hidesDedicatedTrips() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity dedicated = buildAnnouncement(traveler);
            dedicated.setStatus(AnnouncementStatus.ACTIVE);
            dedicated.setLinkedPackageRequestId(UUID.randomUUID());
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(dedicated)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            assertThat(announcementService.getTravelerAnnouncements(null, travelerId)).isEmpty();
        }

        @Test
        @DisplayName("un trajet caché par son voyageur n'apparaît plus sur la fiche voyageur publique")
        void getTravelerAnnouncements_hidesHiddenTrips() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity hidden = buildAnnouncement(traveler);
            hidden.setStatus(AnnouncementStatus.ACTIVE);
            hidden.setHidden(true);
            AnnouncementEntity shown = buildAnnouncement(traveler);
            shown.setStatus(AnnouncementStatus.FULL);

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(hidden)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of(shown)));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result).extracting(r -> r.status()).containsExactly("FULL");
        }

        @Test
        @DisplayName("expose la devise de l'annonce, pas toujours EUR")
        void getTravelerAnnouncements_exposesCurrency() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity active = buildAnnouncement(traveler);
            active.setStatus(AnnouncementStatus.ACTIVE);
            active.setCurrency("CAD");

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(active)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result.get(0).currency()).isEqualTo("CAD");
            assertThat(result.get(0).pricingMode()).isEqualTo("KG");
            assertThat(result.get(0).minGridUnitPriceDisplay()).isNull();
        }

        @Test
        @DisplayName("trajet à la grille : mode MIXED et prix « dès X » de la grille")
        void getTravelerAnnouncements_gridTrip_exposesMinGridPrice() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity grid = buildAnnouncement(traveler);
            grid.setStatus(AnnouncementStatus.ACTIVE);
            grid.setPricingMode(PricingMode.MIXED);
            grid.setPricePerKg(BigDecimal.ZERO);

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(grid)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));
            when(priceGridService.minAnnouncementGridDisplay(grid.getId(), grid.getTravelerId()))
                    .thenReturn(new BigDecimal("16.80"));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result.get(0).pricingMode()).isEqualTo("MIXED");
            assertThat(result.get(0).minGridUnitPriceDisplay()).isEqualByComparingTo("16.80");
        }

        @Test
        @DisplayName("un viewer bloqué (ou bloqueur) reçoit un 404, comme si le voyageur n'existait pas")
        void getTravelerAnnouncements_hiddenTraveler_is404() {
            UUID travelerId = UUID.randomUUID();
            UUID viewerId = UUID.randomUUID();
            UserEntity viewer = buildTraveler();
            setId(viewer, viewerId);
            when(userRepository.findByFirebaseUid("viewer-uid")).thenReturn(Optional.of(viewer));
            doThrow(new YadonyBusinessException(HttpStatus.NOT_FOUND, "not-found", "Not Found", "Ressource introuvable"))
                    .when(blockVisibility).assertVisible(viewerId, travelerId);

            assertThatThrownBy(() -> announcementService.getTravelerAnnouncements("viewer-uid", travelerId))
                    .isInstanceOf(YadonyBusinessException.class);

            verify(announcementRepository, never()).findByTravelerIdAndStatus(any(), any(), any());
        }

        @Test
        @DisplayName("viewer anonyme : aucune garde, la liste est servie")
        void getTravelerAnnouncements_anonymousViewer_skipsGuard() {
            UUID travelerId = UUID.randomUUID();
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of()));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            announcementService.getTravelerAnnouncements(null, travelerId);

            verify(blockVisibility).assertVisible(null, travelerId);
        }
    }

    // ─── markArrived ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("markArrived()")
    class MarkArrivedTests {

        /** Porteur VERIFIED d'un trajet de société, appelant de mark-arrived. */
        private AnnouncementEntity carrierTrip(UserEntity carrier) {
            UserEntity creator = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(creator);
            org.springframework.test.util.ReflectionTestUtils.setField(announcement, "carrierId", carrier.getId());
            carrier.setKycStatus(KycStatus.VERIFIED);
            when(userRepository.findByFirebaseUid("uid-carrier")).thenReturn(Optional.of(carrier));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            return announcement;
        }

        @Test
        @DisplayName("markArrived — porteur refusé tant que l'écran du porteur est éteint (revue finale, point 13)")
        void markArrived_carrierRefusedWhenCarrierUiOff() {
            UserEntity carrier = new UserEntity();
            org.springframework.test.util.ReflectionTestUtils.setField(carrier, "id", UUID.randomUUID());
            AnnouncementEntity announcement = carrierTrip(carrier);
            announcementService.setTripCarrierPort(mock(TripCarrierPort.class)); // carrierUiEnabled() faux

            assertThatThrownBy(() -> announcementService.markArrivedAndCount(announcement.getId(), "uid-carrier", null))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(ex.getErrorCode()).isEqualTo("forbidden");
                    });
            verify(bidRepository, never()).saveAll(any());
        }

        @Test
        @DisplayName("markArrived — porteur accepté quand l'écran du porteur est allumé")
        void markArrived_carrierAllowedWhenCarrierUiOn() {
            UserEntity carrier = new UserEntity();
            org.springframework.test.util.ReflectionTestUtils.setField(carrier, "id", UUID.randomUUID());
            AnnouncementEntity announcement = carrierTrip(carrier);
            TripCarrierPort port = mock(TripCarrierPort.class);
            when(port.carrierUiEnabled()).thenReturn(true);
            announcementService.setTripCarrierPort(port);
            BidEntity bidInTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidInTransit));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            assertThat(announcementService.markArrivedAndCount(announcement.getId(), "uid-carrier", null))
                    .isEqualTo(1);
            assertThat(bidInTransit.getStatus()).isEqualTo(BidStatus.ARRIVED);
        }

        @Test
        @DisplayName("markArrived — transitionne tous les bids IN_TRANSIT vers ARRIVED et publie TripArrivedEvent")
        void markArrived_success() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity bidInTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidInTransit));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(1L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            AnnouncementDetailResponse result =
                    announcementService.markArrived(announcement.getId(), FIREBASE_UID, "Métro Châtelet, sortie 3");

            assertThat(bidInTransit.getStatus()).isEqualTo(BidStatus.ARRIVED);
            assertThat(announcement.getArrivalInstructions()).isEqualTo("Métro Châtelet, sortie 3");
            assertThat(result.arrivalInstructions()).isEqualTo("Métro Châtelet, sortie 3");
            verify(bidRepository).saveAll(List.of(bidInTransit));
            ArgumentCaptor<TripArrivedEvent> captor = ArgumentCaptor.forClass(TripArrivedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getTargets()).hasSize(1);
            assertThat(captor.getValue().getTargets().get(0).bidId()).isEqualTo(bidInTransit.getId());
            assertThat(captor.getValue().getTargets().get(0).senderId()).isEqualTo(bidInTransit.getSenderId());
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(announcement.getId()),
                    eq("TRIP_ARRIVED"), eq(traveler.getId()), anyMap());
        }

        /** Trajet du voyageur avec un colis en route, instructions déjà posées ({@code existing}). */
        private AnnouncementEntity arrivingTrip(String existing) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            announcement.setArrivalInstructions(existing);
            BidEntity bidInTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidInTransit));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return announcement;
        }

        @Test
        @DisplayName("markArrived — sans instructions dans le corps ni magasin : les instructions existantes restent")
        void markArrived_withoutBodyInstructions_keepsExistingOnes() {
            for (String absent : java.util.Arrays.asList(null, "", "   ")) {
                AnnouncementEntity announcement = arrivingTrip("Gare routière de Pompiers, quai 4");

                announcementService.markArrivedAndCount(announcement.getId(), FIREBASE_UID, absent);

                assertThat(announcement.getArrivalInstructions()).as("corps %s", absent)
                        .isEqualTo("Gare routière de Pompiers, quai 4");
            }
        }

        @Test
        @DisplayName("markArrived — des instructions fournies remplacent les existantes")
        void markArrived_bodyInstructions_replaceExistingOnes() {
            AnnouncementEntity announcement = arrivingTrip("Gare routière de Pompiers, quai 4");

            announcementService.markArrivedAndCount(announcement.getId(), FIREBASE_UID, "Marché de Cocody");

            assertThat(announcement.getArrivalInstructions()).isEqualTo("Marché de Cocody");
        }

        @Test
        @DisplayName("markArrived — sans instructions dans le corps, le magasin d'arrivée remplace comme avant")
        void markArrived_withoutBodyInstructions_arrivalStoreReplacesAsBefore() {
            AnnouncementEntity announcement = arrivingTrip("Gare routière de Pompiers, quai 4");
            UUID storeId = UUID.randomUUID();
            announcement.setArrivalStoreId(storeId);
            when(tripStorePort.view(storeId, false)).thenReturn(new com.yadony.api.company.dto.StoreView(storeId,
                    "Abidjan Cocody", "Rue des Jardins", "Abidjan", "CI", BigDecimal.ONE, BigDecimal.ONE,
                    "Africa/Abidjan", null, true, null, null));

            announcementService.markArrivedAndCount(announcement.getId(), FIREBASE_UID, null);

            assertThat(announcement.getArrivalInstructions()).isEqualTo("Abidjan Cocody, Rue des Jardins.");
        }

        @Test
        @DisplayName("markArrived — le trajet quitte le marché : IN_PROGRESS, demandes en attente expirées (FLUTTER-AE)")
        void markArrived_activeTrip_leavesMarket() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            announcement.setStatus(AnnouncementStatus.ACTIVE);
            BidEntity bidInTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            BidEntity pending = buildBid(BidStatus.PENDING, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidInTransit));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList()))
                    .thenReturn(true);
            when(bidRepository.findByAnnouncementIdAndStatusIn(eq(announcement.getId()),
                    eq(List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED, BidStatus.NEGOTIATING))))
                    .thenReturn(List.of(pending));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(1L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.markArrived(announcement.getId(), FIREBASE_UID, null);

            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
            assertThat(pending.getStatus()).isEqualTo(BidStatus.EXPIRED);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(traveler.getId()), eq("ANNOUNCEMENT_IN_PROGRESS"),
                    eq(announcement.getId()), eq(Map.of("previousStatus", "ACTIVE", "trigger", "TRIP_ARRIVED")));
        }

        @Test
        @DisplayName("markArrived — refuse si aucun colis actif n'a été récupéré")
        void markArrived_noParcelDeparted_throws() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity bidAccepted = buildBid(BidStatus.ACCEPTED, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidAccepted));

            assertYadonyError(
                    () -> announcementService.markArrived(announcement.getId(), FIREBASE_UID, null),
                    "trip/no-parcel-departed");
            verify(announcementRepository, never()).save(any());
        }

        /**
         * Le scan Transit est facultatif : un colis récupéré (HANDED_OVER) arrive comme
         * un colis scanné en transit. Seul un colis pas encore récupéré (ACCEPTED) reste
         * intact, et son expéditeur n'est pas notifié d'une arrivée qui ne le concerne pas.
         */
        @Test
        @DisplayName("markArrived — colis récupérés (avec ou sans Transit) → ARRIVED, pas les non récupérés")
        void markArrived_mixedTrip_marksOnlyParcelsInTransit() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity inTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            BidEntity handedOver = buildBid(BidStatus.HANDED_OVER, announcement.getId());
            BidEntity accepted = buildBid(BidStatus.ACCEPTED, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(inTransit, handedOver, accepted));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(3L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.markArrived(announcement.getId(), FIREBASE_UID, "Gare de Dakar");

            assertThat(inTransit.getStatus()).isEqualTo(BidStatus.ARRIVED);
            assertThat(handedOver.getStatus()).isEqualTo(BidStatus.ARRIVED);
            assertThat(accepted.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(announcement.getArrivalInstructions()).isEqualTo("Gare de Dakar");
            verify(bidRepository).saveAll(List.of(inTransit, handedOver));
            ArgumentCaptor<TripArrivedEvent> captor = ArgumentCaptor.forClass(TripArrivedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getTargets())
                    .extracting(TripArrivedEvent.BidTarget::bidId)
                    .containsExactly(inTransit.getId(), handedOver.getId());
        }

        @Test
        @DisplayName("markArrived — l'événement porte le nom du destinataire et le drapeau « vous »")
        void markArrived_eventCarriesRecipientNameAndSelfFlag() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity named = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            named.setRecipientName("Awa Diallo");
            BidEntity self = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            self.setRecipientName("Moi");
            self.setRecipientUserId(self.getSenderId());
            UserEntity selfSender = buildTraveler();
            setId(selfSender, self.getSenderId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(userRepository.findAllById(anyCollection())).thenReturn(List.of(selfSender));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(named, self));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(2L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.markArrived(announcement.getId(), FIREBASE_UID, "Gare de Dakar");

            ArgumentCaptor<TripArrivedEvent> captor = ArgumentCaptor.forClass(TripArrivedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getTargets()).containsExactly(
                    new TripArrivedEvent.BidTarget(named.getId(), named.getSenderId(), "Awa Diallo", false),
                    new TripArrivedEvent.BidTarget(self.getId(), self.getSenderId(), "Moi", true));
        }

        @Test
        @DisplayName("markArrived — refuse si aucun colis actif")
        void markArrived_noActiveParcel_throws() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of());

            assertYadonyError(
                    () -> announcementService.markArrived(announcement.getId(), FIREBASE_UID, null),
                    "trip/no-active-parcel");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("markArrived — refuse si l'appelant n'est pas le voyageur propriétaire")
        void markArrived_notOwner_throws() {
            UserEntity traveler = buildTraveler();
            UserEntity someoneElse = buildTraveler();
            setId(someoneElse, UUID.randomUUID());
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(someoneElse));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));

            assertYadonyError(
                    () -> announcementService.markArrived(announcement.getId(), FIREBASE_UID, null),
                    "forbidden");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("markArrived — refuse si le trajet n'existe pas")
        void markArrived_announcementNotFound_throws() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());

            assertYadonyError(
                    () -> announcementService.markArrived(ANNOUNCEMENT_ID, FIREBASE_UID, null),
                    "announcement-not-found");
        }

        @Test
        @DisplayName("markArrived — refuse si l'utilisateur n'existe pas")
        void markArrived_userNotFound_throws() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.empty());

            assertYadonyError(
                    () -> announcementService.markArrived(ANNOUNCEMENT_ID, FIREBASE_UID, null),
                    "user-not-found");
        }
    }

    // ─── updateArrivalInstructions ─────────────────────────────────────────────

    @Nested
    @DisplayName("updateArrivalInstructions()")
    class UpdateArrivalInstructionsTests {

        @Test
        @DisplayName("updateArrivalInstructions — met à jour le texte tant qu'un colis actif reste")
        void updateArrivalInstructions_success() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity bidArrived = buildBid(BidStatus.ARRIVED, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidArrived));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(1L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(bidRepository.existsByAnnouncementIdAndStatusIn(
                    announcement.getId(), List.of(BidStatus.ARRIVED, BidStatus.COMPLETED)))
                    .thenReturn(true);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "Nouveau point de RDV");

            assertThat(announcement.getArrivalInstructions()).isEqualTo("Nouveau point de RDV");
        }

        /** Lot 3B : les destinataires des colis ARRIVED sont prévenus d'un nouveau point de retrait. */
        private AnnouncementEntity stubArrivedTrip(String previousInstructions, List<BidEntity> activeBids) {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            announcement.setArrivalInstructions(previousInstructions);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            lenient().when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            lenient().when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(activeBids);
            lenient().when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(1L);
            lenient().when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(bidRepository.existsByAnnouncementIdAndStatusIn(
                    announcement.getId(), List.of(BidStatus.ARRIVED, BidStatus.COMPLETED)))
                    .thenReturn(true);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return announcement;
        }

        @Test
        @DisplayName("updateArrivalInstructions — texte modifié : événement avec les seuls colis ARRIVED")
        void updateArrivalInstructions_changed_publishesEventWithArrivedBidsOnly() {
            BidEntity arrived = buildBid(BidStatus.ARRIVED, ANNOUNCEMENT_ID);
            BidEntity inTransit = buildBid(BidStatus.IN_TRANSIT, ANNOUNCEMENT_ID);
            AnnouncementEntity announcement = stubArrivedTrip("Hall A", List.of(arrived, inTransit));

            announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "Hall B");

            ArgumentCaptor<com.yadony.api.matching.events.ArrivalInstructionsUpdatedEvent> captor =
                    ArgumentCaptor.forClass(com.yadony.api.matching.events.ArrivalInstructionsUpdatedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().announcementId()).isEqualTo(announcement.getId());
            assertThat(captor.getValue().bidIds()).containsExactly(arrived.getId());
        }

        @Test
        @DisplayName("updateArrivalInstructions — texte identique (aux espaces près) : aucun événement")
        void updateArrivalInstructions_unchanged_publishesNothing() {
            BidEntity arrived = buildBid(BidStatus.ARRIVED, ANNOUNCEMENT_ID);
            AnnouncementEntity announcement = stubArrivedTrip("Hall A", List.of(arrived));

            announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "  Hall A ");

            verify(eventPublisher, never()).publishEvent(
                    any(com.yadony.api.matching.events.ArrivalInstructionsUpdatedEvent.class));
        }

        @Test
        @DisplayName("updateArrivalInstructions — plus aucun colis ARRIVED : aucun événement")
        void updateArrivalInstructions_noArrivedBid_publishesNothing() {
            BidEntity inTransit = buildBid(BidStatus.IN_TRANSIT, ANNOUNCEMENT_ID);
            AnnouncementEntity announcement = stubArrivedTrip(null, List.of(inTransit));

            announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "Hall B");

            verify(eventPublisher, never()).publishEvent(
                    any(com.yadony.api.matching.events.ArrivalInstructionsUpdatedEvent.class));
        }

        /** Régression I5 : la seule garde était « au moins un colis actif », donc un
         *  voyageur pouvait publier des instructions de retrait à ses expéditeurs alors
         *  que les colis sont encore ACCEPTED/IN_TRANSIT — trajet pas encore arrivé. */
        @Test
        @DisplayName("régression I5 — updateArrivalInstructions refuse si aucun colis n'est encore arrivé")
        void updateArrivalInstructions_notArrivedYet_throws() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity bidInTransit = buildBid(BidStatus.IN_TRANSIT, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidInTransit));
            when(bidRepository.existsByAnnouncementIdAndStatusIn(
                    announcement.getId(), List.of(BidStatus.ARRIVED, BidStatus.COMPLETED)))
                    .thenReturn(false);

            assertYadonyError(
                    () -> announcementService.updateArrivalInstructions(
                            announcement.getId(), FIREBASE_UID, "Devant la gare"),
                    "trip/not-arrived-yet");
            verify(announcementRepository, never()).save(any());
        }

        /** Régression I5 : un trajet partiellement soldé (un colis livré, un autre encore
         *  ARRIVED) reste éditable — COMPLETED compte comme « arrivé ou au-delà ». */
        @Test
        @DisplayName("régression I5 — updateArrivalInstructions accepté si un colis est déjà COMPLETED")
        void updateArrivalInstructions_completedBidCountsAsArrived() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            BidEntity bidArrived = buildBid(BidStatus.ARRIVED, announcement.getId());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(announcementRepository.findById(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of(bidArrived));
            when(bidRepository.countVisibleByAnnouncementId(announcement.getId())).thenReturn(1L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(eq(announcement.getId()), anyList())).thenReturn(0L);
            when(bidRepository.existsByAnnouncementIdAndStatusIn(
                    announcement.getId(), List.of(BidStatus.ARRIVED, BidStatus.COMPLETED)))
                    .thenReturn(true);
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "Hall B");

            assertThat(announcement.getArrivalInstructions()).isEqualTo("Hall B");
        }

        @Test
        @DisplayName("updateArrivalInstructions — refuse si le trajet est totalement livré")
        void updateArrivalInstructions_alreadyDelivered_throws() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));
            when(bidRepository.findByAnnouncementIdAndStatusNotIn(eq(announcement.getId()), anyCollection()))
                    .thenReturn(List.of());

            assertYadonyError(
                    () -> announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "x"),
                    "trip/already-delivered");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("updateArrivalInstructions — refuse si l'appelant n'est pas le voyageur propriétaire")
        void updateArrivalInstructions_notOwner_throws() {
            UserEntity traveler = buildTraveler();
            UserEntity someoneElse = buildTraveler();
            setId(someoneElse, UUID.randomUUID());
            AnnouncementEntity announcement = buildAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(someoneElse));
            when(announcementRepository.findByIdForUpdate(announcement.getId())).thenReturn(Optional.of(announcement));

            assertYadonyError(
                    () -> announcementService.updateArrivalInstructions(announcement.getId(), FIREBASE_UID, "x"),
                    "forbidden");
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("updateArrivalInstructions — refuse si le trajet n'existe pas")
        void updateArrivalInstructions_announcementNotFound_throws() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());

            assertYadonyError(
                    () -> announcementService.updateArrivalInstructions(ANNOUNCEMENT_ID, FIREBASE_UID, "x"),
                    "announcement-not-found");
        }

        @Test
        @DisplayName("updateArrivalInstructions — refuse si l'utilisateur n'existe pas")
        void updateArrivalInstructions_userNotFound_throws() {
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.empty());

            assertYadonyError(
                    () -> announcementService.updateArrivalInstructions(ANNOUNCEMENT_ID, FIREBASE_UID, "x"),
                    "user-not-found");
        }
    }

    /** Régression : jumeau de C2 pour le chemin scheduler/inline (triggerInProgressTransitions).
     *  Avant le fix, applyInProgressTransition interrogeait (ACCEPTED, HANDED_OVER, IN_TRANSIT)
     *  sans ARRIVED : un trajet déjà parti dont tous les colis étaient ARRIVED (retirés du
     *  vol mais pas encore livrés) était forcé à COMPLETED avec l'audit
     *  DEPARTURE_NO_ACCEPTED_BIDS, alors que la livraison n'avait pas eu lieu. */
    @Test
    @DisplayName("régression : trigger inline in-progress — un colis ARRIVED empêche la complétion forcée au départ")
    void triggerInProgressTransitions_arrivedBid_doesNotForceCompletion() {
        UserEntity traveler = buildTraveler();
        AnnouncementEntity announcement = buildAnnouncement(traveler);
        announcement.setStatus(AnnouncementStatus.ACTIVE);
        announcement.setDepartureDate(LocalDate.now().minusDays(1));

        when(announcementRepository.findActiveOrFullDepartingOnOrBefore(any()))
                .thenReturn(List.of(announcement));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                argThat(statuses -> statuses != null && statuses.contains(BidStatus.ARRIVED))))
                .thenReturn(true);

        announcementService.triggerInProgressTransitions();

        assertThat(announcement.getStatus()).isNotEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository, never()).save(argThat(a ->
                a != null && a.getStatus() == AnnouncementStatus.COMPLETED));
        verify(bidRepository).existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID),
                argThat(statuses -> statuses.contains(BidStatus.ARRIVED)));
    }

    @Test
    @DisplayName("FLUTTER-FC — départ sans colis → COMPLETED + événement d'éviction de trips-summary")
    void triggerInProgressTransitions_noBids_completesAndPublishesActivityChange() {
        UserEntity traveler = buildTraveler();
        AnnouncementEntity announcement = buildAnnouncement(traveler);
        announcement.setStatus(AnnouncementStatus.ACTIVE);
        announcement.setDepartureDate(LocalDate.now().minusDays(1));

        when(announcementRepository.findActiveOrFullDepartingOnOrBefore(any()))
                .thenReturn(List.of(announcement));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(ANNOUNCEMENT_ID), anyList()))
                .thenReturn(false);

        announcementService.triggerInProgressTransitions();

        assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(eventPublisher).publishEvent(new com.yadony.api.matching.events.TripActivityChangedEvent(
                ANNOUNCEMENT_ID, announcement.getTravelerId()));
    }

    // ─── Drapeau « négociable » (Task 8) ────────────────────────────────────

    @Nested
    @DisplayName("drapeau negotiable")
    class Negotiable {

        private AnnouncementRequest requestWithNegotiable(Boolean negotiable) {
            LocalDate departure = LocalDate.now().plusDays(10);
            return new AnnouncementRequest(
                    "Paris", "Dakar",
                    departure,
                    LocalTime.of(10, 0), LocalTime.of(22, 0),
                    new AddressDto("CDG Terminal 2E", 49.009, 2.547),
                    new AddressDto("Aéroport LSS", 14.739, -17.490),
                    BigDecimal.valueOf(20), BigDecimal.valueOf(5),
                    TransportMode.PLANE,
                    null, null, null, null, null, null,
                    null, null,
                    departure.atTime(9, 0),
                    null,
                    negotiable,
                null);
        }

        private ArgumentCaptor<AnnouncementEntity> stubCreate() {
            UserEntity traveler = buildTraveler();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(traveler));
            ArgumentCaptor<AnnouncementEntity> captor = ArgumentCaptor.forClass(AnnouncementEntity.class);
            when(announcementRepository.save(captor.capture())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);
            return captor;
        }

        @Test
        @DisplayName("negotiable = true → persisté sur l'annonce et rendu dans la réponse")
        void create_withNegotiableTrue_persistsFlag() {
            ArgumentCaptor<AnnouncementEntity> captor = stubCreate();

            AnnouncementResponse response =
                    announcementService.createAnnouncement(FIREBASE_UID, requestWithNegotiable(true));

            assertThat(captor.getValue().isNegotiable()).isTrue();
            assertThat(response.negotiable()).isTrue();
        }

        @Test
        @DisplayName("champ absent → le trajet reste à prix ferme")
        void create_withoutNegotiable_defaultsToFalse() {
            ArgumentCaptor<AnnouncementEntity> captor = stubCreate();

            AnnouncementResponse response =
                    announcementService.createAnnouncement(FIREBASE_UID, requestWithNegotiable(null));

            assertThat(captor.getValue().isNegotiable()).isFalse();
            assertThat(response.negotiable()).isFalse();
        }

        /**
         * Le drapeau doit voyager jusqu'à CHAQUE surface que l'expéditeur consulte.
         * Exposé sur la seule {@code AnnouncementResponse} (réponse de création et
         * « Mes trajets », deux écrans du VOYAGEUR), il reste invisible de l'expéditeur :
         * le bouton « Proposer un prix » ne s'affiche alors nulle part et la
         * négociation est morte côté produit.
         */
        @Test
        @DisplayName("le détail du trajet porte le drapeau (écran où l'expéditeur propose)")
        void detail_exposesNegotiable() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            a.setNegotiable(true);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result =
                    announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.negotiable()).isTrue();
        }

        @Test
        @DisplayName("le détail d'un trajet à prix ferme rend false")
        void detail_exposesNegotiableFalse() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = buildAnnouncement(traveler);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(bidRepository.countVisibleByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(0L);

            AnnouncementDetailResponse result =
                    announcementService.getAnnouncementDetail(ANNOUNCEMENT_ID, FIREBASE_UID);

            assertThat(result.negotiable()).isFalse();
        }

        @Test
        @DisplayName("la vue compacte du profil voyageur porte le drapeau")
        void travelerAnnouncements_exposeNegotiable() {
            UUID travelerId = UUID.randomUUID();
            UserEntity traveler = buildTraveler();
            setId(traveler, travelerId);
            AnnouncementEntity active = buildAnnouncement(traveler);
            active.setStatus(AnnouncementStatus.ACTIVE);
            active.setNegotiable(true);

            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.ACTIVE), any()))
                    .thenReturn(new PageImpl<>(List.of(active)));
            when(announcementRepository.findByTravelerIdAndStatus(eq(travelerId), eq(AnnouncementStatus.FULL), any()))
                    .thenReturn(new PageImpl<>(List.of()));

            var result = announcementService.getTravelerAnnouncements(null, travelerId);

            assertThat(result.get(0).negotiable()).isTrue();
        }
    }

    // Sentry FLUTTER-DH : trajet publié en espèces avant la fin de l'onboarding Stripe.
    @Nested
    @DisplayName("enableCardOnOpenAnnouncements")
    class EnableCardAfterOnboarding {

        private UserEntity onboardedTraveler() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.ONBOARDING_COMPLETE);
            return traveler;
        }

        private AnnouncementEntity trip(UserEntity traveler, String currency, PaymentMethod... methods) {
            AnnouncementEntity a = buildAnnouncement(traveler);
            setId(a, UUID.randomUUID());
            a.setCurrency(currency);
            a.setAcceptedPaymentMethods(java.util.EnumSet.copyOf(List.of(methods)));
            return a;
        }

        @Test
        @DisplayName("trajet EUR en espèces seulement : la carte est ajoutée et tracée dans l'audit")
        void ajouteLaCarteAuxTrajetsEnEspeces() {
            UserEntity traveler = onboardedTraveler();
            AnnouncementEntity cashOnly = trip(traveler, "EUR", PaymentMethod.CASH);
            when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findActiveByTravelerId(USER_ID)).thenReturn(List.of(cashOnly));

            int updated = announcementService.enableCardOnOpenAnnouncements(USER_ID);

            assertThat(updated).isEqualTo(1);
            assertThat(cashOnly.getAcceptedPaymentMethods())
                    .containsExactlyInAnyOrder(PaymentMethod.STRIPE, PaymentMethod.CASH);
            verify(announcementRepository).save(cashOnly);
            verify(auditService).log(eq("ANNOUNCEMENT"), eq(cashOnly.getId()),
                    eq("ANNOUNCEMENT_CARD_ENABLED_AFTER_ONBOARDING"), eq(USER_ID), any());
        }

        @Test
        @DisplayName("trajet XOF : la carte n'existe pas en zone CFA, rien ne change")
        void ignoreLesDevisesSansCarte() {
            UserEntity traveler = onboardedTraveler();
            AnnouncementEntity xof = trip(traveler, "XOF", PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY);
            when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findActiveByTravelerId(USER_ID)).thenReturn(List.of(xof));

            assertThat(announcementService.enableCardOnOpenAnnouncements(USER_ID)).isZero();
            assertThat(xof.getAcceptedPaymentMethods())
                    .containsExactlyInAnyOrder(PaymentMethod.CASH, PaymentMethod.MOBILE_MONEY);
            verify(announcementRepository, never()).save(any());
            verifyNoInteractions(auditService);
        }

        @Test
        @DisplayName("FLUTTER-FT : carte décochée par le voyageur, jamais réimposée")
        void respecteLeRefusExpliciteDeLaCarte() {
            UserEntity traveler = onboardedTraveler();
            AnnouncementEntity declined = trip(traveler, "EUR", PaymentMethod.CASH);
            declined.setCardDeclined(true);
            when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findActiveByTravelerId(USER_ID)).thenReturn(List.of(declined));

            assertThat(announcementService.enableCardOnOpenAnnouncements(USER_ID)).isZero();
            assertThat(declined.getAcceptedPaymentMethods()).containsExactly(PaymentMethod.CASH);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet acceptant déjà la carte : idempotent, aucune écriture")
        void idempotentSurUnTrajetDejaOuvert() {
            UserEntity traveler = onboardedTraveler();
            AnnouncementEntity withCard = trip(traveler, "EUR", PaymentMethod.STRIPE, PaymentMethod.CASH);
            when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findActiveByTravelerId(USER_ID)).thenReturn(List.of(withCard));

            assertThat(announcementService.enableCardOnOpenAnnouncements(USER_ID)).isZero();
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("compte Stripe pas (ou plus) complet : aucun trajet n'est lu")
        void rienSansCompteStripeComplet() {
            UserEntity traveler = buildTraveler();
            traveler.setStripeAccountStatus(StripeAccountStatus.PENDING_ONBOARDING);
            when(userRepository.findById(USER_ID)).thenReturn(Optional.of(traveler));

            assertThat(announcementService.enableCardOnOpenAnnouncements(USER_ID)).isZero();
            verify(announcementRepository, never()).findActiveByTravelerId(any());
        }

        @Test
        @DisplayName("utilisateur introuvable : zéro, sans erreur")
        void rienPourUnUtilisateurInconnu() {
            when(userRepository.findById(USER_ID)).thenReturn(Optional.empty());

            assertThat(announcementService.enableCardOnOpenAnnouncements(USER_ID)).isZero();
        }
    }

    // ─── Limite mensuelle de trajets (lot 2b) ───────────────────

    @Nested
    @DisplayName("garde « limite mensuelle de trajets »")
    class PublishingLimitGuardTests {

        private com.yadony.api.travelerstatus.PublishingLimitGate gate;

        private void decide(com.yadony.api.travelerstatus.PublishingEligibilityReason reason) {
            gate = org.mockito.Mockito.spy(
                    com.yadony.api.travelerstatus.PublishingLimitGateStubs.gateReturning(reason));
            announcementService.setPublishingLimitGate(gate);
        }

        @org.junit.jupiter.api.BeforeEach
        void wireGate() {
            // Par défaut la limite est atteinte et le statut manque : chaque test précise sa décision au besoin.
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.STATUS_REQUIRED);
        }

        @Test
        @DisplayName("publication directe, limite atteinte et statut non déclaré → 403 traveler-status-required, rien d'écrit")
        void createAnnouncement_directPublish_statusMissing_isRefused() {
            UserEntity user = verifiedProUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(e.getErrorCode()).isEqualTo("traveler-status-required");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("publication directe, éligible → publiée")
        void createAnnouncement_directPublish_statusDeclared_passes() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, buildRequest());

            assertThat(resp.status()).isEqualTo("ACTIVE");
            // Sa date de départ prend une place dans sa semaine (plafond hebdomadaire).
            verify(gate).assertCanPublish(user, java.util.Collections.singletonList(buildRequest().departureDate()));
        }

        @Test
        @DisplayName("brouillon : jamais bloqué, le garde n'est même pas consulté")
        void createAnnouncement_draft_isNeverBlocked() {
            UserEntity user = standardUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createAnnouncement(FIREBASE_UID, draftRequest());

            assertThat(resp.status()).isEqualTo("DRAFT");
            verify(gate, never()).assertCanPublish(any(), any());
        }

        @Test
        @DisplayName("publication d'un brouillon, limite atteinte et statut non déclaré → 403, le brouillon reste brouillon")
        void publishAnnouncement_statusMissing_isRefusedAndDraftStaysDraft() {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("traveler-status-required"));
            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
        }

        @Test
        @DisplayName("publication d'un brouillon, éligible → ACTIVE")
        void publishAnnouncement_eligible_becomesActive() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            // Jamais publié : sa date de départ prend une place dans sa semaine.
            verify(gate).assertCanPublish(user, java.util.Collections.singletonList(draft.getDepartureDate()));
        }

        @Test
        @DisplayName("brouillon de société jamais publié avec porteur : le porteur passe le plafond hebdomadaire à la publication")
        void publishAnnouncement_neverPublishedWithCarrier_checksTheCarrierWeeklyCap() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            org.springframework.test.util.ReflectionTestUtils.setField(draft, "carrierId", UUID.randomUUID());
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            TripCarrierPort port = org.mockito.Mockito.mock(TripCarrierPort.class);
            org.mockito.Mockito.doThrow(YadonyBusinessException.localized(HttpStatus.FORBIDDEN,
                            "weekly-limit-reached", "problem.carrier-weekly-trip-limit-reached.other", 3,
                            new com.yadony.api.common.i18n.LocalizedDate(java.time.LocalDate.of(2026, 12, 14))))
                    .when(port).assertCarrierCanTake(draft, draft.getDepartureDate());
            announcementService.setTripCarrierPort(port);

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached"));
            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet déjà publié une fois, avec porteur : republié sans recompter le porteur")
        void publishAnnouncement_alreadyPublishedWithCarrier_doesNotRecountTheCarrier() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            AnnouncementEntity draft = unpublishedDraftPublishedAt(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMonths(1));
            org.springframework.test.util.ReflectionTestUtils.setField(draft, "carrierId", UUID.randomUUID());
            TripCarrierPort port = org.mockito.Mockito.mock(TripCarrierPort.class);
            announcementService.setTripCarrierPort(port);

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(port, never()).assertCarrierCanTake(any(), any());
        }

        @Test
        @DisplayName("publication d'un brouillon : la date de publication est posée une seule fois")
        void publishAnnouncement_stampsPublishedAtOnce() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            assertThat(draft.getPublishedAt()).isNull();

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            java.time.LocalDateTime first = draft.getPublishedAt();
            assertThat(first).isNotNull();

            // Une seconde publication est refusée (plus un brouillon) et ne touche pas à la date.
            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("not-a-draft"));
            assertThat(draft.getPublishedAt()).isEqualTo(first);
        }

        private AnnouncementEntity unpublishedDraftPublishedAt(java.time.LocalDateTime publishedAt) {
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            draft.setPublishedAt(publishedAt);
            lenient().when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            lenient().when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            return draft;
        }

        @Test
        @DisplayName("dépublié puis republié dans le MÊME mois, à la limite : passe, garde de limite non appelée, date inchangée")
        void republishInTheSameMonth_atTheLimit_passesWithoutTheLimitGate() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED);
            java.time.LocalDateTime earlierThisMonth = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
                    .withDayOfMonth(1).withHour(0).withMinute(0).withSecond(1).withNano(0);
            AnnouncementEntity draft = unpublishedDraftPublishedAt(earlierThisMonth);

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            assertThat(draft.getPublishedAt()).isEqualTo(earlierThisMonth);
            verify(gate, never()).assertCanPublish(any(), any());
        }

        @Test
        @DisplayName("publié le mois précédent, republié ce mois-ci à la limite : compté et bloqué, date inchangée")
        void republishInANewMonth_atTheLimit_isCountedAndBlocked() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED);
            java.time.LocalDateTime lastMonth = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMonths(1);
            AnnouncementEntity draft = unpublishedDraftPublishedAt(lastMonth);

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("monthly-limit-reached"));
            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
            assertThat(draft.getPublishedAt()).isEqualTo(lastMonth);
        }

        @Test
        @DisplayName("publié le mois précédent, republié ce mois-ci sous la limite : la date passe au mois courant")
        void republishInANewMonth_underTheLimit_restampsPublishedAt() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            java.time.LocalDateTime lastMonth = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMonths(1);
            AnnouncementEntity draft = unpublishedDraftPublishedAt(lastMonth);

            announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID);

            assertThat(draft.getPublishedAt()).isAfter(lastMonth.plusDays(20));
            assertThat(java.time.YearMonth.from(draft.getPublishedAt()))
                    .isEqualTo(java.time.YearMonth.now(java.time.ZoneOffset.UTC));
            // Déjà publié une fois : il garde sa place dans sa semaine, seul le mois le recompte.
            verify(gate).assertCanPublish(any(), eq(List.of()));
        }

        @Test
        @DisplayName("republication dans le même mois : le contrôle KYC reste appliqué")
        void republishInTheSameMonth_stillChecksKyc() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED);
            org.springframework.test.util.ReflectionTestUtils.setField(announcementService, "enforceKyc", true);
            AnnouncementEntity draft = unpublishedDraftPublishedAt(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).withDayOfMonth(1).withHour(0).withNano(0));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenAnswer(inv -> {
                UserEntity u = proUser();
                u.setKycStatus(KycStatus.PENDING);
                org.springframework.test.util.ReflectionTestUtils.setField(u, "id", draft.getTravelerId());
                return Optional.of(u);
            });

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("kyc-not-verified"));
        }

        // ── Plafond hebdomadaire à la modification de la date de départ ──

        private final YadonyBusinessException weeklyRefusal = YadonyBusinessException.localized(
                HttpStatus.FORBIDDEN, "weekly-limit-reached", "problem.weekly-trip-limit-reached.other", 3,
                new com.yadony.api.common.i18n.LocalizedDate(java.time.LocalDate.of(2026, 12, 14)));

        /** Trajet du voyageur, date de départ {@code departure}, publié une fois ou non, prêt à être modifié. */
        private AnnouncementEntity editable(UserEntity user, AnnouncementStatus status, boolean publishedOnce,
                                            java.time.LocalDate departure) {
            AnnouncementEntity a = buildAnnouncement(user);
            setId(a, ANNOUNCEMENT_ID);
            a.setStatus(status);
            a.setDepartureDate(departure);
            a.setCarrierReminderStage((short) 2);
            if (publishedOnce) {
                a.setPublishedAt(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(3));
            }
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            lenient().when(announcementRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            lenient().when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            return a;
        }

        private TripCarrierPort carrierPort() {
            TripCarrierPort port = org.mockito.Mockito.mock(TripCarrierPort.class);
            announcementService.setTripCarrierPort(port);
            return port;
        }

        @Test
        @DisplayName("trajet publié déplacé dans une semaine pleine → 403 weekly-limit-reached, rien d'écrit, le mois pas recompté")
        void update_publishedTripMovedIntoAFullWeek_isRefused403() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            java.time.LocalDate newDate = buildRequest().departureDate();
            AnnouncementEntity a = editable(user, AnnouncementStatus.ACTIVE, true, newDate.plusWeeks(2));
            org.mockito.Mockito.doThrow(weeklyRefusal).when(gate)
                    .assertWeeklyRoom(user, java.util.Collections.singletonList(newDate));

            assertThatThrownBy(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached");
                    });
            // Contrôlé AVANT toute écriture : ni la date ni les rappels n'ont bougé.
            assertThat(a.getDepartureDate()).isEqualTo(newDate.plusWeeks(2));
            assertThat(a.getCarrierReminderStage()).isEqualTo((short) 2);
            verify(announcementRepository, never()).save(any());
            verify(gate, never()).assertCanPublish(any(), any());
        }

        @Test
        @DisplayName("trajet porté déplacé dans la semaine pleine du porteur → 403, le porteur est contrôlé sur la nouvelle date")
        void update_carriedTripMovedIntoTheCarrierFullWeek_isRefused403() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity company = verifiedProUser();
            java.time.LocalDate newDate = buildRequest().departureDate();
            AnnouncementEntity a = editable(company, AnnouncementStatus.ACTIVE, true, newDate.plusWeeks(3));
            org.springframework.test.util.ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());
            TripCarrierPort port = carrierPort();
            org.mockito.Mockito.doThrow(weeklyRefusal).when(port).assertCarrierCanTake(a, newDate);

            assertThatThrownBy(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached"));
            assertThat(a.getDepartureDate()).isEqualTo(newDate.plusWeeks(3));
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet publié déplacé à l'intérieur de sa propre semaine → aucun contrôle hebdomadaire")
        void update_publishedTripMovedWithinItsOwnWeek_isNotChecked() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            java.time.LocalDate newDate = buildRequest().departureDate();
            java.time.LocalDate sameWeek = newDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(
                    java.time.DayOfWeek.MONDAY));
            AnnouncementEntity a = editable(user, AnnouncementStatus.ACTIVE, true, sameWeek);
            org.springframework.test.util.ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());
            TripCarrierPort port = carrierPort();

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest());

            assertThat(a.getDepartureDate()).isEqualTo(newDate);
            verify(gate, never()).assertWeeklyRoom(any(), any());
            verify(port, never()).assertCarrierCanTake(any(), any());
        }

        @Test
        @DisplayName("brouillon jamais publié déplacé → aucun contrôle à la modification (contrôlé à sa publication)")
        void update_neverPublishedDraft_isNotChecked() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            java.time.LocalDate newDate = buildRequest().departureDate();
            AnnouncementEntity a = editable(user, AnnouncementStatus.DRAFT, false, newDate.plusWeeks(2));
            org.springframework.test.util.ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());
            TripCarrierPort port = carrierPort();

            announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest());

            assertThat(a.getDepartureDate()).isEqualTo(newDate);
            verify(gate, never()).assertWeeklyRoom(any(), any());
            verify(port, never()).assertCarrierCanTake(any(), any());
        }

        @Test
        @DisplayName("dépublier, changer la date, republier : bloqué dès la modification du brouillon déjà publié")
        void update_unpublishedThenMoved_isBlockedAtTheMove() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.OK);
            UserEntity user = verifiedProUser();
            java.time.LocalDate newDate = buildRequest().departureDate();
            AnnouncementEntity a = editable(user, AnnouncementStatus.DRAFT, true, newDate.plusWeeks(2));
            org.springframework.test.util.ReflectionTestUtils.setField(a, "carrierId", UUID.randomUUID());
            TripCarrierPort port = carrierPort();
            org.mockito.Mockito.doThrow(weeklyRefusal).when(port).assertCarrierCanTake(a, newDate);

            assertThatThrownBy(() -> announcementService.updateAnnouncement(ANNOUNCEMENT_ID, FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("weekly-limit-reached"));
            verify(gate).assertWeeklyRoom(user, java.util.Collections.singletonList(newDate));
            assertThat(a.getDepartureDate()).isEqualTo(newDate.plusWeeks(2));
        }

        @Test
        @DisplayName("limite atteinte par un particulier → 403 monthly-limit-reached, aucun trajet enregistré")
        void createAnnouncement_limitReached_isRefused() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.LIMIT_REACHED);
            UserEntity user = verifiedProUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(e.getErrorCode()).isEqualTo("monthly-limit-reached");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("limite atteinte, demande GP Pro en attente → 403 gp-pro-pending, le brouillon reste brouillon")
        void publishAnnouncement_gpProPending_isRefusedAndDraftStaysDraft() {
            decide(com.yadony.api.travelerstatus.PublishingEligibilityReason.GP_PRO_PENDING);
            UserEntity user = verifiedProUser();
            AnnouncementEntity draft = draftEntityOwnedBy(user);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.findById(draft.getId())).thenReturn(Optional.of(draft));

            assertThatThrownBy(() -> announcementService.publishAnnouncement(draft.getId(), FIREBASE_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("gp-pro-pending"));
            assertThat(draft.getStatus()).isEqualTo(AnnouncementStatus.DRAFT);
        }

        @Test
        @DisplayName("trajet multi-étapes : une étape publiée sans statut déclaré → 403 traveler-status-required, rien d'enregistré")
        void createTripLeg_statusMissing_isRefused() {
            UserEntity user = verifiedProUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> announcementService.createTripLeg(
                    FIREBASE_UID, buildRequest(), UUID.randomUUID(), 1))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(e.getErrorCode()).isEqualTo("traveler-status-required");
                    });
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet multi-étapes enregistré en brouillon : jamais bloqué")
        void createTripLeg_draft_isNeverBlocked() {
            UserEntity user = standardUser();
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));
            when(announcementRepository.countByTravelerIdAndStatus(user.getId(), AnnouncementStatus.DRAFT))
                    .thenReturn(0L);
            when(announcementRepository.save(any())).thenAnswer(inv -> {
                AnnouncementEntity a = inv.getArgument(0);
                setId(a, ANNOUNCEMENT_ID);
                return a;
            });
            when(bidRepository.countVisibleByAnnouncementId(any())).thenReturn(0L);
            when(bidRepository.countByAnnouncementIdAndStatusIn(any(), any())).thenReturn(0L);

            AnnouncementResponse resp = announcementService.createTripLeg(
                    FIREBASE_UID, draftRequest(), UUID.randomUUID(), 1);

            assertThat(resp.status()).isEqualTo("DRAFT");
            verify(gate, never()).assertCanPublish(any(), any());
        }

        @Test
        @DisplayName("le contrôle KYC passe avant le garde : KYC manquant → kyc-not-verified")
        void kycIsCheckedBeforeTheStatusGate() {
            org.springframework.test.util.ReflectionTestUtils.setField(announcementService, "enforceKyc", true);
            UserEntity user = proUser();
            user.setKycStatus(KycStatus.PENDING);
            when(userRepository.findByFirebaseUid(FIREBASE_UID)).thenReturn(Optional.of(user));

            assertThatThrownBy(() -> announcementService.createAnnouncement(FIREBASE_UID, buildRequest()))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("kyc-not-verified"));
            verify(gate, never()).assertCanPublish(any(), any());
        }
    }

    private static List<Object[]> rows(Object[]... rows) {
        return java.util.Arrays.asList(rows);
    }
}
