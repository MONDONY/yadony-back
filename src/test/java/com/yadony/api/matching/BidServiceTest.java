package com.yadony.api.matching;

import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.dto.BidGridItemRequest;
import com.yadony.api.matching.dto.BidRejectRequest;
import com.yadony.api.matching.dto.BidRequest;
import com.yadony.api.matching.dto.BidResponse;
import com.yadony.api.matching.events.BidAcceptedEvent;
import com.yadony.api.matching.events.CashBidCreatedEvent;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationScope;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.ratings.RatingRepository;
import com.yadony.api.matching.events.BidCreatedEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.settings.UserBusinessPrefsEntity;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.time.OffsetDateTime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("BidService — tests unitaires")
class BidServiceTest {

    @Mock private BidRepository bidRepository;
    @Mock private com.yadony.api.matching.reception.BidRecipientLinkRepository recipientLinkRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private RatingRepository ratingRepository;
    @Mock private CancellationRepository cancellationRepository;
    @Mock private BidGridItemRepository bidGridItemRepository;
    @Mock private AnnouncementPriceGridItemRepository annGridItemRepository;
    @Mock private com.yadony.api.auth.BlockService blockService;
    @Mock private com.yadony.api.common.CommissionRateResolver commissionRateResolver;
    @Mock private com.yadony.api.promo.PromoService promoService;
    @Mock private StorageService storageService;
    @Mock private BidPhotoService bidPhotoService;
    @Mock private com.yadony.api.auth.FirebaseContactService firebaseContact;
    @Mock private com.yadony.api.payments.pawapay.PawapayProperties pawapayProperties;
    @Mock private com.yadony.api.payments.PaymentService paymentService;
    @Mock private TripRescheduleRepository rescheduleRepository;
    @Mock private com.yadony.api.common.commission.CommissionGridService commissionGridService;
    @Mock private com.yadony.api.tracking.TravelerTrackingQuery travelerTrackingQuery;
    @Mock private PayoutTriggerPolicy payoutTriggerPolicy;
    @Mock private HttpServletRequest httpRequest;

    private final com.yadony.api.common.RecipientAccountResolver recipientResolver =
            mock(com.yadony.api.common.RecipientAccountResolver.class);

    /** Taux de change de la vraie règle douane : l'euro se convertit sans lecture, les autres devises sont bouchonnées. */
    private final com.yadony.api.payments.currency.ExchangeRateLookup exchangeRateLookup =
            mock(com.yadony.api.payments.currency.ExchangeRateLookup.class);
    @Mock private com.yadony.api.matching.TripStorePort tripStorePort;

    @InjectMocks private BidService bidService;

    private static final String SENDER_UID = "uid-sender-001";
    private static final String TRAVELER_UID = "uid-traveler-001";
    private static final UUID SENDER_ID = UUID.randomUUID();
    private static final UUID TRAVELER_ID = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT_ID = UUID.randomUUID();
    private static final UUID BID_ID = UUID.randomUUID();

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

    private UserEntity buildSender() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(SENDER_UID);
        // Le username est posé par le @PrePersist de UserEntity, qui ne s'exécute pas sur une
        // entité jamais persistée : sans lui, les replis testés ici rendraient null.
        u.setUsername("user1784907068");
        u.getRoles().add(Role.SENDER);
        setId(u, SENDER_ID);
        return u;
    }

    private UserEntity buildTraveler() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(TRAVELER_UID);
        u.getRoles().add(Role.TRAVELER);
        setId(u, TRAVELER_ID);
        return u;
    }

    private AnnouncementEntity buildAnnouncement() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(TRAVELER_ID);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(10));
        a.setAvailableKg(BigDecimal.valueOf(20));
        a.setTotalKg(BigDecimal.valueOf(20));
        a.setPricePerKg(BigDecimal.valueOf(5));
        a.setStatus(AnnouncementStatus.ACTIVE);
        setId(a, ANNOUNCEMENT_ID);
        return a;
    }

    private BidEntity buildBid() {
        BidEntity b = new BidEntity();
        b.setAnnouncementId(ANNOUNCEMENT_ID);
        b.setSenderId(SENDER_ID);
        b.setWeightKg(BigDecimal.valueOf(5));
        b.setDescription("Vêtements");
        b.setContentCategory("CLOTHING");
        b.setRecipientName("Aminata Diallo");
        b.setRecipientPhone("+221701234567");
        b.setStatus(BidStatus.PAYMENT_ESCROWED);
        setId(b, BID_ID);
        return b;
    }

    private BidRequest buildRequest(BigDecimal weight) {
        return new BidRequest(weight, "Vêtements", "CLOTHING",
                "Aminata Diallo", "+221701234567", true, null, null, null, null, null, null);
    }

    private BidRequest buildRequestWithPaymentMethod(BigDecimal weight, String paymentMethod) {
        return new BidRequest(weight, "Vêtements", "CLOTHING",
                "Aminata Diallo", "+221701234567", true, paymentMethod, null, null, null, null, null);
    }

    private UserBusinessPrefsEntity prefsWithCurrency(String code) {
        UserBusinessPrefsEntity prefs = new UserBusinessPrefsEntity();
        prefs.setUserId(SENDER_ID);
        prefs.setCurrencyCode(code);
        return prefs;
    }

    @BeforeEach
    void wireRecipientDesignation() {
        // Vraie désignation (nom + numéro, ou identifiant) branchée sur les mocks du test.
        org.springframework.test.util.ReflectionTestUtils.setField(bidService, "recipientDesignation",
                new BidRecipientDesignation(recipientResolver, auditService));
        // Vraie règle de valeur du colis (seuil 500 €), branchée sur un taux de change bouchonné.
        org.springframework.test.util.ReflectionTestUtils.setField(bidService, "customsValuePolicy",
                new com.yadony.api.common.customs.CustomsValuePolicy(
                        new com.yadony.api.payments.currency.ExchangeRateService(exchangeRateLookup)));
    }

    @BeforeEach
    void stubCancellationRepository() {
        lenient().when(cancellationRepository.findAllByBidId(any()))
                .thenReturn(java.util.List.of());
        // Les numéros viennent de Firebase, plus de la colonne users.phone_number
        lenient().when(firebaseContact.getContact(SENDER_UID)).thenReturn(
                new com.yadony.api.auth.FirebaseContactService.Contact("+33612345678", null));
        lenient().when(firebaseContact.getContact(TRAVELER_UID)).thenReturn(
                new com.yadony.api.auth.FirebaseContactService.Contact("+33611223344", null));
        // Pass-through for presigned avatar URLs — tests don't care about the URL value
        lenient().when(storageService.avatarUrl(any())).thenAnswer(inv -> inv.getArgument(0));
        // Return empty photos list by default — toResponse calls this for every bid
        lenient().when(bidPhotoService.activePhotos(any())).thenReturn(java.util.List.of());
        lenient().when(announcementRepository.findByIdForUpdate(any()))
                .thenAnswer(inv -> announcementRepository.findById(inv.getArgument(0)));
    }

    // ─── createBid ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("createBid()")
    class CreateBidTests {

        @BeforeEach
        void setupHttpRequest() {
            lenient().when(httpRequest.getHeader("X-Forwarded-For")).thenReturn(null);
            lenient().when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        }

        @Test
        @DisplayName("demande valide → bid créé + audit enregistré")
        void createBid_valid_createsBidAndAudits() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse result = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest);

            assertThat(result).isNotNull();
            assertThat(result.weightKg()).isEqualByComparingTo(BigDecimal.valueOf(5));
            assertThat(result.photos()).isEmpty();
            verify(auditService).log(eq("BID"), any(), eq("BID_CREATED"), any(), any());
            // Carte : pas d'événement avant l'autorisation Stripe, sinon le voyageur
            // recevrait une proposition abandonnée ou un doublon après le webhook.
            verify(eventPublisher, never()).publishEvent(any(BidCreatedEvent.class));
        }

        @Test
        @DisplayName("grille en vigueur → son id est figé sur le bid à la création")
        void createBid_freezesCurrentGrid() {
            UUID gridId = UUID.randomUUID();
            stubCreateBidHappyPath();
            com.yadony.api.common.commission.CommissionGrid grid = new com.yadony.api.common.commission.CommissionGrid(
                    gridId, java.time.LocalDateTime.MIN, List.of(), java.util.Map.of());
            when(commissionGridService.current()).thenReturn(Optional.of(grid));
            // La réponse du bid créé relit sa grille figée (total expéditeur sous grille).
            when(commissionGridService.require(gridId)).thenReturn(grid);

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getCommissionGridId()).isEqualTo(gridId);
        }

        @Test
        @DisplayName("aucune grille en vigueur → commission_grid_id reste null (chemin hérité)")
        void createBid_noGrid_null() {
            stubCreateBidHappyPath();
            when(commissionGridService.current()).thenReturn(Optional.empty());

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getCommissionGridId()).isNull();
        }

        private void stubCreateBidHappyPath() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
        }

        @Test
        @DisplayName("expéditeur d'une autre devise que l'annonce → bid quand même créé, aucune garde de devise")
        void createBid_senderCurrencyDiffersFromAnnouncement_stillSucceeds() {
            // Le marché est unifié (fil affichant toutes les devises) : un expéditeur peut
            // désormais enchérir sur une annonce publiée dans n'importe quelle devise.
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            // XOF = zone CFA : seul CASH reste disponible côté colis (STRIPE y est
            // structurellement impossible, cf. CurrencyPaymentRails). Sans lien avec
            // la garde de devise retirée ici : l'annonce doit juste l'accepter.
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidResponse result = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequestWithPaymentMethod(BigDecimal.valueOf(5), "CASH"),
                    httpRequest);

            assertThat(result).isNotNull();
            verify(auditService).log(eq("BID"), any(), eq("BID_CREATED"), any(), any());
        }

        @Test
        @DisplayName("le bid porte toujours la devise de l'annonce, jamais celle de l'expéditeur")
        void createBid_alwaysCopiesAnnouncementCurrency_neverSenderCurrency() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            // Le sender lui-même n'a aucune devise résolue nulle part : la garde qui la
            // comparait à celle de l'annonce a disparu, donc rien ne doit plus la lire.

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequestWithPaymentMethod(BigDecimal.valueOf(5), "CASH"),
                    httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getCurrency()).isEqualTo(announcement.getCurrency());
        }

        // C2 : normalisation à l'écriture — un client pas à jour envoie un libellé/code
        // legacy, le bid doit être persisté avec le libellé canonique.
        @Test
        @DisplayName("contentCategory legacy ('Hi-fi') → persisté normalisé ('Téléphone & électronique')")
        void createBid_legacyContentCategory_isNormalizedOnWrite() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidRequest req = new BidRequest(BigDecimal.valueOf(5),
                    "desc", "Hi-fi, Téléphone",
                    "Aminata Diallo", "+221701234567", true, null, null, null, null, null, null);

            BidResponse result = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest);

            assertThat(result.contentCategory()).isEqualTo("Téléphone & électronique");
        }

        @Test
        @DisplayName("poids au-delà des kilos restants → demande créée, aucune place prise avant l'acceptation")
        void createBid_weightExceedsCapacity_isStillCreated_withoutReservingCapacity() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement(); // 20 kg available
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity bid = inv.getArgument(0);
                setId(bid, BID_ID);
                return bid;
            });

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(25)), // 25 > 20
                    httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getWeightKg()).isEqualByComparingTo("25");
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo("20");
        }

        @Test
        @DisplayName("createBid KG_FREE: 10 kg bid on availableKg=1 → bid created (placement check bypassed)")
        void createBid_kgFree_weightExceedsSentinel_allowed() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.KG_FREE);
            announcement.setAvailableKg(BigDecimal.ONE);  // sentinel

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            // 10 kg > availableKg=1, but KG_FREE — must not throw
            assertThatCode(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.TEN),
                    httpRequest)).doesNotThrowAnyException();
        }

        // ── Taille et poids max par colis (route) ───────────────────────────────

        private BidRequest requestWithSize(BigDecimal weight, String itemSize) {
            return new BidRequest(weight, "Vêtements", "CLOTHING",
                    "Aminata Diallo", "+221701234567", true, null, null, null, null, null, null, itemSize);
        }

        private AnnouncementEntity stubSizedTrip(BigDecimal maxKg, ItemSize maxSize) {
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setMaxParcelWeightKg(maxKg);
            announcement.setMaxItemSize(maxSize);
            // Assez de kilos restants : seul le contrôle par colis doit refuser (le poids max, pas la capacité).
            announcement.setAvailableKg(BigDecimal.valueOf(100));
            announcement.setTotalKg(BigDecimal.valueOf(100));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            lenient().when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            lenient().when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
            return announcement;
        }

        @Test
        @DisplayName("25 kg sur un trajet à 20 kg max par colis → 422 parcel-too-heavy, aucun bid enregistré")
        void bid_25kg_onTripMax20_refused_parcelTooHeavy() {
            stubSizedTrip(new BigDecimal("20.00"), null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(BigDecimal.valueOf(25), null), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy");
                    });
            verify(bidRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any(CashBidCreatedEvent.class));
        }

        @Test
        @DisplayName("colis de taille L sur un trajet de taille max M → 422 parcel-too-big")
        void bid_sizeL_onTripMaxM_refused_parcelTooBig() {
            stubSizedTrip(null, ItemSize.M);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(BigDecimal.valueOf(5), "L"), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("parcel-too-big");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("réservation sans taille (ancienne app) sur un trajet avec taille et poids max → acceptée, taille nulle")
        void bid_withoutItemSize_onSizedTrip_accepted() {
            stubSizedTrip(new BigDecimal("20.00"), ItemSize.M);

            BidResponse result = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(BigDecimal.valueOf(5), null), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getItemSize()).isNull();
            assertThat(result.itemSize()).isNull();
        }

        @Test
        @DisplayName("réservation 12 kg avec le constructeur historique (sans taille) → acceptée comme avant")
        void bid_legacyConstructor_accepted() {
            stubSizedTrip(null, null);

            assertThatCode(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(12)), httpRequest)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("1 200 kg sur un trajet route de 1 500 kg → acceptée (tonnes), taille enregistrée en minuscule tolérée")
        void bid_1200kg_onRoadTrip1500_accepted() {
            AnnouncementEntity road = stubSizedTrip(null, ItemSize.XL);
            road.setTransportMode(TransportMode.CAR);
            road.setAvailableKg(new BigDecimal("1500.00"));
            road.setTotalKg(new BigDecimal("1500.00"));

            BidResponse result = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(new BigDecimal("1200"), "xl"), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getWeightKg()).isEqualByComparingTo("1200");
            assertThat(captor.getValue().getItemSize()).isEqualTo(ItemSize.XL);
            assertThat(result.itemSize()).isEqualTo("XL");
        }

        @Test
        @DisplayName("taille égale à la taille max et poids égal au poids max → acceptée (bornes incluses)")
        void bid_atExactLimits_accepted() {
            stubSizedTrip(new BigDecimal("20.00"), ItemSize.M);

            assertThatCode(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(new BigDecimal("20.00"), "M"), httpRequest)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("kilo libre : 25 kg sans poids max → acceptée ; avec 20 kg max → parcel-too-heavy")
        void bid_kgFree_onlyMaxParcelWeightApplies() {
            AnnouncementEntity trip = stubSizedTrip(null, null);
            trip.setCapacityUnit(CapacityUnit.KG_FREE);
            trip.setAvailableKg(BigDecimal.ONE);

            assertThatCode(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(BigDecimal.valueOf(25), null), httpRequest)).doesNotThrowAnyException();

            trip.setMaxParcelWeightKg(new BigDecimal("20.00"));
            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    requestWithSize(BigDecimal.valueOf(25), null), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-heavy"));
        }

        @Test
        @DisplayName("grille seule (sans poids) sur un trajet avec taille max : seule la taille est contrôlée")
        void bid_gridOnly_noWeight_onlySizeChecked() {
            stubSizedTrip(new BigDecimal("20.00"), ItemSize.M);
            BidRequest gridOnly = new BidRequest(null, "Vêtements", "CLOTHING",
                    "Aminata Diallo", "+221701234567", true, null, null, null, null, null,
                    List.of(new BidGridItemRequest(UUID.randomUUID(), 1)), "XL");

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, gridOnly, httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            ex -> assertThat(ex.getErrorCode()).isEqualTo("parcel-too-big"));
        }

        @Test
        @DisplayName("disclaimer non signé → 422 UNPROCESSABLE_ENTITY")
        void createBid_disclaimerNotSigned_throwsUnprocessable() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);

            BidRequest req = new BidRequest(BigDecimal.valueOf(5),
                    "Desc", "CAT", "Recip", "+221", false, null, null, null, null, null, null); // not signed

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("disclaimer-not-signed"));
        }

        @Test
        @DisplayName("bid déjà existant → 409 CONFLICT")
        void createBid_alreadyHasBid_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(true);

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("already-bid"));
        }

        // Recette du 2026-09-09 : une demande carte restée AWAITING_PAYMENT (feuille Stripe
        // fermée sans payer) laissait passer une seconde demande sur le même trajet : deux
        // colis identiques pour l'expéditeur, deux paiements pour le voyageur.
        @Test
        @DisplayName("demande carte impayée sur le trajet → abandonnée (PaymentIntent annulé, bid supprimé) et remplacée")
        void createBid_unpaidCardBidOnSameTrip_isAbandonedThenReplaced() throws Exception {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            BidEntity unpaid = new BidEntity();
            setId(unpaid, UUID.randomUUID());
            unpaid.setStatus(BidStatus.AWAITING_PAYMENT);
            unpaid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            unpaid.setPaymentIntentId("pi_unpaid");

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                    SENDER_ID, ANNOUNCEMENT_ID, BidStatus.AWAITING_PAYMENT))
                    .thenReturn(Optional.of(unpaid));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(
                    SENDER_ID, ANNOUNCEMENT_ID, List.of(BidStatus.PENDING, BidStatus.PAYMENT_ESCROWED,
                            BidStatus.ACCEPTED, BidStatus.NEGOTIATING)))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                if (b.getId() == null) setId(b, BID_ID);
                return b;
            });

            BidResponse result = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequestWithPaymentMethod(BigDecimal.valueOf(5), "CASH"),
                    httpRequest);

            assertThat(result).isNotNull();
            verify(paymentService).cancelPaymentIntent("pi_unpaid");
            assertThat(unpaid.getDeletedAt()).isNotNull();
            verify(bidRepository).save(unpaid);
            verify(auditService).log(eq("BID"), eq(unpaid.getId()), eq("BID_ABANDONED_UNPAID_CARD"),
                    eq(SENDER_ID), any());
            verify(auditService).log(eq("BID"), any(), eq("BID_CREATED"), any(), any());
        }

        @Test
        @DisplayName("demande mobile money en attente de dépôt sur le trajet → 409 already-bid, rien n'est annulé")
        void createBid_awaitingMobileMoneyBidOnSameTrip_throwsConflict() throws Exception {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity awaitingDeposit = new BidEntity();
            setId(awaitingDeposit, UUID.randomUUID());
            awaitingDeposit.setStatus(BidStatus.AWAITING_PAYMENT);
            awaitingDeposit.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                    SENDER_ID, ANNOUNCEMENT_ID, BidStatus.AWAITING_PAYMENT))
                    .thenReturn(Optional.of(awaitingDeposit));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("already-bid"));
            verify(paymentService, never()).cancelPaymentIntent(any());
            assertThat(awaitingDeposit.getDeletedAt()).isNull();
        }

        @Test
        @DisplayName("commande en ligne accordée (prix d'accord posé) en attente de paiement carte → 409 shopping-agreement-pending, rien n'est effacé")
        void createBid_agreedShoppingBidOnSameTrip_throwsConflictAndKeepsIt() throws Exception {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity agreed = new BidEntity();
            setId(agreed, UUID.randomUUID());
            agreed.setStatus(BidStatus.AWAITING_PAYMENT);
            agreed.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            agreed.setParcelKind(ParcelKind.SHOPPING);
            agreed.setNegotiatedGrossEur(new BigDecimal("56.00"));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                    SENDER_ID, ANNOUNCEMENT_ID, BidStatus.AWAITING_PAYMENT))
                    .thenReturn(Optional.of(agreed));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo("shopping-agreement-pending");
                        assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                    });
            verify(paymentService, never()).cancelPaymentIntent(any());
            assertThat(agreed.getDeletedAt()).isNull();
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("prédicat « commande accordée » : SHOPPING + prix d'accord ; sans accord ou colis ordinaire négocié : non")
        void isAgreedShoppingBid() {
            BidEntity shoppingAgreed = new BidEntity();
            shoppingAgreed.setParcelKind(ParcelKind.SHOPPING);
            shoppingAgreed.setNegotiatedGrossEur(BigDecimal.TEN);
            BidEntity shoppingUnpaid = new BidEntity();
            shoppingUnpaid.setParcelKind(ParcelKind.SHOPPING);
            BidEntity standardNegotiated = new BidEntity();
            standardNegotiated.setNegotiatedGrossEur(BigDecimal.TEN);

            assertThat(BidService.isAgreedShoppingBid(shoppingAgreed)).isTrue();
            assertThat(BidService.isAgreedShoppingBid(shoppingUnpaid)).isFalse();
            assertThat(BidService.isAgreedShoppingBid(standardNegotiated)).isFalse();
        }

        @Test
        @DisplayName("PaymentIntent de la demande carte non annulable (déjà autorisé) → 409 already-bid, demande conservée")
        void createBid_unpaidCardBidWhoseIntentCannotBeCancelled_throwsConflictAndKeepsIt() throws Exception {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity unpaid = new BidEntity();
            setId(unpaid, UUID.randomUUID());
            unpaid.setStatus(BidStatus.AWAITING_PAYMENT);
            unpaid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);
            unpaid.setPaymentIntentId("pi_captured");

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.findBySenderIdAndAnnouncementIdAndStatus(
                    SENDER_ID, ANNOUNCEMENT_ID, BidStatus.AWAITING_PAYMENT))
                    .thenReturn(Optional.of(unpaid));
            doThrow(mock(com.stripe.exception.StripeException.class))
                    .when(paymentService).cancelPaymentIntent("pi_captured");

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("already-bid"));
            assertThat(unpaid.getDeletedAt()).isNull();
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("bid sur sa propre annonce → 409 CONFLICT")
        void createBid_ownAnnouncement_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setTravelerId(SENDER_ID); // Same user is the traveler

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("cannot-bid-own-announcement"));
        }

        @Test
        @DisplayName("bid sur trajet dédié sans surplus ouvert → 409 surplus-not-open")
        void createBid_dedicatedTripSurplusNotOpen_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setLinkedPackageRequestId(UUID.randomUUID()); // trajet dédié
            announcement.setSurplusPublished(false);                   // surplus non ouvert

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("surplus-not-open");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("bid sur trajet dédié avec surplus ouvert + poids ≤ capacité → bid créé")
        void createBid_dedicatedTripSurplusOpen_createsBid() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setLinkedPackageRequestId(UUID.randomUUID()); // trajet dédié
            announcement.setSurplusPublished(true);                    // surplus ouvert
            announcement.setReservedKg(BigDecimal.valueOf(5));
            announcement.setAvailableKg(BigDecimal.valueOf(8));         // surplus = 8 kg

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidResponse result = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(8)),
                    httpRequest);

            assertThat(result).isNotNull();
            assertThat(result.weightKg()).isEqualByComparingTo(BigDecimal.valueOf(8));
            verify(bidRepository).save(any(BidEntity.class));
        }

        @Test
        @DisplayName("bid du sender réservé sur son propre trajet dédié (surplus ouvert) → 409 reserved-sender-cannot-bid")
        void createBid_reservedSender_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setLinkedPackageRequestId(UUID.randomUUID()); // trajet dédié
            announcement.setSurplusPublished(true);                    // surplus ouvert
            announcement.setReservedSenderId(SENDER_ID);               // ce sender est le réservé
            announcement.setReservedKg(BigDecimal.valueOf(5));
            announcement.setAvailableKg(BigDecimal.valueOf(8));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(2)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("reserved-sender-cannot-bid");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("trajet complet (FULL) → demande créée : la place se prend à l'acceptation")
        void createBid_announcementFull_isStillCreated() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.FULL);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity bid = inv.getArgument(0);
                setId(bid, BID_ID);
                return bid;
            });

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest);

            verify(bidRepository).save(any(BidEntity.class));
        }

        @Test
        @DisplayName("annonce annulée → 409 announcement-not-active")
        void createBid_announcementCancelled_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.CANCELLED);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("announcement-not-active"));
        }

        @Test
        @DisplayName("date limite de remise passée → 409 handover-deadline-passed, aucun bid créé (FLUTTER-46)")
        void createBid_handoverDeadlinePassed_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setTimezone("Africa/Abidjan");
            announcement.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("handover-deadline-passed");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("annonce DRAFT (brouillon non publié) → 409 CONFLICT, aucun bid créé")
        void createBidOnDraft_rejected() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.DRAFT);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)),
                    httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("announcement-not-active");
                    });
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("IP extraite du header X-Forwarded-For (proxy)")
        void createBid_withForwardedFor_extractsClientIp() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(httpRequest.getHeader("X-Forwarded-For")).thenReturn("203.0.113.1, 198.51.100.2");
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any())).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(5)), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            // Last hop in X-Forwarded-For is used (added by trusted proxy, not spoofable by client)
            assertThat(captor.getValue().getDisclaimerSignedIp()).isEqualTo("198.51.100.2");
        }

        @Test
        @DisplayName("utilisateur sans rôle SENDER → rôle ajouté automatiquement")
        void createBid_userWithoutSenderRole_addsSenderRole() {
            UserEntity sender = new UserEntity();
            sender.setFirebaseUid(SENDER_UID);
            setId(sender, SENDER_ID);
            // No SENDER role

            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(userRepository.save(any())).thenReturn(sender);
            when(bidRepository.save(any())).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(5)), httpRequest);

            assertThat(sender.getRoles()).contains(Role.SENDER);
        }

        /**
         * Le voyageur décide seul, et sans lui la question ne se pose pas : il n'y a
         * plus de garde KYC de plateforme sur la création d'offre. Un expéditeur non
         * vérifié doit donc être refusé par le réglage du voyageur, pas par
         * yadony.kyc.enforce, qui ne gouverne plus que la publication d'annonces.
         */
        @Test
        @DisplayName("expéditeur non vérifié + voyageur exigeant des profils vérifiés → 403 contact-kyc-required")
        void createBid_senderNotVerified_travelerRequiresVerified_throwsForbidden() {
            UserEntity sender = buildSender();
            // kycStatus null par défaut → != VERIFIED
            UserEntity traveler = new UserEntity();
            setId(traveler, TRAVELER_ID);
            traveler.setContactKycOnly(true);
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(5)), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("contact-kyc-required"));
        }

        @Test
        @DisplayName("expéditeur non vérifié + voyageur ouvert aux non vérifiés → offre créée")
        void createBid_senderNotVerified_travelerAcceptsUnverified_createsBid() {
            UserEntity sender = buildSender();
            // kycStatus null par défaut → l'expéditeur n'est PAS vérifié.
            UserEntity traveler = new UserEntity();
            setId(traveler, TRAVELER_ID);
            traveler.setContactKycOnly(false); // le voyageur a levé l'exigence
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidResponse response = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(5)), httpRequest);

            assertThat(response).isNotNull();
            verify(bidRepository).save(any(BidEntity.class));
        }

        @Test
        @DisplayName("paymentMethod=CASH + annonce accepte cash → bid créé avec PaymentMethod.CASH")
        void createBid_cashAccepted_setsCashOnBid() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                                         com.yadony.api.payments.cash.PaymentMethod.CASH));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidRequest cashReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567", true, "CASH", null, null, null, null, null);

            BidResponse result = bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, cashReq, httpRequest);

            assertThat(result.paymentMethod()).isEqualTo("CASH");
            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getPaymentMethod())
                    .isEqualTo(com.yadony.api.payments.cash.PaymentMethod.CASH);

            // Deux événements : une seule notification (CashBidCreatedEvent, jamais BidCreatedEvent)
            // et la description pour la détection automatique d'envoi d'argent.
            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, times(2)).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getAllValues()).noneMatch(BidCreatedEvent.class::isInstance);
            assertThat(eventCaptor.getAllValues())
                    .filteredOn(com.yadony.api.matching.events.BidDescriptionSubmittedEvent.class::isInstance)
                    .singleElement()
                    .satisfies(e -> assertThat(((com.yadony.api.matching.events.BidDescriptionSubmittedEvent) e)
                            .senderId()).isEqualTo(sender.getId()));
            CashBidCreatedEvent cashEvent = eventCaptor.getAllValues().stream()
                    .filter(CashBidCreatedEvent.class::isInstance).map(CashBidCreatedEvent.class::cast)
                    .reduce((a, b) -> { throw new AssertionError("deux CashBidCreatedEvent"); })
                    .orElseThrow();
            // Tâche B2 : plus de repli "Un expéditeur" en dur ici — buildSender() ne pose
            // aucun prénom, l'événement doit porter null (le rendu du repli générique, dans
            // la langue du destinataire, est délégué à NotificationTexts.newBid).
            assertThat(cashEvent.senderFirstName()).isNull();
            // Demande déposée directement : notification « nouvelle demande » inchangée.
            assertThat(cashEvent.negotiated()).isFalse();
            assertThat(cashEvent.commissionDueBy()).isNull();
        }

        @Test
        @DisplayName("paymentMethod=CASH + annonce n'accepte pas cash → 422 UNPROCESSABLE_ENTITY")
        void createBid_cashNotAcceptedByAnnouncement_throwsUnprocessable() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement(); // default = STRIPE only

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);

            BidRequest cashReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567", true, "CASH", null, null, null, null, null);

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, cashReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("cash-not-accepted");
                    });
        }

        @Test
        @DisplayName("paymentMethod=STRIPE + annonce n'accepte pas la carte → 422 card-not-accepted")
        void createBid_stripeNotAcceptedByAnnouncement_throwsUnprocessable() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);

            BidRequest stripeReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567", true, "STRIPE", null, null, null, null, null);

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, stripeReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("card-not-accepted");
                    });
        }

        @Test
        @DisplayName("paymentMethod omis (défaut STRIPE) + annonce cash-only → 422 card-not-accepted")
        void createBid_noPaymentMethodDefaultsToStripe_cashOnlyAnnouncement_throwsUnprocessable() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);

            // paymentMethod = null → défaut STRIPE (comportement existant) → doit être rejeté
            // sur une annonce cash-only, pas silencieusement accepté.
            BidRequest noMethodReq = buildRequest(BigDecimal.valueOf(5));

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, noMethodReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("card-not-accepted");
                    });
        }

        @Test
        @DisplayName("paymentMethod invalide → 422 UNPROCESSABLE_ENTITY")
        void createBid_invalidPaymentMethod_throwsUnprocessable() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);

            BidRequest badReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567", true, "BITCOIN", null, null, null, null, null);

            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, badReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("invalid-payment-method"));
        }

        @Test
        @DisplayName("paymentMethod=STRIPE + annonce en XOF → 422 payment-method-unavailable-for-currency")
        void resolvePaymentMethodFor_stripeOnCfaCurrency_throwsUnprocessable() {
            // La zone CFA n'est pas un pays Stripe Connect : le versement au voyageur y
            // est structurellement impossible (cf. docs/specs/2026-08-19-multidevise-etat-des-lieux.md
            // section 2.5, country_unsupported empirique sur SN). La carte est retirée
            // AVANT card-not-accepted : une annonce XOF a beau accepter STRIPE dans son
            // EnumSet, le rail reste refusé. Testé directement sur resolvePaymentMethodFor
            // pour isoler cette règle des autres gardes de createBid.
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                                         com.yadony.api.payments.cash.PaymentMethod.CASH));

            assertThatThrownBy(() -> bidService.resolvePaymentMethodFor(announcement, "STRIPE"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("payment-method-unavailable-for-currency");
                    });
        }

        @Test
        @DisplayName("paymentMethod=CASH + annonce en XOF → accepté, cash reste le rail commun")
        void createBid_cashOnCfaCurrencyAnnouncement_isAccepted() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));

            assertThat(bidService.resolvePaymentMethodFor(announcement, "CASH"))
                    .isEqualTo(com.yadony.api.payments.cash.PaymentMethod.CASH);
        }

        @Test
        @DisplayName("paymentMethod=WAVE → 422 mobile-money-bid-payment-retired (retiré)")
        void createBid_wave_isRejectedAsRetired() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                                         com.yadony.api.payments.cash.PaymentMethod.WAVE));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidRequest waveReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567",
                    true, "WAVE", "+221771234567", "SN", null, null, null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, waveReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("mobile-money-bid-payment-retired");
                    });
        }

        @Test
        @DisplayName("paymentMethod=WAVE, même si l'annonce l'accepterait → 422 retiré (avant tout autre check)")
        void createBid_waveEvenIfAnnouncementWouldAccept_isRejectedAsRetiredFirst() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement(); // default = STRIPE only, sans importance ici

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidRequest waveReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567",
                    true, "WAVE", "+221771234567", "SN", null, null, null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, waveReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("mobile-money-bid-payment-retired");
                    });
        }

        @Test
        @DisplayName("paymentMethod=ORANGE_MONEY, même sans phone → 422 retiré (avant le check phone)")
        void createBid_orangeMoneyEvenWithoutPhone_isRejectedAsRetiredFirst() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.ORANGE_MONEY));

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidRequest omReq = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567",
                    true, "ORANGE_MONEY", null, "CI", null, null, null); // phoneNumber null

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, omReq, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("mobile-money-bid-payment-retired");
                    });
        }

        @Test
        @DisplayName("createBid GRID → pricingMode GRID + bidGridItems sauvegardés")
        @SuppressWarnings("unchecked")
        void createBid_GRID_saves_grid_items() {
            UserEntity sender = buildSender();
            sender.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED); // passe le filtre contactKycOnly (défaut true)
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setPricingMode(com.yadony.api.matching.PricingMode.MIXED);
            UUID gridItemId = UUID.randomUUID();

            AnnouncementPriceGridItemEntity annGridItem = new AnnouncementPriceGridItemEntity();
            annGridItem.setAnnouncementId(ANNOUNCEMENT_ID);
            annGridItem.setLabel("Valise cabine");
            annGridItem.setUnitPriceNet(new BigDecimal("10.00"));
            annGridItem.setPosition(0);

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any())).thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
            when(annGridItemRepository.findById(gridItemId)).thenReturn(Optional.of(annGridItem));
            when(bidGridItemRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
            lenient().when(ratingRepository.existsByBidIdAndRaterId(any(), any())).thenReturn(false);
            lenient().when(cancellationRepository.findAllByBidId(any())).thenReturn(java.util.List.of());
            lenient().when(userRepository.findById(any())).thenReturn(Optional.of(sender));

            BidRequest req = new BidRequest(
                null,  // weightKg null → GRID mode
                "Mes affaires", "VETEMENTS",
                "Mamadou Diallo", "+221771234567",
                true, "STRIPE",
                null, null,  // phoneNumber, countryCode
                null,        // promoCode
                null,        // photoKeys
                List.of(new BidGridItemRequest(gridItemId, 2))
            );

            BidResponse resp = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest);

            verify(bidGridItemRepository).saveAll(argThat(items -> {
                List<BidGridItemEntity> list = (List<BidGridItemEntity>) items;
                return list.size() == 1
                    && list.get(0).getQuantity() == 2
                    && list.get(0).getLabelSnapshot().equals("Valise cabine");
            }));
            assertThat(resp.pricingMode()).isEqualTo(BidPricingMode.GRID);
        }

        @Test
        @DisplayName("createBid — weightKg null ET gridItems vide → 422")
        void createBid_fails_when_both_weightKg_and_gridItems_absent() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();

            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any())).thenReturn(false);

            BidRequest req = new BidRequest(
                null,                    // weightKg null
                "Test", "CAT",
                "Name", "+33600000000",
                true, "STRIPE",
                null, null,              // phoneNumber, countryCode
                null,                    // promoCode
                null,                    // photoKeys
                List.of()               // gridItems vide
            );

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                    .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        }

        @Test
        @DisplayName("photoKeys présents → attachPhotos appelé")
        void createBid_withPhotoKeys_attachesPhotos() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidRequest req = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "CLOTHING", "Aminata Diallo", "+221701234567", true,
                    null, null, null, null,
                    java.util.List.of("bids/" + SENDER_ID + "/1.jpg"), null);

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest);

            verify(bidPhotoService).attachPhotos(eq(BID_ID), eq(SENDER_ID),
                    eq(java.util.List.of("bids/" + SENDER_ID + "/1.jpg")));
        }

        @Test
        @DisplayName("catégorie refusée par l'annonce → 422 content-type-refused")
        void createBid_refusedCategory_throws422() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            // Reflète l'état réaliste post-C2/post-V171 : refusedTypes est toujours déjà
            // canonique en production (normalisé à l'écriture par AnnouncementService,
            // ou par V171 pour l'historique). Bid ici aussi déjà canonique — cas de base.
            announcement.setRefusedTypes(java.util.List.of("Téléphone & électronique"));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidRequest req = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "Téléphone & électronique", "Aminata Diallo", "+221701234567", true,
                    null, null, null, null, null, null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("content-type-refused"));
        }

        // C2 : reproduit le scénario exact du finding — announcement.refusedTypes déjà
        // normalisé (état réaliste post-fix : V171 ou écriture via AnnouncementService),
        // mais le bid entrant porte encore un libellé/code legacy ("Hi-fi", client pas à
        // jour). Sans la normalisation AVANT assertNotRefused, cette comparaison
        // échouerait à matcher et un refus explicite du voyageur passerait (plus de 422).
        @Test
        @DisplayName("catégorie refusée (déjà canonique) vs bid legacy non normalisé → 422 quand même")
        void createBid_refusedCanonicalCategory_vsLegacyBidCategory_stillThrows422() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setRefusedTypes(java.util.List.of("Téléphone & électronique"));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidRequest req = new BidRequest(BigDecimal.valueOf(5),
                    "Vêtements", "Hi-fi", "Aminata Diallo", "+221701234567", true,
                    null, null, null, null, null, null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID, req, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("content-type-refused"));
        }
    }

    // ─── Valeur estimée du colis (signature du risque de saisie douanière) ─────

    @Nested
    @DisplayName("createBid() — valeur du colis et signature douane")
    class ParcelValueTests {

        @BeforeEach
        void setupHttpRequest() {
            lenient().when(httpRequest.getHeader("X-Forwarded-For")).thenReturn(null);
            lenient().when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        }

        private void stubCreatable(AnnouncementEntity announcement) {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            lenient().when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            lenient().when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
        }

        private BidRequest withParcelValue(String paymentMethod, String parcelValue, Boolean acknowledged) {
            return new BidRequest(BigDecimal.valueOf(5), "Vêtements", "CLOTHING",
                    "Aminata Diallo", "+221701234567", true, paymentMethod, null, null, null, null, null,
                    null, null, null, null, null,
                    parcelValue == null ? null : new BigDecimal(parcelValue), acknowledged);
        }

        private BidEntity savedBid() {
            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            return captor.getValue();
        }

        @SuppressWarnings("unchecked")
        private java.util.Map<String, Object> bidCreatedAudit() {
            ArgumentCaptor<java.util.Map<String, Object>> details = ArgumentCaptor.forClass(java.util.Map.class);
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_CREATED"), eq(SENDER_ID), details.capture());
            return details.getValue();
        }

        @Test
        @DisplayName("valeur > 500 € sans case cochée → 422 customs-risk-not-acknowledged, aucun colis")
        void createBid_highValueWithoutAck_throws422CustomsRiskNotAcknowledged() {
            stubCreatable(buildAnnouncement());

            for (Boolean acknowledged : java.util.Arrays.asList(null, Boolean.FALSE)) {
                assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                        withParcelValue(null, "600", acknowledged), httpRequest))
                        .isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
                            assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                            assertThat(ex.getErrorCode()).isEqualTo("customs-risk-not-acknowledged");
                        });
            }
            verify(bidRepository, never()).save(any());
            verify(auditService, never()).log(any(), any(), eq("BID_CREATED"), any(), any());
        }

        @Test
        @DisplayName("400 000 F CFA cochés → montant, devise du trajet, 609,7961 € et heure de signature enregistrés")
        void createBid_highValueWithAck_savesParcelValueAndAckTimestamp() {
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCurrency("XOF");
            announcement.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            stubCreatable(announcement);
            when(exchangeRateLookup.unitsPerEur("XOF")).thenReturn(new BigDecimal("655.957"));
            LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);

            BidResponse response = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    withParcelValue("CASH", "400000", true), httpRequest);

            BidEntity bid = savedBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("400000");
            assertThat(bid.getParcelValueCurrency()).isEqualTo("XOF").isEqualTo(announcement.getCurrency());
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("609.7961");
            assertThat(bid.getCustomsRiskAcknowledgedAt())
                    .isBetween(before, LocalDateTime.now(ZoneOffset.UTC));
            assertThat(response.parcelValue()).isEqualByComparingTo("400000");
            assertThat(response.parcelValueCurrency()).isEqualTo("XOF");
            assertThat(response.highValueParcel()).isTrue();
            java.util.Map<String, Object> audit = bidCreatedAudit();
            assertThat(audit).containsEntry("parcelValue", "400000 XOF")
                    .containsEntry("customsRiskAcknowledgedAt", bid.getCustomsRiskAcknowledgedAt().toString());
        }

        @Test
        @DisplayName("500 € exactement, case cochée → valeur et signature enregistrées (avertissement à toute valeur)")
        void createBid_lowValueWithAck_savesValueAndAckTimestamp() {
            stubCreatable(buildAnnouncement());

            BidResponse response = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    withParcelValue(null, "500", true), httpRequest);

            BidEntity bid = savedBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("500");
            assertThat(bid.getParcelValueCurrency()).isEqualTo("EUR");
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("500.0000");
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isEqualTo(bid.getDisclaimerSignedAt());
            assertThat(response.parcelValue()).isEqualByComparingTo("500");
            assertThat(response.highValueParcel()).isFalse();
            assertThat(bidCreatedAudit()).containsEntry("parcelValue", "500 EUR")
                    .containsEntry("customsRiskAcknowledgedAt", String.valueOf(bid.getDisclaimerSignedAt()));
        }

        @Test
        @DisplayName("500 € exactement sans case cochée → accepté (seuil strict), aucune signature enregistrée")
        void createBid_exactly500WithoutAck_accepted() {
            stubCreatable(buildAnnouncement());

            BidResponse response = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    withParcelValue(null, "500.00", null), httpRequest);

            BidEntity bid = savedBid();
            assertThat(bid.getParcelValueAmount()).isEqualByComparingTo("500");
            assertThat(bid.getParcelValueEur()).isEqualByComparingTo("500.0000");
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
            assertThat(response.highValueParcel()).isFalse();
        }

        @Test
        @DisplayName("ancienne app sans valeur → colis créé, quatre champs nuls, highValueParcel=false")
        void createBid_noParcelValue_legacyAccepted_fieldsNull() {
            stubCreatable(buildAnnouncement());

            BidResponse response = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    buildRequest(BigDecimal.valueOf(5)), httpRequest);

            BidEntity bid = savedBid();
            assertThat(bid.getParcelValueAmount()).isNull();
            assertThat(bid.getParcelValueCurrency()).isNull();
            assertThat(bid.getParcelValueEur()).isNull();
            assertThat(bid.getCustomsRiskAcknowledgedAt()).isNull();
            assertThat(response.parcelValue()).isNull();
            assertThat(response.parcelValueCurrency()).isNull();
            assertThat(response.highValueParcel()).isFalse();
            assertThat(bidCreatedAudit()).containsEntry("parcelValue", "null")
                    .containsEntry("customsRiskAcknowledgedAt", "null");
            verifyNoInteractions(exchangeRateLookup);
        }

        @Test
        @DisplayName("réponse : valeur, devise et pastille « > 500 € » lues sur l'équivalent euros enregistré")
        void toResponse_exposesParcelValueAndHighFlag() {
            BidEntity high = buildBid();
            high.setParcelValueAmount(new BigDecimal("750.00"));
            high.setParcelValueCurrency("EUR");
            high.setParcelValueEur(new BigDecimal("750.0000"));
            BidEntity threshold = buildBid();
            threshold.setParcelValueAmount(new BigDecimal("500.00"));
            threshold.setParcelValueCurrency("EUR");
            threshold.setParcelValueEur(new BigDecimal("500.0000"));

            BidResponse highResponse = bidService.toResponse(high, buildSender());
            BidResponse thresholdResponse = bidService.toResponse(threshold, buildSender());
            BidResponse legacyResponse = bidService.toResponse(buildBid(), buildSender());

            assertThat(highResponse.parcelValue()).isEqualByComparingTo("750.00");
            assertThat(highResponse.parcelValueCurrency()).isEqualTo("EUR");
            assertThat(highResponse.highValueParcel()).isTrue();
            assertThat(thresholdResponse.parcelValue()).isEqualByComparingTo("500.00");
            assertThat(thresholdResponse.highValueParcel()).isFalse();
            assertThat(legacyResponse.parcelValue()).isNull();
            assertThat(legacyResponse.parcelValueCurrency()).isNull();
            assertThat(legacyResponse.highValueParcel()).isFalse();
        }
    }

    @Nested
    @DisplayName("createBid — MOBILE_MONEY")
    class CreateBidMobileMoney {

        @BeforeEach
        void setupHttpRequest() {
            lenient().when(httpRequest.getHeader("X-Forwarded-For")).thenReturn(null);
            lenient().when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        }

        private AnnouncementEntity xofAnnouncement(UserEntity traveler) {
            AnnouncementEntity a = buildAnnouncement();
            a.setTravelerId(traveler.getId());
            a.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            a.setCurrency("XOF");
            return a;
        }

        private BidEntity pendingBid(AnnouncementEntity a) {
            BidEntity b = buildBid();
            b.setAnnouncementId(a.getId());
            b.setStatus(BidStatus.PENDING);
            return b;
        }

        /** Voyageur au compte de versement actif, dans la même devise que l'annonce XOF —
         *  le seul état qui satisfait à la fois {@link #eurAnnouncement_is422} (zone) et la
         *  nouvelle garde de devise du compte (point 4 de la ronde 1). */
        private UserEntity activeXofTraveler() {
            UserEntity traveler = buildTraveler();
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XOF");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XOF"));
            return traveler;
        }

        @Test
        @DisplayName("voyageur avec compte actif dans la bonne devise, rail activé → bid PENDING MOBILE_MONEY avec numéro payeur normalisé")
        void createsPendingMobileMoneyBid() {
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity sender = buildSender();
            sender.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            UserEntity traveler = activeXofTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            // "+221771234567" est la forme RÉELLE qui peut venir de l'API : le @Pattern du
            // DTO n'autorise aucun espace ("+221 77 123 45 67" ne le passerait jamais — cf.
            // point 9 de la ronde 1). La normalisation observée ici n'est donc que le retrait
            // du '+', jamais d'espaces.
            BidRequest req = new BidRequest(new BigDecimal("5"), "Documents", "documents", "Awa Ndiaye",
                    "+221770000000", true, "MOBILE_MONEY", "+221771234567", "SN", null, null, null);
            bidService.createBid(a.getId(), SENDER_UID, req, httpRequest);

            ArgumentCaptor<BidEntity> saved = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository, atLeastOnce()).save(saved.capture());
            BidEntity bid = saved.getValue();
            assertThat(bid.getPaymentMethod()).isEqualTo(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PENDING);
            assertThat(bid.getMobileMoneyPhone()).isEqualTo("221771234567");
            assertThat(bid.getMobileMoneyCountryCode()).isEqualTo("SN");

            // Le voyageur doit être notifié tout de suite : c'est son geste manuel, pas une
            // autorisation Stripe, qui fait avancer le dossier (même événement que CASH,
            // dont le texte du listener est déjà générique).
            ArgumentCaptor<Object> eventCaptor = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher, atLeastOnce()).publishEvent(eventCaptor.capture());
            assertThat(eventCaptor.getAllValues())
                    .extracting(ev -> ev.getClass().getSimpleName())
                    .contains("CashBidCreatedEvent");
        }

        @Test
        @DisplayName("numéro payeur absent (optionnel à la création) → bid créé sans numéro, pas d'exception")
        void nullPhoneNumber_isAcceptedAsOptional() {
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity sender = buildSender();
            sender.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            UserEntity traveler = activeXofTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });

            BidRequest req = new BidRequest(new BigDecimal("5"), "Documents", "documents", "Awa Ndiaye",
                    "+221770000000", true, "MOBILE_MONEY", null, "SN", null, null, null);
            bidService.createBid(a.getId(), SENDER_UID, req, httpRequest);

            ArgumentCaptor<BidEntity> saved = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository, atLeastOnce()).save(saved.capture());
            assertThat(saved.getValue().getMobileMoneyPhone()).isNull();
            assertThat(saved.getValue().getMobileMoneyCountryCode()).isEqualTo("SN");
        }

        @Test
        @DisplayName("numéro trop court pour Msisdn.normalize mais valide pour le @Pattern du DTO → 422 mobile-money-invalid-phone, pas 500")
        void phoneTooShortForNormalize_is422NotServerError() {
            // "+1234567" : 7 chiffres, passe le @Pattern de BidRequest.phoneNumber
            // (7 à 20 chiffres) mais Msisdn.normalize exige 8 à 15 chiffres — l'écart entre
            // les deux bornes est une entrée que le DTO accepte et que le service doit
            // donc absorber lui-même, sans laisser fuiter l'IllegalArgumentException vers
            // le filet générique (500 + Sentry).
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity sender = buildSender();
            sender.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            UserEntity traveler = activeXofTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));

            BidRequest req = new BidRequest(new BigDecimal("5"), "Documents", "documents", "Awa Ndiaye",
                    "+221770000000", true, "MOBILE_MONEY", "+1234567", "SN", null, null, null);

            assertThatThrownBy(() -> bidService.createBid(a.getId(), SENDER_UID, req, httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(ex.getErrorCode()).isEqualTo("mobile-money-invalid-phone");
                    });
        }

        @Test
        @DisplayName("compte de versement du voyageur dans une autre devise que l'annonce → 422 mobile-money-currency-mismatch")
        void travelerAccountCurrencyMismatch_is422() {
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity traveler = buildTraveler();
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XAF"); // compte activé zone CEMAC
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XAF"));
            AnnouncementEntity a = xofAnnouncement(traveler); // trajet publié en XOF (zone UEMOA)
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.resolvePaymentMethodFor(a, "MOBILE_MONEY"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("mobile-money-currency-mismatch");
        }

        @Test
        @DisplayName("countryCode trop long (colonne à 5 caractères) → violation de bean validation")
        void oversizedCountryCode_failsBeanValidation() {
            BidRequest req = new BidRequest(new BigDecimal("5"), "Documents", "documents", "Awa Ndiaye",
                    "+221770000000", true, "MOBILE_MONEY", "+221771234567", "SENEGAL", null, null, null);
            jakarta.validation.Validator validator =
                    jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator();

            assertThat(validator.validate(req)).isNotEmpty();
        }

        @Test
        @DisplayName("voyageur sans compte mobile money → 422 mobile-money-not-available")
        void travelerWithoutAccount_is422() {
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.resolvePaymentMethodFor(a, "MOBILE_MONEY"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("mobile-money-not-available");
        }

        @Test
        @DisplayName("rail désactivé → 422 mobile-money-disabled avant tout autre contrôle")
        void disabled_is422() {
            lenient().when(pawapayProperties.enabled()).thenReturn(false);
            AnnouncementEntity a = xofAnnouncement(buildTraveler());

            assertThatThrownBy(() -> bidService.resolvePaymentMethodFor(a, "MOBILE_MONEY"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("mobile-money-disabled");
        }

        @Test
        @DisplayName("annonce EUR → 422 payment-method-unavailable-for-currency")
        void eurAnnouncement_is422() {
            // Le voyageur a un compte de versement pleinement configuré et actif (même
            // devise que rien, ici) : la garde de devise doit répondre EN PREMIER pour ce
            // rail (ronde 1, point 7) — jamais « ce voyageur n'accepte pas », qui laisserait
            // croire à tort qu'un autre voyageur EUR pourrait, lui, l'accepter. userRepository
            // n'est donc plus consulté du tout ici (la garde de devise court-circuite avant),
            // d'où l'absence de tout stub dessus.
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            UserEntity traveler = buildTraveler();
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("EUR");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("EUR"));
            AnnouncementEntity a = buildAnnouncement();
            a.setTravelerId(traveler.getId());
            a.setAcceptedPaymentMethods(
                    java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            a.setCurrency("EUR");

            assertThatThrownBy(() -> bidService.resolvePaymentMethodFor(a, "MOBILE_MONEY"))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("payment-method-unavailable-for-currency");

            verifyNoInteractions(userRepository);
        }

        @Test
        @DisplayName("acceptBid générique sur un bid MOBILE_MONEY → 422 mobile-money-accept-endpoint")
        void genericAccept_isRefused() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            BidEntity bid = pendingBid(a);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            when(bidRepository.findByIdForUpdate(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(a.getId())).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(bid.getId(), TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .extracting(e -> ((YadonyBusinessException) e).getErrorCode())
                    .isEqualTo("mobile-money-accept-endpoint");
        }

        @Test
        @DisplayName("cancelBid d'un bid AWAITING_PAYMENT mobile money rend la capacité réservée")
        void cancel_restoresReservedCapacity() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity a = xofAnnouncement(traveler);
            a.setAvailableKg(new BigDecimal("15"));
            BidEntity bid = pendingBid(a);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
            bid.setStatus(BidStatus.AWAITING_PAYMENT);
            bid.setWeightKg(new BigDecimal("5"));
            when(bidRepository.findById(bid.getId())).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            bidService.cancelBid(bid.getId(), TRAVELER_UID);

            assertThat(a.getAvailableKg()).isEqualByComparingTo("20");
            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
        }
    }

    // ─── acceptBid ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("acceptBid()")
    class AcceptBidTests {

        @Test
        @DisplayName("bid valide → accepté + tokens générés + capacité réduite + event")
        void acceptBid_valid_acceptsAndPublishesEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse result = bidService.acceptBid(BID_ID, TRAVELER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
            assertThat(bid.getQrToken()).isNotNull();
            assertThat(bid.getTrackingNumber()).startsWith("DON-");
            assertThat(bid.getTrackingToken()).isNotNull();
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(15));

            ArgumentCaptor<BidAcceptedEvent> captor = ArgumentCaptor.forClass(BidAcceptedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getBidId()).isEqualTo(BID_ID);
        }

        @Test
        @DisplayName("règle de versement figée sur le trajet et le voyageur, avant le passage à ACCEPTED, et auditée")
        void acceptBid_freezesPayoutTriggerBeforeAccepting() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            java.util.List<BidStatus> statusAtFreeze = new java.util.ArrayList<>();
            // Le gel simulé écrit une vraie règle DEPOSIT (pas la valeur par défaut) : la réponse et l'audit
            // doivent relire la règle figée, pas une constante.
            org.mockito.Mockito.doAnswer(inv -> {
                        BidEntity frozen = inv.getArgument(0);
                        statusAtFreeze.add(frozen.getStatus());
                        frozen.freezePayoutTrigger(PayoutTrigger.DEPOSIT, java.time.LocalDateTime.now());
                        return null;
                    })
                    .when(payoutTriggerPolicy).freeze(bid, announcement, traveler);

            BidResponse result = bidService.acceptBid(BID_ID, TRAVELER_UID);

            assertThat(statusAtFreeze).containsExactly(BidStatus.PAYMENT_ESCROWED);
            assertThat(result.payoutTrigger()).isEqualTo("DEPOSIT");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<java.util.Map<String, Object>> payload = ArgumentCaptor.forClass(java.util.Map.class);
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("BID_ACCEPTED"), eq(traveler.getId()), payload.capture());
            assertThat(payload.getValue()).containsEntry("payoutTrigger", "DEPOSIT");
        }

        @Test
        @DisplayName("refus avant le passage à ACCEPTED (capacité) : la règle n'est jamais figée")
        void acceptBid_refused_neverFreezes() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.valueOf(3));
            BidEntity bid = buildBid();
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class);
            org.mockito.Mockito.verifyNoInteractions(payoutTriggerPolicy);
        }

        @Test
        @DisplayName("autorisation carte expirée → 409, demande non acceptée, aucune capacité prise")
        void acceptBid_cardAuthorizationLost_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(paymentService.isCardAuthorizationLost(BID_ID)).thenReturn(true);

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("payment-authorization-expired"));

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PAYMENT_ESCROWED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(20));
            verify(eventPublisher, never()).publishEvent(any(BidAcceptedEvent.class));
            // Refus avant le passage à ACCEPTED : la règle de versement n'est jamais figée.
            org.mockito.Mockito.verifyNoInteractions(payoutTriggerPolicy);
        }

        @Test
        @DisplayName("capacité insuffisante → 409 CONFLICT")
        void acceptBid_insufficientCapacity_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.valueOf(3)); // Less than bid weight (5 kg)

            BidEntity bid = buildBid();
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("capacity-insufficient"));
        }

        @Test
        @DisplayName("pas propriétaire de l'annonce → 403 FORBIDDEN")
        void acceptBid_notOwner_throwsForbidden() {
            UserEntity otherTraveler = new UserEntity();
            setId(otherTraveler, UUID.randomUUID());
            otherTraveler.setFirebaseUid(TRAVELER_UID);

            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(otherTraveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }

        @Test
        @DisplayName("bid non PAYMENT_ESCROWED → 409 CONFLICT")
        void acceptBid_notPending_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED); // Already accepted

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("acceptBid remplit exactement la capacité → annonce passe FULL")
        void acceptBid_fillsCapacity_becomesFulls() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.valueOf(5)); // exact match avec le bid
            BidEntity bid = buildBid(); // weightKg = 5

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.acceptBid(BID_ID, TRAVELER_UID);

            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.FULL);
        }

        @Test
        @DisplayName("annonce IN_PROGRESS → n'accepte plus de colis → 409 CONFLICT")
        void acceptBid_announcementInProgress_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.IN_PROGRESS);
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("announcement-not-accepting"));
        }

        @Test
        @DisplayName("date limite de dépôt passée → acceptation refusée en 409 handover-deadline-passed (FLUTTER-GA)")
        void acceptBid_handoverDeadlinePassed_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setTimezone("Africa/Abidjan");
            announcement.setHandoverDeadline(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(5));
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException ex = (YadonyBusinessException) e;
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(ex.getErrorCode()).isEqualTo("handover-deadline-passed");
                    });
            assertThat(bid.getStatus()).isEqualTo(BidStatus.PAYMENT_ESCROWED);
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("annonce REMOVED_BY_ADMIN → un bid escrowé ne peut plus être accepté → 409 CONFLICT")
        void acceptBid_announcementRemovedByAdmin_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.REMOVED_BY_ADMIN);
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> {
                        YadonyBusinessException y = (YadonyBusinessException) e;
                        assertThat(y.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(y.getErrorCode()).isEqualTo("announcement-not-accepting");
                    });

            verify(bidRepository, never()).save(any());
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("acceptBid — bid hérite de la date limite de dépôt de l'annonce")
        void acceptBid_copiesHandoverWindowFromAnnouncement() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            LocalDateTime start = LocalDate.now().plusDays(5).atTime(16, 0);
            LocalDateTime end   = LocalDate.now().plusDays(5).atTime(18, 0);
            announcement.setHandoverDeadline(end);
            announcement.setPickupAddressLabel("Gare du Nord");
            BidEntity bid = buildBid();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> inv.getArgument(0));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.acceptBid(BID_ID, TRAVELER_UID);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository, atLeastOnce()).save(captor.capture());
            BidEntity saved = captor.getValue();
            assertThat(saved.getHandoverDeadline()).isEqualTo(end);
            assertThat(saved.getHandoverLocation()).isEqualTo("Gare du Nord");
        }
    }

    // ─── acceptBidBySystem ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("acceptBidBySystem()")
    class AcceptBidBySystemTests {

        @Test
        @DisplayName("travelerId propriétaire → accepté sans résolution firebaseUid")
        void acceptBidBySystem_acceptsWithoutFirebaseUid() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            BidResponse response = bidService.acceptBidBySystem(BID_ID, TRAVELER_ID);

            assertThat(response.status()).isEqualTo(BidStatus.ACCEPTED.name());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        @DisplayName("travelerId ne possède pas l'annonce → IllegalStateException")
        void acceptBidBySystem_throwsWhenAnnouncementNotOwnedByTravelerId() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            UUID otherTravelerId = UUID.randomUUID();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.acceptBidBySystem(BID_ID, otherTravelerId))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("travelerId propriétaire mais introuvable en base → IllegalStateException")
        void acceptBidBySystem_throwsWhenTravelerNotFound() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> bidService.acceptBidBySystem(BID_ID, TRAVELER_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Traveler not found: " + TRAVELER_ID);
        }
    }

    // ─── KgFree capacity — acceptance, cancel, and placement ──────────────────

    @Nested
    @DisplayName("KG_FREE capacity")
    class KgFreeCapacityTests {

        /** KG_FREE announcement: availableKg is stored as a small sentinel (e.g. 1).
         *  Accepting a 10 kg bid should NOT throw and should leave availableKg + status untouched. */
        @Test
        @DisplayName("acceptBid KG_FREE: 10 kg bid on availableKg=1 → accepted, no capacity error")
        void acceptBid_kgFree_largeWeightAllowed() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.KG_FREE);
            announcement.setAvailableKg(BigDecimal.ONE);  // sentinel, must stay unchanged
            BidEntity bid = buildBid();
            bid.setWeightKg(BigDecimal.TEN);              // 10 > 1 — would normally be rejected
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatCode(() -> bidService.acceptBid(BID_ID, TRAVELER_UID)).doesNotThrowAnyException();
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        @DisplayName("acceptBid KG_FREE: availableKg unchanged after acceptance (no decrement)")
        void acceptBid_kgFree_doesNotDecrementAvailableKg() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.KG_FREE);
            announcement.setAvailableKg(BigDecimal.ONE);
            BidEntity bid = buildBid();
            bid.setWeightKg(BigDecimal.TEN);
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.acceptBid(BID_ID, TRAVELER_UID);

            // Sentinel must remain at 1 — not decremented, not set to 0
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.ONE);
            // Status must NOT flip to FULL
            assertThat(announcement.getStatus()).isNotEqualTo(AnnouncementStatus.FULL);
        }

        @Test
        @DisplayName("cancelBid KG_FREE: cancelling an accepted bid does NOT re-increment availableKg")
        void cancelBid_kgFree_doesNotReIncrementAvailableKg() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.KG_FREE);
            announcement.setAvailableKg(BigDecimal.ONE);  // sentinel
            BidEntity bid = buildBid();
            bid.setWeightKg(BigDecimal.TEN);
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.cancelBid(BID_ID, SENDER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            // availableKg must remain at sentinel value — not inflated by 10
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.ONE);
        }

        // ── Regression: non-KG_FREE behavior is unchanged ─────────────────────

        @Test
        @DisplayName("regression — SUITCASE_23KG: weight > availableKg → capacity-insufficient")
        void acceptBid_suitcase_weightExceedsCapacity_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.SUITCASE_23KG);
            announcement.setAvailableKg(BigDecimal.valueOf(5));
            BidEntity bid = buildBid();
            bid.setWeightKg(BigDecimal.TEN);  // 10 > 5
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("capacity-insufficient"));
        }

        @Test
        @DisplayName("regression — SUITCASE_23KG: weight == availableKg → accepted, status FULL")
        void acceptBid_suitcase_exactCapacity_becomesFull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setCapacityUnit(CapacityUnit.SUITCASE_23KG);
            announcement.setAvailableKg(BigDecimal.valueOf(5));
            BidEntity bid = buildBid();
            bid.setWeightKg(BigDecimal.valueOf(5));
            bid.setStatus(BidStatus.PAYMENT_ESCROWED);

            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.save(any())).thenReturn(announcement);
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.acceptBid(BID_ID, TRAVELER_UID);

            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.ZERO);
            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.FULL);
        }
    }

    // ─── rejectBid ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("rejectBid()")
    class RejectBidTests {

        @Test
        @DisplayName("bid valide → rejeté + raison enregistrée + event publié")
        void rejectBid_valid_rejectsAndPublishesEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("NO_CAPACITY"));

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
            assertThat(bid.getRejectionReason()).isEqualTo("NO_CAPACITY");

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getBidId()).isEqualTo(BID_ID);
        }

        @Test
        @DisplayName("motif libre (ancienne app) → non conservé : seule la liste fermée est montrée à l'expéditeur")
        void rejectBid_freeTextReason_isDropped() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("appelle-moi au 06 12 34 56 78"));

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
            assertThat(bid.getRejectionReason()).isNull();
        }

        @Test
        @DisplayName("bid WAVE en PENDING → rejectBid réussit sans exception (bypass off-platform)")
        void rejectBid_wavePending_succeeds() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.WAVE);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            assertThatCode(() ->
                bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"))
            ).doesNotThrowAnyException();

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
        }

        @Test
        @DisplayName("bid ORANGE_MONEY en PENDING → rejectBid réussit sans exception (bypass off-platform)")
        void rejectBid_orangeMoneyPending_succeeds() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.ORANGE_MONEY);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            assertThatCode(() ->
                bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"))
            ).doesNotThrowAnyException();

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
        }

        @Test
        @DisplayName("bid MOBILE_MONEY en PENDING → rejectBid réussit sans exception (bypass off-platform)")
        void rejectBid_mobileMoneyPending_succeeds() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            assertThatCode(() ->
                bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"))
            ).doesNotThrowAnyException();

            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
        }

        @Test
        @DisplayName("bid STRIPE en PENDING → rejectBid lève 409 (STRIPE doit être en PAYMENT_ESCROWED)")
        void rejectBid_stripePending_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.STRIPE);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() ->
                bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("raison"))
            ).isInstanceOf(YadonyBusinessException.class)
             .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                     .isEqualTo(HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("bid PAYMENT_ESCROWED rejeté par le voyageur → event rematchEligible=true")
        void rejectBid_onEscrowedBid_publishesRematchEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED par défaut

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"));

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isTrue();
            assertThat(captor.getValue().getAnnouncementId()).isEqualTo(ANNOUNCEMENT_ID);
        }

        @Test
        @DisplayName("bid cash PENDING (off-platform) rejeté → event rematchEligible=false")
        void rejectBid_onOffPlatformPendingBid_publishesNonEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.WAVE);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"));

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }

        /**
         * Revue finale, point 1 (CRITIQUE) : un bid MOBILE_MONEY naît PENDING et n'atteint jamais
         * PAYMENT_ESCROWED (paiement géré par le rail pawaPay, pas par l'escrow carte) — sans
         * MOBILE_MONEY dans isOffPlatformPending, requireBidStatus rendait un 409 et le refus
         * était structurellement impossible. Couvre aussi le second effet (non demandé par le
         * cahier des charges d'origine) : rematchEligible dérive du MÊME booléen, donc un refus
         * mobile money ne doit PAS déclencher de rematch — le colis n'a jamais été payé.
         */
        @Test
        @DisplayName("bid MOBILE_MONEY PENDING (off-platform) rejeté → event rematchEligible=false")
        void rejectBid_onMobileMoneyPendingBid_publishesNonEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("Non compatible"));

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }

        @Test
        @DisplayName("refus depuis PAYMENT_ESCROWED → l'event porte previousStatus=PAYMENT_ESCROWED (statut d'AVANT)")
        void rejectBid_fromEscrowed_eventCarriesPreviousStatusBeforeTransition() {
            BidEntity bid = buildBid(); // PAYMENT_ESCROWED
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("NO_CAPACITY"));

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
            assertThat(captor.getValue().getPreviousStatus()).isEqualTo(BidStatus.PAYMENT_ESCROWED);
        }

        @Test
        @DisplayName("refus d'un bid PENDING hors carte → l'event porte previousStatus=PENDING")
        void rejectBid_fromOffPlatformPending_eventCarriesPreviousStatusBeforeTransition() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);
            bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("NO_CAPACITY"));

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
            assertThat(captor.getValue().getPreviousStatus()).isEqualTo(BidStatus.PENDING);
        }
    }

    // ─── rejectBidBySystem ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("rejectBidBySystem()")
    class RejectBidBySystemTests {

        @Test
        @DisplayName("travelerId propriétaire → rejeté avec raison, sans résolution firebaseUid")
        void rejectBidBySystem_rejectsWithReason() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            BidResponse response = bidService.rejectBidBySystem(
                    BID_ID, TRAVELER_ID, "Poids trop important pour la capacité restante.");

            assertThat(response.status()).isEqualTo(BidStatus.REJECTED.name());
            assertThat(bid.getRejectionReason()).isEqualTo("Poids trop important pour la capacité restante.");
        }

        @Test
        @DisplayName("travelerId ne possède pas l'annonce → IllegalStateException")
        void rejectBidBySystem_throwsWhenAnnouncementNotOwnedByTravelerId() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            UUID otherTravelerId = UUID.randomUUID();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.rejectBidBySystem(BID_ID, otherTravelerId, "raison"))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("travelerId propriétaire mais introuvable en base → IllegalStateException")
        void rejectBidBySystem_throwsWhenTravelerNotFound() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> bidService.rejectBidBySystem(BID_ID, TRAVELER_ID, "raison"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Traveler not found: " + TRAVELER_ID);
        }

        @Test
        @DisplayName("rejet automatisé (système) sur bid PAYMENT_ESCROWED → event rematchEligible=false")
        void rejectBidBySystem_publishesNonEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED par défaut

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());

            bidService.rejectBidBySystem(BID_ID, TRAVELER_ID, "Poids trop important pour la capacité restante.");

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }
    }

    // ─── cancelBySystem ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("cancelBySystem()")
    class CancelBySystemTests {

        private static final String REASON = BidRejectedEvent.REASON_SHOPPING_DEFERRAL_EXPIRED;

        @Test
        @DisplayName("bid ACCEPTED : CANCELLED, audit sans acteur, BidRejectedEvent sans rematch, aucun événement de fiabilité")
        void cancelsAcceptedBidWithoutActorAndPublishesRefundEvent() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.cancelBySystem(BID_ID, REASON);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            verify(bidRepository).lockForUpdate(BID_ID);
            verify(auditService).log("BID", BID_ID, "BID_CANCELLED", null,
                    java.util.Map.of("actor", "SYSTEM", "reason", REASON));
            ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
            verify(eventPublisher).publishEvent(events.capture());
            assertThat(events.getAllValues()).singleElement().isInstanceOfSatisfying(BidRejectedEvent.class, event -> {
                assertThat(event.getReason()).isEqualTo(REASON);
                assertThat(event.getSenderId()).isEqualTo(SENDER_ID);
                assertThat(event.isRematchEligible()).isFalse();
                assertThat(event.getPreviousStatus()).isEqualTo(BidStatus.ACCEPTED);
            });
        }

        @Test
        @DisplayName("trajet encore à venir : les kilos sont rendus ; trajet parti : rien n'est rendu")
        void capacityIsReturnedOnlyWhileTheTripIsStillAhead() {
            AnnouncementEntity ahead = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(ahead));

            bidService.cancelBySystem(BID_ID, REASON);

            assertThat(ahead.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(25));
            verify(announcementRepository).save(ahead);

            AnnouncementEntity departed = buildAnnouncement();
            departed.setDepartureDate(LocalDate.now().minusDays(5));
            departed.setStatus(AnnouncementStatus.IN_PROGRESS);
            BidEntity second = buildBid();
            second.setStatus(BidStatus.ACCEPTED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(second));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(departed));

            bidService.cancelBySystem(BID_ID, REASON);

            assertThat(second.getStatus()).isEqualTo(BidStatus.CANCELLED);
            assertThat(departed.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(20));
            verify(announcementRepository, times(1)).save(any());
        }

        @Test
        @DisplayName("idempotent : colis inconnu ou plus ACCEPTED, rien n'est écrit ni publié")
        void isANoOpWhenTheBidIsGoneOrNotAcceptedAnymore() {
            BidEntity cancelled = buildBid();
            cancelled.setStatus(BidStatus.CANCELLED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(cancelled));

            bidService.cancelBySystem(BID_ID, REASON);

            UUID unknown = UUID.randomUUID();
            when(bidRepository.findById(unknown)).thenReturn(Optional.empty());
            bidService.cancelBySystem(unknown, REASON);

            verify(bidRepository, never()).save(any());
            verify(auditService, never()).log(any(), any(), any(), any(), any());
            verify(eventPublisher, never()).publishEvent(any(Object.class));
        }
    }

    // ─── cancelBid ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("cancelBid()")
    class CancelBidTests {

        @Test
        @DisplayName("bid PENDING annulé → kg NON restitués (only ACCEPTED triggers restore)")
        void cancelBid_pendingBid_cancelsWithoutRestoringKg() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(
                    Optional.of(buildAnnouncement()));

            bidService.cancelBid(BID_ID, SENDER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("cancelBid publie BidRejectedEvent avec reason CANCELLED_BY_SENDER")
        void cancelBid_publishes_BidRejectedEvent_with_CANCELLED_BY_SENDER_reason() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(
                    Optional.of(buildAnnouncement()));

            bidService.cancelBid(BID_ID, SENDER_UID);

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getBidId()).isEqualTo(bid.getId());
            assertThat(captor.getValue().getSenderId()).isEqualTo(bid.getSenderId());
            assertThat(captor.getValue().getReason()).isEqualTo("CANCELLED_BY_SENDER");
        }

        @Test
        @DisplayName("cancelBid publie BidCancelledByParticipantEvent avec le statut d'avant annulation (FLUTTER-E4)")
        void cancelBid_publishesParticipantEvent_withPreviousStatus() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(
                    Optional.of(buildAnnouncement()));

            bidService.cancelBid(BID_ID, SENDER_UID);

            ArgumentCaptor<com.yadony.api.matching.events.BidCancelledByParticipantEvent> captor =
                    ArgumentCaptor.forClass(com.yadony.api.matching.events.BidCancelledByParticipantEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().bidId()).isEqualTo(BID_ID);
            assertThat(captor.getValue().actorId()).isEqualTo(sender.getId());
            assertThat(captor.getValue().byTraveler()).isFalse();
            assertThat(captor.getValue().previousStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        @DisplayName("cancelBid depuis ACCEPTED → BidRejectedEvent ET BidCancelledByParticipantEvent portent previousStatus=ACCEPTED")
        void cancelBid_fromAccepted_bothEventsCarryPreviousStatusBeforeTransition() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));

            bidService.cancelBid(BID_ID, SENDER_UID);

            ArgumentCaptor<BidRejectedEvent> rejected = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(rejected.capture());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            assertThat(rejected.getValue().getPreviousStatus()).isEqualTo(BidStatus.ACCEPTED);
            ArgumentCaptor<com.yadony.api.matching.events.BidCancelledByParticipantEvent> participant =
                    ArgumentCaptor.forClass(com.yadony.api.matching.events.BidCancelledByParticipantEvent.class);
            verify(eventPublisher).publishEvent(participant.capture());
            assertThat(participant.getValue().previousStatus()).isEqualTo(BidStatus.ACCEPTED);
        }

        @Test
        @DisplayName("bid ACCEPTED annulé → kg restitués à l'annonce")
        void cancelBid_acceptedBid_restoresKg() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.cancelBid(BID_ID, SENDER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(25)); // 20+5
            verify(announcementRepository).save(announcement);
        }

        @Test
        @DisplayName("bid ACCEPTED annulé sur annonce FULL → annonce repasse ACTIVE")
        void cancelBid_acceptedBidOnFullAnnouncement_reactivates() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.ZERO);
            announcement.setStatus(AnnouncementStatus.FULL);
            BidEntity bid = buildBid(); // weightKg = 5
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.cancelBid(BID_ID, SENDER_UID);

            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(5));
        }

        /**
         * Revue finale, point 4 (Important) : restoreCapacityIfNeeded gardait deux conditions
         * INDÉPENDANTES (ajout du poids d'un côté, bascule FULL→ACTIVE de l'autre), alors que
         * {@code MobileMoneyBidPaymentService#expire} (tâche 15) utilise une condition COMBINÉE
         * {@code !kgFree && weightKg != null} pour les deux effets à la fois — voir le Javadoc des
         * deux méthodes. Un bid de grille SANS poids (weightKg null, ex. un item de grille par
         * pièce) sur une annonce FULL faisait donc réapparaître l'annonce en ACTIVE alors qu'aucun
         * kilo n'a été rendu : un trajet réellement à zéro kilo disponible redevenait visible en
         * recherche. Après alignement sur expire(), l'annonce reste FULL et rien n'est écrit.
         */
        @Test
        @DisplayName("bid ACCEPTED SANS poids annulé sur annonce FULL → annonce reste FULL (rien n'est rendu)")
        void cancelBid_acceptedBidWithoutWeightOnFullAnnouncement_staysFullBecauseNothingWasReturned() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.ZERO);
            announcement.setStatus(AnnouncementStatus.FULL);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            bid.setWeightKg(null);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.cancelBid(BID_ID, SENDER_UID);

            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.FULL);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.ZERO);
            verify(announcementRepository, never()).save(announcement);
        }

        @Test
        @DisplayName("tiers (ni expéditeur ni voyageur) → 403 FORBIDDEN")
        void cancelBid_notOwner_throwsForbidden() {
            UserEntity otherUser = new UserEntity();
            setId(otherUser, UUID.randomUUID()); // ni SENDER_ID ni TRAVELER_ID
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(otherUser));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(
                    Optional.of(buildAnnouncement())); // travelerId = TRAVELER_ID

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }

        @Test
        @DisplayName("voyageur annule un bid ACCEPTED → autorisé, kg restitués, reason CANCELLED_BY_TRAVELER")
        void cancelBid_traveler_canCancelAcceptedBid() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

            bidService.cancelBid(BID_ID, TRAVELER_UID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(25)); // 20+5
            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getSenderId()).isEqualTo(SENDER_ID);
            assertThat(captor.getValue().getReason()).isEqualTo("CANCELLED_BY_TRAVELER");
        }

        @Test
        @DisplayName("voyageur ne peut pas annuler un bid IN_TRANSIT (verrou D3) → 409 CONFLICT")
        void cancelBid_traveler_inTransit_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
        }

        /** Régression C1 (financier) : un colis ARRIVED est arrivé à destination, le
         *  voyageur a déjà fourni la prestation. Le laisser annulable rouvrait la fenêtre
         *  d'annulation remboursée après l'arrivée — l'expéditeur récupérait son argent
         *  ET pouvait retirer son colis. Le voyageur non plus ne peut plus se désister. */
        @Test
        @DisplayName("régression C1 — expéditeur ne peut pas annuler un bid ARRIVED → 409 CONFLICT")
        void cancelBid_sender_arrived_throwsConflict() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ARRIVED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
            verify(bidRepository, never()).save(any());
            assertThat(bid.getStatus()).isEqualTo(BidStatus.ARRIVED);
        }

        @Test
        @DisplayName("régression C1 — voyageur ne peut pas annuler un bid ARRIVED → 409 CONFLICT")
        void cancelBid_traveler_arrived_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ARRIVED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("bid déjà annulé → 409 CONFLICT, message sans jargon (ni « bid »)")
        void cancelBid_alreadyCancelled_throwsConflict() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, SENDER_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getMessage()).doesNotContainIgnoringCase("bid");
                    });
        }

        @Test
        @DisplayName("bid REJECTED → 409 CONFLICT")
        void cancelBid_alreadyRejected_throwsConflict() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.REJECTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT));
        }

        @Test
        @DisplayName("D2 : colis refusé, absent, expiré ou négociation close → 409 invalid-status, statut inchangé, aucun événement")
        void cancelBid_terminalRefusalStatuses_throwConflict_withoutSideEffects() {
            UserEntity sender = buildSender();
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            for (BidStatus terminal : List.of(BidStatus.PARCEL_REFUSED, BidStatus.NO_SHOW, BidStatus.EXPIRED,
                    BidStatus.NEGOTIATION_CLOSED)) {
                BidEntity bid = buildBid();
                bid.setStatus(terminal);
                when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

                assertThatThrownBy(() -> bidService.cancelBid(BID_ID, SENDER_UID)).as(terminal.name())
                        .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                            assertThat(e.getErrorCode()).isEqualTo("invalid-status");
                        });
                assertThat(bid.getStatus()).isEqualTo(terminal);
            }
            verify(bidRepository, never()).save(any(BidEntity.class));
            verify(eventPublisher, never()).publishEvent(any(Object.class));
            verify(auditService, never()).log(anyString(), any(), anyString(), any(), any());
        }

        @Test
        @DisplayName("voyageur annule un bid ACCEPTED → event rematchEligible=true")
        void cancelBid_byTraveler_onAcceptedBid_publishesRematchEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

            bidService.cancelBid(BID_ID, TRAVELER_UID);

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isTrue();
            assertThat(captor.getValue().getAnnouncementId()).isEqualTo(announcement.getId());
        }

        @Test
        @DisplayName("voyageur annule un bid PAYMENT_ESCROWED → event rematchEligible=true")
        void cancelBid_byTraveler_onEscrowedBid_publishesRematchEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED par défaut

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

            bidService.cancelBid(BID_ID, TRAVELER_UID);

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isTrue();
        }

        @Test
        @DisplayName("expéditeur annule un bid ACCEPTED → event rematchEligible=false")
        void cancelBid_bySender_publishesNonEligibleEvent() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.cancelBid(BID_ID, SENDER_UID);

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }

        @Test
        @DisplayName("voyageur annule un bid PENDING → event rematchEligible=false")
        void cancelBid_byTraveler_onPendingBid_publishesNonEligibleEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

            bidService.cancelBid(BID_ID, TRAVELER_UID);

            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }
    }

    // ─── cancelBidForDeletedSender ─────────────────────────────────────────────
    // Système : l'expéditeur de ce bid a supprimé son compte (AccountFinalizationService).
    // Réutilise le même cœur que cancelBid (refund via BidRejectedEvent, restitution kg),
    // sans firebaseUid/ownership — l'acteur système n'a pas de session live.

    @Nested
    @DisplayName("cancelBidForDeletedSender()")
    class CancelBidForDeletedSenderTests {

        @Test
        @DisplayName("bid PENDING → CANCELLED + BidRejectedEvent, rematchEligible=false")
        void pendingBid_cancelsAndPublishesNonEligibleEvent() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(
                    Optional.of(buildAnnouncement()));

            bidService.cancelBidForDeletedSender(BID_ID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().getBidId()).isEqualTo(BID_ID);
            assertThat(captor.getValue().getSenderId()).isEqualTo(SENDER_ID);
            assertThat(captor.getValue().isRematchEligible()).isFalse();
        }

        @Test
        @DisplayName("l'event porte previousStatus = statut d'AVANT l'annulation (ACCEPTED, puis PENDING)")
        void eventCarriesPreviousStatusBeforeTransition() {
            for (BidStatus before : new BidStatus[] {BidStatus.ACCEPTED, BidStatus.PENDING}) {
                reset(eventPublisher);
                BidEntity bid = buildBid();
                bid.setStatus(before);
                when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
                when(bidRepository.save(any())).thenReturn(bid);
                when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));

                bidService.cancelBidForDeletedSender(BID_ID);

                ArgumentCaptor<BidRejectedEvent> captor = ArgumentCaptor.forClass(BidRejectedEvent.class);
                verify(eventPublisher).publishEvent(captor.capture());
                assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
                assertThat(captor.getValue().getPreviousStatus()).as("avant " + before).isEqualTo(before);
            }
        }

        @Test
        @DisplayName("bid ACCEPTED → kg restitués à l'annonce")
        void acceptedBid_restoresKg() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(bidRepository.save(any())).thenReturn(bid);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.cancelBidForDeletedSender(BID_ID);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.CANCELLED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo(BigDecimal.valueOf(25)); // 20+5
            verify(announcementRepository).save(announcement);
        }

        @Test
        @DisplayName("bid déjà CANCELLED → idempotent, no-op")
        void alreadyCancelled_isNoOp() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            bidService.cancelBidForDeletedSender(BID_ID);

            verify(bidRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("bid REJECTED → idempotent, no-op")
        void rejectedBid_isNoOp() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.REJECTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            bidService.cancelBidForDeletedSender(BID_ID);

            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("bid COMPLETED → idempotent, no-op")
        void completedBid_isNoOp() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.COMPLETED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));

            bidService.cancelBidForDeletedSender(BID_ID);

            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("bid introuvable → no-op silencieux (pas d'exception)")
        void unknownBid_isNoOp() {
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.empty());

            assertThatCode(() -> bidService.cancelBidForDeletedSender(BID_ID))
                    .doesNotThrowAnyException();

            verify(eventPublisher, never()).publishEvent(any());
        }
    }

    // ─── hideBid ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("hideBidForSender()")
    class HideBidTests {

        @Test
        @DisplayName("propriétaire → bid masqué")
        void hideBidForSender_owner_hides() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.hideBidForSender(BID_ID, SENDER_UID);

            assertThat(bid.isDeletedBySender()).isTrue();
        }

        @Test
        @DisplayName("pas propriétaire → 403 FORBIDDEN")
        void hideBidForSender_notOwner_throwsForbidden() {
            UserEntity otherUser = new UserEntity();
            setId(otherUser, UUID.randomUUID());
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(otherUser));

            assertThatThrownBy(() -> bidService.hideBidForSender(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    // ─── confirmPresence ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("confirmPresence()")
    class ConfirmPresenceTests {

        @Test
        @DisplayName("bid accepté → voyageurConfirmed = true")
        void confirmPresence_acceptedBid_setsConfirmed() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.confirmPresence(BID_ID, TRAVELER_UID);

            assertThat(bid.isVoyageurConfirmed()).isTrue();
        }

        @Test
        @DisplayName("bid non ACCEPTED → 409 CONFLICT")
        void confirmPresence_bidNotAccepted_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid(); // status = PAYMENT_ESCROWED (not ACCEPTED)

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.confirmPresence(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("bid-not-accepted"));
        }
    }

    // ─── getMyBids ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("getMyBids → retourne les bids non masqués de l'expéditeur")
    void getMyBids_returnsVisibleBids() {
        UserEntity sender = buildSender();
        BidEntity visibleBid = buildBid();
        BidEntity hiddenBid = buildBid();
        setId(hiddenBid, UUID.randomUUID());
        hiddenBid.setDeletedBySender(true);

        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(bidRepository.findBySenderId(SENDER_ID)).thenReturn(List.of(visibleBid, hiddenBid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));

        List<BidResponse> result = bidService.getMyBids(SENDER_UID);

        assertThat(result).hasSize(1);
    }

    @Test
    @DisplayName("getMyBids → exclut les fils de négociation, ouverts comme clos (FLUTTER-4Q)")
    void getMyBids_excludesNegotiationThreads() {
        UserEntity sender = buildSender();
        BidEntity shipment = buildBid();
        BidEntity openThread = buildBid();
        setId(openThread, UUID.randomUUID());
        openThread.setStatus(BidStatus.NEGOTIATING);
        BidEntity closedThread = buildBid();
        setId(closedThread, UUID.randomUUID());
        closedThread.setStatus(BidStatus.NEGOTIATION_CLOSED);

        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(bidRepository.findBySenderId(SENDER_ID))
                .thenReturn(List.of(shipment, openThread, closedThread));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));

        List<BidResponse> result = bidService.getMyBids(SENDER_UID);

        assertThat(result).extracting(BidResponse::id).containsExactly(shipment.getId());
    }

    @Test
    @DisplayName("getMyBids → l'expéditeur reçoit son numéro de suivi et le téléphone du destinataire, même en attente")
    void getMyBids_senderSeesTrackingNumberAndRecipientPhone() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.PENDING);
        bid.setTrackingNumber("DON-ABCD1234");
        bid.setRecipientPhone("+221700000000");
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(bidRepository.findBySenderId(SENDER_ID)).thenReturn(List.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));

        BidResponse result = bidService.getMyBids(SENDER_UID).get(0);

        assertThat(result.trackingNumber()).isEqualTo("DON-ABCD1234");
        assertThat(result.recipientPhone()).isEqualTo("+221700000000");
    }

    @Test
    @DisplayName("depositedAt : null avant le dépôt (aucune lecture), heure UTC du DEPART ensuite")
    void getBidById_depositedAt_nullBeforeDeposit_departTimeAfter() {
        BidEntity bid = buildBid();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
        java.time.LocalDateTime depart = java.time.LocalDateTime.of(2026, 11, 26, 9, 30);

        bid.setStatus(BidStatus.ACCEPTED);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).depositedAt()).isNull();
        verify(bidRepository, never()).findDepartScannedAt(any());

        bid.setStatus(BidStatus.HANDED_OVER);
        when(bidRepository.findDepartScannedAt(BID_ID)).thenReturn(depart);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).depositedAt())
                .isEqualTo(depart.atOffset(java.time.ZoneOffset.UTC));
    }

    @Test
    @DisplayName("depositedAt d'une liste : une lecture groupée, chaque colis reçoit son DEPART, aucune lecture à l'unité")
    void getMyBids_depositedAt_prefetchedOnce() {
        UserEntity sender = buildSender();
        BidEntity deposited = buildBid();
        deposited.setStatus(BidStatus.IN_TRANSIT);
        BidEntity accepted = buildBid();
        setId(accepted, UUID.randomUUID());
        accepted.setStatus(BidStatus.ACCEPTED);
        java.time.LocalDateTime depart = java.time.LocalDateTime.of(2026, 11, 26, 9, 30);
        BidRepository.DepartScan scan = new BidRepository.DepartScan() {
            public UUID getBidId() { return BID_ID; }
            public java.time.LocalDateTime getScannedAt() { return depart; }
        };
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(bidRepository.findBySenderId(SENDER_ID)).thenReturn(List.of(deposited, accepted));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(bidRepository.findDepartScannedAtByBidIdIn(List.of(BID_ID))).thenReturn(List.of(scan));

        List<BidResponse> result = bidService.getMyBids(SENDER_UID);

        assertThat(result).filteredOn(r -> r.id().equals(BID_ID)).singleElement()
                .extracting(BidResponse::depositedAt).isEqualTo(depart.atOffset(java.time.ZoneOffset.UTC));
        assertThat(result).filteredOn(r -> r.id().equals(accepted.getId())).singleElement()
                .extracting(BidResponse::depositedAt).isNull();
        verify(bidRepository, never()).findDepartScannedAt(any());
    }

    @Test
    @DisplayName("voyageur : téléphone du destinataire masqué jusqu'au retrait, servi à partir de HANDED_OVER")
    void getBidById_traveler_recipientPhoneOnlyAfterHandover() {
        BidEntity bid = buildBid();
        bid.setRecipientPhone("+221700000000");
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        bid.setStatus(BidStatus.PAYMENT_ESCROWED);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).recipientPhone()).isNull();

        bid.setStatus(BidStatus.ACCEPTED);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).recipientPhone()).isNull();

        bid.setStatus(BidStatus.HANDED_OVER);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).recipientPhone()).isEqualTo("+221700000000");
    }

    @Test
    @DisplayName("expéditeur : téléphone du destinataire toujours servi, y compris à ACCEPTED")
    void getBidById_sender_recipientPhoneAlwaysVisible() {
        BidEntity bid = buildBid();
        bid.setRecipientPhone("+221700000000");
        bid.setStatus(BidStatus.ACCEPTED);
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        assertThat(bidService.getBidById(BID_ID, SENDER_UID).recipientPhone()).isEqualTo("+221700000000");
    }

    // ─── contactWindowOpen (FLUTTER-DK) ────────────────────────────────────────

    private void stubGetBid(BidEntity bid) {
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        lenient().when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
        lenient().when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
        lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
    }

    @Test
    @DisplayName("contactWindowOpen : ouvert en transit, pour le voyageur comme pour l'expéditeur")
    void getBidById_contactWindowOpen_inTransit_bothSides() {
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.IN_TRANSIT);
        stubGetBid(bid);

        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).contactWindowOpen()).isTrue();
        assertThat(bidService.getBidById(BID_ID, SENDER_UID).contactWindowOpen()).isTrue();
    }

    @Test
    @DisplayName("contactWindowOpen : livré il y a 2 jours → ouvert ; il y a 3 jours → fermé")
    void getBidById_contactWindowOpen_afterDelivery() {
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.COMPLETED);
        bid.markDelivered(LocalDateTime.now(ZoneOffset.UTC).minusDays(2));
        stubGetBid(bid);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).contactWindowOpen()).isTrue();
        assertThat(bidService.getBidById(BID_ID, SENDER_UID).contactWindowOpen()).isTrue();

        BidEntity old = buildBid();
        old.setStatus(BidStatus.COMPLETED);
        old.markDelivered(LocalDateTime.now(ZoneOffset.UTC).minusDays(3));
        stubGetBid(old);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).contactWindowOpen()).isFalse();
        assertThat(bidService.getBidById(BID_ID, SENDER_UID).contactWindowOpen()).isFalse();
    }

    @Test
    @DisplayName("contactWindowOpen : annulé → fermé")
    void getBidById_contactWindowOpen_cancelled() {
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.CANCELLED);
        stubGetBid(bid);
        assertThat(bidService.getBidById(BID_ID, SENDER_UID).contactWindowOpen()).isFalse();
    }

    // ─── getBidById ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("expéditeur appelle getBidById → confirmationCode visible")
    void getBidById_callerIsSender_showsConfirmationCode() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        bid.setConfirmationCode("654321");
        AnnouncementEntity announcement = buildAnnouncement();

        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        assertThat(result.confirmationCode()).isEqualTo("654321");
    }

    @Test
    @DisplayName("expéditeur : numéro et jeton de suivi visibles dès l'acceptation")
    void getBidById_callerIsSender_seesTrackingNumberAndToken() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setTrackingNumber("DON-ABCD1234");
        bid.setTrackingToken("tok-123");
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        assertThat(result.trackingNumber()).isEqualTo("DON-ABCD1234");
        assertThat(result.trackingToken()).isEqualTo("tok-123");
    }

    /**
     * Feedback FLUTTER-4R : le numéro de suivi est ce que l'expéditeur communique
     * au voyageur à la remise. Le servir au voyageur avant la prise en charge lui
     * permettait de valider la remise sans l'expéditeur.
     */
    @Test
    @DisplayName("voyageur : numéro et jeton de suivi masqués avant la remise")
    void getBidById_callerIsTraveler_beforeHandover_hidesTrackingNumber() {
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.ACCEPTED);
        bid.setTrackingNumber("DON-ABCD1234");
        bid.setTrackingToken("tok-123");
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        BidResponse result = bidService.getBidById(BID_ID, TRAVELER_UID);

        assertThat(result.trackingNumber()).isNull();
        assertThat(result.trackingToken()).isNull();
    }

    @Test
    @DisplayName("voyageur : numéro visible une fois le colis pris en charge, jeton toujours masqué")
    void getBidById_callerIsTraveler_afterHandover_showsTrackingNumber() {
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.HANDED_OVER);
        bid.setTrackingNumber("DON-ABCD1234");
        bid.setTrackingToken("tok-123");
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        BidResponse result = bidService.getBidById(BID_ID, TRAVELER_UID);

        assertThat(result.trackingNumber()).isEqualTo("DON-ABCD1234");
        assertThat(result.trackingToken()).isNull();
    }

    @Test
    @DisplayName("getBidById expose la devise du bid, pas toujours EUR")
    void getBidById_exposesBidCurrency() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        bid.setCurrency("CAD");
        AnnouncementEntity announcement = buildAnnouncement();

        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        assertThat(result.currency()).isEqualTo("CAD");
    }

    @Test
    @DisplayName("expéditeur : net masqué — pricePerKg + totalNetAmountEur null, brut exposé")
    void getBidById_callerIsSender_hidesNet() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        AnnouncementEntity announcement = buildAnnouncement();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
        when(commissionRateResolver.resolve(any(), any())).thenReturn(new BigDecimal("0.12"));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        // L'expéditeur ne reçoit jamais le net : tarif/kg net + total net masqués.
        assertThat(result.pricePerKg()).isNull();
        assertThat(result.totalNetAmountEur()).isNull();
        // Il reçoit le brut (net + commission) : tarif/kg brut + total brut.
        assertThat(result.pricePerKgSenderEur()).isNotNull();
        assertThat(result.totalSenderAmountEur()).isNotNull();
    }

    /**
     * En espèces l'expéditeur remet le brut (net + commission) en main propre au
     * voyageur, et Yadony prélève ensuite la commission sur le solde de celui-ci :
     * c'est donc bien l'expéditeur qui la paie, indirectement, et le voyageur
     * conserve le net. Annoncer le net à l'expéditeur lui sous-estimait la somme à
     * remettre, à l'endroit le plus sensible du parcours.
     */
    @Test
    @DisplayName("espèces : l'expéditeur voit le brut, comme en carte — jamais le net")
    void getBidById_cashBid_senderStillSeesGross() {
        UserEntity sender = buildSender();
        BidEntity bid = buildBid();
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        AnnouncementEntity announcement = buildAnnouncement();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
        when(commissionRateResolver.resolve(any(), any())).thenReturn(new BigDecimal("0.12"));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        // 5 kg × 5 € = 25 € net → 28 € brut à 12 %.
        assertThat(result.totalSenderAmountEur()).isEqualByComparingTo("28.00");
        assertThat(result.pricePerKgSenderEur()).isEqualByComparingTo("5.60");
        assertThat(result.totalNetAmountEur()).isNull();
        assertThat(result.pricePerKg()).isNull();
    }

    /**
     * Le voyageur, lui, doit voir exactement le net qu'il conservera : la commission
     * lui sera prélevée sur son solde.
     */
    @Test
    @DisplayName("espèces : le voyageur voit son net, pas le brut remis par l'expéditeur")
    void getBidById_cashBid_travelerSeesNet() {
        UserEntity traveler = buildTraveler();
        BidEntity bid = buildBid();
        bid.setPaymentMethod(com.yadony.api.payments.cash.PaymentMethod.CASH);
        AnnouncementEntity announcement = buildAnnouncement();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
        when(commissionRateResolver.resolve(any(), any())).thenReturn(new BigDecimal("0.12"));

        BidResponse result = bidService.getBidById(BID_ID, TRAVELER_UID);

        assertThat(result.totalNetAmountEur()).isEqualByComparingTo("25.00");
        assertThat(result.pricePerKg()).isEqualByComparingTo("5");
    }

    /**
     * Bid issu d'une négociation de prix : l'accord figé remplace intégralement le
     * barème du trajet. Le recomposer en « articles de grille + poids × prix/kg »
     * double-comptait les articles (le prix négocié les couvre déjà) et ignorait
     * complètement les articles hors grille — l'expéditeur voyait alors dans
     * « Mes envois » un total différent de celui du fil, et différent encore de ce
     * qui lui serait débité.
     */
    private BidEntity buildNegotiatedBidWithGridItem() {
        BidEntity bid = buildBid();
        bid.setNegotiatedGrossEur(new BigDecimal("45.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.86"));
        bid.setCommissionRate(new BigDecimal("0.05"));
        BidGridItemEntity item = new BidGridItemEntity();
        item.setBidId(BID_ID);
        item.setLabelSnapshot("Valise");
        item.setUnitPriceNetSnapshot(new BigDecimal("30.00"));
        item.setQuantity(1);
        // lenient : le bid PORTE bien cet article, mais l'accord le couvre déjà —
        // le total ne doit justement plus consulter la grille (cf. never() ci-dessous).
        org.mockito.Mockito.lenient()
                .when(bidGridItemRepository.findByBidId(BID_ID)).thenReturn(List.of(item));
        return bid;
    }

    @Test
    @DisplayName("bid négocié : l'expéditeur voit le brut convenu, pas le barème recomposé")
    void getBidById_negotiatedBid_senderSeesTheAgreedGross() {
        UserEntity sender = buildSender();
        BidEntity bid = buildNegotiatedBidWithGridItem();
        AnnouncementEntity announcement = buildAnnouncement();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));

        BidResponse result = bidService.getBidById(BID_ID, SENDER_UID);

        // 45,00 € = l'accord. Le barème recomposé aurait donné (30,00 + 42,86) × 1,05.
        assertThat(result.totalSenderAmountEur()).isEqualByComparingTo("45.00");
        assertThat(result.totalNetAmountEur()).isNull();
        verify(bidGridItemRepository, never()).findByBidId(BID_ID);
    }

    @Test
    @DisplayName("bid négocié : le voyageur voit le net convenu, pas le barème recomposé")
    void getBidById_negotiatedBid_travelerSeesTheAgreedNet() {
        UserEntity traveler = buildTraveler();
        BidEntity bid = buildNegotiatedBidWithGridItem();
        AnnouncementEntity announcement = buildAnnouncement();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        BidResponse result = bidService.getBidById(BID_ID, TRAVELER_UID);

        assertThat(result.totalNetAmountEur()).isEqualByComparingTo("42.86");
    }

    @Test
    @DisplayName("tiers → 403 FORBIDDEN")
    void getBidById_foreignerForbidden() {
        UserEntity stranger = new UserEntity();
        setId(stranger, UUID.randomUUID());
        stranger.setFirebaseUid(SENDER_UID);
        BidEntity bid = buildBid();
        AnnouncementEntity announcement = buildAnnouncement();

        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(stranger));

        assertThatThrownBy(() -> bidService.getBidById(BID_ID, SENDER_UID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(HttpStatus.FORBIDDEN));
    }

    // ─── Déclarations de remise et de livraison (fiche du colis) ──────────────

    @Test
    @DisplayName("declarations : servies à l'expéditeur et au voyageur sur la fiche, telles que le port les rend")
    void getBidById_declarations_servedToBothParties() {
        BidDeclarationsPort port = org.mockito.Mockito.mock(BidDeclarationsPort.class);
        bidService.setDeclarationsPort(port);
        List<com.yadony.api.matching.dto.BidDeclarationResponse> declarations = List.of(
                new com.yadony.api.matching.dto.BidDeclarationResponse(UUID.randomUUID(), "DELIVERY", "PENDING",
                        "TRAVELER", java.time.LocalDateTime.of(2026, 12, 3, 10, 0)));
        when(port.declarationsOf(BID_ID)).thenReturn(declarations);
        BidEntity bid = buildBid();
        bid.setStatus(BidStatus.IN_TRANSIT);
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        assertThat(bidService.getBidById(BID_ID, SENDER_UID).declarations()).isEqualTo(declarations);
        assertThat(bidService.getBidById(BID_ID, TRAVELER_UID).declarations()).isEqualTo(declarations);
        verify(port, times(2)).declarationsOf(BID_ID);
    }

    @Test
    @DisplayName("declarations : sans déclaration (ou port absent), liste vide sur la fiche, jamais null")
    void getBidById_declarations_emptyListWithoutPort() {
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildBid()));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(buildSender()));
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));

        assertThat(bidService.getBidById(BID_ID, SENDER_UID).declarations()).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("declarations : jamais lues pour un tiers (403), une liste de colis ou une réponse sans appelant")
    void declarations_notReadOutsideTheDetailOfAParty() {
        BidDeclarationsPort port = org.mockito.Mockito.mock(BidDeclarationsPort.class);
        bidService.setDeclarationsPort(port);
        UserEntity sender = buildSender();
        UserEntity stranger = new UserEntity();
        setId(stranger, UUID.randomUUID());
        stranger.setFirebaseUid("uid-stranger");
        BidEntity bid = buildBid();
        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(buildAnnouncement()));
        when(userRepository.findByFirebaseUid("uid-stranger")).thenReturn(Optional.of(stranger));
        when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
        when(bidRepository.findBySenderId(SENDER_ID)).thenReturn(List.of(bid));

        assertThatThrownBy(() -> bidService.getBidById(BID_ID, "uid-stranger"))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(bidService.getMyBids(SENDER_UID)).singleElement()
                .extracting(BidResponse::declarations).isNull();
        assertThat(bidService.toResponse(bid, sender).declarations()).isNull();
        assertThat(bidService.toResponse(bid, sender, stranger.getId()).declarations()).isNull();
        verifyNoInteractions(port);
    }

    // ─── getBidsForAnnouncement ────────────────────────────────────────────────

    @Test
    @DisplayName("propriétaire de l'annonce → retourne les bids non masqués")
    void getBidsForAnnouncement_owner_returnsBids() {
        UserEntity traveler = buildTraveler();
        AnnouncementEntity announcement = buildAnnouncement();
        BidEntity visible = buildBid();
        BidEntity hidden = buildBid();
        setId(hidden, UUID.randomUUID());
        hidden.setDeletedByTraveler(true);

        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        when(bidRepository.findByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(List.of(visible, hidden));
        // Les expéditeurs sont résolus en un seul findAllById (plus de findById par bid) ;
        // seuls les bids visibles y participent, d'où la liste réduite à SENDER_ID.
        when(userRepository.findAllById(List.of(SENDER_ID))).thenReturn(List.of());
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

        List<BidResponse> result = bidService.getBidsForAnnouncement(ANNOUNCEMENT_ID, TRAVELER_UID);

        assertThat(result).hasSize(1);
    }

    @Test
    @DisplayName("getBidsForAnnouncement — les expéditeurs sont résolus en une seule requête batch")
    void getBidsForAnnouncement_resolvesSendersInOneBatch() {
        UserEntity traveler = buildTraveler();
        AnnouncementEntity announcement = buildAnnouncement();
        UserEntity sender = buildSender();
        sender.setFirstName("abou");
        UUID otherSenderId = UUID.randomUUID();
        UserEntity otherSender = new UserEntity();
        otherSender.setFirstName("fatou");
        otherSender.setUsername("user1784907069");
        setId(otherSender, otherSenderId);
        BidEntity first = buildBid();                       // senderId = SENDER_ID
        BidEntity second = buildBid();                      // même expéditeur
        setId(second, UUID.randomUUID());
        BidEntity third = buildBid();
        setId(third, UUID.randomUUID());
        third.setSenderId(otherSenderId);

        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        when(bidRepository.findByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(List.of(first, second, third));
        when(userRepository.findAllById(List.of(SENDER_ID, otherSenderId))).thenReturn(List.of(sender, otherSender));

        List<BidResponse> result = bidService.getBidsForAnnouncement(ANNOUNCEMENT_ID, TRAVELER_UID);

        assertThat(result).hasSize(3);
        assertThat(result).extracting(BidResponse::senderName).containsExactly("abou", "abou", "fatou");
        // Un seul aller-retour pour les expéditeurs, dédoublonné : plus de N+1 sur eux
        // (le voyageur de l'annonce reste lu par toResponse, commun à tous ses appelants).
        verify(userRepository, times(1)).findAllById(any());
        verify(userRepository, never()).findById(SENDER_ID);
        verify(userRepository, never()).findById(otherSenderId);
    }

    @Test
    @DisplayName("getBidsForAnnouncement — non propriétaire → 403 FORBIDDEN")
    void getBidsForAnnouncement_notOwner_throwsForbidden() {
        UserEntity otherTraveler = new UserEntity();
        setId(otherTraveler, UUID.randomUUID()); // different UUID, not TRAVELER_ID
        AnnouncementEntity announcement = buildAnnouncement(); // travelerId = TRAVELER_ID

        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(otherTraveler));

        assertThatThrownBy(() -> bidService.getBidsForAnnouncement(ANNOUNCEMENT_ID, TRAVELER_UID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(HttpStatus.FORBIDDEN));
    }

    // ─── rejectBid null request ────────────────────────────────────────────────

    @Test
    @DisplayName("rejectBid avec request null → pas de raison de rejet")
    void rejectBid_nullRequest_noRejectionReason() {
        UserEntity traveler = buildTraveler();
        AnnouncementEntity announcement = buildAnnouncement();
        BidEntity bid = buildBid();

        when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        when(bidRepository.save(any())).thenReturn(bid);
        when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
        when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

        bidService.rejectBid(BID_ID, TRAVELER_UID, null);

        assertThat(bid.getStatus()).isEqualTo(BidStatus.REJECTED);
        assertThat(bid.getRejectionReason()).isNull();
    }

    // ─── hideBidForTraveler ────────────────────────────────────────────────────

    @Nested
    @DisplayName("hideBidForTraveler()")
    class HideBidTravelerTests {

        @Test
        @DisplayName("bid REJECTED → masqué pour le voyageur")
        void hideBidForTraveler_rejectedBid_dismisses() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.REJECTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.hideBidForTraveler(BID_ID, TRAVELER_UID);

            assertThat(bid.isDeletedByTraveler()).isTrue();
        }

        @Test
        @DisplayName("pas propriétaire → 403 FORBIDDEN")
        void hideBidForTraveler_notOwner_throwsForbidden() {
            UserEntity otherUser = new UserEntity();
            setId(otherUser, UUID.randomUUID());
            otherUser.setFirebaseUid(TRAVELER_UID);
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.REJECTED);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(otherUser));

            assertThatThrownBy(() -> bidService.hideBidForTraveler(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }

        @Test
        @DisplayName("bid PENDING (non REJECTED/CANCELLED) → 409 CONFLICT")
        void hideBidForTraveler_activeBid_throwsConflict() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid(); // status = PENDING

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));

            assertThatThrownBy(() -> bidService.hideBidForTraveler(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("invalid-bid-status"));
        }
    }

    @Nested
    @DisplayName("toResponse() — champs cancellation")
    class ToResponseCancellationTests {

        @Test
        @DisplayName("cancellation présente → noShowStatus et contestationDeadline renseignés")
        void toResponse_withCancellation_populatesNoShowFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            OffsetDateTime deadline = OffsetDateTime.now().plusHours(2);
            CancellationEntity cancellation = new CancellationEntity();
            cancellation.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            cancellation.setContestationDeadline(deadline);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.cancellationNoShowStatus()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(resp.contestationDeadline()).isEqualTo(deadline);
        }

        @Test
        @DisplayName("pas de cancellation → champs null")
        void toResponse_withoutCancellation_fieldsAreNull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of());

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.cancellationNoShowStatus()).isNull();
            assertThat(resp.contestationDeadline()).isNull();
        }

        @Test
        @DisplayName("delivery cancellation présente (signalée par le voyageur) → champs delivery no-show renseignés")
        void getBidResponse_exposesDeliveryNoShowStatusWhenPresent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);

            CancellationEntity delivery = new CancellationEntity();
            delivery.setScope(CancellationScope.DELIVERY);
            delivery.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            OffsetDateTime deadline = OffsetDateTime.now().plusHours(24);
            delivery.setContestationDeadline(deadline);
            delivery.setReason("RECIPIENT_NO_SHOW"); // signalé par le voyageur

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID))
                    .thenReturn(java.util.List.of(delivery));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.deliveryNoShowStatus()).isEqualTo("PENDING_CONFIRMATION");
            assertThat(resp.deliveryNoShowContestationDeadline()).isEqualTo(deadline);
            assertThat(resp.deliveryNoShowReportedByTraveler()).isTrue();
        }

        @Test
        @DisplayName("pas de delivery cancellation → champs delivery no-show null")
        void getBidResponse_deliveryNoShowStatusNullWhenNoDeliveryCancellation() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID))
                    .thenReturn(java.util.List.of());

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.deliveryNoShowStatus()).isNull();
            assertThat(resp.deliveryNoShowContestationDeadline()).isNull();
            assertThat(resp.deliveryNoShowReportedByTraveler()).isNull();
        }

        @Test
        @DisplayName("trajet annulé (announcement CANCELLED) → tripCancellationId et rematchStatus renseignés")
        void toResponse_tripCancelled_populatesTripCancellationFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.CANCELLED);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            UUID cancellationId = UUID.randomUUID();
            CancellationEntity cancellation = new CancellationEntity();
            setId(cancellation, cancellationId);
            cancellation.setScope(CancellationScope.HANDOVER);
            cancellation.setReason("Vol annulé"); // texte libre saisi par le voyageur
            cancellation.setRematchStatus("SUGGESTED");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isEqualTo(cancellationId);
            assertThat(resp.tripCancellationRematchStatus()).isEqualTo("SUGGESTED");
        }

        @Test
        @DisplayName("annulation après remise sur annonce ACTIVE → tripCancellationId exposé : "
                + "trajets proposés pour renvoyer le colis une fois récupéré")
        void toResponse_cancelAfterHandover_exposesRematchCancellation() {
            for (String reason : java.util.List.of("SENDER_CANCEL_AFTER_HANDOVER", "TRAVELER_CANCEL_AFTER_HANDOVER")) {
                UserEntity traveler = buildTraveler();
                AnnouncementEntity announcement = buildAnnouncement(); // status = ACTIVE
                BidEntity bid = buildBid();
                bid.setStatus(BidStatus.CANCELLED);

                UUID cancellationId = UUID.randomUUID();
                CancellationEntity cancellation = new CancellationEntity();
                setId(cancellation, cancellationId);
                cancellation.setScope(CancellationScope.HANDOVER);
                cancellation.setReason(reason);
                cancellation.setNoShowStatus(CancellationStatus.CONFIRMED);
                cancellation.setRematchStatus("SUGGESTED");

                when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
                when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
                when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
                when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
                when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

                BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

                assertThat(resp.tripCancellationId()).as(reason).isEqualTo(cancellationId);
                assertThat(resp.tripCancellationRematchStatus()).as(reason).isEqualTo("SUGGESTED");
            }
        }

        @Test
        @DisplayName("bid actif (announcement ACTIVE) avec cancellation no-show → champs trip cancellation null")
        void toResponse_activeAnnouncementWithNoShowCancellation_tripCancellationFieldsAreNull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(); // status = ACTIVE
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            // Cancellation HANDOVER no-show : n'annule pas le trajet, n'ouvre pas droit au rematch.
            CancellationEntity cancellation = new CancellationEntity();
            setId(cancellation, UUID.randomUUID());
            cancellation.setScope(CancellationScope.HANDOVER);
            cancellation.setReason("SENDER_NO_SHOW");
            cancellation.setRematchStatus("NONE");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isNull();
            assertThat(resp.tripCancellationRematchStatus()).isNull();
        }

        @Test
        @DisplayName("régression LEGACY : no-show préexistant PUIS bulk CANCELLED sans CancellationEntity "
                + "(ancien mécanisme de suppression de compte, avant fix) → champs trip cancellation null")
        void toResponse_accountDeletionBulkCancelAfterPreexistingNoShow_tripCancellationFieldsAreNull() {
            UserEntity traveler = buildTraveler();
            // Scénario du reviewer, désormais HISTORIQUE : (1) reportSenderNoShow crée une
            // CancellationEntity HANDOVER (reason=SENDER_NO_SHOW) sur un bid ACCEPTED, l'annonce
            // reste ACTIVE à ce moment-là ; (2) l'ANCIEN AccountDeletionListener (avant le fix
            // account-deletion) basculait l'annonce (et le bid) en CANCELLED via un bulk UPDATE SQL
            // sans créer de nouvelle CancellationEntity. Ce test simule directement l'état DB qui en
            // résultait (toujours possible sur des lignes déjà annulées avant le fix) : la
            // cancellation no-show préexistante ne doit PAS être exposée comme "trajet annulé".
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setStatus(AnnouncementStatus.CANCELLED);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            CancellationEntity noShowCancellation = new CancellationEntity();
            setId(noShowCancellation, UUID.randomUUID());
            noShowCancellation.setScope(CancellationScope.HANDOVER);
            noShowCancellation.setReason("SENDER_NO_SHOW");
            noShowCancellation.setNoShowStatus(CancellationStatus.PENDING_CONFIRMATION);
            noShowCancellation.setRematchStatus("NONE");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(noShowCancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isNull();
            assertThat(resp.tripCancellationRematchStatus()).isNull();
        }

        @Test
        @DisplayName("bid actif sans cancellation → champs trip cancellation null")
        void toResponse_noCancellation_tripCancellationFieldsAreNull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of());

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isNull();
            assertThat(resp.tripCancellationRematchStatus()).isNull();
        }

        @Test
        @DisplayName("bid CANCELLED par le voyageur (reason=BID_CANCELLED_BY_TRAVELER) sur annonce "
                + "ACTIVE → tripCancellationId et rematchStatus renseignés (rematch bid-only)")
        void toResponse_bidCancelledByTraveler_populatesRematchCancellationFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(); // status = ACTIVE
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            UUID cancellationId = UUID.randomUUID();
            CancellationEntity cancellation = new CancellationEntity();
            setId(cancellation, cancellationId);
            cancellation.setScope(CancellationScope.HANDOVER);
            cancellation.setReason("BID_CANCELLED_BY_TRAVELER");
            cancellation.setRematchStatus("SUGGESTED");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isEqualTo(cancellationId);
            assertThat(resp.tripCancellationRematchStatus()).isEqualTo("SUGGESTED");
        }

        @Test
        @DisplayName("bid REJECTED après paiement (reason=BID_REJECTED_AFTER_PAYMENT) sur annonce "
                + "ACTIVE → tripCancellationId et rematchStatus renseignés (rematch bid-only)")
        void toResponse_bidRejectedAfterPayment_populatesRematchCancellationFields() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(); // status = ACTIVE
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.REJECTED);

            UUID cancellationId = UUID.randomUUID();
            CancellationEntity cancellation = new CancellationEntity();
            setId(cancellation, cancellationId);
            cancellation.setScope(CancellationScope.HANDOVER);
            cancellation.setReason("BID_REJECTED_AFTER_PAYMENT");
            cancellation.setRematchStatus("SUGGESTED");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isEqualTo(cancellationId);
            assertThat(resp.tripCancellationRematchStatus()).isEqualTo("SUGGESTED");
        }

        @Test
        @DisplayName("bid CANCELLED avec reason SENDER_NO_SHOW sur annonce ACTIVE → champs null "
                + "(non-régression : ne doit PAS être traité comme rematch bid-only)")
        void toResponse_senderNoShowOnActiveAnnouncement_tripCancellationFieldsAreNull() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement(); // status = ACTIVE
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.CANCELLED);

            CancellationEntity cancellation = new CancellationEntity();
            setId(cancellation, UUID.randomUUID());
            cancellation.setScope(CancellationScope.HANDOVER);
            cancellation.setReason("SENDER_NO_SHOW");
            cancellation.setRematchStatus("NONE");

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(cancellationRepository.findAllByBidId(BID_ID)).thenReturn(java.util.List.of(cancellation));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.tripCancellationId()).isNull();
            assertThat(resp.tripCancellationRematchStatus()).isNull();
        }

        @Test
        @DisplayName("trajet reporté : dernier report et réponse attendue de l'expéditeur")
        void toResponse_rescheduledTrip_exposesTheLatestRescheduleAndPendingDecision() {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            bid.setHandoverDeadline(java.time.LocalDateTime.now().plusDays(3));
            UUID rescheduleId = UUID.randomUUID();
            bid.setPendingRescheduleId(rescheduleId);
            AnnouncementEntity trip = new AnnouncementEntity();
            org.springframework.test.util.ReflectionTestUtils.setField(trip, "id", bid.getAnnouncementId());
            trip.setTravelerId(UUID.randomUUID());
            trip.setDepartureDate(java.time.LocalDate.now().plusDays(4));
            trip.setRescheduleCount(1);
            TripRescheduleEntity reschedule = new TripRescheduleEntity();
            org.springframework.test.util.ReflectionTestUtils.setField(reschedule, "id", rescheduleId);
            reschedule.setReason(TripRescheduleReason.FLIGHT_CANCELLED);
            reschedule.setPreviousDepartureDate(java.time.LocalDate.now().plusDays(1));
            reschedule.setNewDepartureDate(trip.getDepartureDate());
            when(announcementRepository.findById(bid.getAnnouncementId())).thenReturn(Optional.of(trip));
            when(rescheduleRepository.findFirstByAnnouncementIdOrderByCreatedAtDesc(trip.getId()))
                    .thenReturn(Optional.of(reschedule));

            BidResponse resp = bidService.toResponse(bid, buildSender());

            assertThat(resp.reschedule()).isNotNull();
            assertThat(resp.reschedule().reason()).isEqualTo("FLIGHT_CANCELLED");
            assertThat(resp.reschedule().previousDepartureDate()).isEqualTo(java.time.LocalDate.now().plusDays(1));
            assertThat(resp.reschedule().decisionPending()).isTrue();
            assertThat(resp.reschedule().decisionDeadline()).isEqualTo(bid.getHandoverDeadline());
        }

        @Test
        @DisplayName("trajet jamais reporté : aucune requête, pas de report")
        void toResponse_neverRescheduled_skipsTheLookup() {
            BidEntity bid = buildBid();

            BidResponse resp = bidService.toResponse(bid, buildSender());

            assertThat(resp.reschedule()).isNull();
            verifyNoInteractions(rescheduleRepository);
        }

        @Test
        @DisplayName("bidResponseExposesSenderAndTravelerGpPro : GP Pro suit les comptes, Kilo Pro figé à false")
        void bidResponseExposesSenderAndTravelerGpPro() throws Exception {
            UserEntity sender = buildSender();
            sender.setGpPro(true);
            sender.setKiloPro(true);
            UserEntity traveler = buildTraveler();
            traveler.setGpPro(true);
            traveler.setKiloPro(true);
            BidEntity bid = buildBid();
            when(announcementRepository.findById(bid.getAnnouncementId()))
                    .thenReturn(Optional.of(buildAnnouncement()));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            BidResponse resp = bidService.toResponse(bid, sender);

            var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(resp);
            assertThat(json.get("senderGpPro").asBoolean()).isTrue();
            assertThat(json.get("travelerGpPro").asBoolean()).isTrue();
            assertThat(json.get("senderKiloPro").asBoolean()).isFalse();
            assertThat(json.get("travelerKiloPro").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("expéditeur avec prénom ET nom → nom complet dans la réponse")
        void toResponse_senderWithBothNames_abbreviatesLastName() {
            UserEntity sender = buildSender();
            sender.setFirstName("Alice");
            sender.setLastName("Dupont");
            BidEntity bid = buildBid();

            // announcementRepository non stubbed → Optional.empty() → announcement=null → traveler=null
            BidResponse resp = bidService.toResponse(bid, sender);

            // Ce DTO part vers le voyageur, pas vers le back-office : patronyme abrégé.
            assertThat(resp.senderName()).isEqualTo("Alice D.");
        }

        /**
         * Régression signalée en recette : l'écran « Demandes › À traiter » affichait
         * « Expéditeur » pour toute demande dont l'expéditeur n'avait pas renseigné de
         * prénom. buildSenderName rendait null, et le client comblait avec le rôle, si bien
         * que deux demandes de deux personnes différentes portaient le même nom.
         */
        @Test
        @DisplayName("expéditeur sans prénom → username, jamais null")
        void toResponse_senderWithoutFirstName_fallsBackToUsername() {
            UserEntity sender = buildSender();
            sender.setFirstName(null);
            sender.setLastName(null);
            BidEntity bid = buildBid();

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.senderName()).isEqualTo("user1784907068");
        }

        /** Chaîne vide et null doivent se comporter pareil : la base contient les deux. */
        @Test
        @DisplayName("expéditeur au prénom vide → username")
        void toResponse_senderWithBlankFirstName_fallsBackToUsername() {
            UserEntity sender = buildSender();
            sender.setFirstName("   ");
            sender.setLastName("");
            BidEntity bid = buildBid();

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.senderName()).isEqualTo("user1784907068");
        }

        @Test
        @DisplayName("senderAvatarUrl mappé depuis UserEntity")
        void toResponse_senderAvatarUrl_isMapped() {
            UserEntity sender = buildSender();
            sender.setAvatarUrl("https://cdn.example.com/sender.jpg");
            BidEntity bid = buildBid();

            // No announcement → traveler=null → travelerAvatarUrl=null
            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.senderAvatarUrl()).isEqualTo("https://cdn.example.com/sender.jpg");
            assertThat(resp.travelerAvatarUrl()).isNull();
        }

        @Test
        @DisplayName("travelerAvatarUrl mappé depuis UserEntity du voyageur")
        void toResponse_travelerAvatarUrl_isMapped() {
            UserEntity sender = buildSender();
            UserEntity traveler = buildTraveler();
            traveler.setAvatarUrl("https://cdn.example.com/traveler.jpg");
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(traveler));

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.travelerAvatarUrl()).isEqualTo("https://cdn.example.com/traveler.jpg");
        }

        @Test
        @DisplayName("arrivalInstructions dénormalisé depuis l'announcement liée")
        void toResponse_exposesArrivalInstructionsFromAnnouncement() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setArrivalInstructions("Devant la gare, portail nord");
            BidEntity bid = buildBid();

            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.arrivalInstructions()).isEqualTo("Devant la gare, portail nord");
        }

        private void withAddresses(AnnouncementEntity a) {
            a.setPickupAddressLabel("22 Rue du Séminaire, 94550 Chevilly-Larue, France");
            a.setPickupLat(new BigDecimal("48.766700"));
            a.setPickupLng(new BigDecimal("2.350800"));
            a.setDeliveryAddressLabel("ACI 2000, Bamako, Mali");
            a.setDeliveryLat(new BigDecimal("12.636200"));
            a.setDeliveryLng(new BigDecimal("-8.012100"));
        }

        @Test
        @DisplayName("handoverAddress et deliveryAddress servis avec leurs coordonnées depuis le trajet")
        void toResponse_exposesHandoverAndDeliveryAddresses() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            withAddresses(announcement);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.handoverAddress().label())
                    .isEqualTo("22 Rue du Séminaire, 94550 Chevilly-Larue, France");
            assertThat(resp.handoverAddress().lat()).isEqualTo(48.7667);
            assertThat(resp.handoverAddress().lng()).isEqualTo(2.3508);
            assertThat(resp.deliveryAddress().label()).isEqualTo("ACI 2000, Bamako, Mali");
            assertThat(resp.deliveryAddress().lat()).isEqualTo(12.6362);
            assertThat(resp.deliveryAddress().lng()).isEqualTo(-8.0121);
        }

        /** L'adresse de récupération suit la règle du point de retrait : une demande sortie
         *  de la course ne la reçoit plus. Le lieu de remise, lui, reste servi comme
         *  {@code handoverLocation}. */
        @Test
        @DisplayName("deliveryAddress masquée pour un bid REJECTED/CANCELLED/EXPIRED/PARCEL_REFUSED")
        void toResponse_hidesDeliveryAddressForDeadBidStatuses() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            withAddresses(announcement);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            for (BidStatus dead : List.of(BidStatus.REJECTED, BidStatus.CANCELLED,
                    BidStatus.PARCEL_REFUSED, BidStatus.EXPIRED)) {
                BidEntity bid = buildBid();
                bid.setStatus(dead);

                BidResponse resp = bidService.toResponse(bid, sender);

                assertThat(resp.deliveryAddress())
                        .as("deliveryAddress doit être masquée pour un bid %s", dead)
                        .isNull();
                assertThat(resp.handoverAddress()).isNotNull();
            }
        }

        @Test
        @DisplayName("adresses nulles quand le trajet est introuvable")
        void toResponse_addressesNullWithoutAnnouncement() {
            BidResponse resp = bidService.toResponse(buildBid(), buildSender());

            assertThat(resp.handoverAddress()).isNull();
            assertThat(resp.deliveryAddress()).isNull();
        }

        /** Régression I4 : le point de retrait était servi quel que soit le statut du bid.
         *  Un expéditeur dont l'offre a été refusée / annulée / expirée n'a plus de raison
         *  légitime de connaître l'adresse d'arrivée du voyageur. */
        @Test
        @DisplayName("régression I4 — arrivalInstructions masqué pour un bid REJECTED/CANCELLED/EXPIRED/PARCEL_REFUSED")
        void toResponse_hidesArrivalInstructionsForDeadBidStatuses() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setArrivalInstructions("Devant la gare, portail nord");
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            for (BidStatus dead : List.of(BidStatus.REJECTED, BidStatus.CANCELLED,
                    BidStatus.PARCEL_REFUSED, BidStatus.EXPIRED)) {
                BidEntity bid = buildBid();
                bid.setStatus(dead);

                BidResponse resp = bidService.toResponse(bid, sender);

                assertThat(resp.arrivalInstructions())
                        .as("arrivalInstructions doit être masqué pour un bid %s", dead)
                        .isNull();
            }
        }

        /** Régression I4, versant positif : un bid ARRIVED (celui qui a justement besoin
         *  du point de retrait) continue de recevoir les instructions. */
        @Test
        @DisplayName("régression I4 — arrivalInstructions servi pour un bid ARRIVED")
        void toResponse_exposesArrivalInstructionsForArrivedBid() {
            UserEntity sender = buildSender();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setArrivalInstructions("Devant la gare, portail nord");
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ARRIVED);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.arrivalInstructions()).isEqualTo("Devant la gare, portail nord");
        }

        /** Régression I1 : ARRIVED manquait dans PHONE_VISIBLE_STATUSES côté BidService
         *  alors que ConversationService l'avait déjà. Le numéro disparaissait donc en
         *  pleine coordination de retrait, exactement quand on en a besoin. */
        @Test
        @DisplayName("régression I1 — téléphone visible sur un bid ARRIVED")
        void toResponse_phoneVisibleForArrivedBid() {
            UserEntity sender = buildSender();
            sender.setHidePhoneNumber(false);
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ARRIVED);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.senderPhoneAvailable()).isTrue();
            assertThat(resp.recipientPhone()).isEqualTo("+221701234567");
        }

        @Test
        @DisplayName("sender null → senderAvatarUrl null")
        void toResponse_senderNull_avatarUrlNull() {
            BidEntity bid = buildBid();

            BidResponse resp = bidService.toResponse(bid, null);

            assertThat(resp.senderAvatarUrl()).isNull();
        }

        @Test
        @DisplayName("recipientPhone masqué tant que le bid n'est pas accepté (PENDING → null)")
        void toResponse_recipientPhoneHiddenBeforeAcceptance() {
            // PII destinataire (tiers) : ne doit pas fuiter sur une offre PENDING,
            // sinon un voyageur moissonne des numéros via des offres qu'il refuse.
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.recipientPhone()).isNull();
        }

        @Test
        @DisplayName("recipientPhone toujours masqué au voyageur à ACCEPTED (avant retrait, FLUTTER-JT)")
        void toResponse_recipientPhoneHiddenWhenAcceptedBeforeHandover() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.recipientPhone()).isNull();
            // Le contact expéditeur ↔ voyageur, lui, reste ouvert dès l'acceptation.
            assertThat(resp.senderPhoneAvailable()).isTrue();
        }

        @Test
        @DisplayName("recipientPhone révélé au voyageur une fois le colis retiré (HANDED_OVER)")
        void toResponse_recipientPhoneRevealedAfterHandover() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);

            BidResponse resp = bidService.toResponse(bid, sender);

            assertThat(resp.recipientPhone()).isEqualTo("+221701234567");
        }

        private com.yadony.api.matching.reception.BidRecipientLinkEntity recipientLink(
                com.yadony.api.matching.reception.ReceptionLinkStatus status) {
            var link = new com.yadony.api.matching.reception.BidRecipientLinkEntity(BID_ID, UUID.randomUUID());
            if (status != com.yadony.api.matching.reception.ReceptionLinkStatus.PENDING) {
                link.respond(status, java.time.OffsetDateTime.parse("2026-10-05T08:00:00Z"));
            }
            return link;
        }

        @Test
        @DisplayName("destinataire DECLINED, vue voyageur → nom et numéro masqués, recipientDeclined")
        void toResponse_declinedRecipient_travelerView_hidesNameAndPhone() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);
            var link = recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.DECLINED);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(link));
            when(recipientLinkRepository.lastReplacementRequestAt(link))
                    .thenReturn(Optional.of(java.time.LocalDateTime.parse("2026-10-05T09:30:00")));

            BidResponse resp = bidService.toResponse(bid, sender, TRAVELER_ID);

            assertThat(resp.recipientName()).isNull();
            assertThat(resp.recipientPhone()).isNull();
            assertThat(resp.recipientDeclined()).isTrue();
            assertThat(resp.recipientPhoneHidden()).isFalse();
            assertThat(resp.recipientAppStatus()).isNull();
            assertThat(resp.recipientReplacementRequestedAt())
                    .isEqualTo(java.time.OffsetDateTime.parse("2026-10-05T09:30:00Z"));
        }

        @Test
        @DisplayName("suivi du voyageur : servi à l'expéditeur seul, colis pris en charge, détail isolé")
        void toResponse_travelerTracking_senderOnlyWhenCarried() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);
            var view = new com.yadony.api.tracking.dto.TravelerTrackingView(
                    com.yadony.api.tracking.dto.TravelerTrackingView.TrackingStatus.EN_ROUTE,
                    null, 40, "Lyon", java.util.List.of());
            when(travelerTrackingQuery.forSender(eq(bid), any())).thenReturn(view);

            assertThat(bidService.toResponse(bid, sender, SENDER_ID).travelerTracking()).isEqualTo(view);
            assertThat(bidService.toResponse(bid, sender, TRAVELER_ID).travelerTracking()).isNull();

            bid.setStatus(BidStatus.ACCEPTED);
            assertThat(bidService.toResponse(bid, sender, SENDER_ID).travelerTracking()).isNull();
        }

        private UserEntity designatedAccount(String username) {
            UserEntity u = new UserEntity();
            u.setUsername(username);
            UUID id = UUID.randomUUID();
            setId(u, id);
            lenient().when(userRepository.findById(id)).thenReturn(Optional.of(u));
            return u;
        }

        private BidEntity designatedBid(UserEntity account) {
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            bid.setRecipientUserId(account.getId());
            bid.setRecipientName("@" + account.getUsername());
            bid.setRecipientPhone(null);
            return bid;
        }

        @Test
        @DisplayName("recipientIsSender : compte désigné = expéditeur, ou même numéro, jamais le nom seul")
        void recipientIsSender_byIdOrPhone_neverByNameOnly() {
            BidEntity self = buildBid();
            self.setRecipientUserId(SENDER_ID);
            assertThat(bidService.toResponse(self, buildSender(), SENDER_ID).recipientIsSender()).isTrue();

            BidEntity samePhone = buildBid();
            samePhone.setRecipientPhone("06 12 34 56 78");
            assertThat(bidService.toResponse(samePhone, buildSender(), SENDER_ID).recipientIsSender()).isTrue();

            BidEntity nameOnly = buildBid();
            nameOnly.setRecipientName(buildSender().getFirstName());
            nameOnly.setRecipientPhone("+33 7 99 99 99 99");
            assertThat(bidService.toResponse(nameOnly, buildSender(), SENDER_ID).recipientIsSender()).isFalse();
        }

        @Test
        @DisplayName("recipientIsSender : jamais servi au voyageur, aucune lecture Firebase")
        void recipientIsSender_travelerView_alwaysFalse_noFirebase() {
            BidEntity samePhone = buildBid();
            samePhone.setRecipientPhone("+33612345678");
            BidEntity selfId = buildBid();
            selfId.setRecipientUserId(SENDER_ID);
            org.mockito.Mockito.clearInvocations(firebaseContact);

            assertThat(bidService.toResponse(samePhone, buildSender(), TRAVELER_ID).recipientIsSender()).isFalse();
            assertThat(bidService.toResponse(selfId, buildSender(), TRAVELER_ID).recipientIsSender()).isFalse();
            assertThat(bidService.toResponse(samePhone, buildSender(), TRAVELER_ID,
                    bidService.prefetchFor(java.util.List.of(samePhone))).recipientIsSender()).isFalse();
            org.mockito.Mockito.verify(firebaseContact, org.mockito.Mockito.never()).getContact(SENDER_UID);
        }

        @Test
        @DisplayName("recipientIsSender : numéro déclaré de l'expéditeur, à défaut du numéro SMS")
        void recipientIsSender_declaredPhoneFallback() {
            lenient().when(firebaseContact.getContact(SENDER_UID)).thenReturn(
                    new com.yadony.api.auth.FirebaseContactService.Contact(null, null, "+221771234567"));
            BidEntity bid = buildBid();
            bid.setRecipientPhone("+221 77 123 45 67");
            assertThat(bidService.toResponse(bid, buildSender(), SENDER_ID).recipientIsSender()).isTrue();
        }

        @Test
        @DisplayName("recipientIsSender est sérialisé en JSON, même à false")
        void recipientIsSender_serializedInJson() throws Exception {
            BidEntity bid = buildBid();
            bid.setRecipientUserId(SENDER_ID);
            BidResponse resp = bidService.toResponse(bid, buildSender(), SENDER_ID);
            String json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .writeValueAsString(resp);
            assertThat(json).contains("\"recipientIsSender\":true");
        }

        @Test
        @DisplayName("désigné par identifiant, vue expéditeur, lien absent : drapeau et identifiant actuel")
        void designatedByUsername_senderView_noLink_exposesUsername() {
            UserEntity account = designatedAccount("awa.diallo");
            BidEntity bid = designatedBid(account);

            BidResponse resp = bidService.toResponse(bid, buildSender(), SENDER_ID);

            assertThat(resp.recipientDesignatedByUsername()).isTrue();
            assertThat(resp.recipientUsername()).isEqualTo("awa.diallo");
        }

        @Test
        @DisplayName("désigné par identifiant : l'identifiant servi est l'actuel du compte, pas celui du libellé")
        void designatedByUsername_servesCurrentUsername() {
            UserEntity account = designatedAccount("awa.nouveau");
            BidEntity bid = designatedBid(account);
            bid.setRecipientName("@awa.ancien");

            assertThat(bidService.toResponse(bid, buildSender(), SENDER_ID).recipientUsername())
                    .isEqualTo("awa.nouveau");
        }

        @Test
        @DisplayName("désigné par identifiant, lien PENDING ou DECLINED : identifiant servi")
        void designatedByUsername_pendingOrDeclined_exposesUsername() {
            UserEntity account = designatedAccount("awa.diallo");
            BidEntity bid = designatedBid(account);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(
                    recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.PENDING)));
            assertThat(bidService.toResponse(bid, buildSender(), SENDER_ID).recipientUsername())
                    .isEqualTo("awa.diallo");

            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(
                    recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.DECLINED)));
            BidResponse declined = bidService.toResponse(bid, buildSender(), SENDER_ID);
            assertThat(declined.recipientUsername()).isEqualTo("awa.diallo");
            assertThat(declined.recipientDesignatedByUsername()).isTrue();
        }

        @Test
        @DisplayName("désigné par identifiant, lien CONFIRMED : drapeau vrai, identifiant nul")
        void designatedByUsername_confirmed_noUsername() {
            UserEntity account = designatedAccount("awa.diallo");
            BidEntity bid = designatedBid(account);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(
                    recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.CONFIRMED)));

            BidResponse resp = bidService.toResponse(bid, buildSender(), SENDER_ID);

            assertThat(resp.recipientDesignatedByUsername()).isTrue();
            assertThat(resp.recipientUsername()).isNull();
        }

        @Test
        @DisplayName("désigné par identifiant, vue voyageur : jamais de drapeau ni d'identifiant")
        void designatedByUsername_travelerView_neverExposed() {
            UserEntity account = designatedAccount("awa.diallo");
            BidEntity bid = designatedBid(account);

            BidResponse resp = bidService.toResponse(bid, buildSender(), TRAVELER_ID);

            assertThat(resp.recipientDesignatedByUsername()).isFalse();
            assertThat(resp.recipientUsername()).isNull();
        }

        @Test
        @DisplayName("colis par numéro : drapeau faux, identifiant nul")
        void byNumber_notDesignated() {
            BidResponse resp = bidService.toResponse(buildBid(), buildSender(), SENDER_ID);

            assertThat(resp.recipientDesignatedByUsername()).isFalse();
            assertThat(resp.recipientUsername()).isNull();
        }

        @Test
        @DisplayName("destinataire DECLINED, vue expéditeur → tout reste visible")
        void toResponse_declinedRecipient_senderView_seesEverything() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);
            var link = recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.DECLINED);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(link));

            BidResponse resp = bidService.toResponse(bid, sender, SENDER_ID);

            assertThat(resp.recipientName()).isEqualTo(bid.getRecipientName()).isNotNull();
            assertThat(resp.recipientPhone()).isEqualTo("+221701234567");
            assertThat(resp.recipientDeclined()).isFalse();
            assertThat(resp.recipientAppStatus()).isEqualTo("DECLINED");
            assertThat(resp.recipientReplacementRequestedAt()).isNull();
        }

        @Test
        @DisplayName("destinataire CONFIRMED, vue voyageur → inchangé, aucune lecture d'audit")
        void toResponse_confirmedRecipient_travelerView_unchanged() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.IN_TRANSIT);
            var link = recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.CONFIRMED);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(link));

            BidResponse resp = bidService.toResponse(bid, sender, TRAVELER_ID);

            assertThat(resp.recipientName()).isEqualTo(bid.getRecipientName()).isNotNull();
            assertThat(resp.recipientPhone()).isEqualTo("+221701234567");
            assertThat(resp.recipientDeclined()).isFalse();
            assertThat(resp.recipientAppStatus()).isEqualTo("CONFIRMED");
            assertThat(resp.recipientReplacementRequestedAt()).isNull();
            verify(recipientLinkRepository, never()).lastReplacementRequestAt(any());
        }

        @Test
        @DisplayName("destinataire PENDING, vue voyageur → nom et numéro visibles, statut masqué")
        void toResponse_pendingRecipient_travelerView_keepsNameAndPhone() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);
            when(recipientLinkRepository.findByBidId(BID_ID)).thenReturn(Optional.of(
                    recipientLink(com.yadony.api.matching.reception.ReceptionLinkStatus.PENDING)));

            BidResponse resp = bidService.toResponse(bid, sender, TRAVELER_ID);

            assertThat(resp.recipientName()).isNotNull();
            assertThat(resp.recipientPhone()).isEqualTo("+221701234567");
            assertThat(resp.recipientDeclined()).isFalse();
            assertThat(resp.recipientAppStatus()).isNull();
        }
    }

    @Nested
    @DisplayName("refuseParcel()")
    class RefuseParcelTests {

        @Test
        @DisplayName("colis refusé → status PARCEL_REFUSED + event + audit")
        void refuseParcel_valid_setsStatusAndPublishesEvent() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.save(any())).thenReturn(sender);

            BidResponse resp = bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis endommagé", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
            assertThat(bid.getRefusalReason()).isEqualTo("Colis endommagé");
            assertThat(resp).isNotNull();
            verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.ParcelRefusedEvent.class));
        }

        /** Transit facultatif : le scan TRANSIT fermait la fenêtre de refus d'un colis
         *  récupéré. C'est désormais le départ du trajet, comme pour l'annulation. */
        @Test
        @DisplayName("colis récupéré, trajet parti → 409 parcel-refusal-locked")
        void refuseParcel_handedOverAfterDeparture_isLocked() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setDepartureDate(LocalDate.now().minusDays(2));
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.refuseParcel(BID_ID, TRAVELER_UID, "raison", null))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getErrorCode())
                            .isEqualTo("parcel-refusal-locked"));
            assertThat(bid.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
        }

        @Test
        @DisplayName("colis récupéré, trajet pas encore parti → refus accepté")
        void refuseParcel_handedOverBeforeDeparture_isAllowed() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.save(any())).thenReturn(sender);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
        }

        @Test
        @DisplayName("colis payé au dépôt, déposé, transporteur payé → 409 deposit-paid-no-refund, rien ne change")
        void refuseParcel_depositPaid_409() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = depositBid(BidStatus.HANDED_OVER);
            bidService.setDepositPayoutPort(id -> true);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.refuseParcel(BID_ID, TRAVELER_UID, "raison", null))
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(e.getErrorCode()).isEqualTo("deposit-paid-no-refund");
                    });
            assertThat(bid.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
            verify(bidRepository).lockForUpdate(BID_ID);
            verify(bidRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("colis payé au dépôt pas encore déposé (ACCEPTED) → refus permis, remboursé comme avant")
        void refuseParcel_depositBidBeforeScan_allowedAndRefunded() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            UserEntity sender = buildSender();
            BidEntity bid = depositBid(BidStatus.ACCEPTED);
            java.util.List<UUID> asked = new java.util.ArrayList<>();
            bidService.setDepositPayoutPort(id -> asked.add(id));

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.save(any())).thenReturn(sender);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
            assertThat(asked).isEmpty();
            verify(eventPublisher).publishEvent(any(com.yadony.api.matching.events.ParcelRefusedEvent.class));
        }

        @Test
        @DisplayName("colis payé au dépôt, déposé, aucun argent versé (espèces) → refus permis comme avant")
        void refuseParcel_depositedNotPaid_allowed() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            UserEntity sender = buildSender();
            BidEntity bid = depositBid(BidStatus.HANDED_OVER);
            bidService.setDepositPayoutPort(id -> false);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(bidRepository.save(any())).thenReturn(bid);
            when(userRepository.save(any())).thenReturn(sender);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
        }

        @Test
        @DisplayName("annulation d'un colis payé au dépôt, déposé, transporteur payé → 409 deposit-paid-no-refund")
        void cancelBid_depositPaid_409() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = depositBid(BidStatus.HANDED_OVER);
            bidService.setDepositPayoutPort(id -> true);

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.cancelBid(BID_ID, TRAVELER_UID))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("deposit-paid-no-refund"));
            assertThat(bid.getStatus()).isEqualTo(BidStatus.HANDED_OVER);
            verify(eventPublisher, never()).publishEvent(any());
        }

        private BidEntity depositBid(BidStatus status) {
            BidEntity bid = buildBid();
            bid.setStatus(status);
            org.springframework.test.util.ReflectionTestUtils.setField(bid, "payoutTrigger",
                    com.yadony.api.matching.PayoutTrigger.DEPOSIT);
            org.springframework.test.util.ReflectionTestUtils.setField(bid, "payoutTriggerFrozenAt",
                    java.time.LocalDateTime.now());
            return bid;
        }

        @Test
        @DisplayName("PROD-15 : refus du seul colis d'un trajet FULL avant départ → kilos rendus, trajet ACTIVE")
        void refuseParcel_onFullTripBeforeDeparture_releasesCapacityAndReopens() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.ZERO);
            announcement.setStatus(AnnouncementStatus.FULL);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "content_mismatch", "https://photo.jpg");

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo("5");
            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
            verify(announcementRepository).save(announcement);
        }

        @Test
        @DisplayName("PROD-15 : refus d'un colis remis, trajet ACTIVE avant départ → kilos rendus")
        void refuseParcel_handedOverBeforeDeparture_releasesCapacity() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setAvailableKg(BigDecimal.valueOf(15));
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "content_mismatch", null);

            assertThat(announcement.getAvailableKg()).isEqualByComparingTo("20");
            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        }

        @Test
        @DisplayName("PROD-15 : refus d'un colis accepté après le départ → aucun kilo rendu, statut du trajet intact")
        void refuseParcel_acceptedAfterDeparture_doesNotReleaseCapacity() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            announcement.setDepartureDate(LocalDate.now().minusDays(2));
            announcement.setAvailableKg(BigDecimal.ZERO);
            announcement.setStatus(AnnouncementStatus.IN_PROGRESS);
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "content_mismatch", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
            assertThat(announcement.getAvailableKg()).isEqualByComparingTo("0");
            assertThat(announcement.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
            verify(announcementRepository, never()).save(any());
        }

        @Test
        @DisplayName("status invalide → 422")
        void refuseParcel_invalidStatus_throwsUnprocessable() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.PENDING);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            assertThatThrownBy(() -> bidService.refuseParcel(BID_ID, TRAVELER_UID, "raison", null))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        }

        @Test
        @DisplayName("avec photo URL → photo stockée dans bid")
        void refuseParcel_withPhotoUrl_storesPhotoUrl() {
            UserEntity traveler = buildTraveler();
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.HANDED_OVER);

            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.empty());
            when(bidRepository.save(any())).thenReturn(bid);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "raison", "https://photo.jpg");

            assertThat(bid.getRefusalPhotoUrl()).isEqualTo("https://photo.jpg");
        }
    }

    @Nested
    @DisplayName("entités introuvables (orElseThrow lambdas)")
    class NotFoundTests {

        @Test
        @DisplayName("acceptBid — bid introuvable → 404")
        void acceptBid_bidNotFound_throwsNotFound() {
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("acceptBid — annonce introuvable → 404")
        void acceptBid_announcementNotFound_throwsNotFound() {
            BidEntity bid = buildBid();
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> bidService.acceptBid(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("getBidById — bid introuvable → 404")
        void getBidById_bidNotFound_throwsNotFound() {
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> bidService.getBidById(BID_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("getBidsForAnnouncement — annonce introuvable → 404")
        void getBidsForAnnouncement_announcementNotFound_throwsNotFound() {
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> bidService.getBidsForAnnouncement(ANNOUNCEMENT_ID, TRAVELER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }

        @Test
        @DisplayName("createBid — utilisateur introuvable → 404")
        void createBid_userNotFound_throwsNotFound() {
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> bidService.createBid(
                    ANNOUNCEMENT_ID, SENDER_UID, buildRequest(BigDecimal.valueOf(5)), httpRequest))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND));
        }
    }

    @Nested
    @DisplayName("assertSenderOwnsBid()")
    class AssertSenderOwnsBidTests {

        @Test
        @DisplayName("expéditeur propriétaire → pas d'exception")
        void assertSenderOwnsBid_ownerMatches_noException() {
            UserEntity sender = buildSender();
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));

            bidService.assertSenderOwnsBid(BID_ID, SENDER_UID);
        }

        @Test
        @DisplayName("autre utilisateur → 403")
        void assertSenderOwnsBid_notOwner_throwsForbidden() {
            UserEntity other = new UserEntity();
            setId(other, UUID.randomUUID());
            other.setFirebaseUid(SENDER_UID);
            BidEntity bid = buildBid();

            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(other));

            assertThatThrownBy(() -> bidService.assertSenderOwnsBid(BID_ID, SENDER_UID))
                    .isInstanceOf(YadonyBusinessException.class)
                    .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    @Test
    @DisplayName("getTravelerBids() → chaque colis porte l'EXPÉDITEUR réel, pas le voyageur connecté")
    void getTravelerBids_mapsRealSender_notTraveler() {
        UserEntity traveler = buildTraveler();
        traveler.setFirstName("drissa");
        UserEntity sender = buildSender();
        sender.setFirstName("abou");
        BidEntity bid = buildBid(); // senderId = SENDER_ID

        when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(traveler));
        // L'ensemble exclu est figé et non `any()` : c'est la seule des trois surfaces
        // voyageur qui filtre en SQL, et l'oubli du paramètre y laissait fuiter les fils.
        when(bidRepository.findByTravelerIdFiltered(eq(TRAVELER_ID), isNull(), isNull(), isNull(),
                eq(BidStatus.NEGOTIATION_STATUSES), any()))
                .thenReturn(new PageImpl<>(List.of(bid)));
        when(userRepository.findAllById(any())).thenReturn(List.of(sender));

        Page<BidResponse> page = bidService.getTravelerBids(TRAVELER_UID, null, null, null, 0, 20);

        BidResponse row = page.getContent().get(0);
        assertThat(row.senderId()).isEqualTo(SENDER_ID);
        // Avant le fix, toResponse recevait `traveler` → senderName aurait été "drissa".
        assertThat(row.senderName()).isEqualTo("abou");
    }

    // ─── Supplément de prix à la remise ─────────────────────────────────────────

    @Nested
    @DisplayName("supplément de prix")
    class SupplementTests {

        private final BidSupplementSummaryPort port = org.mockito.Mockito.mock(BidSupplementSummaryPort.class);

        private com.yadony.api.matching.dto.BidSupplementResponse supplement(boolean forSender) {
            return new com.yadony.api.matching.dto.BidSupplementResponse(UUID.randomUUID(), "PAID", "STRIPE", "EUR",
                    forSender ? null : new BigDecimal("10.00"), forSender ? null : new BigDecimal("1.00"),
                    new BigDecimal("11.00"), "GRID_ITEM", null, "Téléphone", "https://signed", null, null, null, false);
        }

        private BidEntity stubAcceptedBid(UserEntity caller) {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(caller.getFirebaseUid())).thenReturn(Optional.of(caller));
            lenient().when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(buildSender()));
            lenient().when(userRepository.findById(TRAVELER_ID)).thenReturn(Optional.of(buildTraveler()));
            bidService.setSupplementSummaryPort(port);
            return bid;
        }

        @Test
        @DisplayName("voyageur : supplément, droit de demander et totaux avec le supplément payé")
        void traveler_seesSupplementAndTotalsWithThePaidSupplement() {
            BidEntity bid = stubAcceptedBid(buildTraveler());
            when(port.view(eq(bid), any(), eq(TRAVELER_ID), any()))
                    .thenReturn(new BidSupplementView(supplement(false), true, new BigDecimal("11.00"), new BigDecimal("10.00")));

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.supplement().netAmount()).isEqualByComparingTo("10.00");
            assertThat(resp.supplementRequestAllowed()).isTrue();
            // 5 kg × 5 € = 25 € (sans taux résolu, brut = net) ; inchangés pour les anciennes apps.
            assertThat(resp.totalSenderAmountEur()).isEqualByComparingTo("25.00");
            assertThat(resp.totalNetAmountEur()).isEqualByComparingTo("25.00");
            assertThat(resp.totalSenderAmountWithSupplementEur()).isEqualByComparingTo("36.00");
            assertThat(resp.totalNetAmountWithSupplementEur()).isEqualByComparingTo("35.00");
        }

        @Test
        @DisplayName("expéditeur : jamais le net, même avec un supplément payé")
        void sender_neverSeesTheNet_evenWithAPaidSupplement() {
            BidEntity bid = stubAcceptedBid(buildSender());
            when(port.view(eq(bid), any(), eq(SENDER_ID), any()))
                    .thenReturn(new BidSupplementView(supplement(true), false, new BigDecimal("11.00"), new BigDecimal("10.00")));

            BidResponse resp = bidService.getBidById(BID_ID, SENDER_UID);

            assertThat(resp.supplement().netAmount()).isNull();
            assertThat(resp.supplementRequestAllowed()).isFalse();
            assertThat(resp.totalSenderAmountWithSupplementEur()).isEqualByComparingTo("36.00");
            assertThat(resp.totalNetAmountEur()).isNull();
            assertThat(resp.totalNetAmountWithSupplementEur()).isNull();
        }

        @Test
        @DisplayName("sans supplément payé : totaux « avec supplément » nuls")
        void withoutPaidSupplement_totalsWithSupplementAreNull() {
            BidEntity bid = stubAcceptedBid(buildTraveler());
            when(port.view(eq(bid), any(), eq(TRAVELER_ID), any())).thenReturn(BidSupplementView.NONE);

            BidResponse resp = bidService.getBidById(BID_ID, TRAVELER_UID);

            assertThat(resp.supplement()).isNull();
            assertThat(resp.supplementRequestAllowed()).isFalse();
            assertThat(resp.totalSenderAmountWithSupplementEur()).isNull();
            assertThat(resp.totalNetAmountWithSupplementEur()).isNull();
        }

        /** Les chemins voyageur passent son id : sans lui, supplementRequestAllowed restait faux. */
        private void verifyViewedByTraveler() {
            verify(port, atLeastOnce()).view(any(), any(), eq(TRAVELER_ID), any());
            verify(port, never()).view(any(), any(), isNull(), any());
        }

        @Test
        @DisplayName("acceptation : la réponse est calculée pour le voyageur")
        void acceptBid_viewsAsTraveler() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bidService.setSupplementSummaryPort(port);
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);
            when(bidRepository.findByIdForUpdate(BID_ID)).thenReturn(Optional.of(bid));
            when(announcementRepository.findByIdForUpdate(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));

            bidService.acceptBid(BID_ID, TRAVELER_UID);

            verifyViewedByTraveler();
        }

        @Test
        @DisplayName("refus de la demande : la réponse est calculée pour le voyageur")
        void rejectBid_viewsAsTraveler() {
            AnnouncementEntity announcement = buildAnnouncement();
            bidService.setSupplementSummaryPort(port);
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);
            when(bidRepository.findById(BID_ID)).thenReturn(Optional.of(buildBid()));
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));

            bidService.rejectBid(BID_ID, TRAVELER_UID, new BidRejectRequest("NO_CAPACITY"));

            verifyViewedByTraveler();
        }

        @Test
        @DisplayName("confirmation de présence et refus du colis : réponse calculée pour le voyageur")
        void confirmPresenceAndRefuseParcel_viewAsTraveler() {
            stubAcceptedBid(buildTraveler());
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);

            bidService.confirmPresence(BID_ID, TRAVELER_UID);
            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            verifyViewedByTraveler();
        }

        @Test
        @DisplayName("listes du voyageur (trajet, mes colis) : calculées pour lui")
        void travelerLists_viewAsTraveler() {
            AnnouncementEntity announcement = buildAnnouncement();
            BidEntity bid = buildBid();
            bid.setStatus(BidStatus.ACCEPTED);
            bidService.setSupplementSummaryPort(port);
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);
            when(announcementRepository.findById(ANNOUNCEMENT_ID)).thenReturn(Optional.of(announcement));
            when(userRepository.findByFirebaseUid(TRAVELER_UID)).thenReturn(Optional.of(buildTraveler()));
            when(bidRepository.findByAnnouncementId(ANNOUNCEMENT_ID)).thenReturn(List.of(bid));
            when(bidRepository.findByTravelerIdFiltered(eq(TRAVELER_ID), isNull(), isNull(), isNull(),
                    eq(BidStatus.NEGOTIATION_STATUSES), any())).thenReturn(new PageImpl<>(List.of(bid)));
            when(userRepository.findAllById(any())).thenReturn(List.of(buildSender()));

            bidService.getBidsForAnnouncement(ANNOUNCEMENT_ID, TRAVELER_UID);
            bidService.getTravelerBids(TRAVELER_UID, null, null, null, 0, 20);

            verify(port, times(2)).view(any(), any(), eq(TRAVELER_ID), any());
            verify(port, never()).view(any(), any(), isNull(), any());
        }

        @Test
        @DisplayName("refus du colis après un supplément refusé ou expiré : pas compté à l'expéditeur")
        void refuseParcel_afterADeclinedSupplement_doesNotCountAgainstTheSender() {
            UserEntity sender = buildSender();
            sender.setRefusedCount(1);
            BidEntity bid = stubAcceptedBid(buildTraveler());
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(port.excusesParcelRefusal(BID_ID)).thenReturn(true);
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            assertThat(bid.getStatus()).isEqualTo(BidStatus.PARCEL_REFUSED);
            assertThat(sender.getRefusedCount()).isEqualTo(1);
            verify(userRepository, never()).save(sender);
        }

        @Test
        @DisplayName("refus du colis sans supplément refusé : compté comme avant")
        void refuseParcel_withoutDeclinedSupplement_countsAsBefore() {
            UserEntity sender = buildSender();
            sender.setRefusedCount(1);
            stubAcceptedBid(buildTraveler());
            when(userRepository.findById(SENDER_ID)).thenReturn(Optional.of(sender));
            when(port.view(any(), any(), any(), any())).thenReturn(BidSupplementView.NONE);

            bidService.refuseParcel(BID_ID, TRAVELER_UID, "Colis non conforme", null);

            assertThat(sender.getRefusedCount()).isEqualTo(2);
            verify(userRepository).save(sender);
        }
    }

    // ─── Destinataire désigné par identifiant (POST /announcements/{id}/bids) ───

    @Nested
    @DisplayName("createBid : destinataire par identifiant")
    class RecipientByUsername {

        private final UUID accountId = UUID.randomUUID();

        @BeforeEach
        void setupHttpRequest() {
            lenient().when(httpRequest.getHeader("X-Forwarded-For")).thenReturn(null);
            lenient().when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        }

        private void stubCommon(UserEntity sender, AnnouncementEntity a, UserEntity traveler) {
            lenient().when(pawapayProperties.enabled()).thenReturn(true);
            when(userRepository.findByFirebaseUid(SENDER_UID)).thenReturn(Optional.of(sender));
            when(announcementRepository.findById(a.getId())).thenReturn(Optional.of(a));
            if (traveler != null) {
                when(userRepository.findById(traveler.getId())).thenReturn(Optional.of(traveler));
            }
            lenient().when(bidRepository.existsBySenderIdAndAnnouncementIdAndStatusIn(any(), any(), any()))
                    .thenReturn(false);
            lenient().when(bidRepository.save(any(BidEntity.class))).thenAnswer(inv -> {
                BidEntity b = inv.getArgument(0);
                setId(b, BID_ID);
                return b;
            });
        }

        private AnnouncementEntity cashAnnouncement() {
            AnnouncementEntity a = buildAnnouncement();
            a.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.STRIPE,
                    com.yadony.api.payments.cash.PaymentMethod.CASH));
            return a;
        }

        private BidRequest request(String method, String name, String phone, String username) {
            return new BidRequest(BigDecimal.valueOf(5), "Vêtements", "CLOTHING", name, phone, true, method,
                    "MOBILE_MONEY".equals(method) ? "+221771234567" : null,
                    "MOBILE_MONEY".equals(method) ? "SN" : null, null, null, null, null, null, null, null, username);
        }

        @Test
        @DisplayName("espèces + identifiant : compte désigné, @identifiant, numéro nul, audit sans numéro")
        void cash_byUsername_designatesAccount() {
            UserEntity sender = buildSender();
            AnnouncementEntity a = cashAnnouncement();
            stubCommon(sender, a, null);
            when(recipientResolver.resolve(SENDER_ID, "awa.diallo"))
                    .thenReturn(new com.yadony.api.common.RecipientAccount(accountId, "awa.diallo"));

            BidResponse r = bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    request("CASH", null, null, "awa.diallo"), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            BidEntity bid = captor.getValue();
            assertThat(bid.getRecipientUserId()).isEqualTo(accountId);
            assertThat(bid.getRecipientName()).isEqualTo("@awa.diallo");
            assertThat(bid.getRecipientPhone()).isNull();
            verify(auditService).log(eq("BID"), eq(BID_ID), eq("RECIPIENT_DESIGNATED_BY_USERNAME"),
                    eq(SENDER_ID), argThat(m -> !m.toString().contains("+221")));
            assertThat(r).isNotNull();
        }

        @Test
        @DisplayName("mobile money + identifiant : compte désigné, numéro nul")
        void mobileMoney_byUsername_designatesAccount() {
            UserEntity sender = buildSender();
            sender.setKycStatus(com.yadony.api.auth.KycStatus.VERIFIED);
            UserEntity traveler = buildTraveler();
            traveler.setMobileMoneyStatus(com.yadony.api.auth.MobileMoneyPayoutStatus.ACTIVE);
            traveler.setMobileMoneyCurrency("XOF");
            traveler.setMobileMoneyCurrencyList(java.util.List.of("XOF"));
            AnnouncementEntity a = buildAnnouncement();
            a.setTravelerId(traveler.getId());
            a.setAcceptedPaymentMethods(java.util.EnumSet.of(com.yadony.api.payments.cash.PaymentMethod.CASH));
            a.setCurrency("XOF");
            stubCommon(sender, a, traveler);
            when(recipientResolver.resolve(SENDER_ID, "awa.diallo"))
                    .thenReturn(new com.yadony.api.common.RecipientAccount(accountId, "awa.diallo"));

            bidService.createBid(a.getId(), SENDER_UID, request("MOBILE_MONEY", null, null, "awa.diallo"), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository, atLeastOnce()).save(captor.capture());
            BidEntity bid = captor.getValue();
            assertThat(bid.getRecipientUserId()).isEqualTo(accountId);
            assertThat(bid.getRecipientPhone()).isNull();
            assertThat(bid.getPaymentMethod()).isEqualTo(com.yadony.api.payments.cash.PaymentMethod.MOBILE_MONEY);
        }

        @Test
        @DisplayName("aucun destinataire : 422 recipient-required, rien d'enregistré")
        void noRecipient_422() {
            UserEntity sender = buildSender();
            AnnouncementEntity a = cashAnnouncement();
            stubCommon(sender, a, null);

            assertThatThrownBy(() -> bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    request("CASH", null, null, null), httpRequest))
                    .isInstanceOfSatisfying(YadonyBusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo("recipient-required"));
            verify(bidRepository, never()).save(any());
        }

        @Test
        @DisplayName("nom + numéro seuls (non-régression) : colis par numéro, aucun compte désigné, pas d'audit")
        void nameAndPhone_nonRegression() {
            UserEntity sender = buildSender();
            AnnouncementEntity a = cashAnnouncement();
            stubCommon(sender, a, null);

            bidService.createBid(ANNOUNCEMENT_ID, SENDER_UID,
                    request("CASH", "Aminata Diallo", "+221701234567", null), httpRequest);

            ArgumentCaptor<BidEntity> captor = ArgumentCaptor.forClass(BidEntity.class);
            verify(bidRepository).save(captor.capture());
            assertThat(captor.getValue().getRecipientUserId()).isNull();
            assertThat(captor.getValue().getRecipientName()).isEqualTo("Aminata Diallo");
            assertThat(captor.getValue().getRecipientPhone()).isEqualTo("+221701234567");
            verify(auditService, never()).log(any(), any(), eq("RECIPIENT_DESIGNATED_BY_USERNAME"), any(), any());
        }
    }
}
